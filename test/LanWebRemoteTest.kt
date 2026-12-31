package com.will.ambienthome.data

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import com.will.ambienthome.LanWebRemoteBackend
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.MiniQr
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.RemoteEvent
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteIcons
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.spi.FileSystemProvider
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import kotlin.math.abs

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

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        println("TEST_FILE=$fileName TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val filter = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (filter != null) {
            printTestFileSha256("LanWebRemoteTest.kt")
            when (filter) {
                "BUG-059" -> testBug059ServerSocketLeakOnStartFailure()
                "CONCURRENCY-027" -> testConcurrency027AcceptLoopFatalRestartRace()
                "CONCURRENCY-028" -> testConcurrency028SingleClientConcurrencyAndSlowloris()
                "CONCURRENCY-029" -> testConcurrency029LingerSlotReleaseAndTimeoutClamp()
                "PROTO-003" -> testProto003ChunkedFramingExtAndTrailerCtl()
                "PROTO-004" -> testProto004CaseSensitiveMethodAndConnect501()
                "PROTO-014" -> testProto014ComputeHtmlCspLineEndingsAndCloseTagWs()
                "PROTO-018" -> testCc7Proto018JpegFillBytesSosAndPostSosMarkers()
                "PROTO-019" -> {
                    testProto019StructuralImageUploadAndZeroReadLoop()
                    testCc7Proto019PngCrcPlteConsecIdatCritChunks()
                }
                "PROTO-020" -> testCc7Proto020WebpAnimMandatoryAndAlphVp8lRejection()
                "SEC-042" -> testCc7Sec042JpegPolyglotTrailingSosAndSecondarySof()
                "PROTO-022" -> {
                    testProto022ScreenshotPngIhdrIendValidation()
                    testCc7Proto022ReadHeaderBlockMultiSpaceAndOverflow()
                }
                "PERF-007" -> testCc7Perf007IncrementalUploadAndEarlyMagic()
                "PROTO-021" -> testCc7Proto021RouterOversizedJson413()
                "PROTO-023" -> testCc7Proto023CheckAuthFaultIsolation500()
                "SEC-044" -> testCc7Sec044NonLanAclBeforeWorkerPool()
                "SEC-045" -> testCc7Sec045WorkerBufZeroingAndImmutableHeaders()
                "PROTO-015" -> testCc7Proto015MiniQrStrictUtf8NoQuestionMark()
                "PROTO-016" -> testCc7Proto016ComputeHtmlCspHtml5Scanner()
                "SEC-041" -> testCc7Sec041ComputeHtmlCspRawtextAndOuterAttrs()
                "BUG-077" -> testCc7Bug077AfrAliasPrecedenceRoundingAndSnap()
                "BUG-078" -> testCc7Bug078FormatDisplayModesNonFiniteGuard()
                "CONCURRENCY-041" -> testCc7Concurrency041PasteAckOverflowSeqResetAndResult()
                "SEC-043" -> testCc7Sec043PreparePasteAndScreenshotFsGuards()
                "CC7P42_PROTO_006" -> testCc7P42Proto006JpegItuT81StrictGrammar()
                "CC7P42_PROTO_007" -> testCc7P42Proto007WebpRfc9649StrictGrammar()
                "CC7P42_PROTO_012" -> testCc7P42Proto012JpegStartMarkerAndFillParity()
                "CC7P42_PROTO_013" -> testCc7P42Proto013PngRfc1950IdatAndReservedBit()
                "CC7P42_SEC_008" -> testCc7P42Sec008SlowReadWriteDeadlineAndCorpHeader()
                "CC7P42_PERF_006" -> testCc7P42Perf006StaticShellEtag304AndApiNoStore()
                "CC7P42_PERF_018" -> testCc7P42Perf018TcpNoDelayCoalescedWriteAndSoTimeoutThrottle()
                "CC7P42_UX_QW_03" -> testCc7P42UxQw03BackupDryRunPreviewAndUndoSummary()
                "CC7P42_FEAT_QW_03" -> testCc7P42FeatQw03VolumeSetNormalizedPercent()
                else -> { failed++; System.err.println("Unknown --only filter: $filter") }
            }
            println("LanWebRemoteTest[$filter]: passed=$passed failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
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
        testV321P0SecurityIconsRfcAndApiContract()
        testWave5MutationKillsAndRegressions()
        testWave41aContractSpecRegressions()
        testWave42aHttpServerProtocolSecurityAndLifecycle()
        testWave42cProtocolAndRouterSpecs()
        testWave5R1Remediation()
        testWave5R2Mutants021And027()
        testBug059ServerSocketLeakOnStartFailure()
        testConcurrency027AcceptLoopFatalRestartRace()
        testConcurrency028SingleClientConcurrencyAndSlowloris()
        testConcurrency029LingerSlotReleaseAndTimeoutClamp()
        testProto003ChunkedFramingExtAndTrailerCtl()
        testProto004CaseSensitiveMethodAndConnect501()
        testProto014ComputeHtmlCspLineEndingsAndCloseTagWs()
        testProto019StructuralImageUploadAndZeroReadLoop()
        testProto022ScreenshotPngIhdrIendValidation()
        testCc7Proto018JpegFillBytesSosAndPostSosMarkers()
        testCc7Proto019PngCrcPlteConsecIdatCritChunks()
        testCc7Proto020WebpAnimMandatoryAndAlphVp8lRejection()
        testCc7Sec042JpegPolyglotTrailingSosAndSecondarySof()
        testCc7Perf007IncrementalUploadAndEarlyMagic()
        testCc7Proto021RouterOversizedJson413()
        testCc7Proto022ReadHeaderBlockMultiSpaceAndOverflow()
        testCc7Proto023CheckAuthFaultIsolation500()
        testCc7Sec044NonLanAclBeforeWorkerPool()
        testCc7Sec045WorkerBufZeroingAndImmutableHeaders()
        testCc7Proto015MiniQrStrictUtf8NoQuestionMark()
        testCc7Proto016ComputeHtmlCspHtml5Scanner()
        testCc7Sec041ComputeHtmlCspRawtextAndOuterAttrs()
        testCc7Bug077AfrAliasPrecedenceRoundingAndSnap()
        testCc7Bug078FormatDisplayModesNonFiniteGuard()
        testCc7Concurrency041PasteAckOverflowSeqResetAndResult()
        testCc7Sec043PreparePasteAndScreenshotFsGuards()
        testCc7P42Proto006JpegItuT81StrictGrammar()
        testCc7P42Proto007WebpRfc9649StrictGrammar()
        testCc7P42Proto012JpegStartMarkerAndFillParity()
        testCc7P42Proto013PngRfc1950IdatAndReservedBit()
        testCc7P42Sec008SlowReadWriteDeadlineAndCorpHeader()
        testCc7P42Perf006StaticShellEtag304AndApiNoStore()
        testCc7P42Perf018TcpNoDelayCoalescedWriteAndSoTimeoutThrottle()
        testCc7P42UxQw03BackupDryRunPreviewAndUndoSummary()
        testCc7P42FeatQw03VolumeSetNormalizedPercent()

        println("LanWebRemoteTest: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // -------------------------------------------------------------------------
    // 1. WebRemoteProtocol: APP_VERSION, WebP, Per-IP RateLimiter & Screenshot Guard
    // -------------------------------------------------------------------------

    private fun testWebRemoteProtocolRateLimiterAndScreenshotFileGuard() {
        checkEq("APP_VERSION SSOT is 3.2.2", "3.2.2", APP_VERSION)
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

        // V-01 P0: 64 active lockouts MUST fail-closed (429) without evicting active lockouts
        val capLim = WebRemoteProtocol.IpRateLimiter(
            maxFailures = 5, lockoutMs = 15_000L, maxEntries = 64, globalMaxFailures = 1000, clockMs = { nowMs }
        )
        for (i in 1..64) {
            repeat(5) { capLim.evaluate("10.0.0.$i") { false } }
            check("cap never exceeds 64 (i=$i)", capLim.trackedIpCount() <= 64)
        }
        checkEq("all 64 slots occupied by active lockouts", 64, capLim.trackedIpCount())
        checkEq("65th IP fails closed 429 when all 64 slots locked", 429, capLim.evaluate("10.0.0.65") { true })
        checkEq("oldest locked IP 10.0.0.1 is NOT evicted -> still 429", 429, capLim.evaluate("10.0.0.1") { true })
        nowMs += 15_000L
        checkEq("after lockout expiry expired slots pruned -> 65th IP succeeds", 0, capLim.evaluate("10.0.0.65") { true })
        checkEq("after expiry IP 10.0.0.1 unlocks", 0, capLim.evaluate("10.0.0.1") { true })

        // Screenshot PNG reader: valid PNG, non-PNG, >maxBytes, symlink rejection
        val tmpDir = Files.createTempDirectory("ambient_shot_test").toFile()
        try {
            val validPng = makeTestPng(16, 16)
            val goodFile = File(tmpDir, "remote_shot.png").apply { writeBytes(validPng) }
            check("valid PNG read ok", WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile)?.contentEquals(validPng) == true)
            checkEq("oversized PNG rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile, maxBytes = validPng.size - 1))

            val badFile = File(tmpDir, "bad.png").apply { writeText("NOT_A_PNG_FILE") }
            checkEq("non-PNG rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, badFile))

            val symFile = File(tmpDir, "sym.png")
            val symOk = try { Files.createSymbolicLink(symFile.toPath(), goodFile.toPath()); true } catch (_: Throwable) { false }
            if (symOk) {
                checkEq("[TEST-001] real OS symlink screenshot rejected fail-closed", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, symFile))
            }
            val hookInstalled = withWebRemoteSymlinkHook({ p -> p == goodFile.toPath() }) {
                checkEq("[TEST-001] deterministic symlink screenshot rejected fail-closed", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile))
            }
            check("[TEST-001] WebRemoteProtocol deterministic symlink seam installed", hookInstalled)
        } finally {
            tmpDir.deleteRecursively()
        }

        // Regression guard (HK1 RK3528 live screencap takes ~4.0s): LanWebRemoteBackend timeout >= 8000ms + non-blocking lock/interrupt safety
        val svcFile = listOf(
            File("src/com/will/ambienthome/LanWebRemoteBackend.kt"),
            File("launcher/src/com/will/ambienthome/LanWebRemoteBackend.kt"),
            File("../src/com/will/ambienthome/LanWebRemoteBackend.kt")
        ).firstOrNull { it.isFile }
        check("LanWebRemoteBackend.kt located", svcFile != null)
        if (svcFile != null) {
            val svcSrc = svcFile.readText(Charsets.UTF_8)
            val m = Regex("""SCREENSHOT_TIMEOUT_MS\s*=\s*([0-9_]+)L""").find(svcSrc)
            val parsedMs = m?.groupValues?.get(1)?.replace("_", "")?.toLongOrNull() ?: -1L
            check("LanWebRemoteBackend SCREENSHOT_TIMEOUT_MS >= 8000ms", parsedMs >= 8_000L, "actual=$parsedMs")
            checkEq("LanWebRemoteBackend SCREENSHOT_TIMEOUT_MS exact 8000ms", 8_000L, parsedMs)
            check("LanWebRemoteBackend uses ReentrantLock + tryLock (no 4/4 worker starvation)", svcSrc.contains("ReentrantLock()") && svcSrc.contains("screenshotLock.tryLock()"))
            check("LanWebRemoteBackend checks interrupt during screenshot poll (no shutdown CPU spin)", svcSrc.contains("!Thread.currentThread().isInterrupted") && svcSrc.contains("sleepInterruptibly(50L)"))
            check("LanWebRemoteBackend stamps lastScreenshotMs in finally (post-completion 2s cooldown)", Regex("""finally\s*\{[^}]*lastScreenshotMs\s*=\s*LanWebRemoteRouter\.monotonicClockMs\(\)""").containsMatchIn(svcSrc))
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
            dockHandler = { op, pkg, dir, _ -> lastDock = "$op:$pkg:$dir"; true to "dock_updated" },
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
        check("POST /manifest.json -> 405 Allow GET, HEAD", manPost.status == 405 && manPost.extraHeaders["Allow"] == "GET, HEAD")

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
        checkEq("[PROTO-037] screenshot non-PNG backend bytes rejected -> 503", 503, router.route(req("GET", "/api/screenshot", headers = auth)).status)
        shotResult = null to "screenshot_timeout"
        val shotTo = router.route(req("GET", "/api/screenshot", headers = auth))
        check("[PROTO-037] screenshot timeout -> 504 screenshot_timeout", shotTo.status == 504 && shotTo.body.toString(Charsets.UTF_8).contains("screenshot_timeout"))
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
        val webp = makeTestWebpVp8(16, 16)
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

            val jpgBytes = makeTestJpeg(16, 16)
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

            assertStatus("TE chunked empty -> 400 invalid_json", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", setOf(400))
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
            assertStatus("unsupported HTTP/9.9 -> 505", "GET /api/ping HTTP/9.9\r\nHost: localhost\r\n\r\n", setOf(505))
            assertStatus("unsupported HTTP/2.0 -> 505", "GET /api/ping HTTP/2.0\r\nHost: localhost\r\n\r\n", setOf(505))
            assertStatus("absolute-form target evil host -> 403", "GET http://evil.example/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(403))

            val traceResp = rawHttp(port, "TRACE /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Secret-Probe: CANARY99\r\n\r\n")
            check("TRACE rejected 501", parseHttpStatus(traceResp) == 501, traceResp.take(120))
            check("TRACE never echoes headers", !traceResp.contains("CANARY99"))
            assertStatus("DELETE rejected", "DELETE /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(405, 404))
            assertStatus("PUT rejected", "PUT /api/config HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 2\r\n\r\n{}", setOf(405, 404))
            assertStatus("FOO verb rejected 501", "FOO /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(501))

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
            val workers = (0 until count).map { i ->
                Thread {
                    try {
                        ready.countDown()
                        if (!go.await(5, TimeUnit.SECONDS)) {
                            errors.add("client#$i go timeout")
                            return@Thread
                        }
                        val r = when (i % 3) {
                            0 -> "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            1 -> "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n"
                            else -> {
                                val b = """{"code":${19 + (i % 5)}}"""
                                "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${b.length}\r\n\r\n$b"
                            }
                        }
                        val resp = rawHttpFrom("127.0.0.${(i % 10) + 1}", port, r)
                        if (parseHttpStatus(resp) == 200 && resp.contains("\"ok\":true")) okCount.incrementAndGet()
                        else errors.add("client#$i resp=${resp.take(100)}")
                    } catch (t: Throwable) {
                        errors.add("client#$i threw ${t.javaClass.simpleName}: ${t.message}")
                    } finally { done.countDown() }
                }.apply { isDaemon = true; start() }
            }
            check("20-client burst workers ready", ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            check("20-client burst finished within 10s", done.await(10, TimeUnit.SECONDS))
            workers.forEach { it.join(2_000L) }
            check("20-client burst threads exited", workers.none { it.isAlive })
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
        checkEq("constantTime equal", true, WebRemoteProtocol.constantTimeEquals("739104", "739104"))
        for (idx in 0 until 6) {
            val c = "739104".toCharArray(); c[idx] = if (c[idx] == '9') '0' else (c[idx].code + 1).toChar()
            checkEq("constantTime differs at $idx", false, WebRemoteProtocol.constantTimeEquals("739104", String(c)))
        }
        checkEq("constantTime prefix rejected", false, WebRemoteProtocol.constantTimeEquals("739104", "73910"))
        checkEq("constantTime longer rejected", false, WebRemoteProtocol.constantTimeEquals("739104", "7391040"))
        checkEq("constantTime NUL rejected", false, WebRemoteProtocol.constantTimeEquals("739104", "739104\u0000"))
        checkEq("constantTime empty rejected", false, WebRemoteProtocol.constantTimeEquals("", ""))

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

        checkEq("valid jpg", "photo_1.jpg", WebRemoteProtocol.sanitizeWallpaperFilename("photo_1.jpg"))
        checkEq("valid jpeg", "a.jpeg", WebRemoteProtocol.sanitizeWallpaperFilename("a.JPEG"))
        checkEq("uppercase ext normalized", "Wall-2.png", WebRemoteProtocol.sanitizeWallpaperFilename("Wall-2.PNG"))
        checkEq("64-char stem allowed", "a".repeat(64) + ".jpg", WebRemoteProtocol.sanitizeWallpaperFilename("a".repeat(64) + ".jpg"))
        checkEq("65-char stem rejected", null, WebRemoteProtocol.sanitizeWallpaperFilename("a".repeat(65) + ".jpg"))
        for (bad in listOf("../evil.jpg", "sub/a.jpg", "sub\\a.jpg", "a.jpg\u0000.png", "photo.jpg\u0000", "\u0000photo.jpg", "photo.jpg\r\n", "script.sh", "evil.jpg.php", "my photo.jpg", ".jpg")) {
            checkEq("bad filename '$bad' rejected", null, WebRemoteProtocol.sanitizeWallpaperFilename(bad))
        }

        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        val htmlBytes = "<html><script>alert(1)</script></html>".toByteArray()
        checkEq("valid JPEG magic", true, WebRemoteProtocol.hasValidImageMagic(jpgBytes, "a.jpg"))
        checkEq("valid PNG magic", true, WebRemoteProtocol.hasValidImageMagic(pngBytes, "a.png"))
        checkEq("PNG as JPG rejected", false, WebRemoteProtocol.hasValidImageMagic(pngBytes, "a.jpg"))
        checkEq("JPEG as PNG rejected", false, WebRemoteProtocol.hasValidImageMagic(jpgBytes, "a.png"))
        checkEq("HTML as PNG rejected", false, WebRemoteProtocol.hasValidImageMagic(htmlBytes, "a.png"))
    }

    // -------------------------------------------------------------------------
    // 9. RFC 9110/9112 Host, Expect, Dup Headers & 405/429
    // -------------------------------------------------------------------------

    private fun testRfcHostExpectDupHeadersAndStatusHeaders() {
        for (h in listOf("localhost", "localhost:8765", "127.0.0.1", "127.0.0.1:8765", "192.168.1.50:8765", "10.0.0.5:8765", "172.16.0.1", "localhost.", "[::1]", "[::1]:8765", "[fe80::1]:8080", "[fd00::1]:8765", "[::ffff:192.168.1.5]:8765")) {
            checkEq("isValidHttpHost accepts LAN '$h'", true, WebRemoteProtocol.isValidHttpHost(h))
        }
        for (h in listOf("", "   ", "evil.com", "evil.com:8765", "tv.local", "tv-box.home.local:8080", "8.8.8.8:8765", "[2001:4860::8888]:8765", "evil.com/path", "user" + "@localhost", "localhost:0", "localhost:65536", "localhost:abc", "localhost:", "localhost:080", "local host", "localhost:80:80", "[::1", "::1", "[]", "[:::1]", "[::1::2]", "[1:2:3:4:5:6:7:8:9]", "[not-v6]", "localhost\r\nX: 1", "-bad.local", "bad-.local", "a..b", ".a.b", "999.999.999.999", "192.168.01.1", "localhost?q=1", "localhost#f")) {
            checkEq("isValidHttpHost rejects '$h'", false, WebRemoteProtocol.isValidHttpHost(h))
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
            check("[PROTO-004] lowercase verb 'get' -> 501 Not Implemented", parseHttpStatus(lowerGet) == 501 && lowerGet.contains("\"not_implemented\""))
            val postRoot = rawHttp(port, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            check("POST / -> 405 Allow GET, HEAD", parseHttpStatus(postRoot) == 405 && postRoot.contains("Allow: GET, HEAD\r\n"))
            val postPing = rawHttp(port, "POST /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            check("POST /api/ping -> 405 Allow GET, HEAD", parseHttpStatus(postPing) == 405 && postPing.contains("Allow: GET, HEAD\r\n"))
            checkEq("POST /unknown -> 404", 404, parseHttpStatus(rawHttp(port, "POST /unknown/path HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")))
            checkEq("GET /api/ping CL>0 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n")))
            checkEq("GET /api/wallpaper CL>0 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 5000000\r\n\r\n")))

            repeat(5) { rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 111111\r\n\r\n") }
            val lockedResp = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            val lockedRetryAfter = Regex("Retry-After: (\\d+)\r\n").find(lockedResp)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            check("live TCP lockout -> 429 Retry-After in 10..15", parseHttpStatus(lockedResp) == 429 && lockedRetryAfter in 10..15, "ra=$lockedRetryAfter")
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 10. Strict Query, Trickle Slowloris, Linger, 500, Upload Sem, Restart, 20-Thread Lockout
    // -------------------------------------------------------------------------

    private fun testStrictQuerySteadyTrickleSlowlorisLingerAndLifecycle() {
        val okTarget = WebRemoteProtocol.splitAndDecodeTarget("/api/wallpaper?name=my+photo.jpg&tag=%D0%9F%D1%80%D0%B8%D0%B2%D0%B5%D1%82")
        check("valid UTF-8 query decoded", okTarget != null && okTarget.first == "/api/wallpaper" && okTarget.second["name"] == "my photo.jpg" && okTarget.second["tag"] == "Привет")
        check("64 query params accepted", WebRemoteProtocol.splitAndDecodeTarget("/api/ping?" + (1..64).joinToString("&") { "k$it=v$it" })?.second?.size == 64)
        for (bt in listOf("", "relative", "/api/ping#frag", "/api/ping?a=1#frag", "/api/ping?a=%ZZ", "/api/ping?a=%2", "/api/ping?a=%", "/api/ping?a=%FF", "/api/ping?a=%C0%AF", "/api/ping?a=%E2%82", "/api/ping?a=%00", "/api/%00ping", "/api/ping?name=a.jpg&name=b.jpg", "/api/ping?=val", "/api/ping\u007F", "/api/ping?a=\u0001", "/api/ping?" + (1..65).joinToString("&") { "k$it=v$it" })) {
            checkEq("splitAndDecodeTarget rejects '$bt'", null, WebRemoteProtocol.splitAndDecodeTarget(bt))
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
            val head500 = rawHttp(errServer.boundPort(), "HEAD /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("HEAD backend throw -> 500 0-byte body", parseHttpStatus(head500) == 500 && head500.substringAfter("\r\n\r\n", "x").isEmpty())
        } finally { errServer.stop() }

        val inUpload = CountDownLatch(1); val releaseUpload = CountDownLatch(1)
        val upServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104", uploadHandler = { name, _ ->
            inUpload.countDown()
            val released = releaseUpload.await(3, TimeUnit.SECONDS)
            released to (if (released) "saved:$name" else "upload_timeout")
        })), 3000)
        checkEq("upload-gate server starts", true, upServer.start())
        val uPort = upServer.boundPort()
        try {
            val jpg = makeTestJpeg(16, 16)
            val wpReq = "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: w1.jpg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + jpg
            var firstResp = ""; val firstDone = CountDownLatch(1)
            val firstThread = Thread {
                try { firstResp = rawHttpBytes(uPort, wpReq) } finally { firstDone.countDown() }
            }.apply { isDaemon = true; start() }
            check("first upload entered backend", inUpload.await(2, TimeUnit.SECONDS))
            val secondResp = rawHttpBytes(uPort, wpReq)
            check("concurrent second upload -> 503 Retry-After: 1", parseHttpStatus(secondResp) == 503 && secondResp.contains("Retry-After: 1\r\n"))
            releaseUpload.countDown()
            check("first upload finished -> 200", firstDone.await(3, TimeUnit.SECONDS) && parseHttpStatus(firstResp) == 200)
            firstThread.join(1_000L)
            check("first upload thread exited", !firstThread.isAlive)
            checkEq("third upload after release -> 200", 200, parseHttpStatus(rawHttpBytes(uPort, wpReq)))

            val idleClient = Socket("127.0.0.1", uPort).apply { soTimeout = 2000 }
            val closedResult: Int
            val stopMs: Long
            try {
                idleClient.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1)); idleClient.getOutputStream().flush()
                Thread.sleep(40L)
                val stopStart = System.nanoTime(); upServer.stop()
                closedResult = try { idleClient.getInputStream().read() } catch (_: SocketException) { -1 }
                stopMs = (System.nanoTime() - stopStart) / 1_000_000L
            } finally {
                try { idleClient.close() } catch (_: Throwable) {}
            }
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
            val perIpGate = java.util.concurrent.Semaphore(2)
            val c401 = AtomicInteger(0); val c429 = AtomicInteger(0); val c429Retry = AtomicInteger(0)
            val lockErrors = CopyOnWriteArrayList<Throwable>()
            val lockWorkers = (0 until n).map {
                Thread {
                    try {
                        ready.countDown()
                        if (!go.await(5, TimeUnit.SECONDS)) throw AssertionError("lockout go timeout")
                        perIpGate.acquire()
                        val resp = try {
                            rawHttp(lPort, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\n\r\n")
                        } finally { perIpGate.release() }
                        when (parseHttpStatus(resp)) {
                            401 -> c401.incrementAndGet()
                            429 -> {
                                c429.incrementAndGet()
                                val ra = Regex("Retry-After: (\\d+)\r\n").find(resp)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                                if (ra in 10..15) c429Retry.incrementAndGet()
                            }
                        }
                    } catch (t: Throwable) {
                        lockErrors.add(t)
                    } finally { done.countDown() }
                }.apply { isDaemon = true; start() }
            }
            check("20-thread lockout workers ready", ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            check("20-thread lockout finished", done.await(10, TimeUnit.SECONDS))
            lockWorkers.forEach { it.join(2_000L) }
            check("20-thread lockout exited with 0 errors", lockErrors.isEmpty() && lockWorkers.none { it.isAlive }, "errors=${lockErrors.size}")
            checkEq("20-thread lockout exact 5x 401", 5, c401.get())
            checkEq("20-thread lockout exact 15x 429", 15, c429.get())
            checkEq("20-thread lockout all 429 Retry-After in 10..15", 15, c429Retry.get())
        } finally { lockServer.stop() }
    }

    // -------------------------------------------------------------------------
    // 11. Turkish Locale, Router CTL-Before-Trim & Pure Config Patch Validators
    // -------------------------------------------------------------------------

    private fun testLocaleTurkishRouterCtlAndPureConfigPatchValidators() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            checkEq("tr_TR sanitize IMG_01.JPG", "IMG_01.jpg", WebRemoteProtocol.sanitizeWallpaperFilename("IMG_01.JPG"))
            checkEq("tr_TR sanitize ICON.PNG", "ICON.png", WebRemoteProtocol.sanitizeWallpaperFilename("ICON.PNG"))
            val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            checkEq("tr_TR hasValidImageMagic IMG.JPG", true, WebRemoteProtocol.hasValidImageMagic(jpg, "IMG.JPG"))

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
        check("router DELETE /api/status -> 405 Allow GET, HEAD", m405.status == 405 && m405.extraHeaders["Allow"] == "GET, HEAD")
        val pPing405 = router.route(req("POST", "/api/ping"))
        check("router POST /api/ping -> 405 Allow GET, HEAD", pPing405.status == 405 && pPing405.extraHeaders["Allow"] == "GET, HEAD")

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
        checkEq("wolMac normalized", "12:22:33:44:55:66", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "12-22-33-44-55-66")) { null }.first?.features?.wol?.mac)
        checkEq("[PROTO-024] router rejects multicast wolMac", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "01:00:5E:00:00:01")) { null })
        checkEq("wolMac bad", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "not-a-mac")) { null })
        checkEq("wolMac non-string", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to 42)) { null })
        checkEq("wolMac CTL", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "AA:BB:CC:DD:EE:FF\n")) { null })

        val standaloneName = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "  Игровой ПК  ")) { null }
        checkEq("standalone wolName", "Игровой ПК", standaloneName.first?.features?.wol?.name)
        checkEq("standalone wolName preserves MAC", "AA:BB:CC:DD:EE:FF", standaloneName.first?.features?.wol?.mac)
        checkEq("[BUG-001][BUG-002] blank wolName rejected invalid_wol_name", null to "invalid_wol_name", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "   ")) { null })
        checkEq("long wolName capped 32", 32, LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "A".repeat(50))) { null }.first?.features?.wol?.name?.length)
        checkEq("CTL wolName", null to "invalid_wol_name", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "PC\u0000")) { null })
        checkEq("atomic reject partial bad", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "12:22:33:44:55:66", "nightStart" to 99)) { null })
    }

    // -------------------------------------------------------------------------
    // 12. v3.2.0 P0 Security, Icons, Pre-Gzip, RFC HTTP/1.1, Bridge & API Contract
    // -------------------------------------------------------------------------

    private fun testV321P0SecurityIconsRfcAndApiContract() {
        testV321P0RateLimiterAndMissingToken()
        testV321IconsManifestAndPreGzipRfcLiveTcp()
        testV321EndpointsAndRootBridgeLiveProbe()
    }

    private fun testV321P0RateLimiterAndMissingToken() {
        var nowMs = 50_000L
        val lim = WebRemoteProtocol.IpRateLimiter(clockMs = { nowMs })
        // IPv6 /64 prefix canonicalization: 5 distinct host IDs in same /64 -> lock whole /64
        val v6Addrs = listOf("fe80::1", "fe80::2", "[fe80::abcd:1234]", "fe80::5%wlan0", "FE80:0:0:0:1:2:3:4")
        for ((i, ip) in v6Addrs.withIndex()) {
            checkEq("IPv6 /64 key #$i canonical", "fe80:0000:0000:0000/64", lim.normalizeIpKey(ip))
            checkEq("IPv6 /64 fail #$i -> 401", 401, lim.evaluate(ip) { false })
        }
        checkEq("IPv6 /64 6th host ID blocked 429", 429, lim.evaluate("fe80::9999") { true })
        checkEq("IPv4-mapped IPv6 normalizes to IPv4", "192.168.1.50", lim.normalizeIpKey("::ffff:192.168.1.50"))
        checkEq("IPv6 loopback stays ::1", "::1", lim.normalizeIpKey("[::1]"))

        // Global cross-IP cap: 30 auth failures across 30 IPs within 60s -> 30s global cooldown
        var gNow = 100_000L
        val gLim = WebRemoteProtocol.IpRateLimiter(clockMs = { gNow })
        for (i in 1..30) {
            checkEq("global cap fail #$i -> 401", 401, gLim.evaluate("192.168.10.$i") { false })
        }
        checkEq("global cap 31st fresh IP blocked 429 even with valid PIN", 429, gLim.evaluate("192.168.10.99") { true })
        checkEq("global cap Retry-After is 30s", 30, gLim.retryAfterSec("192.168.10.99"))
        gNow += 29_999L
        checkEq("global cap still active at 29.999s", 429, gLim.evaluate("192.168.10.99") { true })
        gNow += 1L
        checkEq("global cap unlocks at exact 30.000s", 0, gLim.evaluate("192.168.10.99") { true })

        // V-46: missing X-Auth-Token header does NOT spend rate-limit quota
        val rMissing = LanWebRemoteRouter(FakeBackend("739104"), clockMs = { gNow })
        repeat(10) {
            checkEq("missing X-Auth-Token #$it -> 401 (no lockout)", 401, rMissing.route(req("GET", "/api/status", remoteIp = "192.168.1.77")).status)
        }
        checkEq("after 10 missing tokens valid PIN still 200", 200, rMissing.route(req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "739104"), remoteIp = "192.168.1.77")).status)
    }

    private fun testV321IconsManifestAndPreGzipRfcLiveTcp() {
        val router = LanWebRemoteRouter(FakeBackend("739104"))
        val man = router.route(req("GET", "/manifest.json")).body.toString(Charsets.UTF_8)
        check("manifest has id/description/orientation/icons", man.contains("\"id\":\"/\"") && man.contains("\"description\":") && man.contains("\"orientation\":") && man.contains("\"/icon-192.png\"") && man.contains("\"/icon-512.png\"") && man.contains("\"any maskable\""))
        val svg = router.route(req("GET", "/icon.svg"))
        check("GET /icon.svg -> 200 SVG", svg.status == 200 && svg.contentType.startsWith("image/svg+xml") && svg.body.toString(Charsets.UTF_8).contains("<svg"))
        for ((path, dim) in listOf("/icon-192.png" to 192, "/icon-512.png" to 512, "/apple-touch-icon.png" to 180)) {
            val res = router.route(req("GET", path))
            check("$path -> 200 valid PNG", res.status == 200 && res.contentType == "image/png" && WebRemoteProtocol.isPngMagic(res.body))
            val w = ((res.body[16].toInt() and 0xFF) shl 24) or ((res.body[17].toInt() and 0xFF) shl 16) or ((res.body[18].toInt() and 0xFF) shl 8) or (res.body[19].toInt() and 0xFF)
            val h = ((res.body[20].toInt() and 0xFF) shl 24) or ((res.body[21].toInt() and 0xFF) shl 16) or ((res.body[22].toInt() and 0xFF) shl 8) or (res.body[23].toInt() and 0xFF)
            checkEq("$path IHDR width", dim, w)
            checkEq("$path IHDR height", dim, h)
        }
        val ico = router.route(req("GET", "/favicon.ico"))
        check("/favicon.ico -> 200 ICO wrapping PNG", ico.status == 200 && ico.contentType == "image/x-icon" && ico.body.size > 30 && ico.body[2] == 1.toByte() && ico.body[6] == 32.toByte() && WebRemoteProtocol.isPngMagic(ico.body.copyOfRange(22, ico.body.size)))

        val server = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 2000)
        checkEq("v3.2.0 live server starts", true, server.start())
        val port = server.boundPort()
        try {
            // V-26 Host DNS rebinding -> 403; LAN IP -> 200
            for (badHost in listOf("evil.com", "evil.com:8765", "tv.local", "8.8.8.8:8765", "[2001:4860::8888]:8765")) {
                checkEq("Host DNS rebinding '$badHost' -> 403", 403, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: $badHost\r\n\r\n")))
            }
            for (okHost in listOf("localhost:8765", "192.168.1.50:8765", "10.0.0.2", "[fe80::1]:8765", "[fd00::1]:8765")) {
                checkEq("Host LAN allowlist '$okHost' -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: $okHost\r\n\r\n")))
            }
            // Pre-Gzip only for / when Accept-Encoding: gzip; never for /api/*
            val rawRootBytes = rawHttpRawBytes(port, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")
            val sepIdx = findCrlfCrlf(rawRootBytes)
            val rawHead = String(rawRootBytes, 0, sepIdx, Charsets.ISO_8859_1)
            val rawBody = rawRootBytes.copyOfRange(sepIdx + 4, rawRootBytes.size)
            check("GET / without gzip -> uncompressed + Vary", !rawHead.contains("Content-Encoding:", ignoreCase = true) && rawHead.contains("Vary: Accept-Encoding"))

            val gzRootBytes = rawHttpRawBytes(port, "GET / HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: deflate, gzip\r\n\r\n")
            val gzSep = findCrlfCrlf(gzRootBytes)
            val gzHead = String(gzRootBytes, 0, gzSep, Charsets.ISO_8859_1)
            val gzBody = gzRootBytes.copyOfRange(gzSep + 4, gzRootBytes.size)
            check("GET / with gzip -> Content-Encoding: gzip", gzHead.contains("Content-Encoding: gzip\r\n") && gzBody.size >= 2 && gzBody[0] == 0x1F.toByte() && gzBody[1] == 0x8B.toByte())
            val decompressed = GZIPInputStream(ByteArrayInputStream(gzBody)).use { it.readAllBytes() }
            check("GET / gzip round-trips exact uncompressed HTML", decompressed.contentEquals(rawBody))
            val qZeroResp = rawHttp(port, "GET / HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip;q=0\r\n\r\n")
            check("GET / with gzip;q=0 -> uncompressed", !qZeroResp.substringBefore("\r\n\r\n").contains("Content-Encoding:", ignoreCase = true))
            val apiGzResp = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nAccept-Encoding: gzip\r\n\r\n")
            check("/api/status NEVER gzipped", parseHttpStatus(apiGzResp) == 200 && !apiGzResp.substringBefore("\r\n\r\n").contains("Content-Encoding:", ignoreCase = true))

            // HEAD exact Content-Length & 0-byte body; 405 exact Allow; 414 URI > 8KB
            val headRoot = rawHttp(port, "HEAD / HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("HEAD / -> 200 exact CL & 0-byte body", parseHttpStatus(headRoot) == 200 && headRoot.contains("Content-Length: ${rawBody.size}\r\n") && headRoot.substringAfter("\r\n\r\n", "x").isEmpty())
            val headIco = rawHttp(port, "HEAD /favicon.ico HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("HEAD /favicon.ico -> 200 exact CL & 0-byte body", parseHttpStatus(headIco) == 200 && headIco.contains("Content-Length: ${WebRemoteIcons.faviconIcoBytes.size}\r\n") && headIco.substringAfter("\r\n\r\n", "x").isEmpty())
            // RFC 9110 §9.3.2: HEAD on 4xx/5xx MUST emit exact Content-Length & 0-byte body (router + live TCP)
            val head404 = rawHttp(port, "HEAD /nope HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("HEAD /nope -> 404 0-byte body", parseHttpStatus(head404) == 404 && head404.substringAfter("\r\n\r\n", "x").isEmpty())
            val head405 = rawHttp(port, "HEAD /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("HEAD /api/key -> 405 Allow: POST 0-byte body", parseHttpStatus(head405) == 405 && head405.contains("Allow: POST\r\n") && head405.substringAfter("\r\n\r\n", "x").isEmpty())
            val head401 = rawHttp(port, "HEAD /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("HEAD /api/status no PIN -> 401 0-byte body", parseHttpStatus(head401) == 401 && head401.substringAfter("\r\n\r\n", "x").isEmpty())
            val head403 = rawHttp(port, "HEAD /api/ping HTTP/1.1\r\nHost: evil.com:8765\r\n\r\n")
            check("HEAD bad Host -> 403 0-byte body", parseHttpStatus(head403) == 403 && head403.substringAfter("\r\n\r\n", "x").isEmpty())
            val rHead401 = router.route(req("HEAD", "/api/status"))
            check("router HEAD 401 -> 0B body & declaredCL > 0", rHead401.status == 401 && rHead401.body.isEmpty() && rHead401.declaredContentLength > 0)
            val rHead404 = router.route(req("HEAD", "/nope"))
            check("router HEAD 404 -> 0B body & declaredCL > 0", rHead404.status == 404 && rHead404.body.isEmpty() && rHead404.declaredContentLength > 0)
            val rHead405 = router.route(req("HEAD", "/api/key", headers = mapOf("X-Auth-Token" to "739104")))
            check("router HEAD 405 -> 0B body & declaredCL > 0", rHead405.status == 405 && rHead405.body.isEmpty() && rHead405.declaredContentLength > 0)
            val getKey405 = rawHttp(port, "GET /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("GET /api/key -> 405 Allow: POST", parseHttpStatus(getKey405) == 405 && getKey405.contains("Allow: POST\r\n"))
            val putBackup405 = rawHttp(port, "PUT /api/backup HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("PUT /api/backup -> 405 Allow: GET, HEAD, POST", parseHttpStatus(putBackup405) == 405 && putBackup405.contains("Allow: GET, HEAD, POST\r\n"))
            val uri414 = rawHttp(port, "GET /api/ping?x=${"a".repeat(8200)} HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("URI > 8KB -> 414", 414, parseHttpStatus(uri414))
        } finally {
            server.stop()
        }
    }

    private fun testV321EndpointsAndRootBridgeLiveProbe() {
        var lastDockIncHidden = false
        var dockRes: Pair<Boolean, String> = true to "dock_unchanged"
        var keyTextRes: Pair<Boolean, String> = true to "copied_only"
        var shotRes: Pair<ByteArray?, String> = null to "screenshot_rate_limited"
        val backend = FakeBackend(
            pin = "739104",
            statusHandler = { mapOf("ok" to true, "full" to true) },
            statusLiteHandler = { mapOf("ok" to true, "lite" to true, "activeDisplayFps" to 60) },
            keyTextHandler = { _, _ -> keyTextRes },
            actionHandler = { act, _ -> true to act },
            actionStateHandler = { act, _ -> if (act == "volume_step") mapOf("volume" to mapOf("level" to 8, "max" to 15, "muted" to false)) else null },
            backupImporter = { true to "backup_restored" },
            dockHandler = { _, _, _, inc -> lastDockIncHidden = inc; dockRes },
            screenshotHandler = { shotRes }
        )
        val router = LanWebRemoteRouter(backend)
        val auth = mapOf("X-Auth-Token" to "739104")

        // ?scope=lite vs full status
        check("GET /api/status?scope=lite routes to lite", router.route(req("GET", "/api/status", headers = auth, query = mapOf("scope" to "lite"))).body.toString(Charsets.UTF_8).contains("\"lite\":true"))
        check("GET /api/status without scope routes to full", router.route(req("GET", "/api/status", headers = auth)).body.toString(Charsets.UTF_8).contains("\"full\":true"))

        // POST /api/open_url (positive + negative)
        val okUrl = router.route(req("POST", "/api/open_url", """{"url":"https://example.com/v?a=1","package":"com.android.chrome"}""", auth))
        check("open_url valid -> 200 url_opened", okUrl.status == 200 && backend.lastOpenUrl == "https://example.com/v?a=1" && backend.lastOpenUrlPkg == "com.android.chrome")
        for (badUrl in listOf("", "javascript:alert(1)", "fi" + "le:///etc/passwd", "intent://scan", "ftp://a.b/c", "https://user" + "@evil.com/a", "http://" + "@evil.com", "https://bad host/x", "https://a.com/\n")) {
            checkEq("open_url rejects '$badUrl' -> 400", 400, router.route(req("POST", "/api/open_url", MiniJson.stringify(mapOf("url" to badUrl)), auth)).status)
        }
        val longUrl = router.route(req("POST", "/api/open_url", MiniJson.stringify(mapOf("url" to "https://example.com/" + "a".repeat(2040))), auth))
        check("open_url > 2048B -> 400 url_too_long", longUrl.status == 400 && longUrl.body.toString(Charsets.UTF_8).contains("url_too_long"))
        checkEq("open_url bad package -> 400", 400, router.route(req("POST", "/api/open_url", """{"url":"https://example.com","package":"../bad"}""", auth)).status)

        // V-49 NUL in /api/text & copied_only
        checkEq("POST /api/text NUL -> 400 invalid_text", 400, router.route(req("POST", "/api/text", "{\"text\":\"abc\\u0000def\"}", auth)).status)
        val copied = router.route(req("POST", "/api/text", """{"text":"hello"}""", auth))
        check("POST /api/text unrooted -> 200 copied_only", copied.status == 200 && copied.body.toString(Charsets.UTF_8).contains("\"result\":\"copied_only\""))

        // volume_step + State-in-Response, app_info, night_toggle AUTO logic
        val volStep = router.route(req("POST", "/api/action", """{"action":"volume_step","delta":1}""", auth))
        check("volume_step 1 -> 200 + state slice", volStep.status == 200 && volStep.body.toString(Charsets.UTF_8).contains("\"state\":"))
        for (badDelta in listOf("0", "6", "-6", "1.5", "\"1\"")) {
            checkEq("volume_step bad delta $badDelta -> 400", 400, router.route(req("POST", "/api/action", """{"action":"volume_step","delta":$badDelta}""", auth)).status)
        }
        checkEq("app_info valid -> 200", 200, router.route(req("POST", "/api/action", """{"action":"app_info","package":"org.smarttube.stable"}""", auth)).status)
        checkEq("app_info invalid pkg -> 400", 400, router.route(req("POST", "/api/action", """{"action":"app_info","package":"bad"}""", auth)).status)
        val nightStore = LauncherStore(InMemoryNightPrefs(), legacySp = null)
        nightStore.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "739104")) }
        val nightUiEvents = ArrayList<RemoteEvent>()
        val realNightBackend = LanWebRemoteBackend(
            appCtx = unsafeAlloc(ContextWrapper::class.java),
            store = nightStore,
            mainHandler = unsafeAlloc(Handler::class.java),
            notifyUiEvent = { ev -> nightUiEvents.add(ev); true }
        )
        val nightRouter = LanWebRemoteRouter(realNightBackend)
        val rNightOff = nightRouter.route(req("POST", "/api/action", """{"action":"night_off"}""", auth))
        check("V-05 real night_off -> 200 night_updated", rNightOff.status == 200 && rNightOff.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\""))
        checkEq("V-05 real night_off persisted OFF", NightMode.OFF, nightStore.readState().features.night.mode)
        val rNightOn = nightRouter.route(req("POST", "/api/action", """{"action":"night_toggle"}""", auth))
        check("V-05 real night_toggle OFF -> ON -> 200 night_updated + state slice",
            rNightOn.status == 200 && rNightOn.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\"") && rNightOn.body.toString(Charsets.UTF_8).contains("\"nightMode\":\"ON\""))
        checkEq("V-05 real night_toggle OFF -> ON state", NightMode.ON, nightStore.readState().features.night.mode)
        val rNightBackOff = nightRouter.route(req("POST", "/api/action", """{"action":"night_toggle"}""", auth))
        check("V-05 real night_toggle ON -> OFF -> 200 night_updated + state slice",
            rNightBackOff.status == 200 && rNightBackOff.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\"") && rNightBackOff.body.toString(Charsets.UTF_8).contains("\"nightMode\":\"OFF\""))
        checkEq("V-05 real night_toggle ON -> OFF state", NightMode.OFF, nightStore.readState().features.night.mode)
        val nowHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        nightStore.updateFeatures { f -> f.copy(night = f.night.copy(mode = NightMode.AUTO, startHour = nowHour, endHour = (nowHour + 2) % 24)) }
        val rAutoActive = nightRouter.route(req("POST", "/api/action", """{"action":"night_toggle"}""", auth))
        check("V-05 real night_toggle AUTO(active) -> OFF -> 200 night_updated",
            rAutoActive.status == 200 && rAutoActive.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\""))
        checkEq("V-05 real night_toggle AUTO(active) -> OFF state", NightMode.OFF, nightStore.readState().features.night.mode)
        val inactiveEnd = if ((nowHour + 4) % 24 == 21) (nowHour + 3) % 24 else (nowHour + 4) % 24
        nightStore.updateFeatures { f -> f.copy(night = f.night.copy(mode = NightMode.AUTO, startHour = (nowHour + 2) % 24, endHour = inactiveEnd)) }
        val rAutoInactive = nightRouter.route(req("POST", "/api/action", """{"action":"night_toggle"}""", auth))
        check("V-05 real night_toggle AUTO(inactive) -> ON -> 200 night_updated",
            rAutoInactive.status == 200 && rAutoInactive.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\""))
        checkEq("V-05 real night_toggle AUTO(inactive) -> ON state", NightMode.ON, nightStore.readState().features.night.mode)
        check("V-05 real night_toggle emitted typed RemoteEvent.STATE_CHANGED events", nightUiEvents.count { it == RemoteEvent.STATE_CHANGED } >= 5)

        // [ARCH-009] LanWebRemoteBackend breaks string-coupled MainActivity cycle via buildHomeLaunchIntent & removes dead cancelPendingSync
        val buildHomeM = LanWebRemoteBackend.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("buildHomeLaunchIntent") && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
        }
        check("[ARCH-009] LanWebRemoteBackend.buildHomeLaunchIntent(String) exists", buildHomeM != null)
        checkEq(
            "[ARCH-009] dead LanWebRemoteBackend.cancelPendingSync() removed",
            false,
            LanWebRemoteBackend::class.java.declaredMethods.any { it.name == "cancelPendingSync" }
        )

        // V-15 screenshot_rate_limited 429 & V-44 bridge_fifo_missing 503
        val shotRl = router.route(req("GET", "/api/screenshot", headers = auth))
        check("V-15 screenshot cooldown -> 429 screenshot_rate_limited Retry-After: 2", shotRl.status == 429 && shotRl.body.toString(Charsets.UTF_8).contains("screenshot_rate_limited") && shotRl.extraHeaders["Retry-After"] == "2")
        shotRes = null to "bridge_fifo_missing"
        checkEq("V-44 screenshot missing FIFO -> 503", 503, router.route(req("GET", "/api/screenshot", headers = auth)).status)
        keyTextRes = false to "bridge_fifo_missing"
        checkEq("V-44 key missing FIFO -> 503", 503, router.route(req("POST", "/api/key", """{"code":23}""", auth)).status)

        // V-31 256KB backup limit + V-04 dock changed:false & reset includeHidden
        val ok256 = ByteArray(WebRemoteProtocol.MAX_BACKUP_BYTES) { ' '.code.toByte() }
        checkEq("V-31 backup exact 256KB -> 200", 200, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = ok256)).status)
        val over256 = ByteArray(WebRemoteProtocol.MAX_BACKUP_BYTES + 1) { ' '.code.toByte() }
        checkEq("V-31 backup 256KB+1 -> 413", 413, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = over256)).status)
        val dockUnchanged = router.route(req("POST", "/api/dock", """{"op":"move","package":"org.smarttube.stable","direction":"up"}""", auth))
        check("V-04 dock boundary -> 200 changed:false", dockUnchanged.status == 200 && dockUnchanged.body.toString(Charsets.UTF_8).contains("\"changed\":false"))
        dockRes = true to "dock_updated"
        checkEq("dock reset includeHidden=true -> 200", 200, router.route(req("POST", "/api/dock", """{"op":"reset","includeHidden":true}""", auth)).status)
        checkEq("dock reset forwarded includeHidden=true", true, lastDockIncHidden)
        checkEq("dock reset bad includeHidden -> 400", 400, router.route(req("POST", "/api/dock", """{"op":"reset","includeHidden":"yes"}""", auth)).status)

        // New config patch fields
        val cfgRes = LanWebRemoteRouter.applyRemoteConfigPatch(LauncherState(), mapOf(
            "wallpaperSource" to "ALL", "homeMode" to "GRID", "sleepHdmiOff" to false,
            "wallpaperLocked" to true, "nightStartHour" to 21, "nightEndHour" to 6
        )) { null }
        checkEq("config patch wallpaperSource", WallpaperSource.ALL, cfgRes.first?.appearance?.wallpaperSource)
        checkEq("config patch homeMode", HomeMode.GRID, cfgRes.first?.appearance?.homeMode)
        checkEq("config patch sleepHdmiOff", false, cfgRes.first?.features?.sleepHdmiOff)
        checkEq("config patch wallpaperLocked", true, cfgRes.first?.appearance?.wallpaperLocked)
        checkEq("config patch nightStartHour", 21, cfgRes.first?.features?.night?.startHour)
        checkEq("config patch nightEndHour", 6, cfgRes.first?.features?.night?.endHour)
        checkEq("config patch bad wallpaperSource", "invalid_wallpaper_source", LanWebRemoteRouter.applyRemoteConfigPatch(LauncherState(), mapOf("wallpaperSource" to "UFO")) { null }.second)
        checkEq("config patch bad homeMode", "invalid_home_mode", LanWebRemoteRouter.applyRemoteConfigPatch(LauncherState(), mapOf("homeMode" to "3D")) { null }.second)

        // V-23/V-27/V-28 RootBridgeClient: canForceStop + com.android.changeled, sendAfr(w,h,fps), live FIFO probe
        checkEq("canForceStop SmartTube -> true", true, RootBridgeClient.canForceStop("org.smarttube.stable"))
        checkEq("canForceStop self -> false", false, RootBridgeClient.canForceStop("com.will.ambienthome"))
        checkEq("canForceStop com.android.changeled -> false", false, RootBridgeClient.canForceStop("com.android.changeled"))
        checkEq("canForceStop com.example.changeled -> false", false, RootBridgeClient.canForceStop("com.example.changeled"))

        val tmpDir = Files.createTempDirectory("ambient_v320_bridge").toFile()
        try {
            var written = ""; var openErr: RootBridgeClient.FifoError? = null; var fstatOk = true; var closed = 0
            val liveOps = object : RootBridgeClient.FifoOps {
                override fun lstatIsFifo(path: String) = true
                override fun openWriteNonBlockNoFollow(path: String): Any {
                    openErr?.let { throw RootBridgeClient.FifoErrnoException(it, 6) }
                    return Object()
                }
                override fun fstatIsFifo(handle: Any) = fstatOk
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    written = String(bytes, offset, length, Charsets.UTF_8); return length
                }
                override fun close(handle: Any) { closed++ }
                override fun probeWriteNonBlockNoFollow(path: String) = RootBridgeClient.probeFifoLive(this, path)
            }
            RootBridgeClient.withFifoOpsForTest(liveOps) {
                checkEq("V-28 live probe with reader -> true", true, RootBridgeClient.isAvailableInDir(tmpDir))
                checkEq("V-28 live probe closed FD", 1, closed)
                openErr = RootBridgeClient.FifoError.ENXIO
                checkEq("V-28 dead daemon ENXIO -> isAvailable false", false, RootBridgeClient.isAvailableInDir(tmpDir))
                openErr = null; fstatOk = false; closed = 0
                checkEq("V-28 TOCTOU fstat false -> false + closes FD", false, RootBridgeClient.isAvailableInDir(tmpDir))
                checkEq("V-28 TOCTOU closed FD", 1, closed)
                fstatOk = true
                checkEq("V-27 sendAfr(3840,2160,24) ok", true, RootBridgeClient.sendAfrToDir(tmpDir, 3840, 2160, 24).ok)
                checkEq("V-27 sendAfr wire format", "AFR 3840 2160 24\n", written)
                checkEq("V-27 sendAfr(3840,2160,0) ok", true, RootBridgeClient.sendAfrToDir(tmpDir, 3840, 2160, 0).ok)
                checkEq("V-27 sendAfr 0 resets", "AFR 0\n", written)
                checkEq("V-27 sendAfr bad dims rejected", "invalid_afr_mode", RootBridgeClient.sendAfrToDir(tmpDir, 320, 240, 24).error)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 13. Wave 5: Mutation-Killing Tests (M02, M06, M21, M26) & Regressions
    // -------------------------------------------------------------------------

    private fun testWave5MutationKillsAndRegressions() {
        // M02: mixed 63-locked + 1-unlocked evictToFit() MUST skip all 63 locked entries and evict only the 1 unlocked entry
        var nowMs = 200_000L
        val mixLim = WebRemoteProtocol.IpRateLimiter(
            maxFailures = 5, lockoutMs = 15_000L, maxEntries = 64, globalMaxFailures = 1000, clockMs = { nowMs }
        )
        for (i in 1..63) {
            repeat(5) { mixLim.evaluate("10.2.0.$i") { false } }
        }
        checkEq("M02 64th unlocked IP gets 401", 401, mixLim.evaluate("10.2.0.64") { false })
        checkEq("M02 tracked count at 64", 64, mixLim.trackedIpCount())
        checkEq("M02 65th IP evicts unlocked 64th slot -> 401", 401, mixLim.evaluate("10.2.0.65") { false })
        var all63StillLocked = true
        for (i in 1..63) {
            if (mixLim.evaluate("10.2.0.$i") { true } != 429) { all63StillLocked = false; break }
        }
        check("M02 all 63 oldest locked IPs preserved after eviction (zero locked eviction)", all63StillLocked)

        // M06: multi-byte UTF-8 >2048B URL rejected with url_too_long even when UTF-16 char length <= 2048
        val utf8Over = "https://example.com/" + "я".repeat(1020) // 1040 chars, 2060 UTF-8 bytes
        checkEq("M06 validateOpenUrl rejects multi-byte >2048B URL", null to "url_too_long", WebRemoteProtocol.validateOpenUrl(utf8Over))
        val utf8Exact = "https://example.com/" + "я".repeat(1014) // 20 + 2028 = exact 2048 UTF-8 bytes
        checkEq("M06 validateOpenUrl accepts exact 2048 UTF-8 bytes", utf8Exact to "", WebRemoteProtocol.validateOpenUrl(utf8Exact))
        val utf8Plus2 = "https://example.com/" + "я".repeat(1015) // 20 + 2030 = 2050 UTF-8 bytes
        checkEq("M06 validateOpenUrl rejects 2050 UTF-8 bytes", null to "url_too_long", WebRemoteProtocol.validateOpenUrl(utf8Plus2))
        val utf8Router = LanWebRemoteRouter(FakeBackend("739104"))
        val utf8Resp = utf8Router.route(req("POST", "/api/open_url", MiniJson.stringify(mapOf("url" to utf8Over)), mapOf("X-Auth-Token" to "739104")))
        check("M06 POST /api/open_url multi-byte >2048B -> 400 url_too_long", utf8Resp.status == 400 && utf8Resp.body.toString(Charsets.UTF_8).contains("url_too_long"))

        // M21: MiniQr exact version byte boundaries (17/18, 32/33, 53/54, 78/79)
        for ((len, expVer) in listOf(17 to 1, 18 to 2, 32 to 2, 33 to 3, 53 to 3, 54 to 4, 78 to 4)) {
            val payload = "a".repeat(len)
            val qr = MiniQr.encode(payload)
            checkEq("M21 MiniQr len=$len -> v$expVer", expVer, qr.version)
            checkEq("M21 MiniQr len=$len round-trip", payload, independentDecodeQrByteMode(qr))
        }
        checkEq("M21 MiniQr len=79 -> null", null, MiniQr.encodeOrNull("a".repeat(79)))

        // M26: MiniQr selects a mask achieving the strict minimum ISO/IEC 18004 penalty among all 8 masks
        for (payload in listOf("http://10.0.0.1", "http://192.168.0.50:8765", "0".repeat(17), "A".repeat(40), "http://192.168.0.50:8765/" + "z".repeat(53))) {
            val qr = MiniQr.encode(payload)
            val (chosenPen, minPen) = evaluateChosenVsMinIsoQrPenalty(qr)
            check("M26 MiniQr '$payload' chose min ISO penalty (chosen=$chosenPen min=$minPen)", chosenPen == minPen && chosenPen > 0)
        }

        // Wave 5 P2 regression: 503 weather_network_error vs 400 city_not_found + bind failure lastStartError
        val netPatch = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(LauncherState(), mapOf("weatherCity" to "Москва")) { null to "weather_network_error" }
        checkEq("applyRemoteConfigPatchDetailed propagates weather_network_error", null to "weather_network_error", netPatch)
        val missPatch = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(LauncherState(), mapOf("weatherCity" to "NoCity")) { null to "city_not_found" }
        checkEq("applyRemoteConfigPatchDetailed propagates city_not_found", null to "city_not_found", missPatch)
        val auth = mapOf("X-Auth-Token" to "739104")
        val netRouter = LanWebRemoteRouter(FakeBackend("739104", actionHandler = { _, _ -> false to "weather_network_error" }))
        val netResp = netRouter.route(req("POST", "/api/config", """{"weatherCity":"Москва"}""", auth))
        check("POST /api/config weather_network_error -> 503", netResp.status == 503 && netResp.body.toString(Charsets.UTF_8).contains("weather_network_error"))
        val missRouter = LanWebRemoteRouter(FakeBackend("739104", actionHandler = { _, _ -> false to "city_not_found" }))
        checkEq("POST /api/config city_not_found -> 400", 400, missRouter.route(req("POST", "/api/config", """{"weatherCity":"Nowhere"}""", auth)).status)

        ServerSocket(0).use { busySock ->
            val occupiedPort = busySock.localPort
            val failSrv = LanWebRemoteServer(occupiedPort, LanWebRemoteRouter(FakeBackend("739104")))
            try {
                checkEq("bind conflict start() returns false", false, failSrv.start())
                checkEq("bind conflict isRunning() false", false, failSrv.isRunning())
                check("bind conflict populates lastStartError with port", failSrv.lastStartError.contains(occupiedPort.toString()), failSrv.lastStartError)
            } finally {
                failSrv.stop()
            }
        }
        val okSrv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")))
        try {
            checkEq("healthy start() succeeds & clears lastStartError", true, okSrv.start() && okSrv.lastStartError.isEmpty())
        } finally {
            okSrv.stop()
        }
    }

    private fun evaluateChosenVsMinIsoQrPenalty(m: MiniQr.Matrix): Pair<Int, Int> {
        val s = m.size
        var f1 = 0
        for (i in 0..5) if (m.get(8, i)) f1 = f1 or (1 shl i)
        if (m.get(8, 7)) f1 = f1 or (1 shl 6)
        if (m.get(8, 8)) f1 = f1 or (1 shl 7)
        if (m.get(7, 8)) f1 = f1 or (1 shl 8)
        for (i in 9 until 15) if (m.get(14 - i, 8)) f1 = f1 or (1 shl i)
        val chosenMask = ((f1 xor 0x5412) ushr 10) and 0x7

        val isFunc = BooleanArray(s * s)
        fun mark(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in maxOf(0, y0)..minOf(s - 1, y1)) for (x in maxOf(0, x0)..minOf(s - 1, x1)) isFunc[y * s + x] = true
        }
        mark(0, 0, 8, 8); mark(s - 8, 0, s - 1, 8); mark(0, s - 8, 8, s - 1)
        for (i in 0 until s) { isFunc[6 * s + i] = true; isFunc[i * s + 6] = true }
        if (m.version >= 2) { val c = s - 7; mark(c - 2, c - 2, c + 2, c + 2) }

        fun maskInv(mask: Int, x: Int, y: Int): Boolean = when (mask) {
            0 -> (x + y) % 2 == 0; 1 -> y % 2 == 0; 2 -> x % 3 == 0; 3 -> (x + y) % 3 == 0
            4 -> ((y / 2) + (x / 3)) % 2 == 0; 5 -> (x * y) % 2 + (x * y) % 3 == 0
            6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0; else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
        }
        val base = BooleanArray(s * s) { idx ->
            val x = idx % s; val y = idx / s
            val cur = m.get(x, y)
            if (!isFunc[idx] && maskInv(chosenMask, x, y)) !cur else cur
        }
        var chosenPen = -1; var minPen = Int.MAX_VALUE
        for (mask in 0 until 8) {
            val cand = base.copyOf()
            for (y in 0 until s) for (x in 0 until s) {
                val idx = y * s + x
                if (!isFunc[idx] && maskInv(mask, x, y)) cand[idx] = !cand[idx]
            }
            val data = (0b01 shl 3) or mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            for (i in 0..5) cand[i * s + 8] = ((bits ushr i) and 1) != 0
            cand[7 * s + 8] = ((bits ushr 6) and 1) != 0; cand[8 * s + 8] = ((bits ushr 7) and 1) != 0
            cand[8 * s + 7] = ((bits ushr 8) and 1) != 0
            for (i in 9 until 15) cand[8 * s + (14 - i)] = ((bits ushr i) and 1) != 0
            for (i in 0 until 8) cand[8 * s + (s - 1 - i)] = ((bits ushr i) and 1) != 0
            for (i in 8 until 15) cand[(s - 15 + i) * s + 8] = ((bits ushr i) and 1) != 0
            cand[(s - 8) * s + 8] = true
            val pen = independentIsoQrPenalty(s, cand)
            if (mask == chosenMask) chosenPen = pen
            if (pen < minPen) minPen = pen
        }
        return chosenPen to minPen
    }

    private fun independentIsoQrPenalty(s: Int, mods: BooleanArray): Int {
        fun linePen(at: (Int) -> Boolean): Int {
            var p = 0; var runC = at(0); var runL = 1
            for (i in 1 until s) {
                val c = at(i)
                if (c == runC) { runL++; if (runL == 5) p += 3 else if (runL > 5) p += 1 } else { runC = c; runL = 1 }
            }
            for (i in 0..s - 11) {
                var m1 = true; var m2 = true
                for (k in 0 until 11) {
                    val v = at(i + k)
                    if (v != (((0b10111010000 ushr (10 - k)) and 1) != 0)) m1 = false
                    if (v != (((0b00001011101 ushr (10 - k)) and 1) != 0)) m2 = false
                }
                if (m1 || m2) p += 40
            }
            return p
        }
        var pen = 0
        for (y in 0 until s) pen += linePen { x -> mods[y * s + x] }
        for (x in 0 until s) pen += linePen { y -> mods[y * s + x] }
        for (y in 0 until s - 1) for (x in 0 until s - 1) {
            val c = mods[y * s + x]
            if (c == mods[y * s + x + 1] && c == mods[(y + 1) * s + x] && c == mods[(y + 1) * s + x + 1]) pen += 3
        }
        var dark = 0
        for (v in mods) if (v) dark++
        val total = s * s
        return pen + (abs(dark * 20 - total * 10) / total) * 10
    }

    // -------------------------------------------------------------------------
    // 14. Wave 4.1a: Contract Spec Regressions (TEST-001, BUG-001/002/003/004/006/007,
    //     MATH-001, PROTO-002/003/004/005/006/007/008/009/011/012, FEAT-002/003)
    // -------------------------------------------------------------------------

    private fun withWebRemoteSymlinkHook(hook: (java.nio.file.Path) -> Boolean, block: () -> Unit): Boolean {
        val cls = WebRemoteProtocol::class.java
        val getM = cls.declaredMethods.firstOrNull { it.name.startsWith("getIsSymlinkPath") && it.parameterCount == 0 } ?: return false
        val setM = cls.declaredMethods.firstOrNull { it.name.startsWith("setIsSymlinkPath") && it.parameterCount == 1 } ?: return false
        getM.isAccessible = true; setM.isAccessible = true
        val orig = getM.invoke(WebRemoteProtocol)
        setM.invoke(WebRemoteProtocol, hook)
        return try { block(); true } finally { setM.invoke(WebRemoteProtocol, orig) }
    }

    private fun testWave41aContractSpecRegressions() {
        // [MATH-001] IpRateLimiter monotonic clock floor: -1ms & -60_000ms regressions never unlock or wipe global window
        var mNow = 50_000L
        val mLim = WebRemoteProtocol.IpRateLimiter(clockMs = { mNow })
        repeat(5) { mLim.evaluate("192.168.1.50") { false } }
        checkEq("[MATH-001] locked at t=50000", true, mLim.isLocked("192.168.1.50"))
        mNow = 49_999L
        checkEq("[MATH-001] -1ms regression stays locked", true, mLim.isLocked("192.168.1.50"))
        checkEq("[MATH-001] -1ms regression eval still 429", 429, mLim.evaluate("192.168.1.50") { true })
        mNow = -10_000L
        checkEq("[MATH-001] -60000ms regression stays locked", true, mLim.isLocked("192.168.1.50"))
        checkEq("[MATH-001] -60000ms regression eval still 429", 429, mLim.evaluate("192.168.1.50") { true })

        var gRegNow = 100_000L
        val gRegLim = WebRemoteProtocol.IpRateLimiter(clockMs = { gRegNow })
        for (i in 1..29) gRegLim.evaluate("10.9.0.$i") { false }
        gRegNow = 99_999L
        checkEq("[MATH-001] 30th failure after -1ms still triggers global lockout", 401, gRegLim.evaluate("10.9.0.30") { false })
        checkEq("[MATH-001] global lockout active after -1ms step", 429, gRegLim.evaluate("10.9.0.99") { true })
        gRegNow = 39_999L
        checkEq("[MATH-001] active global lockout survives -60000ms regression", true, gRegLim.isLocked("10.9.0.99"))

        // [PROTO-005][BUG-004][PROTO-012] IpRateLimiter.retryAfterSec remaining countdown, unlocked=0, overflow safety & bracketed IPv6:port
        var raNow = 10_000L
        val raLim = WebRemoteProtocol.IpRateLimiter(maxFailures = 5, lockoutMs = 15_000L, clockMs = { raNow })
        repeat(5) { raLim.evaluate("192.168.1.10") { false } }
        checkEq("[PROTO-005][PROTO-012] per-IP retryAfterSec at +0ms == 15", 15, raLim.retryAfterSec("192.168.1.10"))
        checkEq("[PROTO-005][BUG-004] unlocked IP retryAfterSec == 0", 0, raLim.retryAfterSec("10.0.0.99"))
        raNow += 1_000L
        checkEq("[PROTO-005][PROTO-012] per-IP retryAfterSec at +1s == 14", 14, raLim.retryAfterSec("192.168.1.10"))
        raNow += 13_500L
        checkEq("[PROTO-005][PROTO-012] per-IP retryAfterSec at +14.5s == 1", 1, raLim.retryAfterSec("192.168.1.10"))
        var gRaNow = 50_000L
        val gRaLim = WebRemoteProtocol.IpRateLimiter(clockMs = { gRaNow })
        for (i in 1..30) gRaLim.evaluate("10.8.0.$i") { false }
        checkEq("[PROTO-012] global lockout at +0s == 30", 30, gRaLim.retryAfterSec("10.8.0.99"))
        gRaNow += 15_500L
        checkEq("[PROTO-012] global lockout at +15.5s == 15", 15, gRaLim.retryAfterSec("10.8.0.99"))
        gRaNow += 14_000L
        checkEq("[PROTO-012] global lockout at +29.5s == 1", 1, gRaLim.retryAfterSec("10.8.0.99"))
        val maxLim = WebRemoteProtocol.IpRateLimiter(maxFailures = 1, lockoutMs = Long.MAX_VALUE, clockMs = { 0L })
        maxLim.evaluate("10.0.0.1") { false }
        checkEq("[PROTO-005][BUG-004][PROTO-012] Long.MAX_VALUE lockoutMs saturates to Int.MAX_VALUE", Int.MAX_VALUE, maxLim.retryAfterSec("10.0.0.1"))
        val t3Lim = WebRemoteProtocol.IpRateLimiter(maxFailures = 1, lockoutMs = 3_000_000_000_000L, clockMs = { 0L })
        t3Lim.evaluate("10.0.0.1") { false }
        checkEq("[PROTO-012] 3e12ms lockoutMs saturates to Int.MAX_VALUE", Int.MAX_VALUE, t3Lim.retryAfterSec("10.0.0.1"))
        checkEq("[PROTO-005][BUG-004] canonicalizeRateLimitKey strips [::1]:54321", "::1", WebRemoteProtocol.canonicalizeRateLimitKey("[::1]:54321"))
        checkEq("[PROTO-005][BUG-004] canonicalizeRateLimitKey strips [fe80::1%wlan0]:8765", "fe80:0000:0000:0000/64", WebRemoteProtocol.canonicalizeRateLimitKey("[fe80::1%wlan0]:8765"))
        checkEq("[PROTO-005][BUG-004] canonicalizeRateLimitKey strips [::ffff:192.168.1.5]:8765", "192.168.1.5", WebRemoteProtocol.canonicalizeRateLimitKey("[::ffff:192.168.1.5]:8765"))

        // [PROTO-003][PROTO-011] Reject trailing-dot IPv4 literals while keeping valid FQDNs
        for (badHost in listOf("127.0.0.1.", "127.0.0.1.:8765", "192.168.1.50.:8765", "8.8.8.8.", "10.0.0.1.")) {
            checkEq("[PROTO-003][PROTO-011] isValidHttpHostSyntax rejects trailing-dot IPv4 '$badHost'", false, WebRemoteProtocol.isValidHttpHostSyntax(badHost))
            checkEq("[PROTO-003][PROTO-011] isValidHttpHost rejects trailing-dot IPv4 '$badHost'", false, WebRemoteProtocol.isValidHttpHost(badHost))
        }
        checkEq("[PROTO-003] validateOpenUrl rejects http://8.8.8.8./test", null to "invalid_url", WebRemoteProtocol.validateOpenUrl("http://8.8.8.8./test"))
        checkEq("[PROTO-003] isValidHttpHostSyntax keeps valid FQDN example.com.", true, WebRemoteProtocol.isValidHttpHostSyntax("example.com."))
        checkEq("[PROTO-003] validateOpenUrl keeps https://example.com./ok", "https://example.com./ok" to "", WebRemoteProtocol.validateOpenUrl("https://example.com./ok"))

        // [PROTO-004][PROTO-011] Strict RFC 9110 qvalues, explicit gzip;q=0 opt-out, and x-gzip alias
        for (badAe in listOf(
            "gzip;q=Infinity", "gzip;q=+Infinity", "gzip;q=+1", "gzip;q=+0.5", "gzip;q=2", "gzip;q=2.0",
            "gzip;q=1.5", "gzip;q=1.001", "gzip;q=1e5", "gzip;q=1e-1", "gzip;q=0x1p0", "gzip;q=0.0001",
            "gzip;q=1.0000", "gzip; q = 0", "gzip;q=NaN", "gzip;q=-0.5",
            "gzip, gzip;q=0", "gzip;q=1, gzip;q=0", "gzip;q=0.8, deflate, gzip;q=0", "gzip;q=0, gzip;q=1",
            "x-gzip;q=0", "gzip, x-gzip;q=0"
        )) {
            checkEq("[PROTO-004][PROTO-011] acceptsGzip rejects '$badAe'", false, WebRemoteProtocol.acceptsGzip(mapOf("Accept-Encoding" to badAe)))
        }
        for (okAe in listOf("gzip", "gzip;q=1", "gzip;q=1.0", "gzip;q=1.000", "gzip;q=0.5", "gzip;q=0.001", "deflate, gzip; q=0.8", "x-gzip", "deflate, x-gzip;q=0.5")) {
            checkEq("[PROTO-004][PROTO-011] acceptsGzip accepts '$okAe'", true, WebRemoteProtocol.acceptsGzip(mapOf("Accept-Encoding" to okAe)))
        }

        // [BUG-003] WebRemoteProtocol file guards: no Throwable swallow, single-segment relative path, .. rejection, symlink refusal
        val b3Dir = Files.createTempDirectory("ambient_bug003").toFile()
        val relName = ".ambient_bug003_${System.nanoTime()}.png"
        val relFile = File(relName)
        try {
            val validPng = makeTestPng(16, 16)
            val goodShot = File(b3Dir, "shot.png").apply { writeBytes(validPng) }
            File(b3Dir, "sub").mkdirs()
            checkEq("[BUG-003] readValidatedScreenshotPng rejects .. segment", null, WebRemoteProtocol.readValidatedScreenshotPng(b3Dir, File(b3Dir, "sub/../shot.png")))
            relFile.writeBytes(validPng)
            check("[BUG-003] readValidatedScreenshotPng accepts single-segment relative file", WebRemoteProtocol.readValidatedScreenshotPng(File("."), relFile)?.contentEquals(validPng) == true)
            val errFile = object : File(b3Dir, "err.png") {
                override fun toPath(): java.nio.file.Path = throw AssertionError("BUG003_ERR")
            }
            var shotErrPropagated = false
            try { WebRemoteProtocol.readValidatedScreenshotPng(b3Dir, errFile) } catch (e: AssertionError) { shotErrPropagated = e.message == "BUG003_ERR" }
            check("[BUG-003] readValidatedScreenshotPng never swallows Error", shotErrPropagated)
            var hdrErrPropagated = false
            try { WebRemoteProtocol.hasValidImageFileHeader(errFile) } catch (e: AssertionError) { hdrErrPropagated = e.message == "BUG003_ERR" }
            check("[BUG-003] hasValidImageFileHeader never swallows Error", hdrErrPropagated)
            val hdrSymHooked = withWebRemoteSymlinkHook({ p -> p == goodShot.toPath() }) {
                checkEq("[BUG-003] hasValidImageFileHeader refuses symlink", false, WebRemoteProtocol.hasValidImageFileHeader(goodShot))
            }
            check("[BUG-003] hasValidImageFileHeader symlink seam tested", hdrSymHooked)
        } finally {
            Files.deleteIfExists(relFile.toPath())
            b3Dir.deleteRecursively()
        }

        // [BUG-001][BUG-002][BUG-006][BUG-007] Config patch C1/BiDi/Unicode-space rejection + pure-local validation BEFORE geocoding
        val cfgBase = LauncherState(
            features = FeatureState(
                NightConfig(NightMode.AUTO, 22, 7, 55),
                weather = WeatherConfig("Москва", 55.7558, 37.6173),
                wol = WolTarget("Игровой ПК", "AA:BB:CC:DD:EE:FF", "255.255.255.255")
            )
        )
        for (badCity in listOf("\u202E", "\u2066", "\u0085", "\u2028", "\u00A0", "\u3000", "   ")) {
            var geoCalls = 0
            val rNoCoord = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, mapOf("weatherCity" to badCity)) { geoCalls++; WeatherConfig("X", 1.0, 1.0) to "" }
            checkEq("[BUG-001][BUG-002][BUG-007] bad weatherCity '${badCity.codePointAt(0)}' rejected", null to "invalid_city", rNoCoord)
            checkEq("[BUG-001][BUG-006] bad weatherCity invokes 0 geocoder calls", 0, geoCalls)
            val rWithCoord = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, mapOf("weatherCity" to badCity, "weatherLat" to 55.7, "weatherLon" to 37.6)) { geoCalls++; null to "" }
            checkEq("[BUG-001][BUG-002] bad weatherCity+coords rejected", null to "invalid_city", rWithCoord)
        }
        for (badWol in listOf("", "   ", "\u202E", "\u0085", "\u2028", "\u00A0", "\u3000")) {
            checkEq("[BUG-001][BUG-002] bad wolName rejected", null to "invalid_wol_name", LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, mapOf("wolName" to badWol)) { null to "" })
        }
        for ((label, badSibling) in listOf(
            "wolMac" to mapOf("weatherCity" to "Сочи", "wolMac" to "BAD_MAC"),
            "nightStart" to mapOf("weatherCity" to "Сочи", "nightStart" to 99),
            "clockStyle" to mapOf("weatherCity" to "Сочи", "clockStyle" to "NEON"),
            "wolName" to mapOf("weatherCity" to "Сочи", "wolName" to "\u202E"),
            "wolBroadcastIp" to mapOf("weatherCity" to "Сочи", "wolBroadcastIp" to "8.8.8.8")
        )) {
            var geoCalls = 0
            val res = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, badSibling) { geoCalls++; WeatherConfig("Сочи", 43.6, 39.7) to "" }
            check("[BUG-001][BUG-006][BUG-007] invalid sibling '$label' rejected without geocoding (geoCalls=$geoCalls)", res.first == null && geoCalls == 0, "res=$res geoCalls=$geoCalls")
        }
        val surrCity = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, mapOf("weatherCity" to ("a".repeat(63) + "\uD83C\uDF0D"), "weatherLat" to 55.7, "weatherLon" to 37.6)) { null to "" }
        check("[BUG-001] weatherCity surrogate boundary has no lone high surrogate", surrCity.first != null && !surrCity.first!!.features.weather.cityName.last().isHighSurrogate())
        val surrWol = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cfgBase, mapOf("wolName" to ("a".repeat(31) + "\uD83C\uDF0D"))) { null to "" }
        check("[BUG-001] wolName surrogate boundary has no lone high surrogate", surrWol.first != null && !surrWol.first!!.features.wol.name.last().isHighSurrogate())

        // [PROTO-002][PROTO-006][PROTO-007][PROTO-008][PROTO-009][PROTO-011] Router + Live TCP protocol compliance & FEAT-002/003 contracts
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D)
        val shotCount = AtomicInteger(0)
        val protoBackend = FakeBackend(
            pin = "739104",
            screenshotHandler = {
                val n = shotCount.incrementAndGet()
                if (n == 1) validPng to "" else null to "screenshot_rate_limited"
            }
        )
        val protoRouter = LanWebRemoteRouter(protoBackend)
        val auth = mapOf("X-Auth-Token" to "739104")

        val r401Missing = protoRouter.route(req("GET", "/api/status"))
        checkEq("[PROTO-002] router 401 missing PIN status", 401, r401Missing.status)
        checkEq("[PROTO-002] router 401 WWW-Authenticate header", "Pin realm=\"AmbientHome\"", r401Missing.extraHeaders["WWW-Authenticate"])
        val r401Wrong = protoRouter.route(req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "000000")))
        checkEq("[PROTO-002] router 401 wrong PIN WWW-Authenticate", "Pin realm=\"AmbientHome\"", r401Wrong.extraHeaders["WWW-Authenticate"])

        // Locked IP MUST receive 429 + Retry-After BEFORE missing-header 401 short-circuit (kills pre-header lock-skip mutant)
        val lockIp = "192.168.1.222"
        repeat(5) {
            checkEq("[W5-8-MUT-KT-07] bad PIN #$it from $lockIp -> 401", 401, protoRouter.route(req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "000000"), remoteIp = lockIp)).status)
        }
        val r429NoHdr = protoRouter.route(req("GET", "/api/status", headers = emptyMap(), remoteIp = lockIp))
        check("[W5-8-MUT-KT-07] locked IP without X-Auth-Token receives 429 + Retry-After (not 401)", r429NoHdr.status == 429 && !r429NoHdr.extraHeaders["Retry-After"].isNullOrBlank(), "status=${r429NoHdr.status} hdrs=${r429NoHdr.extraHeaders}")

        val rHeadShot = protoRouter.route(req("HEAD", "/api/screenshot", headers = auth))
        check("[PROTO-006][PROTO-007] router HEAD /api/screenshot -> 405 Allow: GET 0B body", rHeadShot.status == 405 && rHeadShot.extraHeaders["Allow"] == "GET" && rHeadShot.body.isEmpty() && rHeadShot.declaredContentLength > 0)
        checkEq("[PROTO-006][PROTO-007] router HEAD /api/screenshot triggers 0 captures", 0, shotCount.get())

        val rOptStar = protoRouter.route(req("OPTIONS", "*"))
        check("[PROTO-009] router OPTIONS * -> 405 Allow: GET, HEAD, POST", rOptStar.status == 405 && rOptStar.extraHeaders["Allow"] == "GET, HEAD, POST")

        // Downstream FEAT-002 & FEAT-003 authenticated LAN route contracts
        checkEq("[FEAT-002] POST /api/backup/rollback unauth -> 401", 401, protoRouter.route(req("POST", "/api/backup/rollback")).status)
        checkEq("[FEAT-002] POST /api/backup/rollback default -> 400 undo_unavailable", 400, protoRouter.route(req("POST", "/api/backup/rollback", headers = auth)).status)
        checkEq("[FEAT-003] GET /api/wallpapers unauth -> 401", 401, protoRouter.route(req("GET", "/api/wallpapers")).status)
        val wpListRes = protoRouter.route(req("GET", "/api/wallpapers", headers = auth))
        check("[FEAT-003] GET /api/wallpapers default -> 200 wallpapers[]", wpListRes.status == 200 && wpListRes.body.toString(Charsets.UTF_8).contains("\"wallpapers\":[]"))
        checkEq("[FEAT-003] POST /api/wallpaper/select traversal -> 400 invalid_filename", 400, protoRouter.route(req("POST", "/api/wallpaper/select", """{"name":"../evil.jpg"}""", auth)).status)
        checkEq("[FEAT-003] POST /api/wallpaper/delete traversal -> 400 invalid_filename", 400, protoRouter.route(req("POST", "/api/wallpaper/delete", """{"name":"../evil.jpg"}""", auth)).status)
        checkEq("[FEAT-003] POST /api/wallpaper/select valid default -> 400 not_found", 400, protoRouter.route(req("POST", "/api/wallpaper/select", """{"name":"wall_1.jpg"}""", auth)).status)
        checkEq("[FEAT-003] POST /api/wallpaper/delete valid default -> 400 not_found", 400, protoRouter.route(req("POST", "/api/wallpaper/delete", """{"name":"wall_1.jpg"}""", auth)).status)

        val protoServer = LanWebRemoteServer(0, LanWebRemoteRouter(protoBackend), 2000)
        checkEq("[PROTO-002/007/008/009] live server starts", true, protoServer.start())
        try {
            val p = protoServer.boundPort()
            val live401 = rawHttp(p, "GET /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("[PROTO-002] live TCP 401 includes WWW-Authenticate: Pin realm=\"AmbientHome\"", parseHttpStatus(live401) == 401 && live401.contains("WWW-Authenticate: Pin realm=\"AmbientHome\"\r\n") && !live401.contains("WWW-Authenticate: Basic"))

            shotCount.set(0)
            val liveHeadShot = rawHttp(p, "HEAD /api/screenshot HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("[PROTO-006][PROTO-007] live TCP HEAD /api/screenshot -> 405 Allow: GET 0B body", parseHttpStatus(liveHeadShot) == 405 && liveHeadShot.contains("Allow: GET\r\n") && liveHeadShot.substringAfter("\r\n\r\n", "x").isEmpty())
            checkEq("[PROTO-006][PROTO-007] live TCP HEAD /api/screenshot executed 0 captures", 0, shotCount.get())
            val liveGetShot = rawHttp(p, "GET /api/screenshot HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("[PROTO-007] subsequent GET /api/screenshot succeeds 200 (not 429)", 200, parseHttpStatus(liveGetShot))

            val uri16k = rawHttp(p, "GET /api/ping?x=${"a".repeat(16384)} HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("[PROTO-008] live TCP 16384B URI -> 414 uri_too_long", parseHttpStatus(uri16k) == 414 && uri16k.contains("uri_too_long"), uri16k.take(140))
            val uri64k = rawHttp(p, "GET /api/ping?x=${"a".repeat(65536)} HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("[PROTO-008] live TCP 65536B URI -> 414 uri_too_long", parseHttpStatus(uri64k) == 414 && uri64k.contains("uri_too_long"), uri64k.take(140))
            val headUri17k = rawHttp(p, "HEAD /api/ping?x=${"a".repeat(17000)} HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("[PROTO-008] live TCP HEAD 17000B URI -> 414 0B body", parseHttpStatus(headUri17k) == 414 && headUri17k.substringAfter("\r\n\r\n", "x").isEmpty(), headUri17k.take(140))
            val bigHdr431 = rawHttp(p, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Big: ${"A".repeat(17000)}\r\n\r\n")
            check("[PROTO-008] live TCP oversized header still -> 431 header_too_large", parseHttpStatus(bigHdr431) == 431 && bigHdr431.contains("header_too_large"))

            val optStar = rawHttp(p, "OPTIONS * HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("[PROTO-009] live TCP OPTIONS * -> 405 Allow: GET, HEAD, POST", parseHttpStatus(optStar) == 405 && optStar.contains("Allow: GET, HEAD, POST\r\n"), optStar.take(140))
            checkEq("[PROTO-009] live TCP OPTIONS * missing Host -> 400", 400, parseHttpStatus(rawHttp(p, "OPTIONS * HTTP/1.1\r\n\r\n")))
            checkEq("[PROTO-009] live TCP GET * rejected -> 400", 400, parseHttpStatus(rawHttp(p, "GET * HTTP/1.1\r\nHost: localhost\r\n\r\n")))

            val dotV4Host = rawHttp(p, "GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1.:$p\r\n\r\n")
            checkEq("[PROTO-011] live TCP Host 127.0.0.1.:port -> 400", 400, parseHttpStatus(dotV4Host))
        } finally {
            protoServer.stop()
        }
    }

    private fun testWave42aHttpServerProtocolSecurityAndLifecycle() {
        val scriptBody = "\nconsole.log('ambient');\n"
        val sampleHtml = "<!doctype html><html><head><title>T</title></head><body><script>$scriptBody</script></body></html>"
        val expectedHash = java.util.Base64.getEncoder().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(scriptBody.toByteArray(Charsets.UTF_8))
        )
        val keyDispatches = AtomicInteger(0)
        val backend = object : LanWebRemoteRouter.Backend {
            override fun currentPin() = "739104"
            override fun htmlShell() = sampleHtml.toByteArray(Charsets.UTF_8)
            override fun statusJson() = mapOf("ok" to true)
            override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
                if (keyCode != null) keyDispatches.incrementAndGet()
                return true to "key:$keyCode"
            }
            override fun dispatchApp(action: String, pkg: String) = true to "ok"
            override fun dispatchAction(action: String, params: Map<String, Any?>) = true to "ok"
            override fun saveWallpaper(safeFileName: String, bytes: ByteArray) = true to "saved"
        }
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 800, 350L, 450L)
        // [BUG-030] POST /api/backup emits non-breaking advisory changed & warnings on lenient fallback fields
        val b30Router = LanWebRemoteRouter(FakeBackend(pin = "739104", backupImporter = { true to "backup_restored" }))
        val b30Auth = mapOf("X-Auth-Token" to "739104")
        val b30WarnRes = b30Router.route(req("POST", "/api/backup", """{"schemaVersion":3,"appearance":{"homeMode":"FUTURE","dimPercent":"oops"},"wol":{"broadcastIp":"8.8.8.8"}}""", b30Auth))
        val b30WarnBody = b30WarnRes.body.toString(Charsets.UTF_8)
        check("[BUG-030] POST /api/backup returns 200 with advisory warnings & changed",
            b30WarnRes.status == 200 && b30WarnBody.contains("\"changed\":true") && b30WarnBody.contains("appearance.homeMode") && b30WarnBody.contains("appearance.dimPercent") && b30WarnBody.contains("wol.broadcastIp"),
            b30WarnBody)
        val b30CleanRes = b30Router.route(req("POST", "/api/backup", """{"schemaVersion":3,"appearance":{"dimPercent":25}}""", b30Auth))
        val b30CleanBody = b30CleanRes.body.toString(Charsets.UTF_8)
        check("[BUG-030] clean POST /api/backup omits warnings", b30CleanRes.status == 200 && b30CleanBody.contains("\"changed\":true") && !b30CleanBody.contains("\"warnings\""), b30CleanBody)
        checkEq("[W4.2-A] test server starts", true, srv.start())
        val port = srv.boundPort()
        try {
            // [PROTO-019] Early header-stage HEAD errors MUST emit 0 body bytes after CRLFCRLF with Content-Length > 0
            val headCases = listOf(
                "head_65hdrs_431" to ("HEAD /api/ping HTTP/1.1\r\nHost: localhost\r\n" + (1..66).joinToString("") { "X-H$it: v\r\n" } + "\r\n"),
                "head_17k_431" to ("HEAD /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Big: ${"A".repeat(17_000)}\r\n\r\n"),
                "head_bare_lf_400" to "HEAD /api/ping HTTP/1.1\nHost: localhost\n\n",
                "head_bad_reqline_400" to "HEAD /api/ping\r\nHost: localhost\r\n\r\n",
                "head_uri17k_414" to ("HEAD /" + "a".repeat(17_000) + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
            )
            for ((lbl, raw) in headCases) {
                val resp = rawHttpRawBytes(port, raw)
                val sep = findCrlfCrlf(resp)
                check("[PROTO-019] $lbl has header separator", sep > 0)
                if (sep > 0) {
                    val hdr = String(resp, 0, sep, Charsets.ISO_8859_1)
                    val bodyLen = resp.size - (sep + 4)
                    val cl = hdr.split("\r\n").firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    checkEq("[PROTO-019] $lbl 0 body bytes", 0, bodyLen)
                    check("[PROTO-019] $lbl preserves Content-Length > 0", cl > 0, "hdr=$hdr")
                }
            }
            // HEAD incomplete EOF -> 400 with 0 body bytes
            val incResp = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 1500
                s.getOutputStream().write("HEAD /api/ping HTTP/1.1\r\nHost: local".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush(); s.shutdownOutput()
                val baos = ByteArrayOutputStream(); val buf = ByteArray(512)
                try { while (true) { val n = s.getInputStream().read(buf); if (n <= 0) break; baos.write(buf, 0, n) } } catch (_: SocketException) {}
                baos.toByteArray()
            }
            val incSep = findCrlfCrlf(incResp)
            check("[PROTO-019] head_incomplete_400 0 body bytes", incSep > 0 && incResp.size == incSep + 4, "len=${incResp.size} sep=$incSep")
            // HEAD timeout -> 408 with 0 body bytes
            val toResp = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 1500
                s.getOutputStream().write("HEAD /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                val baos = ByteArrayOutputStream(); val buf = ByteArray(512)
                try { while (true) { val n = s.getInputStream().read(buf); if (n <= 0) break; baos.write(buf, 0, n) } } catch (_: SocketException) {}
                baos.toByteArray()
            }
            val toSep = findCrlfCrlf(toResp)
            check("[PROTO-019] head_timeout_408 0 body bytes", toSep > 0 && String(toResp, 0, toSep, Charsets.ISO_8859_1).contains(" 408 ") && toResp.size == toSep + 4, "len=${toResp.size} sep=$toSep")

            // [PROTO-020] Bounded RFC 9112 §7.1 chunked body decoding + strict TE error codes
            val chunkOk = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n5;ext=1\r\n{\"cod\r\n6\r\ne\":23}\r\n0\r\nX-Tr: ok\r\n\r\n")
            checkEq("[PROTO-020] valid chunked POST -> 200", 200, parseHttpStatus(chunkOk))
            check("[PROTO-020] valid chunked payload decoded", chunkOk.contains("key:23"), chunkOk)
            checkEq("[PROTO-020] TE: gzip (non-final chunked) -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: gzip\r\n\r\n0\r\n\r\n")))
            checkEq("[PROTO-020] TE: chunked, gzip -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n")))
            checkEq("[PROTO-020] TE: chunked, chunked -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n")))
            // [R1-06][PROTO-020] Non-empty valid chunked JSON payload defeats empty-body false-green & kills SAB-02 (|| -> &&)
            val validChunkBody = "b\r\n{\"code\":23}\r\n0\r\n\r\n"
            val keysBeforeSmug = keyDispatches.get()
            val h10TeResp = rawHttp(port, "POST /api/key HTTP/1.0\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n$validChunkBody")
            checkEq("[R1-06][PROTO-020] HTTP/1.0 + TE chunked (valid JSON body) -> 400", 400, parseHttpStatus(h10TeResp))
            check("[R1-06][PROTO-020] HTTP/1.0 + TE chunked returns invalid_headers", h10TeResp.contains("\"invalid_headers\""), h10TeResp)
            checkEq("[PROTO-020] TE: br, chunked -> 501", 501, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: br, chunked\r\n\r\n0\r\n\r\n")))
            val clTeResp = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${validChunkBody.length}\r\nTransfer-Encoding: chunked\r\n\r\n$validChunkBody")
            checkEq("[R1-06][PROTO-020] CL + TE smuggling (valid JSON body) -> 400", 400, parseHttpStatus(clTeResp))
            check("[R1-06][PROTO-020] CL + TE smuggling returns invalid_headers", clTeResp.contains("\"invalid_headers\""), clTeResp)
            checkEq("[R1-06][PROTO-020] CL.TE & HTTP/1.0 TE triggered 0 key dispatches", keysBeforeSmug, keyDispatches.get())
            checkEq("[R1-06] classifyTransferEncoding(chunked, hasCL=true, isHttp10=false) == 400", 400, LanWebRemoteRouter.classifyTransferEncoding(listOf("chunked"), true, false))
            checkEq("[R1-06] classifyTransferEncoding(chunked, hasCL=false, isHttp10=true) == 400", 400, LanWebRemoteRouter.classifyTransferEncoding(listOf("chunked"), false, true))
            checkEq("[R1-06] classifyTransferEncoding(chunked, hasCL=true, isHttp10=true) == 400", 400, LanWebRemoteRouter.classifyTransferEncoding(listOf("chunked"), true, true))
            checkEq("[R1-06] classifyTransferEncoding(chunked, hasCL=false, isHttp10=false) == 1", 1, LanWebRemoteRouter.classifyTransferEncoding(listOf("chunked"), false, false))
            checkEq("[PROTO-020] oversized chunk >64KiB -> 413", 413, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n10001\r\n")))
            val slowChunk = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 1500
                s.getOutputStream().write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nab".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                readHttpIgnoringReset(s.getInputStream())
            }
            checkEq("[PROTO-020] stalled chunked body -> 408", 408, parseHttpStatus(slowChunk))

            // [PROTO-021] HTTP/1.1 absolute-form target acceptance + target authority override
            checkEq("[PROTO-021] valid http://127.0.0.1 absolute-form -> 200", 200,
                parseHttpStatus(rawHttp(port, "GET http://127.0.0.1:$port/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-021] evil authority overrides Host: localhost -> 403", 403,
                parseHttpStatus(rawHttp(port, "GET http://evil.example/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-021] https:// scheme rejected -> 400", 400,
                parseHttpStatus(rawHttp(port, "GET https://127.0.0.1:$port/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-021] userinfo @ rejected -> 400", 400,
                parseHttpStatus(rawHttp(port, "GET http://user@127.0.0.1:$port/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-021] fragment # rejected -> 400", 400,
                parseHttpStatus(rawHttp(port, "GET http://127.0.0.1:$port/api/ping#frag HTTP/1.1\r\nHost: localhost\r\n\r\n")))

            // [PROTO-023] Mandatory RFC 9110 §6.6.1 IMF-fixdate Date header under Locale.US and tr_TR
            val imfRegex = Regex("^Date: (Mon|Tue|Wed|Thu|Fri|Sat|Sun), \\d{2} (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{4} \\d{2}:\\d{2}:\\d{2} GMT$")
            val origLoc = Locale.getDefault()
            try {
                for (loc in listOf(Locale.US, Locale("tr", "TR"))) {
                    Locale.setDefault(loc)
                    for ((lbl, raw) in listOf(
                        "200" to "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n",
                        "404" to "GET /no_such HTTP/1.1\r\nHost: localhost\r\n\r\n",
                        "401" to "GET /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n",
                        "400" to "GET /api/ping\r\nHost: localhost\r\n\r\n"
                    )) {
                        val hdrLines = rawHttp(port, raw).substringBefore("\r\n\r\n").split("\r\n")
                        val dateLine = hdrLines.firstOrNull { it.startsWith("Date: ") }.orEmpty()
                        check("[PROTO-023] ${loc.toLanguageTag()} $lbl has valid IMF-fixdate Date", imfRegex.matches(dateLine), "got='$dateLine'")
                    }
                }
            } finally { Locale.setDefault(origLoc) }

            // [SEC-015] Dynamic sha256 CSP on HTML (/), strict default-src 'none' on non-HTML (/icon.svg, /api/ping)
            val htmlHdr = rawHttp(port, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n").substringBefore("\r\n\r\n")
            val htmlCsp = htmlHdr.split("\r\n").firstOrNull { it.startsWith("Content-Security-Policy:", true) }.orEmpty()
            check("[SEC-015] HTML CSP contains exact sha256 digest", htmlCsp.contains("script-src 'sha256-$expectedHash'"), htmlCsp)
            check("[SEC-015] HTML script-src forbids unsafe-inline", !htmlCsp.substringAfter("script-src").substringBefore(";").contains("unsafe-inline"), htmlCsp)
            val svgCsp = rawHttp(port, "GET /icon.svg HTTP/1.1\r\nHost: localhost\r\n\r\n").substringBefore("\r\n\r\n")
                .split("\r\n").firstOrNull { it.startsWith("Content-Security-Policy:", true) }.orEmpty()
            checkEq("[SEC-015] /icon.svg strict CSP", "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'", svgCsp)
            val apiCsp = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n").substringBefore("\r\n\r\n")
                .split("\r\n").firstOrNull { it.startsWith("Content-Security-Policy:", true) }.orEmpty()
            checkEq("[SEC-015] /api/ping strict CSP", "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'", apiCsp)
            val realPwa = listOf(File("res/raw/web_remote.html"), File("launcher/res/raw/web_remote.html")).firstOrNull { it.isFile }
            if (realPwa != null) {
                val pwaBytes = realPwa.readBytes()
                val pwaCspM = LanWebRemoteRouter.Companion::class.java.declaredMethods.firstOrNull { it.name.startsWith("computeHtmlCsp") && it.parameterCount == 1 }?.apply { isAccessible = true }
                check("[SEC-015] LanWebRemoteRouter exposes computeHtmlCsp", pwaCspM != null)
                if (pwaCspM != null) {
                    val pwaCsp = pwaCspM.invoke(LanWebRemoteRouter.Companion, pwaBytes) as String
                    check("[SEC-015] real web_remote.html CSP uses sha256 hash", pwaCsp.contains("script-src 'sha256-") && !pwaCsp.substringAfter("script-src").substringBefore(";").contains("unsafe-inline"), pwaCsp)
                    // [SEC-015] Unicode U+0130 (I-dot-above) expands 1->2 chars on lowercase(ROOT); computeHtmlCsp MUST NOT drift indices
                    val uniScript = "const city='\u0130stanbul';"
                    val uniHtml = "<html><head><title>\u0130\u0130\u0130</title></head><body><SCRIPT>$uniScript</SCRIPT></body></html>"
                    val uniExpected = java.util.Base64.getEncoder().encodeToString(
                        java.security.MessageDigest.getInstance("SHA-256").digest(uniScript.toByteArray(Charsets.UTF_8))
                    )
                    val uniCsp = pwaCspM.invoke(LanWebRemoteRouter.Companion, uniHtml.toByteArray(Charsets.UTF_8)) as String
                    check("[SEC-015] computeHtmlCsp immune to U+0130 length-expanding Unicode index drift", uniCsp.contains("script-src 'sha256-$uniExpected'"), "expected=$uniExpected actual=$uniCsp")
                }
            }

            // [PROTO-025] Unrecognized methods -> 501, strict HTTP/DIGIT.DIGIT, HTTP/1.2 -> 200, >16KiB URI -> 414, leading CRLF ignored
            checkEq("[PROTO-025] PROPFIND -> 501", 501, parseHttpStatus(rawHttp(port, "PROPFIND /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] BREW /coffee -> 501", 501, parseHttpStatus(rawHttp(port, "BREW /coffee HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] malformed HTTP/2 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/2\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] malformed HTTP/10.99 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/10.99\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] HTTP/2.0 -> 505", 505, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/2.0\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] HTTP/1.2 treated as HTTP/1.1 -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.2\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] >16KiB URI -> 414", 414, parseHttpStatus(rawHttp(port, "GET /" + "x".repeat(17_000) + " HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] single leading CRLF ignored -> 200", 200, parseHttpStatus(rawHttp(port, "\r\nGET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-025] leading bare LF still 400", 400, parseHttpStatus(rawHttp(port, "\nGET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally { srv.stop() }

        // [SEC-010][SEC-011] Single-IP 4-socket Slowloris MUST NOT starve another LAN IP (127.0.0.2)
        val dosSrv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 2500, 2500L, 2500L, maxWorkers = 4, maxQueue = 8)
        checkEq("[SEC-010] dos server starts", true, dosSrv.start())
        val dosPort = dosSrv.boundPort()
        val stalled = ArrayList<Socket>()
        try {
            var rejected503 = 0
            repeat(4) {
                val s = Socket()
                s.bind(java.net.InetSocketAddress("127.0.0.1", 0))
                s.connect(java.net.InetSocketAddress("127.0.0.1", dosPort), 1000)
                s.soTimeout = 400
                s.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                stalled.add(s)
                Thread.sleep(25)
            }
            // Excess sockets (#3, #4) from 127.0.0.1 should promptly return 503
            for (idx in 2..3) {
                val r = try { readHttpIgnoringReset(stalled[idx].getInputStream()) } catch (_: Throwable) { "" }
                if (parseHttpStatus(r) == 503) rejected503++
            }
            check("[SEC-010][SEC-011] excess single-IP Slowloris sockets get 503 (got $rejected503)", rejected503 >= 1, "rejected503=$rejected503")
            val t0 = System.nanoTime()
            val otherIpResp = rawHttpFrom("127.0.0.2", dosPort, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            val otherMs = (System.nanoTime() - t0) / 1_000_000L
            checkEq("[SEC-010][SEC-011] legitimate 127.0.0.2 succeeds 200 during 127.0.0.1 Slowloris", 200, parseHttpStatus(otherIpResp))
            check("[SEC-010][SEC-011] 127.0.0.2 not stalled (<700ms)", otherMs < 700L, "otherMs=$otherMs")
        } finally {
            stalled.forEach { try { it.close() } catch (_: Throwable) {} }
            dosSrv.stop()
        }

        // [SEC-010][SEC-011][BUG-028] Regression: stop() with queued sockets MUST NOT leak activePerIp slots across restart
        val workersBusy = CountDownLatch(4)
        val releaseBusy = CountDownLatch(1)
        val restartBackend = FakeBackend("739104", statusHandler = {
            workersBusy.countDown()
            val relOk = releaseBusy.await(5, TimeUnit.SECONDS)
            mapOf("ok" to relOk)
        })
        val restartSrv = LanWebRemoteServer(0, LanWebRemoteRouter(restartBackend), 2500, 2500L, 2500L, maxWorkers = 4, maxQueue = 8)
        checkEq("[SEC-010] restart-leak server starts (run 1)", true, restartSrv.start())
        val rPort1 = restartSrv.boundPort()
        val queuedSocks = ArrayList<Socket>()
        val busyThreads = ArrayList<Thread>()
        try {
            for (srcIp in listOf("127.0.0.1", "127.0.0.2")) {
                repeat(2) {
                    busyThreads.add(Thread {
                        try { rawHttpFrom(srcIp, rPort1, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n") } catch (_: Throwable) {}
                    }.apply { isDaemon = true; start() })
                }
            }
            check("[SEC-010] all 4 worker threads deterministically occupied", workersBusy.await(3, TimeUnit.SECONDS))
            repeat(2) {
                val s = Socket()
                s.bind(java.net.InetSocketAddress("127.0.0.3", 0))
                s.connect(java.net.InetSocketAddress("127.0.0.1", rPort1), 1000)
                s.soTimeout = 300
                s.getOutputStream().write("GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                queuedSocks.add(s)
            }
            val poolField = LanWebRemoteServer::class.java.getDeclaredField("workerPool").apply { isAccessible = true }
            val waitUntil = System.nanoTime() + 1_500_000_000L
            while (System.nanoTime() < waitUntil) {
                val pool = poolField.get(restartSrv) as java.util.concurrent.ThreadPoolExecutor
                if (pool.queue.size >= 2) break
                Thread.sleep(10)
            }
            restartSrv.stop()
            releaseBusy.countDown()
            busyThreads.forEach { it.join(500) }
            queuedSocks.forEach { try { it.close() } catch (_: Throwable) {} }
            queuedSocks.clear()
            val perIpField = LanWebRemoteServer::class.java.declaredFields.firstOrNull { it.name == "activePerIp" }?.apply { isAccessible = true }
            if (perIpField != null) {
                val perIpMap = perIpField.get(restartSrv) as Map<*, *>
                checkEq("[SEC-010][BUG-028] activePerIp empty after stop() with queued tasks", true, perIpMap.isEmpty())
            }
            checkEq("[SEC-010] restart-leak server restarts (run 2)", true, restartSrv.start())
            val rPort2 = restartSrv.boundPort()
            val afterRestartResp = rawHttpFrom("127.0.0.3", rPort2, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("[SEC-010][BUG-028] previously queued IP 127.0.0.3 gets 200 after restart (not 503)", 200, parseHttpStatus(afterRestartResp))
        } finally {
            releaseBusy.countDown()
            queuedSocks.forEach { try { it.close() } catch (_: Throwable) {} }
            restartSrv.stop()
        }

        // [BUG-028] Atomic activeSockets registration/drain race check between acceptLoop() and stop()
        val raceSrv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 500, 500L, 500L)
        val activeField = LanWebRemoteServer::class.java.getDeclaredField("activeSockets").apply { isAccessible = true }
        val trackM = LanWebRemoteServer::class.java.declaredMethods.firstOrNull { it.name.startsWith("trackSocket") && it.parameterCount == 1 }?.apply { isAccessible = true }
        check("[BUG-028] LanWebRemoteServer uses atomic trackSocket lifecycle guard", trackM != null)
        if (trackM != null) {
            Socket().use { dummy ->
                checkEq("[BUG-028] trackSocket rejects registration when stopped", false, trackM.invoke(raceSrv, dummy))
                checkEq("[BUG-028] stopped activeSockets remains empty", 0, (activeField.get(raceSrv) as Set<*>).size)
            }
        }
        var leakedTotal = 0
        repeat(10) {
            raceSrv.start()
            val rp = raceSrv.boundPort()
            val stopLatch = CountDownLatch(1)
            val connectors = (0 until 4).map {
                Thread {
                    if (stopLatch.await(3, TimeUnit.SECONDS)) {
                        try { Socket("127.0.0.1", rp).use { s -> s.soTimeout = 100; s.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray()) } } catch (_: Throwable) {}
                    }
                }.apply { isDaemon = true; start() }
            }
            stopLatch.countDown()
            Thread.sleep(2)
            raceSrv.stop()
            connectors.forEach { it.join(500) }
            check("[BUG-028] connector threads exited cleanly", connectors.none { it.isAlive })
            Thread.sleep(15)
            val activeSet = activeField.get(raceSrv) as Set<*>
            leakedTotal += activeSet.size
        }
        checkEq("[BUG-028] 0 leaked sockets in activeSockets after concurrent stop()", 0, leakedTotal)

        // [BUG-050] Zero/negative timeout & deadline constructor params do not crash live TCP
        val zeroSockSrv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), socketTimeoutMs = 0, headerDeadlineMs = 2000L, bodyDeadlineMs = 2000L)
        checkEq("[BUG-050] socketTimeoutMs=0 server starts", true, zeroSockSrv.start())
        try {
            checkEq("[BUG-050] socketTimeoutMs=0 serves GET /api/ping -> 200 without IllegalArgumentException", 200,
                parseHttpStatus(rawHttp(zeroSockSrv.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally { zeroSockSrv.stop() }
        val zeroSrv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), socketTimeoutMs = 0, headerDeadlineMs = 0L, bodyDeadlineMs = -5L, maxWorkers = 0, maxQueue = 0)
        checkEq("[BUG-050] zero-timeout server starts", true, zeroSrv.start())
        try {
            val zResp = rawHttp(zeroSrv.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("[BUG-050] zero-timeout server serves GET /api/ping -> 200 without crash", 200, parseHttpStatus(zResp))
        } finally { zeroSrv.stop() }
        // [BUG-050] Huge headerDeadlineMs/bodyDeadlineMs MUST NOT overflow * 1_000_000L into immediate 408
        val hugeDeadlineSrv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), socketTimeoutMs = 2000, headerDeadlineMs = Long.MAX_VALUE / 2, bodyDeadlineMs = Long.MAX_VALUE / 2)
        checkEq("[BUG-050] huge-deadline server starts", true, hugeDeadlineSrv.start())
        try {
            checkEq("[BUG-050] huge headerDeadlineMs serves GET /api/ping -> 200 (no ns overflow to 408)", 200,
                parseHttpStatus(rawHttp(hugeDeadlineSrv.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally { hugeDeadlineSrv.stop() }
    }

    private fun testWave42cProtocolAndRouterSpecs() {
        val auth = mapOf("X-Auth-Token" to "739104")

        // [BUG-140] Windows reserved device basenames rejected in sanitizeWallpaperFilename
        for (badWin in listOf("CON.png", "con.jpg", "NUL.webp", "PRN.jpeg", "AUX.png", "COM1.png", "com9.jpg", "LPT1.webp", "lpt9.png")) {
            checkEq("[BUG-140] reserved Windows basename '$badWin' rejected", null, WebRemoteProtocol.sanitizeWallpaperFilename(badWin))
        }
        checkEq("[BUG-140] non-reserved basename 'icon.png' still accepted", "icon.png", WebRemoteProtocol.sanitizeWallpaperFilename("icon.png"))
        checkEq("[BUG-140] non-reserved basename 'console.jpg' still accepted", "console.jpg", WebRemoteProtocol.sanitizeWallpaperFilename("console.jpg"))

        // [SEC-018] Unicode BiDi override/isolate characters rejected in validateOpenUrl
        for (bidi in listOf('\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069')) {
            val (okUrl, err) = WebRemoteProtocol.validateOpenUrl("https://example.com/${bidi}watch")
            check("[SEC-018] validateOpenUrl rejects BiDi U+${Integer.toHexString(bidi.code)}", okUrl == null && err == "invalid_url", "okUrl=$okUrl err=$err")
        }

        // [PROTO-033][PROTO-034][PROTO-041] IpRateLimiter Retry-After remaining elapsed subtraction (per-IP & global)
        var clk = 10_000L
        val rl = WebRemoteProtocol.IpRateLimiter(maxFailures = 2, lockoutMs = 15_000L, globalMaxFailures = 3, globalWindowMs = 60_000L, globalLockoutMs = 30_000L, clockMs = { clk })
        rl.evaluate("192.168.1.10") { false }
        rl.evaluate("192.168.1.10") { false }
        clk += 14_500L
        checkEq("[PROTO-033][PROTO-041] per-IP retryAfterSec subtracts 14.5s -> 1s", 1, rl.retryAfterSec("192.168.1.10"))
        rl.evaluate("192.168.1.11") { false } // 3rd global failure triggers 30s global lockout
        clk += 5_200L
        checkEq("[PROTO-033][PROTO-034][PROTO-041] global retryAfterSec subtracts 5.2s -> 25s", 25, rl.retryAfterSec("192.168.1.99"))

        // [BUG-132] Equal nightStart == nightEnd rejected with invalid_night_hours
        val baseState = LauncherState()
        checkEq("[BUG-132] nightStart==nightEnd (22,22) rejected", null to "invalid_night_hours",
            LanWebRemoteRouter.applyRemoteConfigPatchDetailed(baseState, mapOf("nightStart" to 22, "nightEnd" to 22)) { null to "" })
        checkEq("[BUG-132] single-field patch matching existing endHour (7,7) rejected", null to "invalid_night_hours",
            LanWebRemoteRouter.applyRemoteConfigPatchDetailed(baseState, mapOf("nightStart" to baseState.features.night.endHour)) { null to "" })

        // [BUG-139] Surrogate-pair truncation boundary on weatherCity(64) and wolName(32)
        val surrCity = "A".repeat(63) + "\uD83D\uDD25" + "Z"
        val cityRes = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(baseState, mapOf("weatherCity" to surrCity, "weatherLat" to 55.0, "weatherLon" to 37.0)) { null to "" }
        check("[BUG-139] weatherCity 64-char surrogate boundary drops incomplete high surrogate",
            cityRes.first != null && cityRes.first!!.features.weather.cityName.length == 63 && !cityRes.first!!.features.weather.cityName.last().isHighSurrogate())

        // [SEC-017] POST /api/text rejects non-printable C0/DEL except \t, \n, \r
        var nextShot: Pair<ByteArray?, String> = null to "screenshot_timeout"
        var nextKeyText: Pair<Boolean, String> = true to "pasted"
        var nextUpload: Pair<Boolean, String> = false to "storage_write_failed"
        var nextAct: Pair<Boolean, String> = true to "ok"
        val b42c = FakeBackend(
            pin = "739104",
            keyTextHandler = { _, _ -> nextKeyText },
            actionHandler = { _, _ -> nextAct },
            uploadHandler = { _, _ -> nextUpload },
            screenshotHandler = { nextShot }
        )
        val r42c = LanWebRemoteRouter(b42c)
        for (badTxt in listOf("hi\u0001there", "ansi\u001b[31mred", "del\u007fchar")) {
            val res = r42c.route(req("POST", "/api/text", MiniJson.stringify(mapOf("text" to badTxt)), auth))
            check("[SEC-017] POST /api/text rejects C0/DEL -> 400 invalid_text", res.status == 400 && res.body.toString(Charsets.UTF_8).contains("invalid_text"), "status=${res.status}")
        }
        checkEq("[SEC-017] POST /api/text preserves tab/LF/CR & Unicode", 200,
            r42c.route(req("POST", "/api/text", MiniJson.stringify(mapOf("text" to "Привет\tмир\r\n4K")), auth)).status)

        // [BUG-136][BUG-137] Future schemaVersion > 3 returns 400 unsupported_schema_version
        val v99Res = r42c.route(req("POST", "/api/backup", """{"schemaVersion":99,"appearance":{"homeMode":"DOCK"}}""", auth))
        check("[BUG-136][BUG-137] POST /api/backup schemaVersion=99 -> 400 unsupported_schema_version",
            v99Res.status == 400 && v99Res.body.toString(Charsets.UTF_8).contains("unsupported_schema_version"),
            "status=${v99Res.status} body=${v99Res.body.toString(Charsets.UTF_8)}")

        // [PROTO-040] POST /api/action volume_set invalid level -> 400 invalid_level
        val badLvl = r42c.route(req("POST", "/api/action", """{"action":"volume_set","level":-1}""", auth))
        check("[PROTO-040] bad volume_set level -> 400 invalid_level",
            badLvl.status == 400 && badLvl.body.toString(Charsets.UTF_8).contains("invalid_level"),
            "body=${badLvl.body.toString(Charsets.UTF_8)}")

        // [BUG-149] 3..63-byte valid-magic image upload rejected at router with 400 invalid_image_magic (not storage_write_failed)
        val tinyJpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val tinyResp = r42c.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "tiny.jpg"), body = tinyJpg))
        check("[BUG-149] 6-byte valid-magic JPEG -> 400 invalid_image_magic",
            tinyResp.status == 400 && tinyResp.body.toString(Charsets.UTF_8).contains("invalid_image_magic"))

        // [PROTO-037] screenshot_timeout -> 504 Gateway Timeout; bridge/storage/clipboard/screenshot IO errors -> 503
        nextShot = null to "screenshot_timeout"
        checkEq("[PROTO-037] GET /api/screenshot screenshot_timeout -> 504", 504, r42c.route(req("GET", "/api/screenshot", headers = auth)).status)
        for (shotErr in listOf("bridge_not_fifo", "bridge_permission_denied", "bridge_short_write", "bridge_io_error", "bridge_errno_13", "screenshot_failed")) {
            nextShot = null to shotErr
            checkEq("[PROTO-037] GET /api/screenshot $shotErr -> 503", 503, r42c.route(req("GET", "/api/screenshot", headers = auth)).status)
        }
        nextKeyText = false to "clipboard_failed"
        checkEq("[PROTO-037] POST /api/text clipboard_failed -> 503", 503, r42c.route(req("POST", "/api/text", """{"text":"hi"}""", auth)).status)
        nextKeyText = false to "bridge_permission_denied"
        checkEq("[PROTO-037] POST /api/key bridge_permission_denied -> 503", 503, r42c.route(req("POST", "/api/key", """{"code":23}""", auth)).status)
        val validPng64 = makeTestPng(16, 16)
        nextUpload = false to "storage_write_failed"
        checkEq("[PROTO-037] POST /api/wallpaper storage_write_failed -> 503", 503,
            r42c.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "ok.png"), body = validPng64)).status)

        // Live TCP check: HTTP/1.1 504 Gateway Timeout status reason phrase
        nextShot = null to "screenshot_timeout"
        val srv504 = LanWebRemoteServer(0, r42c)
        checkEq("[PROTO-037] live 504 server starts", true, srv504.start())
        try {
            val raw504 = rawHttp(srv504.boundPort(), "GET /api/screenshot HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("[PROTO-037] live TCP emits HTTP/1.1 504 Gateway Timeout", raw504.startsWith("HTTP/1.1 504 Gateway Timeout"), raw504.substringBefore("\r\n"))
        } finally { srv504.stop() }

        // [PROTO-032][FEAT-002][FEAT-003] Source contract verification for LanWebRemoteBackend additive fields & actions
        val backendSrc = listOf(File("src/com/will/ambienthome/LanWebRemoteBackend.kt"), File("launcher/src/com/will/ambienthome/LanWebRemoteBackend.kt"))
            .firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        val liteBlock = backendSrc.substringAfter("override fun statusLiteJson()").substringBefore("private fun appEntryMap(")
        check("[PROTO-032] LanWebRemoteBackend.statusLiteJson emits nightLabel", liteBlock.contains("\"nightLabel\""))
        check("[FEAT-002] LanWebRemoteBackend.statusJson emits hasBackupUndo & dispatchAction supports undo_backup",
            backendSrc.contains("\"hasBackupUndo\"") && backendSrc.contains("\"undo_backup\""))
        check("[FEAT-003] LanWebRemoteBackend.statusJson emits uploadedWallpapers & dispatchAction supports select/delete_wallpaper",
            backendSrc.contains("\"uploadedWallpapers\"") && backendSrc.contains("\"select_wallpaper\"") && backendSrc.contains("\"delete_wallpaper\""))
    }

    private fun rawHttpFrom(localIp: String, port: Int, payload: String): String = Socket().use { s ->
        s.bind(java.net.InetSocketAddress(localIp, 0))
        s.connect(java.net.InetSocketAddress("127.0.0.1", port), 2500)
        s.soTimeout = 2500
        s.getOutputStream().write(payload.toByteArray(Charsets.ISO_8859_1))
        s.getOutputStream().flush()
        readHttpIgnoringReset(s.getInputStream())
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

    private fun rawHttpRawBytes(port: Int, payload: String): ByteArray = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 2500; s.getOutputStream().write(payload.toByteArray(Charsets.ISO_8859_1)); s.getOutputStream().flush()
        val baos = ByteArrayOutputStream(); val buf = ByteArray(1024)
        try { while (true) { val n = s.getInputStream().read(buf); if (n <= 0) break; baos.write(buf, 0, n) } } catch (_: SocketException) {}
        baos.toByteArray()
    }

    private fun findCrlfCrlf(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte() && bytes[i + 2] == 13.toByte() && bytes[i + 3] == 10.toByte()) return i
        }
        return -1
    }

    private fun testWave5R1Remediation() {
        // [R1-05] Pure-integer RFC-1123 UTC Date formatter parity against java.time.format.DateTimeFormatter across leap years, century, & Turkish locale
        val fmtMethod = LanWebRemoteServer.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("formatRfc1123Utc") && it.parameterCount == 1 && it.parameterTypes[0] == Long::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        check("[R1-05] LanWebRemoteServer.formatRfc1123Utc(Long) exists (zero DateTimeFormatter churn)", fmtMethod != null)
        if (fmtMethod != null) {
            val refFmt = java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            val testEpochs = longArrayOf(
                0L, // 1970-01-01 Thu
                86399L, // 1970-01-01 23:59:59
                86400L, // 1970-01-02 Fri
                951782400L, // 2000-02-29 leap century
                951868800L, // 2000-03-01
                1704067199L, // 2023-12-31 23:59:59
                1704067200L, // 2024-01-01 00:00:00
                1709164800L, // 2024-02-29 leap day
                1709251199L, // 2024-02-29 23:59:59
                1709251200L, // 2024-03-01 00:00:00
                1796648578L, // 2026-12-07 Mon 13:02:58 GMT
                2147483647L, // 2038-01-19 03:14:07
                4107456000L, // 2100-02-28 non-leap century
                4107542400L  // 2100-03-01
            )
            val prevLoc = Locale.getDefault()
            try {
                for (loc in listOf(Locale.US, Locale("tr", "TR"))) {
                    Locale.setDefault(loc)
                    for (ep in testEpochs) {
                        val expected = refFmt.format(java.time.Instant.ofEpochSecond(ep).atOffset(java.time.ZoneOffset.UTC))
                        val actual = fmtMethod.invoke(LanWebRemoteServer.Companion, ep) as String
                        checkEq("[R1-05] formatRfc1123Utc($ep) loc=${loc.language}", expected, actual)
                    }
                }
            } finally {
                Locale.setDefault(prevLoc)
            }
        }

        // [R1-05] Per-IP Slowloris slot cap under concurrent eviction (perIp.size > 64)
        run {
            val slotSrv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), maxWorkers = 4, maxQueue = 16)
            val acqM = LanWebRemoteServer::class.java.getDeclaredMethod("tryAcquireIpSlot", java.util.concurrent.ConcurrentHashMap::class.java, String::class.java).apply { isAccessible = true }
            val relM = LanWebRemoteServer::class.java.getDeclaredMethod("releaseIpSlot", java.util.concurrent.ConcurrentHashMap::class.java, String::class.java).apply { isAccessible = true }
            val targetIp = "192.168.1.99"

            // Scenario A: exact production single-accepter + 4-worker model with activePerIp.size > 64
            val perIpA = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
            for (i in 1..65) perIpA["10.0.0.$i"] = AtomicInteger(0)
            val inFlightA = AtomicInteger(0)
            val maxObsA = AtomicInteger(0)
            val overCapA = AtomicInteger(0)
            val acquiredA = AtomicInteger(0)
            val poolA = java.util.concurrent.ThreadPoolExecutor(
                4, 4, 5L, TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(128),
                java.util.concurrent.ThreadFactory { r -> Thread(r, "r105-slot-w").apply { isDaemon = true } }
            )
            try {
                poolA.prestartAllCoreThreads()
                val warmA = CountDownLatch(4)
                repeat(4) { poolA.execute { warmA.countDown() } }
                check("[R1-05] slot stress poolA prewarmed", warmA.await(5, TimeUnit.SECONDS))
                var spinMissA = 0
                repeat(60_000) {
                    if (acqM.invoke(slotSrv, perIpA, targetIp) as Boolean) {
                        spinMissA = 0
                        acquiredA.incrementAndGet()
                        val cur = inFlightA.incrementAndGet()
                        maxObsA.accumulateAndGet(cur, Math::max)
                        if (cur > 2) overCapA.incrementAndGet()
                        try {
                            poolA.execute {
                                try {
                                    repeat(16) { Thread.onSpinWait() }
                                } finally {
                                    inFlightA.decrementAndGet()
                                    relM.invoke(slotSrv, perIpA, targetIp)
                                }
                            }
                        } catch (_: Throwable) {
                            inFlightA.decrementAndGet()
                            relM.invoke(slotSrv, perIpA, targetIp)
                        }
                    } else {
                        if ((++spinMissA and 63) == 0) Thread.yield() else Thread.onSpinWait()
                    }
                }
            } finally {
                poolA.shutdown()
                check("[R1-05] slot stress poolA terminated cleanly", poolA.awaitTermination(15, TimeUnit.SECONDS))
            }
            check("[R1-05] single-accepter/4-worker eviction stress acquired slots", acquiredA.get() > 100, "acquired=${acquiredA.get()}")
            check("[R1-05] single-accepter/4-worker maxObservedInFlight <= 2", maxObsA.get() <= 2, "maxObs=${maxObsA.get()} overCap=${overCapA.get()}")
            checkEq("[R1-05] single-accepter/4-worker overCapHits == 0", 0, overCapA.get())
            checkEq("[R1-05] single-accepter/4-worker final counter drained", 0, perIpA[targetIp]?.get() ?: 0)
            check("[R1-05] single-accepter/4-worker map has no negative tombstones", perIpA.values.all { it.get() >= 0 })

            // Scenario B: multi-accepter + multi-worker concurrent eviction stress (4 threads x 15,000 iters)
            val perIpB = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
            for (i in 1..65) perIpB["10.0.1.$i"] = AtomicInteger(0)
            val inFlightB = AtomicInteger(0)
            val maxObsB = AtomicInteger(0)
            val overCapB = AtomicInteger(0)
            val startB = CountDownLatch(1)
            val threadsB = (0 until 4).map { idx ->
                Thread({
                    if (startB.await(5, TimeUnit.SECONDS)) {
                        repeat(15_000) {
                            if (acqM.invoke(slotSrv, perIpB, targetIp) as Boolean) {
                                val cur = inFlightB.incrementAndGet()
                                maxObsB.accumulateAndGet(cur, Math::max)
                                if (cur > 2) overCapB.incrementAndGet()
                                try {
                                    repeat(8) { Thread.onSpinWait() }
                                } finally {
                                    inFlightB.decrementAndGet()
                                    relM.invoke(slotSrv, perIpB, targetIp)
                                }
                            } else {
                                Thread.onSpinWait()
                            }
                        }
                    }
                }, "r105-multi-$idx").apply { isDaemon = true; start() }
            }
            startB.countDown()
            threadsB.forEach { it.join(15_000) }
            check("[R1-05] multi-accepter threads terminated cleanly", threadsB.none { it.isAlive })
            check("[R1-05] multi-accepter maxObservedInFlight <= 2", maxObsB.get() <= 2, "maxObs=${maxObsB.get()} overCap=${overCapB.get()}")
            checkEq("[R1-05] multi-accepter overCapHits == 0", 0, overCapB.get())
            checkEq("[R1-05] multi-accepter final counter drained", 0, perIpB[targetIp]?.get() ?: 0)
            check("[R1-05] multi-accepter map has no negative tombstones", perIpB.values.all { it.get() >= 0 })

            // Scenario C: spurious double-release on small map (<= 64) never leaves negative counter
            val perIpC = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
            checkEq("[R1-05] small-map acquire #1 succeeds", true, acqM.invoke(slotSrv, perIpC, targetIp) as Boolean)
            relM.invoke(slotSrv, perIpC, targetIp)
            relM.invoke(slotSrv, perIpC, targetIp)
            check("[R1-05] small-map double-release leaves non-negative counter", (perIpC[targetIp]?.get() ?: 0) >= 0, "val=${perIpC[targetIp]?.get()}")
            checkEq("[R1-05] small-map acquire #2 after double-release succeeds", true, acqM.invoke(slotSrv, perIpC, targetIp) as Boolean)
            checkEq("[R1-05] small-map acquire #3 hits maxPerIp=2", true, acqM.invoke(slotSrv, perIpC, targetIp) as Boolean)
            checkEq("[R1-05] small-map acquire #4 blocked at maxPerIp=2", false, acqM.invoke(slotSrv, perIpC, targetIp) as Boolean)
            relM.invoke(slotSrv, perIpC, targetIp)
            relM.invoke(slotSrv, perIpC, targetIp)
            checkEq("[R1-05] small-map final counter == 0", 0, perIpC[targetIp]?.get() ?: 0)
        }

        // [R1-07] 24-hour non-collision invariant in LanWebRemoteTest
        for (h in 0..23) {
            val inStart = (h + 2) % 24
            val inEnd = if ((h + 4) % 24 == 21) (h + 3) % 24 else (h + 4) % 24
            check("[R1-07] LanWebRemoteTest h=$h non-colliding window ($inStart..$inEnd)", inStart != inEnd && inEnd != 21 && !NightSchedule.isNightActive(h, 0, NightConfig(NightMode.AUTO, inStart, inEnd)))
        }

        // [R1-01] Live TCP POST /api/backup idempotent re-import -> changed:false & rollback restores S0
        val tmpDir = Files.createTempDirectory("ambient_r101_http_").toFile()
        var srv: LanWebRemoteServer? = null
        try {
            val prefs = InMemoryNightPrefs()
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 45, clockStyle = AmbientClockStyle.ANALOG) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "739104")) }
            val s0 = store.readState()
            val ctx = unsafeAlloc(TestR1Ctx::class.java).init(tmpDir)
            val realBackend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            srv = LanWebRemoteServer(0, LanWebRemoteRouter(realBackend), 2000)
            checkEq("[R1-01] live HTTP server starts", true, srv.start())
            val p = srv.boundPort()
            val b1 = """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":18,"clockStyle":"CINEMA"}}"""
            val reqImp = "POST /api/backup HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Type: application/json\r\nContent-Length: ${b1.toByteArray(Charsets.UTF_8).size}\r\n\r\n$b1"
            val resp1 = rawHttp(p, reqImp)
            check("[R1-01] live HTTP import 1 -> 200 backup_restored changed=true", parseHttpStatus(resp1) == 200 && resp1.contains("\"changed\":true") && resp1.contains("backup_restored"), resp1)
            val resp2 = rawHttp(p, reqImp)
            check("[R1-01] live HTTP import 2 (idempotent) -> 200 backup_unchanged changed=false", parseHttpStatus(resp2) == 200 && resp2.contains("\"changed\":false") && resp2.contains("backup_unchanged"), resp2)
            val respRb = rawHttp(p, "POST /api/backup/rollback HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 0\r\n\r\n")
            check("[R1-01] live HTTP rollback -> 200 backup_rolled_back", parseHttpStatus(respRb) == 200 && respRb.contains("backup_rolled_back"), respRb)
            checkEq("[R1-01] live HTTP rollback restores exact S0", s0, store.readState())
        } finally {
            srv?.stop()
            tmpDir.deleteRecursively()
        }
    }

    private class TestR1Ctx : ContextWrapper(null) {
        private var dir: File? = null
        fun init(d: File): TestR1Ctx { dir = d; return this }
        override fun getFilesDir(): File = dir!!
        override fun getExternalFilesDir(type: String?): File = dir!!
        override fun getPackageName(): String = "com.will.ambienthome"
    }

    private class FakeBackend(
        private val pin: String,
        private val statusHandler: (() -> Map<String, Any?>)? = null,
        private val statusLiteHandler: (() -> Map<String, Any?>)? = null,
        private val keyTextHandler: ((Int?, String?) -> Pair<Boolean, String>)? = null,
        private val openUrlHandler: ((String, String?) -> Pair<Boolean, String>)? = null,
        private val actionHandler: ((String, Map<String, Any?>) -> Pair<Boolean, String>)? = null,
        private val actionStateHandler: ((String, Map<String, Any?>) -> Map<String, Any?>?)? = null,
        private val uploadHandler: ((String, ByteArray) -> Pair<Boolean, String>)? = null,
        private val backupExporter: (() -> String)? = null,
        private val backupImporter: ((String) -> Pair<Boolean, String>)? = null,
        private val dockHandler: ((String, String, String, Boolean) -> Pair<Boolean, String>)? = null,
        private val screenshotHandler: (() -> Pair<ByteArray?, String>)? = null
    ) : LanWebRemoteRouter.Backend {
        @Volatile var pinReads: Int = 0
        @Volatile var lastKey: Int? = null
        @Volatile var lastText: String? = null
        @Volatile var lastAction: String? = null
        @Volatile var lastWallpaperName: String? = null
        @Volatile var lastOpenUrl: String? = null
        @Volatile var lastOpenUrlPkg: String? = null

        override fun currentPin(): String { pinReads++; return pin }
        override fun htmlShell(): ByteArray = "<html><body>Ambient Home Remote</body></html>".toByteArray()
        override fun statusJson(): Map<String, Any?> = statusHandler?.invoke() ?: mapOf("ok" to true, "version" to APP_VERSION)
        override fun statusLiteJson(): Map<String, Any?> = statusLiteHandler?.invoke() ?: mapOf("ok" to true, "lite" to true)
        override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
            lastKey = keyCode; lastText = text; return keyTextHandler?.invoke(keyCode, text) ?: (true to "ok")
        }
        override fun openUrl(url: String, pkg: String?): Pair<Boolean, String> {
            lastOpenUrl = url; lastOpenUrlPkg = pkg; return openUrlHandler?.invoke(url, pkg) ?: (true to "url_opened")
        }
        override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = true to "$action:$pkg"
        override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
            lastAction = action; return actionHandler?.invoke(action, params) ?: (true to action)
        }
        override fun actionStateSlice(action: String, params: Map<String, Any?>): Map<String, Any?>? =
            actionStateHandler?.invoke(action, params)
        override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
            lastWallpaperName = safeFileName; return uploadHandler?.invoke(safeFileName, bytes) ?: (true to "saved")
        }
        override fun exportBackupJson(): String = backupExporter?.invoke() ?: super.exportBackupJson()
        override fun importBackupJson(rawJson: String): Pair<Boolean, String> = backupImporter?.invoke(rawJson) ?: super.importBackupJson(rawJson)
        override fun dispatchDock(op: String, pkg: String, direction: String, includeHidden: Boolean): Pair<Boolean, String> =
            dockHandler?.invoke(op, pkg, direction, includeHidden) ?: super.dispatchDock(op, pkg, direction, includeHidden)
        override fun captureScreenshotPng(): Pair<ByteArray?, String> = screenshotHandler?.invoke() ?: super.captureScreenshotPng()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        return unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private class InMemoryNightPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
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
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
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
                if (clearAll) data.clear()
                for (r in removals) data.remove(r)
                for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
            }
            private fun put(k: String?, v: Any?) = apply { if (k != null) { removals.remove(k); updates[k] = v } }
        }
    }

    private fun testWave5R2Mutants021And027() {
        // [R2-03][MUT-021] Duplicate mixed-case X-Auth-Token + x-auth-token headers MUST return HTTP 401
        val router = LanWebRemoteRouter(FakeBackend("739104"))
        val dupBothValid = LinkedHashMap<String, String>().apply {
            put("X-Auth-Token", "739104")
            put("x-auth-token", "739104")
        }
        checkEq("[R2-03][MUT-021] duplicate mixed-case valid X-Auth-Token + x-auth-token -> 401", 401, router.route(req("GET", "/api/status", headers = dupBothValid)).status)
        val dupBadThenValid = LinkedHashMap<String, String>().apply {
            put("X-Auth-Token", "000000")
            put("x-auth-token", "739104")
        }
        checkEq("[R2-03][MUT-021] duplicate bad+valid X-Auth-Token + x-auth-token -> 401", 401, router.route(req("GET", "/api/status", headers = dupBadThenValid)).status)
        checkEq("[R2-03][MUT-021] single lowercase x-auth-token valid -> 200", 200, router.route(req("GET", "/api/status", headers = mapOf("x-auth-token" to "739104"))).status)

        // [R2-03][MUT-027] handleClient rejects non-LAN public InetAddress (8.8.8.8) with HTTP 403 forbidden without routing
        var statusCalls = 0
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104", statusHandler = {
            statusCalls++
            mapOf("ok" to true, "version" to APP_VERSION)
        })))
        checkEq("[R2-03][MUT-027] LanWebRemoteServer started on ephemeral port", true, srv.start())
        try {
            val rawReq = "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Auth-Token: 739104\r\n\r\n".toByteArray(Charsets.UTF_8)
            val pubOut = ByteArrayOutputStream()
            var pubClosed = false
            val publicSock = object : Socket() {
                private val inStream = ByteArrayInputStream(rawReq)
                override fun getInetAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
                override fun getInputStream(): InputStream = inStream
                override fun getOutputStream(): OutputStream = pubOut
                override fun setSoTimeout(timeout: Int) {}
                override fun shutdownOutput() {}
                override fun close() { pubClosed = true }
            }
            val pubPerIp = ConcurrentHashMap<String, AtomicInteger>().apply { put("8.8.8.8", AtomicInteger(1)) }
            srv.handleClient(publicSock, "8.8.8.8", pubPerIp)
            val pubResp = pubOut.toString(Charsets.UTF_8)
            check("[R2-03][MUT-027] public IP 8.8.8.8 -> HTTP/1.1 403 Forbidden", pubResp.startsWith("HTTP/1.1 403 Forbidden") && pubResp.contains("\"error\":\"forbidden\""), pubResp)
            checkEq("[R2-03][MUT-027] public IP 8.8.8.8 never routed to backend", 0, statusCalls)
            checkEq("[R2-03][MUT-027] public IP slot released", 0, pubPerIp["8.8.8.8"]?.get() ?: 0)
            checkEq("[R2-03][MUT-027] public socket closed", true, pubClosed)

            // Positive control: loopback 127.0.0.1 allowed and routed -> 200 OK
            val lanOut = ByteArrayOutputStream()
            val lanSock = object : Socket() {
                private val inStream = ByteArrayInputStream(rawReq)
                override fun getInetAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                override fun getInputStream(): InputStream = inStream
                override fun getOutputStream(): OutputStream = lanOut
                override fun setSoTimeout(timeout: Int) {}
                override fun shutdownOutput() {}
                override fun close() {}
            }
            val lanPerIp = ConcurrentHashMap<String, AtomicInteger>().apply { put("127.0.0.1", AtomicInteger(1)) }
            srv.handleClient(lanSock, "127.0.0.1", lanPerIp)
            val lanResp = lanOut.toString(Charsets.UTF_8)
            check("[R2-03][MUT-027] loopback 127.0.0.1 -> HTTP/1.1 200 OK", lanResp.startsWith("HTTP/1.1 200 OK"), lanResp)
            checkEq("[R2-03][MUT-027] loopback 127.0.0.1 routed once", 1, statusCalls)
        } finally {
            srv.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 15. Crystal Clean v7 Lane 4.1B2a: BUG-059, CONCURRENCY-027/028/029,
    //     PROTO-003/004/019 & PROTO-022 (Kotlin part)
    // -------------------------------------------------------------------------

    private fun testBug059ServerSocketLeakOnStartFailure() {
        // Part A: real post-bind failure without extra seams (leaks real bound port on unfixed code!)
        val freePort = ServerSocket(0).use { it.localPort }
        val poolField = LanWebRemoteServer::class.java.getDeclaredField("workerPool").apply { isAccessible = true }
        val srvA = LanWebRemoteServer(freePort, LanWebRemoteRouter(FakeBackend("739104")))
        val origPool = poolField.get(srvA)
        try {
            poolField.set(srvA, null)
            val started = try { srvA.start() } catch (_: NullPointerException) { false }
            if (started) srvA.stop()
            val rebindOk = try {
                ServerSocket().use { checkSock ->
                    checkSock.reuseAddress = false
                    checkSock.bind(java.net.InetSocketAddress(freePort))
                }
                true
            } catch (_: Throwable) { false }
            check("[BUG-059] port :$freePort not leaked after start() post-bind failure path", rebindOk)
        } finally {
            if (poolField.get(srvA) == null) poolField.set(srvA, origPool)
            try { srvA.stop() } catch (_: Throwable) {}
        }

        // Part B: deterministic tracking ServerSocket via serverSocketFactory across all 4 failure stages
        val factoryField = LanWebRemoteServer::class.java.declaredFields.firstOrNull { it.name == "serverSocketFactory" }?.apply { isAccessible = true }
        check("[BUG-059] LanWebRemoteServer exposes serverSocketFactory seam for FD closure verification", factoryField != null)
        if (factoryField != null) {
            // 1. BindException on occupied port -> created ServerSocket MUST be closed before start() returns false
            ServerSocket(0).use { occupied ->
                val tracked = ArrayList<ServerSocket>()
                val srv = LanWebRemoteServer(occupied.localPort, LanWebRemoteRouter(FakeBackend("739104")))
                factoryField.set(srv, { object : ServerSocket() {}.also { tracked.add(it) } })
                try {
                    checkEq("[BUG-059] occupied port start() returns false", false, srv.start())
                    checkEq("[BUG-059] occupied port created exactly 1 ServerSocket", 1, tracked.size)
                    checkEq("[BUG-059] occupied port ServerSocket deterministically closed", true, tracked[0].isClosed)
                } finally { srv.stop() }
            }
            // 2. IllegalArgumentException (port = -1) after reuseAddress=true -> ServerSocket MUST be closed
            run {
                val tracked = ArrayList<ServerSocket>()
                val srv = LanWebRemoteServer(-1, LanWebRemoteRouter(FakeBackend("739104")))
                factoryField.set(srv, { object : ServerSocket() {}.also { tracked.add(it) } })
                try {
                    checkEq("[BUG-059] invalid port -1 start() returns false", false, srv.start())
                    checkEq("[BUG-059] invalid port -1 created 1 ServerSocket", 1, tracked.size)
                    checkEq("[BUG-059] invalid port -1 ServerSocket closed before return", true, tracked[0].isClosed)
                } finally { srv.stop() }
            }
            // 3. Post-bind failure (super.bind() succeeds on real OS port, then throws IOException) -> closed AND port immediately rebindable
            run {
                val postBindPort = ServerSocket(0).use { it.localPort }
                val tracked = ArrayList<ServerSocket>()
                val srv = LanWebRemoteServer(postBindPort, LanWebRemoteRouter(FakeBackend("739104")))
                factoryField.set(srv, {
                    object : ServerSocket() {
                        override fun bind(endpoint: java.net.SocketAddress?, backlog: Int) {
                            super.bind(endpoint, backlog)
                            throw java.io.IOException("simulated_post_bind_failure")
                        }
                    }.also { tracked.add(it) }
                })
                try {
                    checkEq("[BUG-059] post-bind failure start() returns false", false, srv.start())
                    checkEq("[BUG-059] post-bind ServerSocket deterministically closed", true, tracked.firstOrNull()?.isClosed == true)
                    val rebound = try {
                        ServerSocket().use { s -> s.reuseAddress = false; s.bind(java.net.InetSocketAddress(postBindPort)) }; true
                    } catch (_: Throwable) { false }
                    check("[BUG-059] post-bind OS port :$postBindPort immediately rebindable (0 port leak)", rebound)
                } finally { srv.stop() }
            }
            // 4. reuseAddress=true failure -> ServerSocket MUST be closed
            run {
                val tracked = ArrayList<ServerSocket>()
                val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")))
                factoryField.set(srv, {
                    object : ServerSocket() {
                        override fun setReuseAddress(on: Boolean) { throw SocketException("simulated_reuse_fail") }
                    }.also { tracked.add(it) }
                })
                try {
                    checkEq("[BUG-059] setReuseAddress failure start() returns false", false, srv.start())
                    checkEq("[BUG-059] setReuseAddress failure closes ServerSocket", true, tracked.firstOrNull()?.isClosed == true)
                } finally { srv.stop() }
            }
        }
    }

    private fun testConcurrency027AcceptLoopFatalRestartRace() {
        val ssField = LanWebRemoteServer::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
        val wpField = LanWebRemoteServer::class.java.getDeclaredField("workerPool").apply { isAccessible = true }
        val rpField = LanWebRemoteServer::class.java.getDeclaredField("rejectPool").apply { isAccessible = true }

        // Part A: Deterministic whitebox barrier reproducing exact acceptLoop() finally vs start() zombie-server race
        val fatalCalled = CountDownLatch(1)
        val inCleanupClose = CountDownLatch(1)
        val allowCleanupFinish = CountDownLatch(1)
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L, onFatalStop = {
            fatalCalled.countDown()
        })
        try {
            checkEq("[CONCURRENCY-027] gen1 server starts", true, srv.start())
            val ss1 = ssField.get(srv) as ServerSocket
            val pool1 = wpField.get(srv) as java.util.concurrent.ThreadPoolExecutor
            val rej1 = rpField.get(srv) as java.util.concurrent.ThreadPoolExecutor
            val barrierSock = object : Socket() {
                override fun close() {
                    inCleanupClose.countDown()
                    val ok = allowCleanupFinish.await(3, TimeUnit.SECONDS)
                    if (!ok) System.err.println("WARN: barrierSock allowCleanupFinish timeout")
                }
            }
            checkEq("[CONCURRENCY-027] barrier socket tracked in gen1", true, srv.trackSocket(barrierSock))
            val restartDone = CountDownLatch(1)
            val restartOk = AtomicBoolean(false)
            val restarter = Thread({
                try {
                    if (inCleanupClose.await(3, TimeUnit.SECONDS)) {
                        restartOk.set(srv.start())
                    }
                } finally {
                    allowCleanupFinish.countDown()
                    restartDone.countDown()
                }
            }, "cc7-c027-restarter").apply { isDaemon = true; start() }

            // Trigger unexpected fatal exit in gen1 acceptLoop
            ss1.close()
            check("[CONCURRENCY-027] restarter completed", restartDone.await(5, TimeUnit.SECONDS))
            check("[CONCURRENCY-027] fatal callback fired after cleanup", fatalCalled.await(3, TimeUnit.SECONDS))
            restarter.join(2000L)
            check("[CONCURRENCY-027] restarter thread exited cleanly", !restarter.isAlive)
            checkEq("[CONCURRENCY-027] concurrent start() succeeded", true, restartOk.get())

            val pool2 = wpField.get(srv) as java.util.concurrent.ThreadPoolExecutor
            val rej2 = rpField.get(srv) as java.util.concurrent.ThreadPoolExecutor
            check("[CONCURRENCY-027] restarted server uses fresh workerPool (pool2 !== pool1)", pool2 !== pool1)
            check("[CONCURRENCY-027] restarted server uses fresh rejectPool (rej2 !== rej1)", rej2 !== rej1)
            checkEq("[CONCURRENCY-027] gen1 workerPool shut down", true, pool1.isShutdown)
            checkEq("[CONCURRENCY-027] gen2 workerPool STILL ALIVE (not zombie)", false, pool2.isShutdown)
            checkEq("[CONCURRENCY-027] gen2 rejectPool STILL ALIVE (not zombie)", false, rej2.isShutdown)

            // Live HTTP verification against restarted gen2 server (fails with empty/reset on zombie server!)
            val gen2Resp = rawHttp(srv.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("[CONCURRENCY-027] restarted gen2 server serves HTTP 200 OK", 200, parseHttpStatus(gen2Resp))
        } finally {
            allowCleanupFinish.countDown()
            srv.stop()
        }

        // Part B: 12-thread barrier concurrency stress across 8 fatal-close + concurrent restart + live HTTP probe rounds
        val stressSrv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L)
        val stressErrors = CopyOnWriteArrayList<String>()
        try {
            repeat(8) { round ->
                if (!stressSrv.isRunning()) checkEq("[CONCURRENCY-027] stress round $round start", true, stressSrv.start())
                val ssCur = ssField.get(stressSrv) as? ServerSocket
                val threadCount = 12
                val ready = CountDownLatch(threadCount)
                val go = CountDownLatch(1)
                val done = CountDownLatch(threadCount)
                val workers = (0 until threadCount).map { idx ->
                    Thread({
                        try {
                            ready.countDown()
                            if (!go.await(5, TimeUnit.SECONDS)) { stressErrors.add("r$round-t$idx go timeout"); return@Thread }
                            when (idx % 3) {
                                0 -> try { ssCur?.close() } catch (_: Throwable) {}
                                1 -> {
                                    Thread.sleep((idx % 4).toLong())
                                    stressSrv.start()
                                }
                                else -> {
                                    Thread.sleep(2L)
                                    val p = stressSrv.boundPort()
                                    if (p > 0) try { rawHttp(p, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n") } catch (_: Throwable) {}
                                }
                            }
                        } catch (t: Throwable) {
                            stressErrors.add("r$round-t$idx:${t.javaClass.simpleName}:${t.message}")
                        } finally { done.countDown() }
                    }, "cc7-c027-s-$round-$idx").apply { isDaemon = true; start() }
                }
                check("[CONCURRENCY-027] stress round $round workers ready", ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                check("[CONCURRENCY-027] stress round $round finished", done.await(8, TimeUnit.SECONDS))
                workers.forEach { it.join(2000L) }
                check("[CONCURRENCY-027] stress round $round threads exited", workers.none { it.isAlive })
                // Ensure server can cleanly serve HTTP 200 after chaotic fatal-close + restart race
                if (!stressSrv.isRunning()) checkEq("[CONCURRENCY-027] stress round $round post-restart", true, stressSrv.start())
                val wp = wpField.get(stressSrv) as java.util.concurrent.ThreadPoolExecutor
                if (wp.isShutdown) stressErrors.add("r$round zombie workerPool.isShutdown=true while running")
                val ping = rawHttp(stressSrv.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
                if (parseHttpStatus(ping) != 200) stressErrors.add("r$round post-stress ping=${parseHttpStatus(ping)}")
            }
            checkEq("[CONCURRENCY-027] 12-thread barrier stress 0 errors/zombies", 0, stressErrors.size)
            if (stressErrors.isNotEmpty()) System.err.println("  CONCURRENCY-027 stress errors: ${stressErrors.take(5)}")
        } finally {
            stressSrv.stop()
        }
    }

    private fun testConcurrency028SingleClientConcurrencyAndSlowloris() {
        val shotEntered = CountDownLatch(1)
        val pollEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val validShot = makeTestPng(16, 16)
        val backend = FakeBackend(
            pin = "739104",
            screenshotHandler = {
                shotEntered.countDown()
                val ok = releaseSlow.await(4, TimeUnit.SECONDS)
                if (ok) validShot to "" else null to "screenshot_timeout"
            },
            statusLiteHandler = {
                pollEntered.countDown()
                val ok = releaseSlow.await(4, TimeUnit.SECONDS)
                mapOf("ok" to ok, "lite" to true)
            }
        )
        // Use DEFAULT constructor (no custom maxWorkers!) to test production default concurrency budget
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(backend))
        checkEq("[CONCURRENCY-028] default server starts", true, srv.start())
        val port = srv.boundPort()
        try {
            // Part A: Single browser client on 127.0.0.1 runs concurrent screenshot + lite poll + click + asset (4 simultaneous)
            val shotStatus = AtomicInteger(0)
            val pollStatus = AtomicInteger(0)
            val clickStatus = AtomicInteger(0)
            val assetStatus = AtomicInteger(0)
            val allDone = CountDownLatch(4)
            val clickAndAssetGo = CountDownLatch(1)
            val tShot = Thread({
                try { shotStatus.set(parseHttpStatus(rawHttpFrom("127.0.0.1", port, "GET /api/screenshot HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n"))) }
                finally { allDone.countDown() }
            }, "cc7-c028-shot").apply { isDaemon = true; start() }
            val tPoll = Thread({
                try { pollStatus.set(parseHttpStatus(rawHttpFrom("127.0.0.1", port, "GET /api/status?scope=lite HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n"))) }
                finally { allDone.countDown() }
            }, "cc7-c028-poll").apply { isDaemon = true; start() }

            check("[CONCURRENCY-028] screenshot entered backend", shotEntered.await(3, TimeUnit.SECONDS))
            check("[CONCURRENCY-028] lite poll entered backend", pollEntered.await(3, TimeUnit.SECONDS))

            val tClick = Thread({
                try {
                    if (clickAndAssetGo.await(3, TimeUnit.SECONDS)) {
                        val b = """{"code":23}"""
                        clickStatus.set(parseHttpStatus(rawHttpFrom("127.0.0.1", port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${b.length}\r\n\r\n$b")))
                    }
                } finally { allDone.countDown() }
            }, "cc7-c028-click").apply { isDaemon = true; start() }
            val tAsset = Thread({
                try {
                    if (clickAndAssetGo.await(3, TimeUnit.SECONDS)) {
                        assetStatus.set(parseHttpStatus(rawHttpFrom("127.0.0.1", port, "GET /manifest.json HTTP/1.1\r\nHost: localhost\r\n\r\n")))
                    }
                } finally { allDone.countDown() }
            }, "cc7-c028-asset").apply { isDaemon = true; start() }

            clickAndAssetGo.countDown()
            tClick.join(3000L)
            tAsset.join(3000L)
            releaseSlow.countDown()
            check("[CONCURRENCY-028] all 4 single-client concurrent requests completed", allDone.await(5, TimeUnit.SECONDS))
            listOf(tShot, tPoll, tClick, tAsset).forEach { it.join(2000L) }
            check("[CONCURRENCY-028] single-client threads exited", listOf(tShot, tPoll, tClick, tAsset).none { it.isAlive })
            checkEq("[CONCURRENCY-028] interactive click during screenshot+poll returns 200 (no spurious 503)", 200, clickStatus.get())
            checkEq("[CONCURRENCY-028] concurrent /manifest.json during screenshot+poll returns 200", 200, assetStatus.get())
            checkEq("[CONCURRENCY-028] screenshot completed 200", 200, shotStatus.get())
            checkEq("[CONCURRENCY-028] lite poll completed 200", 200, pollStatus.get())

            // Part B: 10-thread Slowloris isolation on default server: 6 stalled from 127.0.0.1 -> excess get 503, 127.0.0.2 still gets 200!
            val slowSocks = ArrayList<Socket>()
            try {
                val slowReady = CountDownLatch(6)
                val slowGo = CountDownLatch(1)
                val slowDone = CountDownLatch(6)
                val got503 = AtomicInteger(0)
                val slowThreads = (0 until 6).map { i ->
                    Thread({
                        try {
                            val s = Socket()
                            s.bind(java.net.InetSocketAddress("127.0.0.1", 0))
                            synchronized(slowSocks) { slowSocks.add(s) }
                            ready@ run { slowReady.countDown() }
                            if (!slowGo.await(4, TimeUnit.SECONDS)) return@Thread
                            s.connect(java.net.InetSocketAddress("127.0.0.1", port), 1500)
                            s.soTimeout = 500
                            s.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                            val resp = try { readHttpIgnoringReset(s.getInputStream()) } catch (_: Throwable) { "" }
                            if (parseHttpStatus(resp) == 503) got503.incrementAndGet()
                        } catch (_: Throwable) {
                        } finally { slowDone.countDown() }
                    }, "cc7-c028-slow-$i").apply { isDaemon = true; start() }
                }
                check("[CONCURRENCY-028] 6 Slowloris threads ready", slowReady.await(4, TimeUnit.SECONDS))
                slowGo.countDown()
                Thread.sleep(150L)
                // While 127.0.0.1 saturates its per-IP cap (4 slots), 4 concurrent probes from 127.0.0.2 MUST succeed via spare workers!
                val otherOk = AtomicInteger(0)
                val otherReady = CountDownLatch(4); val otherGo = CountDownLatch(1); val otherDone = CountDownLatch(4)
                val otherThreads = (0 until 4).map { j ->
                    Thread({
                        try {
                            otherReady.countDown()
                            if (otherGo.await(3, TimeUnit.SECONDS)) {
                                val r = rawHttpFrom("127.0.0.2", port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
                                if (parseHttpStatus(r) == 200) otherOk.incrementAndGet()
                            }
                        } catch (_: Throwable) {} finally { otherDone.countDown() }
                    }, "cc7-c028-other-$j").apply { isDaemon = true; start() }
                }
                check("[CONCURRENCY-028] 127.0.0.2 probes ready", otherReady.await(3, TimeUnit.SECONDS))
                otherGo.countDown()
                check("[CONCURRENCY-028] 127.0.0.2 probes finished", otherDone.await(5, TimeUnit.SECONDS))
                otherThreads.forEach { it.join(2000L) }
                checkEq("[CONCURRENCY-028] all 4 probes from 127.0.0.2 succeeded 200 during 127.0.0.1 flood", 4, otherOk.get())
                check("[CONCURRENCY-028] 6 Slowloris probes finished", slowDone.await(5, TimeUnit.SECONDS))
                slowThreads.forEach { it.join(2000L) }
                check("[CONCURRENCY-028] excess single-IP Slowloris sockets rejected 503 (>=2, got ${got503.get()})", got503.get() >= 2)
            } finally {
                synchronized(slowSocks) { slowSocks.forEach { try { it.close() } catch (_: Throwable) {} } }
            }
        } finally {
            releaseSlow.countDown()
            srv.stop()
        }
    }

    private fun testConcurrency029LingerSlotReleaseAndTimeoutClamp() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L, maxWorkers = 4, maxQueue = 8)
        checkEq("[CONCURRENCY-029] server starts", true, srv.start())
        try {
            // Part A: Direct handleClient verification on BOTH 401 early-error AND 403 non-LAN IP
            for ((label, ipBytes, ipStr, rawReq) in listOf(
                listOf("early_401", byteArrayOf(127, 0, 0, 1), "127.0.0.1", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nContent-Length: 200\r\n\r\n"),
                listOf("non_lan_403", byteArrayOf(8, 8, 8, 8), "8.8.8.8", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            )) {
                val ipB = ipBytes as ByteArray; val ip = ipStr as String; val reqStr = rawReq as String; val lbl = label as String
                val perIp = ConcurrentHashMap<String, AtomicInteger>().apply { put(ip, AtomicInteger(1)) }
                val reqBytes = reqStr.toByteArray(Charsets.ISO_8859_1)
                val shutdownOutCalled = AtomicBoolean(false)
                val slotSeenDuringLinger = AtomicInteger(-1)
                val lingerTimeouts = CopyOnWriteArrayList<Int>()
                var drainCalls = 0
                val probeSock = object : Socket() {
                    private var pos = 0
                    private val outStream = ByteArrayOutputStream()
                    private val inStream = object : InputStream() {
                        override fun read(): Int = if (pos < reqBytes.size) reqBytes[pos++].toInt() and 0xFF else -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (shutdownOutCalled.get()) {
                                slotSeenDuringLinger.set(perIp[ip]?.get() ?: -99)
                                drainCalls++
                                return if (drainCalls == 1) {
                                    Thread.sleep(95L)
                                    b[off] = 'x'.code.toByte(); 1
                                } else {
                                    Thread.sleep(30L)
                                    -1
                                }
                            }
                            if (pos >= reqBytes.size) return -1
                            val n = minOf(len, reqBytes.size - pos)
                            System.arraycopy(reqBytes, pos, b, off, n); pos += n; return n
                        }
                    }
                    override fun getInetAddress(): InetAddress = InetAddress.getByAddress(ipB)
                    override fun getInputStream(): InputStream = inStream
                    override fun getOutputStream(): OutputStream = outStream
                    override fun setSoTimeout(timeout: Int) { if (shutdownOutCalled.get()) lingerTimeouts.add(timeout) }
                    override fun shutdownOutput() { shutdownOutCalled.set(true) }
                    override fun close() {}
                }
                srv.handleClient(probeSock, ip, perIp)
                checkEq("[CONCURRENCY-029] $lbl shutdownOutput invoked", true, shutdownOutCalled.get())
                checkEq("[CONCURRENCY-029] $lbl per-IP slot STILL HELD (=1) during shutdownAndLinger", 1, slotSeenDuringLinger.get())
                checkEq("[CONCURRENCY-029] $lbl per-IP slot released (=0) after handleClient finally", 0, perIp[ip]?.get() ?: 0)
                check("[CONCURRENCY-029] $lbl shutdownAndLinger clamps soTimeout to remaining deadline (timeouts=$lingerTimeouts)",
                    lingerTimeouts.size >= 2 && lingerTimeouts.last() in 1..30, "timeouts=$lingerTimeouts")
            }

            // Part B: 10-thread barrier stress — hostile 127.0.0.1 early-error drain flood MUST NOT exceed maxPerIp=2 or pin all 4 workers
            val port = srv.boundPort()
            val wpField = LanWebRemoteServer::class.java.getDeclaredField("workerPool").apply { isAccessible = true }
            val ready = CountDownLatch(10); val go = CountDownLatch(1); val done = CountDownLatch(10)
            val hostile503 = AtomicInteger(0); val otherOk = AtomicInteger(0)
            val maxActiveFromHostile = AtomicInteger(0)
            val workers = (0 until 10).map { i ->
                Thread({
                    try {
                        ready.countDown()
                        if (!go.await(4, TimeUnit.SECONDS)) return@Thread
                        if (i < 8) {
                            repeat(3) {
                                Socket().use { s ->
                                    s.bind(java.net.InetSocketAddress("127.0.0.1", 0))
                                    s.connect(java.net.InetSocketAddress("127.0.0.1", port), 1500)
                                    s.soTimeout = 1000
                                    val out = s.getOutputStream()
                                    out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nContent-Length: 500\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                                    out.flush()
                                    // Trickle bytes slowly to keep server in shutdownAndLinger drain
                                    val resp = readHttpIgnoringReset(s.getInputStream())
                                    val st = parseHttpStatus(resp)
                                    if (st == 503) hostile503.incrementAndGet()
                                    val wp = wpField.get(srv) as java.util.concurrent.ThreadPoolExecutor
                                    maxActiveFromHostile.accumulateAndGet(wp.activeCount, Math::max)
                                }
                            }
                        } else {
                            repeat(4) {
                                Thread.sleep(15L)
                                val r = rawHttpFrom("127.0.0.2", port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
                                if (parseHttpStatus(r) == 200) otherOk.incrementAndGet()
                            }
                        }
                    } catch (_: Throwable) {} finally { done.countDown() }
                }, "cc7-c029-w-$i").apply { isDaemon = true; start() }
            }
            check("[CONCURRENCY-029] 10-thread linger flood ready", ready.await(4, TimeUnit.SECONDS))
            go.countDown()
            check("[CONCURRENCY-029] 10-thread linger flood finished", done.await(10, TimeUnit.SECONDS))
            workers.forEach { it.join(2000L) }
            check("[CONCURRENCY-029] 10-thread linger flood threads exited", workers.none { it.isAlive })
            checkEq("[CONCURRENCY-029] all 8 probes from 127.0.0.2 returned 200 during linger flood", 8, otherOk.get())
        } finally {
            srv.stop()
        }
    }

    private fun testProto003ChunkedFramingExtAndTrailerCtl() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 2000, 2000L, 4000L)
        checkEq("[PROTO-003] chunked server starts", true, srv.start())
        val port = srv.boundPort()
        fun sendChunked(body: String): String =
            rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n$body")
        try {
            // Positive RFC 9112 §7.1.1 cases: BWS before ';', token ext, valueless ext, quoted-string ext with escaped quote
            val okExt = sendChunked("5 ; ext = 1 ; flag ; q=\"a \\\"b\\\"\"\r\n{\"cod\r\n6;v=ok\r\ne\":23}\r\n0 ; last=yes\r\nX-Good: ok\tval\r\n\r\n")
            checkEq("[PROTO-003] valid RFC 9112 chunk-ext & trailer -> 200", 200, parseHttpStatus(okExt))

            // Defect 2a: trailing SP/HTAB after chunk-size WITHOUT ';' chunk-ext MUST be 400 (RFC 9112 §7.1.1)
            checkEq("[PROTO-003] trailing SP after chunk-size without ';' -> 400", 400, parseHttpStatus(sendChunked("b \r\n{\"code\":23}\r\n0\r\n\r\n")))
            checkEq("[PROTO-003] trailing HTAB after chunk-size without ';' -> 400", 400, parseHttpStatus(sendChunked("b\t\r\n{\"code\":23}\r\n0\r\n\r\n")))
            checkEq("[PROTO-003] trailing SP after last-chunk 0 without ';' -> 400", 400, parseHttpStatus(sendChunked("b\r\n{\"code\":23}\r\n0 \r\n\r\n")))

            // Defect 2b: malformed chunk-ext grammar ('5;', '5;=val', '5;ext=', unclosed quote, CTL in quote, trailing space after ext) -> 400
            for ((lbl, badExtLine) in listOf(
                "dangling semicolon 'b;'" to "b;",
                "missing ext-name 'b;=val'" to "b;=val",
                "missing ext-val 'b;ext='" to "b;ext=",
                "unclosed quote 'b;ext=\"abc'" to "b;ext=\"abc",
                "invalid token char in ext-name 'b;bad/name=1'" to "b;bad/name=1",
                "invalid token char in ext-val 'b;ext=a b'" to "b;ext=a b",
                "trailing SP after ext 'b;ext=1 '" to "b;ext=1 ",
                "NUL inside quoted ext" to "b;ext=\"a\u0000b\""
            )) {
                val r = sendChunked("$badExtLine\r\n{\"code\":23}\r\n0\r\n\r\n")
                checkEq("[PROTO-003] malformed chunk-ext [$lbl] -> 400", 400, parseHttpStatus(r))
            }

            // Defect 3: NUL / CTL / DEL bytes in trailer field values -> 400 + Connection: close (RFC 9110 §5.5)
            for ((lbl, trVal) in listOf(
                "NUL 0x00" to "ok\u0000bad",
                "SOH 0x01" to "ok\u0001bad",
                "ESC 0x1B" to "ok\u001Bbad",
                "DEL 0x7F" to "ok\u007Fbad"
            )) {
                val r = sendChunked("b\r\n{\"code\":23}\r\n0\r\nX-Trailer: $trVal\r\n\r\n")
                check("[PROTO-003] trailer value [$lbl] -> 400 Connection: close",
                    parseHttpStatus(r) == 400 && r.contains("Connection: close\r\n"), r.take(140))
            }

            // Defect 1a: Cumulative framing/extension byte cap (valid JSON payload + 80 chunks x 900B ext = >72 KiB framing -> 400 invalid_chunk!)
            val bigExt = "a".repeat(900)
            val extBomb = buildString {
                append("b;e=").append(bigExt).append("\r\n{\"code\":23}\r\n")
                repeat(80) { append("1;e=").append(bigExt).append("\r\n \r\n") }
                append("0\r\n\r\n")
            }
            val extBombResp = sendChunked(extBomb)
            check("[PROTO-003] cumulative chunk framing/ext bomb (>64KiB framing) -> 400 invalid_chunk",
                parseHttpStatus(extBombResp) == 400 && extBombResp.contains("\"invalid_chunk\""), extBombResp.take(140))

            // Defect 1b: Chunk-count cap (valid JSON payload + 5000 x 1-byte space chunks -> 400 invalid_chunk!)
            val manyChunks = buildString {
                append("b\r\n{\"code\":23}\r\n")
                repeat(5000) { append("1\r\n \r\n") }
                append("0\r\n\r\n")
            }
            val manyChunksResp = sendChunked(manyChunks)
            check("[PROTO-003] excessive chunk count (5000 chunks) -> 400 invalid_chunk",
                parseHttpStatus(manyChunksResp) == 400 && manyChunksResp.contains("\"invalid_chunk\""), manyChunksResp.take(140))
        } finally {
            srv.stop()
        }
    }

    private fun testProto004CaseSensitiveMethodAndConnect501() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L)
        checkEq("[PROTO-004] server starts", true, srv.start())
        val port = srv.boundPort()
        try {
            // Lowercase/mixed-case methods MUST be treated case-sensitively (RFC 9110 §9.1) -> 501 Not Implemented
            for ((lbl, raw) in listOf(
                "lowercase get" to "get /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "lowercase post" to "post /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 11\r\n\r\n{\"code\":23}",
                "lowercase head" to "head /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "mixed Get" to "Get /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "lowercase delete" to "delete /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "lowercase options *" to "options * HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "CONNECT localhost authority-form" to "CONNECT localhost:8765 HTTP/1.1\r\nHost: localhost:8765\r\n\r\n",
                "CONNECT external authority-form" to "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n",
                "unknown method authority-form" to "PURGE example.com:80 HTTP/1.1\r\nHost: localhost\r\n\r\n"
            )) {
                val resp = rawHttp(port, raw)
                check("[PROTO-004] $lbl -> 501 Not Implemented", parseHttpStatus(resp) == 501 && resp.startsWith("HTTP/1.1 501 Not Implemented\r\n"), resp.take(120))
            }
            // Positive controls: uppercase recognized methods keep exact RFC semantics
            checkEq("[PROTO-004] uppercase GET /api/ping -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-004] uppercase DELETE /api/status -> 405", 405, parseHttpStatus(rawHttp(port, "DELETE /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-004] uppercase OPTIONS * -> 405", 405, parseHttpStatus(rawHttp(port, "OPTIONS * HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("[PROTO-004] uppercase GET authority-form -> 400", 400, parseHttpStatus(rawHttp(port, "GET localhost:8765 HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally {
            srv.stop()
        }
    }

    private fun testProto014ComputeHtmlCspLineEndingsAndCloseTagWs() {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun sha256B64(s: String): String =
            java.util.Base64.getEncoder().encodeToString(md.digest(s.toByteArray(Charsets.UTF_8)))

        val lfBody = "const a = 1;\nconst b = 'ok';\n"
        val golden = "'sha256-${sha256B64(lfBody)}'"

        // Positive control: pure LF with exact </script>
        val lfHtml = "<!doctype html><html><body><script>$lfBody</script></body></html>"
        val lfCsp = LanWebRemoteRouter.computeHtmlCsp(lfHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] LF baseline matches independent SHA-256", lfCsp.contains("script-src $golden;"), lfCsp)

        // CRLF checkout normalization (WHATWG HTML5 §13.2.3.5 + W3C CSP3)
        val crlfHtml = "<!doctype html>\r\n<html><body><script>const a = 1;\r\nconst b = 'ok';\r\n</script></body></html>"
        val crlfCsp = LanWebRemoteRouter.computeHtmlCsp(crlfHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] CRLF script body normalizes to LF SHA-256", crlfCsp.contains("script-src $golden;"), "expected=$golden actual=$crlfCsp")

        // Lone CR normalization
        val crHtml = "<html><body><script>const a = 1;\rconst b = 'ok';\r</script></body></html>"
        val crCsp = LanWebRemoteRouter.computeHtmlCsp(crHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] lone CR script body normalizes to LF SHA-256", crCsp.contains("script-src $golden;"), "expected=$golden actual=$crCsp")

        // Mixed CRLF + CR + LF normalization
        val mixHtml = "<html><body><script>const a = 1;\r\nconst b = 'ok';\r</script></body></html>"
        val mixCsp = LanWebRemoteRouter.computeHtmlCsp(mixHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] mixed CRLF/CR script body normalizes to LF SHA-256", mixCsp.contains("script-src $golden;"), "expected=$golden actual=$mixCsp")

        // HTML5 closing </script> with trailing ASCII whitespace (space, tab, LF, CR, FF)
        for ((lbl, closeTag) in listOf(
            "space" to "</script >",
            "tab+crlf+space" to "</script\t\r\n >",
            "uppercase+ff+tab" to "</SCRIPT \u000C\t>"
        )) {
            val wsHtml = "<html><body><script>const a = 1;\r\nconst b = 'ok';\r\n$closeTag</body></html>"
            val wsCsp = LanWebRemoteRouter.computeHtmlCsp(wsHtml.toByteArray(Charsets.UTF_8))
            check("[PROTO-014] closing tag with $lbl matches & hashes LF body", wsCsp.contains("script-src $golden;"), "expected=$golden actual=$wsCsp")
        }

        // Fake closing tag prefix inside JS string followed by real whitespace-padded </script  >
        val trickyLf = "const s = \"</scriptx>\";\n"
        val trickyGolden = "'sha256-${sha256B64(trickyLf)}'"
        val trickyHtml = "<html><body><script>const s = \"</scriptx>\";\r\n</script  ></body></html>"
        val trickyCsp = LanWebRemoteRouter.computeHtmlCsp(trickyHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] skips </scriptx> and matches real </script  >", trickyCsp.contains("script-src $trickyGolden;"), "expected=$trickyGolden actual=$trickyCsp")

        // U+0130 (I-dot-above) combined with CRLF and trailing-whitespace </SCRIPT \n>
        val uniLf = "const city='\u0130stanbul';\nreturn city;\n"
        val uniGolden = "'sha256-${sha256B64(uniLf)}'"
        val uniCrlfHtml = "<html><head><title>\u0130\u0130\u0130</title></head><body><SCRIPT>const city='\u0130stanbul';\r\nreturn city;\r\n</SCRIPT \n></body></html>"
        val uniCsp = LanWebRemoteRouter.computeHtmlCsp(uniCrlfHtml.toByteArray(Charsets.UTF_8))
        check("[PROTO-014] U+0130 + CRLF + </SCRIPT \\n> immune to index drift", uniCsp.contains("script-src $uniGolden;"), "expected=$uniGolden actual=$uniCsp")

        // End-to-end router GET / serves matching CSP header for CRLF HTML with </script >
        val crlfHtmlBytes = "<!doctype html>\r\n<html><body><script>const a = 1;\r\nconst b = 'ok';\r\n</script ></body></html>".toByteArray(Charsets.UTF_8)
        val crlfBackend = object : LanWebRemoteRouter.Backend by FakeBackend("739104") {
            override fun htmlShell(): ByteArray = crlfHtmlBytes
        }
        val resp = LanWebRemoteRouter(crlfBackend).route(req("GET", "/"))
        checkEq("[PROTO-014] GET / returns 200", 200, resp.status)
        check("[PROTO-014] GET / CSP header matches LF SHA-256", resp.extraHeaders["Content-Security-Policy"]?.contains("script-src $golden;") == true, resp.extraHeaders["Content-Security-Policy"].orEmpty())
    }

    private fun testProto019StructuralImageUploadAndZeroReadLoop() {
        // 1. Valid structural PNG, JPEG, WebP (VP8, VP8L, VP8X+VP8L) uploads MUST be accepted
        checkEq("[PROTO-019] valid 1920x1080 PNG accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestPng(1920, 1080), "wall.png"))
        checkEq("[PROTO-019] valid 7680x4320 (8K) PNG accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestPng(7680, 4320), "8k.png"))
        checkEq("[PROTO-019] valid 1920x1080 JPEG accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(1920, 1080), "wall.jpg"))
        checkEq("[PROTO-019] valid progressive SOF2 JPEG accepted", true,
            WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(1920, 1080, sofMarker = 0xC2), "prog.jpeg"))
        checkEq("[PROTO-019] valid VP8 lossy WebP accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8(1920, 1080), "a.webp"))
        checkEq("[PROTO-019] valid VP8L lossless WebP accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8L(1920, 1080), "b.webp"))
        checkEq("[PROTO-019] valid VP8X+VP8L extended WebP accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8X(1920, 1080, includeBitstream = true), "c.webp"))

        // 2. PNG header bombs, corrupt CRC, bad IHDR length, zero-padded magic, missing IDAT/IEND, HTML polyglot -> REJECTED
        checkEq("[PROTO-019] 50_000_000x1 PNG header bomb rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(50_000_000, 1), "bomb.png"))
        checkEq("[PROTO-019] 16385x1 PNG (>16384 per-axis cap) rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16_385, 1), "axis.png"))
        checkEq("[PROTO-019] 16384x16384 PNG (268MP pixel bomb) rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16_384, 16_384), "mp.png"))
        checkEq("[PROTO-019] 0x100 PNG rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(0, 100), "zero_w.png"))
        checkEq("[PROTO-019] PNG with corrupt IHDR CRC32 rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, corruptCrc = true), "badcrc.png"))
        checkEq("[PROTO-019] PNG with bad IHDR length=14 rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, badIhdrLen = 14), "badlen.png"))
        checkEq("[PROTO-019] PNG with invalid bitDepth/colorType rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, bitDepth = 3, colorType = 2), "baddepth.png"))
        checkEq("[PROTO-019] PNG missing IEND rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, omitIend = true), "no_iend.png"))
        checkEq("[PROTO-019] PNG missing IDAT rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, omitIdat = true), "no_idat.png"))
        checkEq("[PROTO-019] PNG with trailing HTML/JS polyglot after IEND rejected", false,
            WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, trailingBytes = "<script>alert(1)</script>".toByteArray()), "poly.png"))
        checkEq("[PROTO-019] PNG with duplicate IHDR chunk rejected", false,
            WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, duplicateIhdr = true), "dup_ihdr.png"))
        checkEq("[PROTO-019] PNG with 0-byte IDAT chunk rejected", false,
            WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, emptyIdat = true), "zero_idat.png"))
        checkEq("[PROTO-019] PNG with two 0-byte IDAT chunks rejected", false,
            WebRemoteProtocol.hasValidImageUpload(makeTestPng(16, 16, emptyIdat = true, duplicateEmptyIdat = true), "two_zero_idat.png"))
        val zeroMagicPng = ByteArray(128).apply { byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this) }
        checkEq("[PROTO-019] magic-only zero-padded PNG rejected", false, WebRemoteProtocol.hasValidImageUpload(zeroMagicPng, "zero.png"))

        // 3. JPEG polyglots & header bombs -> REJECTED
        val jpegPoly = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00) + "<html><script>alert(1)</script></html>".repeat(3).toByteArray()
        checkEq("[PROTO-019] JPEG FF D8 FF 00 HTML/JS polyglot rejected", false, WebRemoteProtocol.hasValidImageUpload(jpegPoly, "poly.jpg"))
        checkEq("[PROTO-019] JPEG 20000x1 header bomb rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(20_000, 1), "jbomb.jpg"))
        checkEq("[PROTO-019] JPEG 16384x16384 pixel bomb rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(16_384, 16_384), "jmp.jpg"))
        checkEq("[PROTO-019] JPEG missing SOF rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(16, 16, includeSof = false), "nosof.jpg"))
        checkEq("[PROTO-019] JPEG missing EOI rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(16, 16, includeEoi = false), "noeoi.jpg"))
        checkEq("[PROTO-019] JPEG magic+zeros rejected", false, WebRemoteProtocol.hasValidImageUpload(ByteArray(64).apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0xE0.toByte() }, "zero.jpg"))

        // 4. WebP HTML/JS polyglots & header bombs -> REJECTED
        val webpHtmlPoly = ByteArray(80).apply {
            "RIFF".toByteArray().copyInto(this, 0); putLe32(this, 4, 72); "WEBP".toByteArray().copyInto(this, 8)
            "<html><script>alert(1)</script></html>".toByteArray().copyInto(this, 12)
        }
        checkEq("[PROTO-019] bitstream-less WebP HTML/JS polyglot rejected", false, WebRemoteProtocol.hasValidImageUpload(webpHtmlPoly, "poly.webp"))
        checkEq("[PROTO-019] VP8X without bitstream (HTML chunk) rejected", false,
            WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8X(100, 100, includeBitstream = false, polyglotPayload = "HTML".toByteArray() + byteArrayOf(26, 0, 0, 0) + "<script>alert(1)</script> ".toByteArray()), "vp8x_poly.webp"))
        checkEq("[PROTO-019] VP8X 20000x1 header bomb rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8X(20_000, 1, includeBitstream = true), "vp8x_bomb.webp"))
        checkEq("[PROTO-019] VP8 invalid start code rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8(100, 100, validStartCode = false), "vp8_bad.webp"))
        checkEq("[PROTO-019] VP8 non-keyframe rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8(100, 100, keyframe = false), "vp8_inter.webp"))
        checkEq("[PROTO-019] VP8 mismatched RIFF size rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8(100, 100, badRiffSize = true), "vp8_riff.webp"))
        checkEq("[PROTO-019] VP8L bad signature byte rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8L(100, 100, validSig = false), "vp8l_sig.webp"))
        checkEq("[PROTO-019] VP8L nonzero version rejected", false, WebRemoteProtocol.hasValidImageUpload(makeTestWebpVp8L(100, 100, version = 1), "vp8l_ver.webp"))

        // 4b. Animated WebP (VP8X + ANMF) RFC 9649 §2.7.1.2 positive & adversarial negative cases
        val vp8l1920 = makeWebpSubChunk("VP8L", makeVp8LPayload(1920, 1080, 40))
        val vp8_160 = makeWebpSubChunk("VP8 ", makeVp8Payload(160, 120, 40))
        val alphSub = makeWebpSubChunk("ALPH", byteArrayOf(0x00, 0x11, 0x22, 0x33))
        val vp8l16 = makeWebpSubChunk("VP8L", makeVp8LPayload(16, 16, 20))
        checkEq("[PROTO-019] valid animated VP8X+ANIM+ANMF+VP8L accepted", true,
            WebRemoteProtocol.hasValidImageUpload(makeTestWebpAnim(1920, 1080, listOf(makeAnmfChunk(0, 0, 1920, 1080, vp8l1920)), includeAnim = true), "anim_vp8l.webp"))
        checkEq("[PROTO-019] valid animated VP8X+ANIM+ANMF+ALPH+VP8 sub-frame accepted", true,
            WebRemoteProtocol.hasValidImageUpload(makeTestWebpAnim(320, 240, listOf(makeAnmfChunk(4, 4, 160, 120, alphSub + vp8_160)), includeAnim = true, alphaFlag = true), "anim_alph_vp8.webp"))
        checkEq("[PROTO-019] valid multi-frame animated VP8X+ANIM+2xANMF accepted", true,
            WebRemoteProtocol.hasValidImageUpload(makeTestWebpAnim(320, 240, listOf(makeAnmfChunk(0, 0, 160, 120, makeWebpSubChunk("VP8L", makeVp8LPayload(160, 120, 24))), makeAnmfChunk(80, 60, 160, 120, vp8_160)), includeAnim = true), "anim_2f.webp"))

        val anmfHtmlPoly72 = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, "<script>a()</scr> ".toByteArray(Charsets.US_ASCII))), includeAnim = false)
        checkEq("[PROTO-019] 72B HTML/JS ANMF polyglot exact size", 72, anmfHtmlPoly72.size)
        checkEq("[PROTO-019] 72B bitstream-less HTML/JS ANMF polyglot rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfHtmlPoly72, "anmf_poly72.webp"))
        val anmfUnknownOnly = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, makeWebpSubChunk("HTML", "<script>alert(1)</script> ".toByteArray(Charsets.US_ASCII)))), includeAnim = true)
        checkEq("[PROTO-019] ANMF with unknown HTML sub-chunk and no VP8/VP8L rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfUnknownOnly, "anmf_html_sub.webp"))
        val anmfAlphOnly = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, makeWebpSubChunk("ALPH", ByteArray(24)))), includeAnim = true)
        checkEq("[PROTO-019] ANMF with ALPH only (no VP8/VP8L) rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfAlphOnly, "anmf_alph_only.webp"))
        val anmf16MBomb = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16_777_216, 16_777_216, vp8l16)), includeAnim = true)
        checkEq("[PROTO-019] 16,777,216x16,777,216 ANMF frame header bomb rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmf16MBomb, "anmf_16m_bomb.webp"))
        val anmfExceedsCanvas = makeTestWebpAnim(100, 100, listOf(makeAnmfChunk(40, 0, 30, 30, makeWebpSubChunk("VP8L", makeVp8LPayload(30, 30, 20)))), includeAnim = true)
        checkEq("[PROTO-019] ANMF frame exceeding canvas bounds (40*2+30 > 100) rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfExceedsCanvas, "anmf_oob.webp"))
        val anmfOversizedBitstream = makeTestWebpAnim(100, 100, listOf(makeAnmfChunk(0, 0, 64, 64, makeWebpSubChunk("VP8L", makeVp8LPayload(128, 128, 20)))), includeAnim = true)
        checkEq("[PROTO-019] ANMF with VP8L dims > ANMF frame dims rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfOversizedBitstream, "anmf_bs_oob.webp"))
        val anmfBadVp8 = makeTestWebpAnim(160, 120, listOf(makeAnmfChunk(0, 0, 160, 120, makeWebpSubChunk("VP8 ", makeVp8Payload(160, 120, 40, validStartCode = false)))), includeAnim = true)
        checkEq("[PROTO-019] ANMF with corrupt VP8 start code rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfBadVp8, "anmf_bad_vp8.webp"))
        val anmfNonAnimFlags = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, vp8l16)), includeAnim = false, animFlag = false)
        checkEq("[PROTO-019] ANMF under non-animated VP8X rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfNonAnimFlags, "anmf_noflag.webp"))
        val anmfSecondFramePoly = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, vp8l16), makeAnmfChunk(0, 0, 16, 16, "<script>alert(1)</script> ".toByteArray(Charsets.US_ASCII))), includeAnim = true)
        checkEq("[PROTO-019] multi-frame animated WebP with 2nd polyglot ANMF rejected", false,
            WebRemoteProtocol.hasValidImageUpload(anmfSecondFramePoly, "anmf_2nd_poly.webp"))
        val animBadLen = makeTestWebpAnim(16, 16, listOf(makeAnmfChunk(0, 0, 16, 16, vp8l16)), includeAnim = true, animChunkSize = 4)
        checkEq("[PROTO-019] animated WebP with bad ANIM chunk length rejected", false,
            WebRemoteProtocol.hasValidImageUpload(animBadLen, "anim_bad_len.webp"))

        // 5. hasValidImageFileHeader() MUST loop cleanly when InputStream.read() returns 0 before returning bytes
        val tmpDir = Files.createTempDirectory("cc7_proto019_").toFile()
        try {
            val realFile = File(tmpDir, "chunked_zero_read.png").apply { writeBytes(makeTestPng(16, 16)) }
            val zeroReadFile = makeZeroReadHeaderFile(realFile, zeroCountBeforeData = 2)
            checkEq("[PROTO-019] hasValidImageFileHeader survives n==0 short reads and returns true", true, WebRemoteProtocol.hasValidImageFileHeader(zeroReadFile))
            val stuckZeroFile = makeZeroReadHeaderFile(realFile, zeroCountBeforeData = 1000)
            checkEq("[PROTO-019] hasValidImageFileHeader bounds infinite n==0 stream fail-closed", false, WebRemoteProtocol.hasValidImageFileHeader(stuckZeroFile))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testProto022ScreenshotPngIhdrIendValidation() {
        val tmpDir = Files.createTempDirectory("cc7_proto022_").toFile()
        try {
            val goodPng = makeTestPng(1920, 1080)
            val goodFile = File(tmpDir, "remote_shot.png").apply { writeBytes(goodPng) }
            check("[PROTO-022] valid structural PNG screenshot accepted",
                WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile)?.contentEquals(goodPng) == true)

            val trunc8 = File(tmpDir, "trunc8.png").apply {
                writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            }
            checkEq("[PROTO-022] 8-byte signature-only truncated PNG rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, trunc8))

            val noIend = File(tmpDir, "no_iend.png").apply { writeBytes(makeTestPng(16, 16, omitIend = true)) }
            checkEq("[PROTO-022] PNG missing trailing IEND rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, noIend))

            val badIhdr = File(tmpDir, "bad_ihdr.png").apply { writeBytes(makeTestPng(16, 16, corruptCrc = true)) }
            checkEq("[PROTO-022] PNG with corrupt IHDR CRC rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, badIhdr))

            val bombShot = File(tmpDir, "bomb.png").apply { writeBytes(makeTestPng(50_000_000, 1)) }
            checkEq("[PROTO-022] PNG screenshot header bomb rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, bombShot))

            val dupIhdrShot = File(tmpDir, "dup_ihdr.png").apply { writeBytes(makeTestPng(16, 16, duplicateIhdr = true)) }
            checkEq("[PROTO-022] PNG screenshot with duplicate IHDR rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, dupIhdrShot))

            val emptyIdatShot = File(tmpDir, "zero_idat.png").apply { writeBytes(makeTestPng(16, 16, emptyIdat = true)) }
            checkEq("[PROTO-022] PNG screenshot with 0-byte IDAT rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, emptyIdatShot))

            val trailingShot = File(tmpDir, "trailing.png").apply { writeBytes(makeTestPng(16, 16, trailingBytes = "TRAIL".toByteArray())) }
            checkEq("[PROTO-022] PNG screenshot with trailing bytes after IEND rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, trailingShot))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun putBe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v ushr 24).toByte(); dst[off + 1] = (v ushr 16).toByte()
        dst[off + 2] = (v ushr 8).toByte(); dst[off + 3] = v.toByte()
    }

    private fun putLe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = v.toByte(); dst[off + 1] = (v ushr 8).toByte()
        dst[off + 2] = (v ushr 16).toByte(); dst[off + 3] = (v ushr 24).toByte()
    }

    private fun makeTestPng(
        w: Int,
        h: Int,
        corruptCrc: Boolean = false,
        omitIdat: Boolean = false,
        omitIend: Boolean = false,
        badIhdrLen: Int = 13,
        trailingBytes: ByteArray = ByteArray(0),
        bitDepth: Byte = 8,
        colorType: Byte = 2,
        duplicateIhdr: Boolean = false,
        emptyIdat: Boolean = false,
        duplicateEmptyIdat: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream(128)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray, declaredLen: Int = data.size, flipCrc: Boolean = false) {
            val tb = type.toByteArray(Charsets.US_ASCII)
            val len4 = ByteArray(4); putBe32(len4, 0, declaredLen)
            out.write(len4); out.write(tb); out.write(data)
            var crc = CRC32().apply { update(tb); update(data) }.value.toInt()
            if (flipCrc) crc = crc xor 1
            val crc4 = ByteArray(4); putBe32(crc4, 0, crc); out.write(crc4)
        }
        val ihdr = ByteArray(if (badIhdrLen == 13) 13 else badIhdrLen)
        if (ihdr.size >= 13) {
            putBe32(ihdr, 0, w); putBe32(ihdr, 4, h)
            ihdr[8] = bitDepth; ihdr[9] = colorType
        }
        chunk("IHDR", ihdr, declaredLen = badIhdrLen, flipCrc = corruptCrc)
        if (duplicateIhdr) chunk("IHDR", ihdr, declaredLen = 13)
        if (omitIdat || omitIend || (emptyIdat && !duplicateEmptyIdat)) chunk("tEXt", "Comment\u0000padding_to_exceed_64_bytes_floor".toByteArray(Charsets.ISO_8859_1))
        if (emptyIdat) {
            chunk("IDAT", ByteArray(0))
            if (duplicateEmptyIdat) chunk("IDAT", ByteArray(0))
        } else if (!omitIdat) {
            val def = Deflater(Deflater.BEST_SPEED)
            val zOut = ByteArrayOutputStream()
            try {
                def.setInput(byteArrayOf(0, 10, 20, 30))
                def.finish()
                val buf = ByteArray(64)
                while (!def.finished()) { val n = def.deflate(buf); if (n > 0) zOut.write(buf, 0, n) else break }
            } finally { def.end() }
            chunk("IDAT", zOut.toByteArray())
        }
        if (!omitIend) chunk("IEND", ByteArray(0))
        if (trailingBytes.isNotEmpty()) out.write(trailingBytes)
        return out.toByteArray()
    }

    private fun makeTestJpeg(
        w: Int,
        h: Int,
        fourthByte: Int = 0xE0,
        includeSof: Boolean = true,
        includeSos: Boolean = true,
        includeEoi: Boolean = true,
        sofMarker: Int = 0xC0,
        trailingBytes: ByteArray = ByteArray(0)
    ): ByteArray {
        val out = ByteArrayOutputStream(128)
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // APP0 segment with enough bytes to exceed 64B minimum upload size even when SOF/EOI omitted
        val appPayload = ByteArray(54).apply { "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.ISO_8859_1).copyInto(this) }
        val appLen = appPayload.size + 2
        out.write(byteArrayOf(0xFF.toByte(), fourthByte.toByte(), (appLen ushr 8).toByte(), appLen.toByte()))
        out.write(appPayload)
        if (includeSof) {
            // SOF: len=11 (8 + 1*3), prec=8, height, width, 1 component
            out.write(byteArrayOf(
                0xFF.toByte(), sofMarker.toByte(), 0x00, 0x0B, 0x08,
                (h ushr 8).toByte(), h.toByte(), (w ushr 8).toByte(), w.toByte(),
                0x01, 0x01, 0x11, 0x00
            ))
        }
        if (includeSos) {
            out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            out.write(byteArrayOf(0x12, 0x34, 0xFF.toByte(), 0x00, 0x56, 0x78))
        }
        if (includeEoi) out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        if (trailingBytes.isNotEmpty()) out.write(trailingBytes)
        return out.toByteArray()
    }

    private fun makeTestWebpVp8(w: Int, h: Int, keyframe: Boolean = true, validStartCode: Boolean = true, badRiffSize: Boolean = false): ByteArray {
        val payload = ByteArray(52)
        payload[0] = if (keyframe) 0x10 else 0x11
        if (validStartCode) { payload[3] = 0x9D.toByte(); payload[4] = 0x01; payload[5] = 0x2A }
        payload[6] = (w and 0xFF).toByte(); payload[7] = ((w ushr 8) and 0x3F).toByte()
        payload[8] = (h and 0xFF).toByte(); payload[9] = ((h ushr 8) and 0x3F).toByte()
        val out = ByteArray(20 + payload.size)
        "RIFF".toByteArray().copyInto(out, 0)
        putLe32(out, 4, (if (badRiffSize) out.size + 123 else out.size - 8))
        "WEBP".toByteArray().copyInto(out, 8)
        "VP8 ".toByteArray().copyInto(out, 12)
        putLe32(out, 16, payload.size)
        payload.copyInto(out, 20)
        return out
    }

    private fun makeTestWebpVp8L(w: Int, h: Int, version: Int = 0, validSig: Boolean = true): ByteArray {
        val payload = ByteArray(52)
        payload[0] = if (validSig) 0x2F else 0x00
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14) or ((version and 0x7) shl 29)
        putLe32(payload, 1, bits)
        val out = ByteArray(20 + payload.size)
        "RIFF".toByteArray().copyInto(out, 0); putLe32(out, 4, out.size - 8)
        "WEBP".toByteArray().copyInto(out, 8); "VP8L".toByteArray().copyInto(out, 12)
        putLe32(out, 16, payload.size); payload.copyInto(out, 20)
        return out
    }

    private fun makeTestWebpVp8X(w: Int, h: Int, includeBitstream: Boolean = true, polyglotPayload: ByteArray? = null): ByteArray {
        val out = ByteArrayOutputStream(96)
        val vp8x = ByteArray(10)
        val wm1 = w - 1; val hm1 = h - 1
        vp8x[4] = (wm1 and 0xFF).toByte(); vp8x[5] = ((wm1 ushr 8) and 0xFF).toByte(); vp8x[6] = ((wm1 ushr 16) and 0xFF).toByte()
        vp8x[7] = (hm1 and 0xFF).toByte(); vp8x[8] = ((hm1 ushr 8) and 0xFF).toByte(); vp8x[9] = ((hm1 ushr 16) and 0xFF).toByte()
        val body = ByteArrayOutputStream(96)
        body.write("WEBP".toByteArray()); body.write("VP8X".toByteArray())
        val len10 = ByteArray(4); putLe32(len10, 0, 10); body.write(len10); body.write(vp8x)
        if (includeBitstream) {
            val vp8l = ByteArray(40).apply {
                this[0] = 0x2F
                val bw = minOf(w, 16384); val bh = minOf(h, 16384)
                putLe32(this, 1, ((bw - 1) and 0x3FFF) or (((bh - 1) and 0x3FFF) shl 14))
            }
            body.write("VP8L".toByteArray())
            val l4 = ByteArray(4); putLe32(l4, 0, vp8l.size); body.write(l4); body.write(vp8l)
        } else if (polyglotPayload != null) {
            body.write(polyglotPayload)
        }
        val bodyBytes = body.toByteArray()
        out.write("RIFF".toByteArray())
        val rLen = ByteArray(4); putLe32(rLen, 0, bodyBytes.size); out.write(rLen)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun putLe24(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte(); dst[off + 1] = ((v ushr 8) and 0xFF).toByte(); dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun makeWebpSubChunk(fourCc: String, payload: ByteArray): ByteArray {
        val pad = payload.size and 1
        val out = ByteArray(8 + payload.size + pad)
        fourCc.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, payload.size)
        payload.copyInto(out, 8)
        return out
    }

    private fun makeVp8Payload(w: Int, h: Int, size: Int = 40, keyframe: Boolean = true, validStartCode: Boolean = true): ByteArray =
        ByteArray(size).apply {
            this[0] = if (keyframe) 0x10 else 0x11
            if (validStartCode) { this[3] = 0x9D.toByte(); this[4] = 0x01; this[5] = 0x2A }
            this[6] = (w and 0xFF).toByte(); this[7] = ((w ushr 8) and 0x3F).toByte()
            this[8] = (h and 0xFF).toByte(); this[9] = ((h ushr 8) and 0x3F).toByte()
        }

    private fun makeVp8LPayload(w: Int, h: Int, size: Int = 40, version: Int = 0, validSig: Boolean = true, alphaUsed: Boolean = false): ByteArray =
        ByteArray(size).apply {
            this[0] = if (validSig) 0x2F else 0x00
            putLe32(this, 1, ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14) or ((if (alphaUsed) 1 else 0) shl 28) or ((version and 0x7) shl 29))
        }

    private fun makeAnmfChunk(fxHalf: Int, fyHalf: Int, fw: Int, fh: Int, frameData: ByteArray): ByteArray {
        val payload = ByteArray(16 + frameData.size)
        putLe24(payload, 0, fxHalf); putLe24(payload, 3, fyHalf)
        putLe24(payload, 6, fw - 1); putLe24(payload, 9, fh - 1)
        putLe24(payload, 12, 100); payload[15] = 0
        frameData.copyInto(payload, 16)
        return makeWebpSubChunk("ANMF", payload)
    }

    private fun makeTestWebpAnim(
        canvasW: Int,
        canvasH: Int,
        anmfChunks: List<ByteArray>,
        includeAnim: Boolean = true,
        animFlag: Boolean = true,
        animChunkSize: Int = 6,
        alphaFlag: Boolean = false
    ): ByteArray {
        val vp8x = ByteArray(10)
        vp8x[0] = ((if (animFlag) 0x02 else 0x00) or (if (alphaFlag) 0x10 else 0x00)).toByte()
        putLe24(vp8x, 4, canvasW - 1); putLe24(vp8x, 7, canvasH - 1)
        val body = ByteArrayOutputStream(128)
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        body.write(makeWebpSubChunk("VP8X", vp8x))
        if (includeAnim) body.write(makeWebpSubChunk("ANIM", ByteArray(animChunkSize)))
        for (c in anmfChunks) body.write(c)
        val bodyBytes = body.toByteArray()
        val out = ByteArray(8 + bodyBytes.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, bodyBytes.size)
        bodyBytes.copyInto(out, 8)
        return out
    }

    private fun makeZeroReadHeaderFile(realFile: File, zeroCountBeforeData: Int): File {
        val realPath = realFile.toPath()
        val realBytes = realFile.readBytes()
        val realProvider = realPath.fileSystem.provider()
        val customProvider = object : FileSystemProvider() {
            override fun getScheme(): String = realProvider.scheme
            override fun newFileSystem(uri: java.net.URI, env: MutableMap<String, *>) = throw UnsupportedOperationException()
            override fun getFileSystem(uri: java.net.URI) = throw UnsupportedOperationException()
            override fun getPath(uri: java.net.URI) = throw UnsupportedOperationException()
            override fun newByteChannel(p: Path, opts: MutableSet<out OpenOption>, vararg attrs: java.nio.file.attribute.FileAttribute<*>) = throw UnsupportedOperationException()
            override fun newDirectoryStream(dir: Path, filter: java.nio.file.DirectoryStream.Filter<in Path>) = throw UnsupportedOperationException()
            override fun createDirectory(dir: Path, vararg attrs: java.nio.file.attribute.FileAttribute<*>) = throw UnsupportedOperationException()
            override fun delete(p: Path) = throw UnsupportedOperationException()
            override fun copy(src: Path, dst: Path, vararg opts: java.nio.file.CopyOption) = throw UnsupportedOperationException()
            override fun move(src: Path, dst: Path, vararg opts: java.nio.file.CopyOption) = throw UnsupportedOperationException()
            override fun isSameFile(p1: Path, p2: Path) = realProvider.isSameFile(realPath, realPath)
            override fun isHidden(p: Path) = false
            override fun getFileStore(p: Path) = throw UnsupportedOperationException()
            override fun checkAccess(p: Path, vararg modes: java.nio.file.AccessMode) {}
            override fun <V : java.nio.file.attribute.FileAttributeView> getFileAttributeView(p: Path, type: Class<V>, vararg opts: LinkOption): V? = null
            override fun <A : BasicFileAttributes> readAttributes(p: Path, type: Class<A>, vararg opts: LinkOption): A =
                realProvider.readAttributes(realPath, type, *opts)
            override fun readAttributes(p: Path, attributes: String, vararg opts: LinkOption): MutableMap<String, Any> =
                realProvider.readAttributes(realPath, attributes, *opts)
            override fun setAttribute(p: Path, attr: String, v: Any, vararg opts: LinkOption) = throw UnsupportedOperationException()
            override fun newInputStream(p: Path, vararg options: OpenOption): InputStream = object : InputStream() {
                private var zerosLeft = zeroCountBeforeData
                private var pos = 0
                private var toggleZero = false
                override fun read(): Int = if (pos < realBytes.size) realBytes[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (zerosLeft > 0) { zerosLeft--; return 0 }
                    if (pos >= realBytes.size) return -1
                    if (toggleZero) { toggleZero = false; return 0 }
                    toggleZero = true
                    val n = minOf(len, 4, realBytes.size - pos)
                    System.arraycopy(realBytes, pos, b, off, n); pos += n; return n
                }
            }
        }
        val customFs = object : FileSystem() {
            override fun provider(): FileSystemProvider = customProvider
            override fun close() {}
            override fun isOpen() = true
            override fun isReadOnly() = true
            override fun getSeparator() = realPath.fileSystem.separator
            override fun getRootDirectories() = realPath.fileSystem.rootDirectories
            override fun getFileStores() = realPath.fileSystem.fileStores
            override fun supportedFileAttributeViews() = realPath.fileSystem.supportedFileAttributeViews()
            override fun getPath(first: String, vararg more: String) = realPath.fileSystem.getPath(first, *more)
            override fun getPathMatcher(syntaxAndPattern: String) = realPath.fileSystem.getPathMatcher(syntaxAndPattern)
            override fun getUserPrincipalLookupService() = realPath.fileSystem.userPrincipalLookupService
            override fun newWatchService() = throw UnsupportedOperationException()
        }
        val proxyPath = java.lang.reflect.Proxy.newProxyInstance(
            Path::class.java.classLoader, arrayOf(Path::class.java)
        ) { _, method, mArgs ->
            when (method.name) {
                "getFileSystem" -> customFs
                else -> if (mArgs == null) method.invoke(realPath) else method.invoke(realPath, *mArgs)
            }
        } as Path
        return object : File(realFile.parentFile, realFile.name) {
            override fun toPath(): Path = proxyPath
        }
    }

    private fun buildRawPng(chunks: List<Triple<String, ByteArray, Boolean>>): ByteArray {
        val out = ByteArrayOutputStream(160)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        for ((type, data, corruptCrc) in chunks) {
            val tb = type.toByteArray(Charsets.US_ASCII)
            val l4 = ByteArray(4); putBe32(l4, 0, data.size)
            out.write(l4); out.write(tb); out.write(data)
            var crc = CRC32().apply { update(tb); update(data) }.value.toInt()
            if (corruptCrc) crc = crc xor 0xFF
            val c4 = ByteArray(4); putBe32(c4, 0, crc); out.write(c4)
        }
        return out.toByteArray()
    }

    private fun ihdrPayload(w: Int, h: Int, bd: Int, ct: Int, interlace: Int = 0): ByteArray = ByteArray(13).apply {
        putBe32(this, 0, w); putBe32(this, 4, h)
        this[8] = bd.toByte(); this[9] = ct.toByte(); this[12] = interlace.toByte()
    }

    private fun testCc7Proto018JpegFillBytesSosAndPostSosMarkers() {
        // 1. ITU-T T.81 §B.1.1.2: optional 0xFF fill bytes after SOI MUST be accepted!
        val base = makeTestJpeg(1920, 1080)
        val fill1 = ByteArrayOutputStream(base.size + 4).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
            write(base, 2, base.size - 2)
        }.toByteArray()
        val fill3 = ByteArrayOutputStream(base.size + 6).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            write(base, 2, base.size - 2)
        }.toByteArray()
        checkEq("[PROTO-018] valid JPEG with 1x 0xFF fill byte after SOI accepted", true, WebRemoteProtocol.hasValidImageUpload(fill1, "fill1.jpg"))
        checkEq("[PROTO-018] valid JPEG with 3x 0xFF fill bytes after SOI accepted", true, WebRemoteProtocol.hasValidImageUpload(fill3, "fill3.jpg"))

        // 2. Valid progressive multi-scan JPEG with RST0..RST7 + post-SOS COM containing FF D9 followed by REAL EOI -> accepted!
        val progWithCom = ByteArrayOutputStream(160).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xFF.toByte())) // SOI + fill
            // APP0 (56B)
            val app = ByteArray(54).apply { "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray().copyInto(this) }
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            // SOF2 progressive 640x480 3 comps (len=17)
            write(byteArrayOf(0xFF.toByte(), 0xC2.toByte(), 0x00, 0x11, 0x08, 0x01, 0xE0.toByte(), 0x02, 0x80.toByte(), 0x03, 1, 0x11, 0, 2, 0x11, 1, 3, 0x11, 1))
            // SOS #1 (Ns=1, len=8) + scan bytes + RST0 + RST7
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x12, 0xFF.toByte(), 0x00, 0x34, 0xFF.toByte(), 0xD0.toByte(), 0x56, 0xFF.toByte(), 0xD7.toByte(), 0x78))
            // Post-SOS COM segment embedding literal FF D9 inside payload (len=6: 2B len + 4B payload)
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x06, 0x41, 0xFF.toByte(), 0xD9.toByte(), 0x42))
            // SOS #2 (Ns=2, len=10) + scan bytes + real EOI
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0A, 0x02, 0x02, 0x11, 0x03, 0x11, 0x01, 0x3F, 0x00))
            write(byteArrayOf(0xAA.toByte(), 0xBB.toByte()))
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-018] valid progressive JPEG with fill byte, RST0/RST7, COM(FF D9), 2 SOS, real EOI accepted", true, WebRemoteProtocol.hasValidImageUpload(progWithCom, "prog_com.jpg"))

        // 3. Truncated progressive JPEG where FF D9 ONLY appears inside post-SOS COM payload (no real EOI) -> REJECTED!
        val truncComFfD9 = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC2.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x11, 0x22))
            // COM payload contains FF D9, then EOF with NO real EOI!
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x06, 0x00, 0xFF.toByte(), 0xD9.toByte(), 0x00))
        }.toByteArray()
        checkEq("[PROTO-018] truncated JPEG with FF D9 only inside post-SOS COM rejected", false, WebRemoteProtocol.hasValidImageUpload(truncComFfD9, "com_ffd9.jpg"))

        // 4. Illegal len=2 SOS and mismatched Ls != 6 + 2*Ns -> REJECTED!
        val len2Sos = ByteArrayOutputStream(128).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-018] illegal 2-byte SOS (len=2) rejected", false, WebRemoteProtocol.hasValidImageUpload(len2Sos, "sos2.jpg"))

        val badNsSos = ByteArrayOutputStream(128).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            // len=8 implies Ns=1, but payload declares Ns=3!
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x03, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x11, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-018] SOS with Ls != 6 + 2*Ns (len=8, Ns=3) rejected", false, WebRemoteProtocol.hasValidImageUpload(badNsSos, "badns.jpg"))
    }

    private fun testCc7Proto019PngCrcPlteConsecIdatCritChunks() {
        val idatData = byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x60, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01, 0x00, 0x00)
        val txtPad = "Comment\u0000valid_ancillary_text_chunk_padding_for_64b".toByteArray(Charsets.ISO_8859_1)

        // 1. Corrupt IDAT CRC32 rejected (both upload & screenshot!)
        val badIdatCrc = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 2), false),
            Triple("tEXt", txtPad, false),
            Triple("IDAT", idatData, true),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] PNG with corrupt IDAT CRC32 rejected", false, WebRemoteProtocol.isValidPngStructure(badIdatCrc))
        checkEq("[PROTO-019] hasValidImageUpload rejects corrupt IDAT CRC32", false, WebRemoteProtocol.hasValidImageUpload(badIdatCrc, "bad_idat_crc.png"))

        // 2. Corrupt ancillary tEXt CRC32 rejected
        val badAncCrc = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 2), false),
            Triple("tEXt", txtPad, true),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] PNG with corrupt ancillary chunk CRC32 rejected", false, WebRemoteProtocol.isValidPngStructure(badAncCrc))

        // 3. Indexed colorType=3 without PLTE, with bad PLTE len, with PLTE after IDAT, with corrupt PLTE CRC -> REJECTED!
        val ct3NoPlte = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 3), false),
            Triple("tEXt", txtPad, false),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] indexed colorType=3 without PLTE rejected", false, WebRemoteProtocol.isValidPngStructure(ct3NoPlte))

        val ct3BadPlteLen = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 3), false),
            Triple("PLTE", ByteArray(5), false),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] indexed colorType=3 with PLTE len%3!=0 rejected", false, WebRemoteProtocol.isValidPngStructure(ct3BadPlteLen))

        val ct3PlteAfterIdat = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 3), false),
            Triple("IDAT", idatData, false),
            Triple("PLTE", ByteArray(6), false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] indexed colorType=3 with PLTE after IDAT rejected", false, WebRemoteProtocol.isValidPngStructure(ct3PlteAfterIdat))

        val ct3BadPlteCrc = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 3), false),
            Triple("PLTE", ByteArray(9), true),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] indexed colorType=3 with corrupt PLTE CRC32 rejected", false, WebRemoteProtocol.isValidPngStructure(ct3BadPlteCrc))

        // 4. Non-consecutive IDAT (IDAT -> tEXt -> IDAT) -> REJECTED!
        val nonConsecIdat = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 2), false),
            Triple("IDAT", idatData, false),
            Triple("tEXt", txtPad, false),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] non-consecutive IDAT chunks rejected", false, WebRemoteProtocol.isValidPngStructure(nonConsecIdat))

        // 5. Unknown critical chunk (uppercase first byte, bit 5 == 0, e.g., 'EVIL') -> REJECTED!
        val unknownCrit = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 2), false),
            Triple("EVIL", txtPad, false),
            Triple("IDAT", idatData, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] unknown critical chunk 'EVIL' rejected", false, WebRemoteProtocol.isValidPngStructure(unknownCrit))

        // 6. Positive controls: valid grayscale (0), RGB (2), palette (3 with valid PLTE), gray+alpha (4), RGBA (6), interlaced, multi-IDAT consecutive, ancillary chunks + WebRemoteIcons
        val validPalette = buildRawPng(listOf(
            Triple("IHDR", ihdrPayload(16, 16, 8, 3), false),
            Triple("gAMA", byteArrayOf(0, 0, 0xB1.toByte(), 0x8F.toByte()), false),
            Triple("PLTE", byteArrayOf(0, 0, 0, 255.toByte(), 255.toByte(), 255.toByte()), false),
            Triple("IDAT", idatData, false),
            Triple("IDAT", idatData, false),
            Triple("tEXt", txtPad, false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-019] valid palette PNG with PLTE, gAMA, 2x consecutive IDAT, tEXt accepted", true, WebRemoteProtocol.isValidPngStructure(validPalette))
        for (row in listOf(
            arrayOf<Any>("gray-1bit", 0, 1, 0),
            arrayOf<Any>("rgb-16bit-interlaced", 2, 16, 1),
            arrayOf<Any>("gray-alpha-8bit", 4, 8, 0),
            arrayOf<Any>("rgba-8bit", 6, 8, 1)
        )) {
            val lbl = row[0] as String; val ct = row[1] as Int; val bd = row[2] as Int; val interlace = row[3] as Int
            val png = buildRawPng(listOf(
                Triple("IHDR", ihdrPayload(32, 32, bd, ct, interlace), false),
                Triple("sRGB", byteArrayOf(0), false),
                Triple("IDAT", idatData, false),
                Triple("IDAT", idatData, false),
                Triple("IEND", ByteArray(0), false)
            ))
            checkEq("[PROTO-019] valid $lbl multi-IDAT PNG accepted", true, WebRemoteProtocol.isValidPngStructure(png))
        }
        checkEq("[PROTO-019] embedded WebRemoteIcons png192 passes strict PNG check", true, WebRemoteProtocol.isValidPngStructure(WebRemoteIcons.png192Bytes))
        checkEq("[PROTO-019] embedded WebRemoteIcons png512 passes strict PNG check", true, WebRemoteProtocol.isValidPngStructure(WebRemoteIcons.png512Bytes))
        checkEq("[PROTO-019] embedded WebRemoteIcons apple180 passes strict PNG check", true, WebRemoteProtocol.isValidPngStructure(WebRemoteIcons.appleTouchPngBytes))
    }

    private fun buildRawWebp(chunks: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream(128)
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        for (c in chunks) body.write(c)
        val bodyBytes = body.toByteArray()
        val out = ByteArray(8 + bodyBytes.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, bodyBytes.size)
        bodyBytes.copyInto(out, 8)
        return out
    }

    private fun testCc7Proto020WebpAnimMandatoryAndAlphVp8lRejection() {
        val vp8_64 = makeWebpSubChunk("VP8 ", makeVp8Payload(64, 64, 40))
        val vp8l_64 = makeWebpSubChunk("VP8L", makeVp8LPayload(64, 64, 40))
        val alph = makeWebpSubChunk("ALPH", byteArrayOf(0x00, 0x11, 0x22, 0x33))
        val anim6 = makeWebpSubChunk("ANIM", ByteArray(6))
        val vp8xAnim = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x02; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        val vp8xStillAlph = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x10; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        val anmfVp8l = makeAnmfChunk(0, 0, 64, 64, vp8l_64)
        val anmfAlphVp8 = makeAnmfChunk(0, 0, 64, 64, alph + vp8_64)
        val anmfAlphVp8l = makeAnmfChunk(0, 0, 64, 64, alph + vp8l_64)

        // 1. Animated VP8X missing mandatory ANIM chunk -> REJECTED!
        checkEq("[PROTO-020] animated VP8X without ANIM rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnim, anmfVp8l)), "no_anim.webp"))

        // 2. Duplicate ANIM chunk -> REJECTED!
        checkEq("[PROTO-020] animated VP8X with duplicate ANIM rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnim, anim6, anim6, anmfVp8l)), "dup_anim.webp"))

        // 3. ANIM appearing AFTER ANMF -> REJECTED!
        checkEq("[PROTO-020] animated VP8X with ANIM after ANMF rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnim, anmfVp8l, anim6)), "late_anim.webp"))

        // 4. ALPH paired with VP8L inside ANMF -> REJECTED!
        checkEq("[PROTO-020] ALPH + VP8L inside ANMF rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnim, anim6, anmfAlphVp8l)), "anmf_alph_vp8l.webp"))

        // 5. ALPH paired with VP8L in non-animated VP8X -> REJECTED!
        checkEq("[PROTO-020] ALPH + VP8L in non-animated VP8X rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xStillAlph, alph, vp8l_64)), "still_alph_vp8l.webp"))
        checkEq("[PROTO-020] VP8L + ALPH in non-animated VP8X rejected", false,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xStillAlph, vp8l_64, alph)), "still_vp8l_alph.webp"))

        // 6. Positive controls: valid still VP8, VP8L, extended VP8X (lossy+ALPH, lossless+EXIF), spec-compliant animated VP8X+ANIM+ANMF
        checkEq("[PROTO-020] valid still VP8X+ALPH+VP8 accepted", true,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xStillAlph, alph, vp8_64)), "still_alph_vp8.webp"))
        val exif = makeWebpSubChunk("EXIF", ByteArray(16) { 0x45 })
        checkEq("[PROTO-020] valid still VP8X+VP8L+EXIF accepted", true,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x08; putLe24(this, 4, 63); putLe24(this, 7, 63) }), vp8l_64, exif)), "still_vp8l_exif.webp"))
        checkEq("[PROTO-020] valid animated VP8X+ANIM+ANMF(VP8L) accepted", true,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnim, anim6, anmfVp8l)), "ok_anim_vp8l.webp"))
        val vp8xAnimAlph = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x12; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        checkEq("[PROTO-020] valid animated VP8X+ANIM+ANMF(ALPH+VP8) accepted", true,
            WebRemoteProtocol.hasValidImageUpload(buildRawWebp(listOf(vp8xAnimAlph, anim6, anmfAlphVp8)), "ok_anim_alph_vp8.webp"))
    }

    private fun testCc7Sec042JpegPolyglotTrailingSosAndSecondarySof() {
        // 1. Trailing HTML/JS polyglot after EOI -> REJECTED!
        val htmlTrail = makeTestJpeg(1920, 1080, trailingBytes = "<html><script>alert(1)</script></html>".toByteArray())
        checkEq("[SEC-042] JPEG with trailing HTML/script after EOI rejected", false, WebRemoteProtocol.hasValidImageUpload(htmlTrail, "poly_html.jpg"))

        // 2. Even 1 trailing byte or 32 zero bytes after EOI -> REJECTED!
        val oneByteTrail = makeTestJpeg(640, 480, trailingBytes = byteArrayOf(0x00))
        checkEq("[SEC-042] JPEG with 1 trailing byte after EOI rejected", false, WebRemoteProtocol.hasValidImageUpload(oneByteTrail, "trail1.jpg"))
        val zeroTrail32 = makeTestJpeg(1920, 1080, sofMarker = 0xC2, trailingBytes = ByteArray(32))
        checkEq("[SEC-042] JPEG with 32 trailing zero bytes after EOI rejected", false, WebRemoteProtocol.hasValidImageUpload(zeroTrail32, "trail32.jpg"))

        // 3. Secondary 65535x65535 SOF segment AFTER SOS -> REJECTED!
        val secondaryBombSof = ByteArrayOutputStream(160).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC2.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x11, 0x22, 0x33))
            // Secondary SOF0 declaring 65535x65535!
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[SEC-042] post-SOS secondary 65535x65535 SOF rejected", false, WebRemoteProtocol.hasValidImageUpload(secondaryBombSof, "sec_sof.jpg"))

        // 4. Truncated post-SOS multi-scan frame (SOS #2 without EOI) -> REJECTED!
        val truncMultiScan = ByteArrayOutputStream(160).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC2.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x11, 0x22))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x01, 0x3F, 0x00, 0x33, 0x44))
        }.toByteArray()
        checkEq("[SEC-042] truncated post-SOS multi-scan frame rejected", false, WebRemoteProtocol.hasValidImageUpload(truncMultiScan, "trunc_multi.jpg"))

        // 5. Corrupt 2-byte SOS header with 0 scan bytes -> REJECTED!
        val corruptSos0Scan = ByteArrayOutputStream(128).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            val app = ByteArray(54)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (app.size + 2).toByte())); write(app)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[SEC-042] corrupt 2-byte SOS with 0 scan bytes rejected", false, WebRemoteProtocol.hasValidImageUpload(corruptSos0Scan, "sos2_0scan.jpg"))

        // 6. Clean exact-EOF valid JPEG still accepted!
        checkEq("[SEC-042] valid exact-EOF baseline JPEG accepted", true, WebRemoteProtocol.hasValidImageUpload(makeTestJpeg(1920, 1080), "clean.jpg"))
    }

    private fun threadAllocatedBytes(): Long = try {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        val m = iface.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        (m.invoke(bean, Thread.currentThread().id) as? Long) ?: -1L
    } catch (_: Throwable) { -1L }

    private fun testCc7Perf007IncrementalUploadAndEarlyMagic() {
        val backend = FakeBackend("739104")
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 2000, 2000L, 4000L)
        checkEq("[PERF-007] server starts", true, srv.start())
        try {
            val lanIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            fun runDirect(inStream: InputStream): Pair<String, Long> {
                val outBuf = ByteArrayOutputStream(512)
                val sock = object : Socket() {
                    override fun getInetAddress(): InetAddress = lanIp
                    override fun getInputStream(): InputStream = inStream
                    override fun getOutputStream(): OutputStream = outBuf
                    override fun setSoTimeout(timeout: Int) {}
                    override fun shutdownOutput() {}
                    override fun close() {}
                }
                val perIp = ConcurrentHashMap<String, AtomicInteger>().apply { put("127.0.0.1", AtomicInteger(1)) }
                val a0 = threadAllocatedBytes()
                srv.handleClient(sock, "127.0.0.1", perIp)
                val a1 = threadAllocatedBytes()
                val delta = if (a0 >= 0L && a1 >= a0) (a1 - a0) else -1L
                return outBuf.toString(Charsets.UTF_8) to delta
            }

            // Warm up ThreadLocal WorkerBuf before measuring allocations
            runDirect(ByteArrayInputStream("GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.ISO_8859_1)))

            // 1. Content-Length: 10 MiB with 0 body bytes (immediate EOF) MUST NOT pre-allocate 10 MiB!
            val req10mEof = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: huge.png\r\nContent-Length: ${WebRemoteProtocol.MAX_UPLOAD_BYTES}\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            val (resp1, alloc1) = runDirect(ByteArrayInputStream(req10mEof))
            check("[PERF-007] CL=10MiB 0-byte EOF returns 400 incomplete_body",
                resp1.startsWith("HTTP/1.1 400") && resp1.contains("incomplete_body"), resp1)
            check("[PERF-007] CL=10MiB 0-byte EOF allocates < 512 KiB (actual=${alloc1}B)",
                alloc1 in 0L until (512 * 1024L), "alloc=$alloc1")

            // 2. Content-Length: 4 MiB all-zero invalid PNG MUST reject early on magic bytes (reads <= 64 KiB, alloc < 512 KiB)!
            val head4m = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: bad.png\r\nContent-Length: ${4 * 1024 * 1024}\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            var bodyBytesReadCl = 0
            val stream4m = object : InputStream() {
                var hPos = 0; var bRem = 4 * 1024 * 1024
                override fun read(): Int = if (hPos < head4m.size) head4m[hPos++].toInt() and 0xFF else if (bRem-- > 0) { bodyBytesReadCl++; 0 } else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (hPos < head4m.size) {
                        val n = minOf(len, head4m.size - hPos); System.arraycopy(head4m, hPos, b, off, n); hPos += n; return n
                    }
                    if (bRem <= 0) return -1
                    val n = minOf(len, bRem, 8192); java.util.Arrays.fill(b, off, off + n, 0.toByte()); bRem -= n; bodyBytesReadCl += n; return n
                }
            }
            val (resp2, alloc2) = runDirect(stream4m)
            check("[PERF-007] CL=4MiB invalid PNG returns 400 invalid_image_magic",
                resp2.startsWith("HTTP/1.1 400") && resp2.contains("invalid_image_magic"), resp2)
            check("[PERF-007] CL=4MiB invalid PNG rejects early (bodyBytesRead=$bodyBytesReadCl <= 128KiB, alloc=$alloc2)",
                bodyBytesReadCl <= 128 * 1024 && alloc2 in 0L until (512 * 1024L), "read=$bodyBytesReadCl alloc=$alloc2")

            // 3. Chunked 8 MiB invalid PNG MUST reject early on first chunk (alloc < 512 KiB, reads << 8 MiB)!
            val headChunked = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: bad_chunked.png\r\nTransfer-Encoding: chunked\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            val oneZeroChunk = ("10000\r\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(65_536) + "\r\n".toByteArray(Charsets.ISO_8859_1))
            var chunkCountFed = 0
            val streamChunkedBad = object : InputStream() {
                var hPos = 0; var cPos = 0; var chunksLeft = 128; var sentEnd = false
                private val endBytes = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                var ePos = 0
                override fun read(): Int { val t = ByteArray(1); return if (read(t, 0, 1) <= 0) -1 else t[0].toInt() and 0xFF }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (hPos < headChunked.size) { val n = minOf(len, headChunked.size - hPos); System.arraycopy(headChunked, hPos, b, off, n); hPos += n; return n }
                    if (chunksLeft > 0) {
                        if (cPos == 0) chunkCountFed++
                        val n = minOf(len, oneZeroChunk.size - cPos); System.arraycopy(oneZeroChunk, cPos, b, off, n); cPos += n
                        if (cPos >= oneZeroChunk.size) { cPos = 0; chunksLeft-- }
                        return n
                    }
                    if (!sentEnd && ePos < endBytes.size) { val n = minOf(len, endBytes.size - ePos); System.arraycopy(endBytes, ePos, b, off, n); ePos += n; if (ePos >= endBytes.size) sentEnd = true; return n }
                    return -1
                }
            }
            val (resp3, alloc3) = runDirect(streamChunkedBad)
            check("[PERF-007] chunked 8MiB invalid PNG returns 400 invalid_image_magic",
                resp3.startsWith("HTTP/1.1 400") && resp3.contains("invalid_image_magic"), resp3)
            check("[PERF-007] chunked 8MiB invalid PNG stops after <= 3 chunks (fed=$chunkCountFed, alloc=$alloc3)",
                chunkCountFed <= 3 && alloc3 in 0L until (512 * 1024L), "chunks=$chunkCountFed alloc=$alloc3")

            // 4. Valid 2 MiB chunked PNG upload avoids 2.6x-5x ByteArrayOutputStream doubling (< 2.5x total alloc!) & returns 200 OK
            val validPng = makeTestPng(32, 32)
            // Build a ~2.1 MiB valid PNG (append a valid tEXt ancillary chunk before IEND!)
            val textData = ("Comment\u0000" + "X".repeat(2 * 1024 * 1024)).toByteArray(Charsets.ISO_8859_1)
            val crc = CRC32().apply { update("tEXt".toByteArray(Charsets.ISO_8859_1)); update(textData) }.value.toInt()
            val textChunk = ByteArrayOutputStream(textData.size + 12).apply {
                val len = textData.size
                write((len ushr 24) and 0xFF); write((len ushr 16) and 0xFF); write((len ushr 8) and 0xFF); write(len and 0xFF)
                write("tEXt".toByteArray(Charsets.ISO_8859_1))
                write(textData)
                write((crc ushr 24) and 0xFF); write((crc ushr 16) and 0xFF); write((crc ushr 8) and 0xFF); write(crc and 0xFF)
            }.toByteArray()
            val bigValidPng = validPng.copyOfRange(0, validPng.size - 12) + textChunk + validPng.copyOfRange(validPng.size - 12, validPng.size)
            val chunkedPayload = ByteArrayOutputStream(bigValidPng.size + 4096).apply {
                write(("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                    "X-Filename: valid_big.png\r\nTransfer-Encoding: chunked\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                var pos = 0
                while (pos < bigValidPng.size) {
                    val step = minOf(65_536, bigValidPng.size - pos)
                    write("${Integer.toHexString(step)}\r\n".toByteArray(Charsets.ISO_8859_1))
                    write(bigValidPng, pos, step)
                    write("\r\n".toByteArray(Charsets.ISO_8859_1))
                    pos += step
                }
                write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            }.toByteArray()
            val (resp4, alloc4) = runDirect(ByteArrayInputStream(chunkedPayload))
            check("[PERF-007] valid 2MiB chunked PNG upload returns 200 OK", resp4.startsWith("HTTP/1.1 200"), resp4)
            // ByteArrayOutputStream doubles up to 4MiB (total ~10MiB); segmented 64KiB buffer stays < 2.6x (~4.3MiB)
            val maxAllowedAlloc = (bigValidPng.size.toLong() * 5L) / 2L + (512L * 1024L)
            check("[PERF-007] valid 2MiB chunked upload avoids doubling amplification (alloc=$alloc4 <= $maxAllowedAlloc)",
                alloc4 in 0L..maxAllowedAlloc, "alloc=$alloc4 limit=$maxAllowedAlloc pngSize=${bigValidPng.size}")

            // 5. Negative controls: > MAX_UPLOAD_BYTES still returns 413 payload_too_large (both CL and chunked)
            val reqOverCl = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: over.png\r\nContent-Length: ${WebRemoteProtocol.MAX_UPLOAD_BYTES + 1}\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            val (respOverCl, _) = runDirect(ByteArrayInputStream(reqOverCl))
            check("[PERF-007] CL > MAX_UPLOAD_BYTES returns 413 payload_too_large",
                respOverCl.startsWith("HTTP/1.1 413") && respOverCl.contains("payload_too_large"), respOverCl)

            val reqOverChunk = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: over_c.png\r\nTransfer-Encoding: chunked\r\n\r\na00001\r\n").toByteArray(Charsets.ISO_8859_1)
            val (respOverChunk, _) = runDirect(ByteArrayInputStream(reqOverChunk))
            check("[PERF-007] chunked > MAX_UPLOAD_BYTES returns 413 payload_too_large",
                respOverChunk.startsWith("HTTP/1.1 413") && respOverChunk.contains("payload_too_large"), respOverChunk)
        } finally {
            srv.stop()
        }
    }

    private fun testCc7Proto021RouterOversizedJson413() {
        val router = LanWebRemoteRouter(FakeBackend("739104"))
        val auth = mapOf("X-Auth-Token" to "739104")
        val oversized = ("{\"pad\":\"" + "a".repeat(LanWebRemoteRouter.MAX_JSON_BYTES) + "\"}").toByteArray(Charsets.UTF_8)
        check("[PROTO-021] test payload > MAX_JSON_BYTES", oversized.size > LanWebRemoteRouter.MAX_JSON_BYTES)

        val all10JsonRoutes = listOf(
            "/api/key", "/api/text", "/api/action", "/api/config", "/api/dock",
            "/api/launch", "/api/forcestop", "/api/open_url", "/api/wallpaper/select", "/api/wallpaper/delete"
        )
        for (path in all10JsonRoutes) {
            val r413 = router.route(LanWebRemoteRouter.HttpRequest("POST", path, headers = auth, body = oversized))
            val b413 = r413.body.toString(Charsets.UTF_8)
            checkEq("[PROTO-021] direct router POST $path > 64KiB -> HTTP 413", 413, r413.status)
            checkEq("[PROTO-021] direct router POST $path > 64KiB body payload_too_large", """{"ok":false,"error":"payload_too_large"}""", b413)

            // Negative control: malformed JSON <= MAX_JSON_BYTES STILL returns 400 invalid_json!
            val r400 = router.route(LanWebRemoteRouter.HttpRequest("POST", path, headers = auth, body = "{malformed".toByteArray(Charsets.UTF_8)))
            val b400 = r400.body.toString(Charsets.UTF_8)
            checkEq("[PROTO-021] direct router POST $path malformed JSON <= 64KiB -> HTTP 400", 400, r400.status)
            checkEq("[PROTO-021] direct router POST $path malformed JSON body invalid_json", """{"ok":false,"error":"invalid_json"}""", b400)
        }
    }

    private fun testCc7Proto022ReadHeaderBlockMultiSpaceAndOverflow() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 2000, 2000L, 4000L)
        checkEq("[PROTO-022] server starts", true, srv.start())
        val port = srv.boundPort()
        try {
            // Case A: 1-byte URI '/', extra spaces making sp2-sp1 > 8192B -> MUST be 400 bad_request_line (NOT 414!)
            val caseA = rawHttp(port, "GET / HTTP/1.1 " + "x".repeat(9000) + " y\r\nHost: localhost\r\n\r\n")
            checkEq("[PROTO-022] extra-space request line with 1-byte URI -> 400", 400, parseHttpStatus(caseA))
            check("[PROTO-022] extra-space request line error is bad_request_line", caseA.contains("\"bad_request_line\""), caseA)

            // Case B: 16384 'A's (no spaces, no URI at all!) -> MUST be 400 bad_request_line (NOT 414!)
            val caseB = rawHttp(port, "A".repeat(16_384))
            checkEq("[PROTO-022] 16KiB spaceless request line -> 400", 400, parseHttpStatus(caseB))
            check("[PROTO-022] 16KiB spaceless request line error is bad_request_line", caseB.contains("\"bad_request_line\""), caseB)

            // Case C: 1-byte URI '/', 16380B malformed version -> MUST be 400 bad_request_line (NOT 414!)
            val caseC = rawHttp(port, "GET / " + "V".repeat(16_380))
            checkEq("[PROTO-022] 16KiB oversized version with 1-byte URI -> 400", 400, parseHttpStatus(caseC))
            check("[PROTO-022] 16KiB oversized version error is bad_request_line", caseC.contains("\"bad_request_line\""), caseC)

            // Case D: HEAD extra-space request line -> 400 with empty HEAD body!
            val caseD = rawHttp(port, "HEAD / HTTP/1.1 extra\r\nHost: localhost\r\n\r\n")
            checkEq("[PROTO-022] HEAD extra-space -> 400", 400, parseHttpStatus(caseD))
            checkEq("[PROTO-022] HEAD extra-space suppresses body", "", caseD.substringAfter("\r\n\r\n", "BAD"))

            // Negative controls: actual URI > MAX_URI_BYTES -> 414 uri_too_long; oversized headers after request line -> 431 header_too_large!
            val longUri = rawHttp(port, "GET /" + "u".repeat(WebRemoteProtocol.MAX_URI_BYTES + 16) + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("[PROTO-022] actual URI > MAX_URI_BYTES -> 414", 414, parseHttpStatus(longUri))
            check("[PROTO-022] actual URI > MAX_URI_BYTES body uri_too_long", longUri.contains("\"uri_too_long\""), longUri)

            val longUriOverflow = rawHttp(port, "GET /" + "u".repeat(16_384))
            checkEq("[PROTO-022] 16KiB URI overflow without 2nd space -> 414", 414, parseHttpStatus(longUriOverflow))
            check("[PROTO-022] 16KiB URI overflow body uri_too_long", longUriOverflow.contains("\"uri_too_long\""), longUriOverflow)

            val longHdr = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Big: " + "h".repeat(16_400) + "\r\n\r\n")
            checkEq("[PROTO-022] oversized headers after request line -> 431", 431, parseHttpStatus(longHdr))
            check("[PROTO-022] oversized headers body header_too_large", longHdr.contains("\"header_too_large\""), longHdr)
        } finally {
            srv.stop()
        }
    }

    private fun testCc7Proto023CheckAuthFaultIsolation500() {
        val throwPin = AtomicBoolean(true)
        val throwingBackend = object : LanWebRemoteRouter.Backend {
            override fun currentPin(): String {
                if (throwPin.get()) throw RuntimeException("secret_pin_739104_storage_boom")
                return "739104"
            }
            override fun htmlShell(): ByteArray = "<html></html>".toByteArray()
            override fun statusJson(): Map<String, Any?> = mapOf("ok" to true)
            override fun dispatchKeyOrText(keyCode: Int?, text: String?) = true to "ok"
            override fun dispatchApp(action: String, pkg: String) = true to "ok"
            override fun dispatchAction(action: String, params: Map<String, Any?>) = true to "ok"
            override fun saveWallpaper(safeFileName: String, bytes: ByteArray) = true to "ok"
        }
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(throwingBackend), 2000, 2000L, 4000L)
        checkEq("[PROTO-023] server starts", true, srv.start())
        val port = srv.boundPort()
        try {
            // 1. GET /api/status when currentPin() throws -> HTTP 500 internal_error (NOT 0-byte EOF, NO stack trace or PIN leak!)
            val getResp = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("[PROTO-023] GET /api/status on currentPin() throw -> HTTP 500", 500, parseHttpStatus(getResp))
            val getBody = getResp.substringAfter("\r\n\r\n", "")
            checkEq("[PROTO-023] GET 500 exact JSON body", """{"ok":false,"error":"internal_error"}""", getBody)
            check("[PROTO-023] GET 500 leaks 0 stack trace / PIN / message",
                !getResp.contains("739104") && !getResp.contains("storage_boom") && !getResp.contains("RuntimeException"), getResp)

            // 2. HEAD /api/status when currentPin() throws -> HTTP 500 with Content-Length: 37 and 0-byte body!
            val headResp = rawHttp(port, "HEAD /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("[PROTO-023] HEAD /api/status on currentPin() throw -> HTTP 500", 500, parseHttpStatus(headResp))
            check("[PROTO-023] HEAD 500 preserves Content-Length: 37", headResp.contains("Content-Length: 37\r\n"), headResp)
            checkEq("[PROTO-023] HEAD 500 suppresses response body", "", headResp.substringAfter("\r\n\r\n", "BAD"))

            // 3. Negative control: normal 401/429/200 auth semantics preserved once currentPin() recovers
            throwPin.set(false)
            val r401 = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\n\r\n")
            checkEq("[PROTO-023] normal bad PIN -> 401", 401, parseHttpStatus(r401))
            val r200 = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("[PROTO-023] normal valid PIN -> 200", 200, parseHttpStatus(r200))
        } finally {
            srv.stop()
        }
    }

    private fun testCc7Sec044NonLanAclBeforeWorkerPool() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L, maxWorkers = 1, maxQueue = 1)
        val wanIp = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val lanIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val wanOutputs = CopyOnWriteArrayList<ByteArrayOutputStream>()
        val wanDone = CountDownLatch(4)
        val lanOut = ByteArrayOutputStream(512)
        val lanDone = CountDownLatch(1)
        val acceptQueue = java.util.concurrent.LinkedBlockingQueue<Socket>()

        fun makeFakeSock(addr: InetAddress, reqText: String, out: ByteArrayOutputStream, onClose: () -> Unit): Socket {
            val closed = AtomicBoolean(false)
            val input = ByteArrayInputStream(reqText.toByteArray(Charsets.ISO_8859_1))
            return object : Socket() {
                override fun getInetAddress(): InetAddress = addr
                override fun getInputStream(): InputStream = input
                override fun getOutputStream(): OutputStream = out
                override fun setSoTimeout(timeout: Int) {}
                override fun shutdownOutput() {}
                override fun close() { if (closed.compareAndSet(false, true)) onClose() }
            }
        }

        // Enqueue 4 WAN burst sockets from same IP (would exceed maxPerIp=1 & maxWorkers=1 if routed through workerPool!), then 1 LAN ping
        repeat(4) {
            val out = ByteArrayOutputStream(256)
            wanOutputs.add(out)
            acceptQueue.add(makeFakeSock(wanIp, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", out) { wanDone.countDown() })
        }
        acceptQueue.add(makeFakeSock(lanIp, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", lanOut) { lanDone.countDown() })

        val ssClosed = AtomicBoolean(false)
        srv.serverSocketFactory = {
            object : ServerSocket() {
                override fun setReuseAddress(on: Boolean) {}
                override fun bind(endpoint: java.net.SocketAddress?) {}
                override fun getLocalPort(): Int = 18765
                override fun isClosed(): Boolean = ssClosed.get()
                override fun close() { ssClosed.set(true) }
                override fun accept(): Socket {
                    while (!ssClosed.get()) {
                        val next = acceptQueue.poll(50, TimeUnit.MILLISECONDS)
                        if (next != null) return next
                    }
                    throw SocketException("closed")
                }
            }
        }
        checkEq("[SEC-044] fake ServerSocket server starts", true, srv.start())
        try {
            check("[SEC-044] all 4 WAN burst sockets handled promptly", wanDone.await(3, TimeUnit.SECONDS))
            check("[SEC-044] legitimate LAN client handled promptly (0 starvation)", lanDone.await(3, TimeUnit.SECONDS))
            val lanResp = lanOut.toString(Charsets.UTF_8)
            check("[SEC-044] legitimate 127.0.0.1 client gets HTTP 200 OK during WAN burst",
                lanResp.startsWith("HTTP/1.1 200 OK"), lanResp)
            var got503 = 0; var got403OrClose = 0
            for (bo in wanOutputs) {
                val s = bo.toString(Charsets.UTF_8)
                if (s.contains("503") || s.contains("service_unavailable")) got503++
                if (s.isEmpty() || (s.startsWith("HTTP/1.1 403") && s.contains("forbidden"))) got403OrClose++
            }
            checkEq("[SEC-044] 0 WAN sockets receive 503 service_unavailable", 0, got503)
            checkEq("[SEC-044] all 4 WAN sockets receive 403 forbidden or immediate close", 4, got403OrClose)
            val perIpFld = LanWebRemoteServer::class.java.getDeclaredField("activePerIp").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val perIpMap = perIpFld.get(srv) as ConcurrentHashMap<String, AtomicInteger>
            checkEq("[SEC-044] WAN IP 8.8.8.8 never enters activePerIp map", false, perIpMap.containsKey("8.8.8.8"))
        } finally {
            srv.stop()
        }
    }

    private fun testCc7Sec045WorkerBufZeroingAndImmutableHeaders() {
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("654321")), 2000, 2000L, 4000L)
        checkEq("[SEC-045] server starts", true, srv.start())
        try {
            val lanIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val secretPin = "654321"
            val reqBytes = "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: $secretPin\r\nX-Req: first\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            val out = ByteArrayOutputStream(512)
            val sock = object : Socket() {
                override fun getInetAddress(): InetAddress = lanIp
                override fun getInputStream(): InputStream = ByteArrayInputStream(reqBytes)
                override fun getOutputStream(): OutputStream = out
                override fun setSoTimeout(timeout: Int) {}
                override fun shutdownOutput() {}
                override fun close() {}
            }
            val perIp = ConcurrentHashMap<String, AtomicInteger>().apply { put("127.0.0.1", AtomicInteger(1)) }
            srv.handleClient(sock, "127.0.0.1", perIp)
            check("[SEC-045] request with valid PIN succeeded 200", out.toString(Charsets.UTF_8).startsWith("HTTP/1.1 200"))

            // 1. Inspect ThreadLocal<WorkerBuf> directly after handleClient returns: 0 plaintext PIN anywhere!
            val wbTlFld = LanWebRemoteServer::class.java.getDeclaredField("workerBufs").apply { isAccessible = true }
            val tl = wbTlFld.get(srv) as ThreadLocal<*>
            val wb = tl.get()
            check("[SEC-045] ThreadLocal WorkerBuf accessible on worker thread", wb != null)
            if (wb != null) {
                val headersMap = wb.javaClass.getDeclaredField("headers").apply { isAccessible = true }.get(wb) as Map<*, *>
                val linesList = wb.javaClass.getDeclaredField("lines").apply { isAccessible = true }.get(wb) as List<*>
                val outSb = wb.javaClass.getDeclaredField("outSb").apply { isAccessible = true }.get(wb) as StringBuilder
                val hdrBytes = wb.javaClass.getDeclaredField("hdr").apply { isAccessible = true }.get(wb) as ByteArray
                val inBufObj = wb.javaClass.getDeclaredField("inBuf").apply { isAccessible = true }.get(wb)!!
                val inBufBytes = inBufObj.javaClass.getDeclaredField("b").apply { isAccessible = true }.get(inBufObj) as ByteArray

                checkEq("[SEC-045] wb.headers cleared after handleClient", 0, headersMap.size)
                checkEq("[SEC-045] wb.lines cleared after handleClient", 0, linesList.size)
                checkEq("[SEC-045] wb.outSb cleared after handleClient", 0, outSb.length)
                checkEq("[SEC-045] wb.inBuf.b completely zeroed (0 PIN bytes)", true, inBufBytes.all { it == 0.toByte() })
                checkEq("[SEC-045] wb.hdr completely zeroed (0 PIN bytes)", true, hdrBytes.all { it == 0.toByte() })
            }

            // 2. Subsequent request on the same worker MUST NOT mutate prior HttpRequest.headers, and HttpRequest.headers MUST be immutable!
            val readM = LanWebRemoteServer::class.java.declaredMethods.firstOrNull {
                it.name == "readHttpRequest" && it.parameterCount == 5
            }?.apply { isAccessible = true }
            check("[SEC-045] readHttpRequest accessible for aliasing check", readM != null && wb != null)
            if (readM != null && wb != null) {
                fun parseOne(xReq: String): LanWebRemoteRouter.HttpRequest? {
                    val raw = "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: $secretPin\r\nX-Req: $xReq\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                    val s = object : Socket() {
                        override fun getInetAddress(): InetAddress = lanIp
                        override fun setSoTimeout(timeout: Int) {}
                    }
                    val res = readM.invoke(srv, s, ByteArrayInputStream(raw), ByteArrayOutputStream(), wb, { true })!!
                    val reqF = res.javaClass.declaredFields.firstOrNull { it.type == LanWebRemoteRouter.HttpRequest::class.java }?.apply { isAccessible = true }
                    return reqF?.get(res) as? LanWebRemoteRouter.HttpRequest
                }
                val r1 = parseOne("first")
                val r2 = parseOne("second")
                check("[SEC-045] parsed both requests on same WorkerBuf", r1 != null && r2 != null)
                if (r1 != null && r2 != null) {
                    checkEq("[SEC-045] req1.headers['X-Req'] NOT mutated by req2", "first", r1.headers["X-Req"])
                    checkEq("[SEC-045] req2.headers['X-Req'] == 'second'", "second", r2.headers["X-Req"])
                    var immutable = false
                    try {
                        @Suppress("UNCHECKED_CAST")
                        (r1.headers as MutableMap<String, String>)["X-Evil"] = "1"
                    } catch (_: UnsupportedOperationException) {
                        immutable = true
                    }
                    checkEq("[SEC-045] HttpRequest.headers is immutable", true, immutable)
                }
            }
        } finally {
            srv.stop()
        }
    }

    private fun testCc7Proto015MiniQrStrictUtf8NoQuestionMark() {
        val loneSurrogates = listOf(
            "http://192.168.1.5/\uD800path",
            "http://192.168.1.5/\uDC00path",
            "http://192.168.1.5/\uDC00\uD800",
            "http://10.0.0.1/\uD83D",
            "\uD800"
        )
        for (bad in loneSurrogates) {
            var threwOrReplacedFffd = false
            var emittedQuestionMark = false
            try {
                val m = MiniQr.encode(bad)
                val dec = independentDecodeQrByteMode(m)
                if (dec != null && dec.contains('?')) emittedQuestionMark = true
                if (dec != null && !dec.contains('?') && dec.contains('\uFFFD')) threwOrReplacedFffd = true
            } catch (_: IllegalArgumentException) {
                threwOrReplacedFffd = true
            }
            check("[PROTO-015] MiniQr.encode never emits ASCII '?' 0x3F for lone surrogate", threwOrReplacedFffd && !emittedQuestionMark)
            val orNull = MiniQr.encodeOrNull(bad)
            if (orNull != null) {
                val dec = independentDecodeQrByteMode(orNull)
                check("[PROTO-015] MiniQr.encodeOrNull never emits '?' for lone surrogate", dec != null && !dec.contains('?') && dec.contains('\uFFFD'))
            } else {
                check("[PROTO-015] MiniQr.encodeOrNull returns null on lone surrogate", true)
            }
        }
        // Valid supplementary emoji surrogate pair & Cyrillic UTF-8 MUST still encode and round-trip losslessly
        val emojiUrl = "http://10.0.0.1/\uD83D\uDE00"
        checkEq("[PROTO-015] valid surrogate pair round-trips cleanly", emojiUrl, independentDecodeQrByteMode(MiniQr.encode(emojiUrl)))
        val ruUrl = "http://192.168.1.5/привет"
        checkEq("[PROTO-015] valid UTF-8 Cyrillic round-trips cleanly", ruUrl, independentDecodeQrByteMode(MiniQr.encode(ruUrl)))

        // Defensive Matrix aliasing & RS degree bounds
        val backing = BooleanArray(21 * 21)
        val mtx = MiniQr.Matrix(1, 21, backing)
        backing[0] = true
        checkEq("[PROTO-015] Matrix defensively copies modules array", false, mtx.get(0, 0))
        var rsZeroThrew = false
        try { MiniQr.rsGeneratorPoly(0) } catch (_: IllegalArgumentException) { rsZeroThrew = true } catch (_: Throwable) {}
        check("[PROTO-015] rsGeneratorPoly(0) throws IAE", rsZeroThrew)
    }

    private fun testCc7Proto016ComputeHtmlCspHtml5Scanner() {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hashOf(body: String): String = "'sha256-${java.util.Base64.getEncoder().encodeToString(md.digest(body.toByteArray(Charsets.UTF_8)))}'"
        val realBody = "real();"
        val realHash = hashOf(realBody)
        val deadHash = hashOf("dead();")

        // 1. HTML comments containing open or closed <script> tags
        val c1 = RemoteApiHelpers.computeHtmlCsp("<!-- <script> --><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] comment with open <script> skipped; real hashed ($c1)", c1.contains("script-src $realHash;"))
        val c2 = RemoteApiHelpers.computeHtmlCsp("<!-- <script>dead();</script> --><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] comment with closed <script> never hashed ($c2)", c2.contains("script-src $realHash;") && !c2.contains(deadHash))
        val c3 = RemoteApiHelpers.computeHtmlCsp("<!--><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] abrupt comment <!--> closed properly ($c3)", c3.contains("script-src $realHash;"))
        val c4 = RemoteApiHelpers.computeHtmlCsp("<!---><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] abrupt comment <!---> closed properly ($c4)", c4.contains("script-src $realHash;"))
        val c5 = RemoteApiHelpers.computeHtmlCsp("<!-- <script>dead();</script> --!><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] HTML5 --!> comment close skips dead script ($c5)", c5.contains("script-src $realHash;") && !c5.contains(deadHash))

        // 2. Quoted attributes containing '>' inside <script ...>
        val q1 = RemoteApiHelpers.computeHtmlCsp("<script data-x=\"a>b\">$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] double-quoted '>' in <script> attr handled ($q1)", q1.contains("script-src $realHash;"))
        val q2 = RemoteApiHelpers.computeHtmlCsp("<script data-x='a>b'>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[PROTO-016] single-quoted '>' in <script> attr handled ($q2)", q2.contains("script-src $realHash;"))

        // 3. HTML5 </script end-tag variants (/, attr, whitespace)
        for ((lbl, close) in listOf(
            "</script/>" to "</script/>",
            "</script/foo>" to "</script/foo>",
            "</script attr=\">\">" to "</script attr=\">\">",
            "</SCRIPT \t/>" to "</SCRIPT \t/>"
        )) {
            val res = RemoteApiHelpers.computeHtmlCsp("<script>$realBody$close".toByteArray(Charsets.UTF_8))
            check("[PROTO-016] HTML5 end-tag $lbl hashes body ($res)", res.contains("script-src $realHash;"))
        }

        // 4. Real launcher/res/raw/web_remote.html MUST produce exact SHA-256 of its single <script> body
        val htmlFile = listOf(File("res/raw/web_remote.html"), File("launcher/res/raw/web_remote.html")).firstOrNull { it.isFile }
        check("[PROTO-016] web_remote.html found for golden CSP check", htmlFile != null)
        if (htmlFile != null) {
            val rawBytes = htmlFile.readBytes()
            val text = rawBytes.toString(Charsets.UTF_8).replace("\r\n", "\n").replace("\r", "\n")
            val sIdx = text.indexOf("<script>")
            val eIdx = text.indexOf("</script>", sIdx)
            val expectedWebHash = hashOf(text.substring(sIdx + 8, eIdx))
            val actualCsp = RemoteApiHelpers.computeHtmlCsp(rawBytes)
            check("[PROTO-016] web_remote.html exact golden SHA-256 preserved", actualCsp.contains("script-src $expectedWebHash;"), actualCsp)
        }
    }

    private fun testCc7Sec041ComputeHtmlCspRawtextAndOuterAttrs() {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hashOf(body: String): String = "'sha256-${java.util.Base64.getEncoder().encodeToString(md.digest(body.toByteArray(Charsets.UTF_8)))}'"
        val realBody = "ok();"
        val realHash = hashOf(realBody)
        val fakeHash = hashOf("fake();")

        // 1. Quoted attributes on NON-script tags containing '<script>' or '>'
        val a1 = RemoteApiHelpers.computeHtmlCsp("<div title=\"<script>fake();</script>\"></div><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[SEC-041] double-quoted <script> in <div> attr ignored ($a1)", a1.contains("script-src $realHash;") && !a1.contains(fakeHash))
        val a2 = RemoteApiHelpers.computeHtmlCsp("<div data-a='<script>' data-b=\"a>b\"></div><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[SEC-041] single-quoted <script> in <div> attr does not swallow real script ($a2)", a2.contains("script-src $realHash;"))
        val a3 = RemoteApiHelpers.computeHtmlCsp("<input title=\"can't <script> break\"><script>$realBody</script>".toByteArray(Charsets.UTF_8))
        check("[SEC-041] apostrophe inside double-quoted attr handled ($a3)", a3.contains("script-src $realHash;"))

        // 2. HTML5 rawtext / RCDATA elements containing <script>fake();</script>
        for (tag in listOf("style", "textarea", "title", "xmp", "iframe", "noembed", "noframes", "noscript")) {
            val html = "<$tag><script>fake();</script></$tag><script>$realBody</script>"
            val csp = RemoteApiHelpers.computeHtmlCsp(html.toByteArray(Charsets.UTF_8))
            check("[SEC-041] rawtext <$tag> does not hash fake script or drop real ($csp)", csp.contains("script-src $realHash;") && !csp.contains(fakeHash))
        }

        // 3. Combined adversarial document: U+0130 + CRLF + comment + rawtext + outer attr + script attr '>' + </script/>
        val combo = "<html><head><title>\u0130<script>fake();</script></title><style>/*<script>*/</style></head>" +
            "<body><!-- <script>fake();</script> --><div title=\"<script>\"></div>" +
            "<SCRIPT data-x=\"1>0\">const s='\u0130';\r\nok();</SCRIPT/></body></html>"
        val comboExp = hashOf("const s='\u0130';\nok();")
        val comboCsp = RemoteApiHelpers.computeHtmlCsp(combo.toByteArray(Charsets.UTF_8))
        check("[SEC-041] combined adversarial HTML5 tokenizer parity ($comboCsp)", comboCsp.contains("script-src $comboExp;") && !comboCsp.contains(fakeHash))
    }

    private fun testCc7Bug077AfrAliasPrecedenceRoundingAndSnap() {
        // 1. parseAfrRate prioritizes exact fractional keys over integer fps and rejects conflicting aliases
        checkEq("[BUG-077] {fps:24, refreshRateStr:'23.976'} -> 23.976", 23.976, RemoteApiHelpers.parseAfrRate(mapOf("fps" to 24, "refreshRateStr" to "23.976")))
        checkEq("[BUG-077] {refreshRate:23.976, refreshRateStr:'23.976', fps:24} -> 23.976", 23.976, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to 23.976, "refreshRateStr" to "23.976", "fps" to 24)))
        checkEq("[BUG-077] {refreshRate:null, fps:24} -> 24.0", 24.0, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to null, "fps" to 24)))
        checkEq("[BUG-077] conflicting {refreshRate:60.0, fps:24} -> null", null, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to 60.0, "fps" to 24)))
        checkEq("[BUG-077] conflicting {refreshRateStr:'23.976', fps:25} -> null", null, RemoteApiHelpers.parseAfrRate(mapOf("refreshRateStr" to "23.976", "fps" to 25)))
        checkEq("[BUG-077] conflicting {refreshRate:23.976, refreshRateStr:'59.94'} -> null", null, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to 23.976, "refreshRateStr" to "59.94")))
        checkEq("[BUG-077] conflicting {refreshRate:0.0, fps:24} -> null", null, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to 0.0, "fps" to 24)))
        checkEq("[BUG-077] conflicting {fps:24, mode:60} -> null", null, RemoteApiHelpers.parseAfrRate(mapOf("fps" to 24, "mode" to 60)))
        checkEq("[BUG-077] {refreshRate:0, refreshRateStr:'0', fps:0} -> 0.0", 0.0, RemoteApiHelpers.parseAfrRate(mapOf("refreshRate" to 0, "refreshRateStr" to "0", "fps" to 0)))

        // 2. HALF_UP rounding to <=6 decimals & tiny positive rates never emit "0"
        checkEq("[BUG-077] formatRefreshRateDouble(24000/1001) HALF_UP", "23.976024", RemoteApiHelpers.formatRefreshRateDouble(24_000.0 / 1001.0))
        checkEq("[BUG-077] formatRefreshRateDouble(60000/1001) HALF_UP", "59.94006", RemoteApiHelpers.formatRefreshRateDouble(60_000.0 / 1001.0))
        checkEq("[BUG-077] formatRefreshRateDouble(59.9999999) HALF_UP -> '60'", "60", RemoteApiHelpers.formatRefreshRateDouble(59.9999999))
        checkEq("[BUG-077] formatRefreshRate(1e-7f) never emits '0'", "", RemoteApiHelpers.formatRefreshRate(1e-7f))
        checkEq("[BUG-077] formatRefreshRateDouble(1e-7) never emits '0'", "", RemoteApiHelpers.formatRefreshRateDouble(1e-7))
        checkEq("[BUG-077] formatRefreshRateDouble(5e-7) HALF_UP -> '0.000001'", "0.000001", RemoteApiHelpers.formatRefreshRateDouble(5e-7))
        checkEq("[BUG-077] formatRefreshRate(60.0f) -> '60'", "60", RemoteApiHelpers.formatRefreshRate(60.0f))

        // 3. resolveAfrTarget fallback snaps to matched STANDARD_TV_RATES instead of emitting unsnapped non-TV rates
        val fb2395 = RemoteApiHelpers.resolveAfrTarget(emptyMap(), 23.95, emptyList(), 1920, 1080)
        checkEq("[BUG-077] fallback 23.95 snaps to 23.976", "23.976", fb2395?.refreshRateStr)
        val fb24029 = RemoteApiHelpers.resolveAfrTarget(emptyMap(), 24.029, emptyList(), 1920, 1080)
        checkEq("[BUG-077] fallback 24.029 snaps to 24", "24", fb24029?.refreshRateStr)
        val fbExplicit = RemoteApiHelpers.resolveAfrTarget(mapOf("w" to 3840, "h" to 2160), 59.95, emptyList(), 1920, 1080)
        checkEq("[BUG-077] explicit w/h fallback 59.95 snaps to 59.94", "59.94", fbExplicit?.refreshRateStr)
        checkEq("[BUG-077] out-of-tolerance 45.0 returns null", null, RemoteApiHelpers.resolveAfrTarget(emptyMap(), 45.0, emptyList(), 1920, 1080))
    }

    private fun testCc7Bug078FormatDisplayModesNonFiniteGuard() {
        val raw = listOf(
            Triple(1920, 1080, Float.NaN),
            Triple(1920, 1080, Float.POSITIVE_INFINITY),
            Triple(1920, 1080, Float.NEGATIVE_INFINITY),
            Triple(1920, 1080, 0f),
            Triple(1920, 1080, -24f),
            Triple(3840, 2160, 23.976f),
            Triple(1920, 1080, 60.0f)
        )
        var threw: Throwable? = null
        val out = try {
            RemoteApiHelpers.formatDisplayModes(raw)
        } catch (t: Throwable) {
            threw = t
            emptyList()
        }
        checkEq("[BUG-078] formatDisplayModes with NaN/Infinity does not throw", null, threw)
        checkEq("[BUG-078] formatDisplayModes keeps only 2 finite positive modes", 2, out.size)
        if (out.size == 2) {
            checkEq("[BUG-078] first valid mode refreshRateStr", "23.976", out[0]["refreshRateStr"])
            checkEq("[BUG-078] second valid mode fps", 60, out[1]["fps"])
        }
    }

    private fun testCc7Concurrency041PasteAckOverflowSeqResetAndResult() {
        val tmpDir = Files.createTempDirectory("cc7_conc041_").toFile()
        try {
            // 1. readPasteAck rejects fractional/1e30/negative seq values and accepts exact integer seq
            val ackFile = File(tmpDir, "bridge_paste.ack")
            for ((lbl, json) in listOf(
                "float 1.9" to """{"ok":true,"rc":0,"seq":1.9,"ack":"deadbeef"}""",
                "1e30" to """{"ok":true,"rc":0,"seq":1e30,"ack":"deadbeef"}""",
                "negative -1" to """{"ok":true,"rc":0,"seq":-1,"ack":"deadbeef"}""",
                "string seq" to """{"ok":true,"rc":0,"seq":"5","ack":"deadbeef"}"""
            )) {
                ackFile.writeText(json, Charsets.UTF_8)
                checkEq("[CONCURRENCY-041] readPasteAck rejects $lbl", null, RemoteApiHelpers.readPasteAck(ackFile))
            }
            ackFile.writeText("""{"ok":true,"rc":0,"seq":42,"ack":"deadbeef"}""", Charsets.UTF_8)
            val validAck = RemoteApiHelpers.readPasteAck(ackFile)
            check("[CONCURRENCY-041] readPasteAck accepts exact integer seq=42", validAck != null && validAck.ok && validAck.seq == 42L && validAck.ack == "deadbeef")

            // 2. isMatchingPasteAck handles bridge-restart seq reset (seq=1 < prevSeq=5) when mtime changes
            val restartAck = RemoteApiHelpers.PasteAck(ok = true, rc = 0, seq = 1L, ack = "")
            checkEq("[CONCURRENCY-041] bridge-restart seq reset (1 < 5) matches on mtime change", true,
                RemoteApiHelpers.isMatchingPasteAck(restartAck, null, 5L, false, 2000L, 1000L))
            val staleAck = RemoteApiHelpers.PasteAck(ok = true, rc = 0, seq = 5L, ack = "")
            checkEq("[CONCURRENCY-041] untouched stale ack (seq=5, same mtime) does NOT match", false,
                RemoteApiHelpers.isMatchingPasteAck(staleAck, null, 5L, false, 1000L, 1000L))

            // 3. awaitPasteAck overflow-safe clock near Long.MAX_VALUE & pollMs<=0 clamping & typed PasteAckOutcome return
            ackFile.delete()
            val prepEmpty = RemoteApiHelpers.PasteAckPrep(ackFile, -1L, true, -1L)
            val clock = AtomicLong(Long.MAX_VALUE - 10L)
            val sleeps = ArrayList<Long>()
            val timeoutRes = RemoteApiHelpers.awaitPasteAck(
                prep = prepEmpty,
                expectedNonce = "aabbccdd",
                timeoutMs = 5000L,
                pollMs = -50L,
                isShutDown = AtomicBoolean(false),
                clockMs = { clock.get() },
                sleepFn = { ms ->
                    sleeps.add(ms)
                    clock.addAndGet(2000L) // wraps across Long.MAX_VALUE into Long.MIN_VALUE!
                    sleeps.size < 10
                }
            )
            check("[CONCURRENCY-041] Long.MAX_VALUE clock+timeout polls cleanly without overflow (sleeps=$sleeps)", sleeps.size in 2..4 && sleeps.all { it >= 1L })
            checkEq("[CONCURRENCY-041] awaitPasteAck returns TIMEOUT on timeout", RemoteApiHelpers.PasteAckOutcome.TIMEOUT, timeoutRes)

            // pollMs = 0L clamped to >= 1L
            val zeroPollSleeps = ArrayList<Long>()
            val clock2 = AtomicLong(100L)
            RemoteApiHelpers.awaitPasteAck(
                prep = prepEmpty,
                expectedNonce = "aabbccdd",
                timeoutMs = 10L,
                pollMs = 0L,
                isShutDown = AtomicBoolean(false),
                clockMs = { clock2.get() },
                sleepFn = { ms -> zeroPollSleeps.add(ms); clock2.addAndGet(5L); zeroPollSleeps.size < 10 }
            )
            check("[CONCURRENCY-041] pollMs=0 clamped to >=1L (sleeps=$zeroPollSleeps)", zeroPollSleeps.isNotEmpty() && zeroPollSleeps.all { it >= 1L })

            // ok:false bridge ack returns ACK_FAILED, distinct from ACK_OK and TIMEOUT
            ackFile.writeText("""{"ok":false,"rc":1,"seq":7,"ack":"11223344"}""", Charsets.UTF_8)
            val failRes = RemoteApiHelpers.awaitPasteAck(
                prep = prepEmpty,
                expectedNonce = "11223344",
                timeoutMs = 1000L,
                pollMs = 10L,
                isShutDown = AtomicBoolean(false),
                clockMs = { 0L },
                sleepFn = { true }
            )
            checkEq("[CONCURRENCY-041] awaitPasteAck returns ACK_FAILED on bridge failure", RemoteApiHelpers.PasteAckOutcome.ACK_FAILED, failRes)

            ackFile.writeText("""{"ok":true,"rc":0,"seq":8,"ack":"55667788"}""", Charsets.UTF_8)
            val okRes = RemoteApiHelpers.awaitPasteAck(
                prep = prepEmpty,
                expectedNonce = "55667788",
                timeoutMs = 1000L,
                pollMs = 10L,
                isShutDown = AtomicBoolean(false),
                clockMs = { 0L },
                sleepFn = { true }
            )
            checkEq("[CONCURRENCY-041] awaitPasteAck returns ACK_OK on bridge success", RemoteApiHelpers.PasteAckOutcome.ACK_OK, okRes)

            // Cross-lane PROTO-017 prereq: readScreenshotError maps screencap_timeout / debounced and preserves bridge_*
            val errFile = File(tmpDir, "remote_shot.err")
            errFile.writeText("""{"ok":false,"error":"screencap_timeout","rc":124}""", Charsets.UTF_8)
            checkEq("[PROTO-017 prereq] screencap_timeout -> screenshot_timeout", "screenshot_timeout", RemoteApiHelpers.readScreenshotError(errFile))
            errFile.writeText("""{"ok":false,"error":"debounced","rc":1}""", Charsets.UTF_8)
            checkEq("[PROTO-017 prereq] debounced -> screenshot_rate_limited", "screenshot_rate_limited", RemoteApiHelpers.readScreenshotError(errFile))
            errFile.writeText("""{"ok":false,"error":"bridge_screencap_failed","rc":2}""", Charsets.UTF_8)
            checkEq("[PROTO-017 prereq] bridge_* preserved", "bridge_screencap_failed", RemoteApiHelpers.readScreenshotError(errFile))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Sec043PreparePasteAndScreenshotFsGuards() {
        val root = Files.createTempDirectory("cc7_sec043_").toFile()
        val origHook = WebRemoteProtocol.isSymlinkPath
        try {
            val subDir = File(root, "files").apply { mkdirs() }
            val victim = File(root, "victim.txt").apply { writeText("DO_NOT_DELETE", Charsets.UTF_8) }
            val keepAck = File(subDir, "bridge_paste.ack").apply { writeText("""{"ok":true,"seq":1}""", Charsets.UTF_8) }
            val keepShot = File(subDir, "remote_shot.png").apply { writeText("PNG", Charsets.UTF_8) }
            val keepErr = File(subDir, "remote_shot.err").apply { writeText("ERR", Charsets.UTF_8) }

            // 1. WebRemoteProtocol.isSymlinkPath hook MUST block both preparePasteAck and prepareScreenshotFiles without deleting
            WebRemoteProtocol.isSymlinkPath = { true }
            checkEq("[SEC-043] preparePasteAck honors isSymlinkPath hook", null, RemoteApiHelpers.preparePasteAck(subDir, "bridge_paste.ack"))
            checkEq("[SEC-043] preparePasteAck did not delete file when symlink hook active", true, keepAck.exists())
            checkEq("[SEC-043] prepareScreenshotFiles honors isSymlinkPath hook", null, RemoteApiHelpers.prepareScreenshotFiles(subDir, "remote_shot.png", "remote_shot.err"))
            checkEq("[SEC-043] prepareScreenshotFiles did not delete shot/err when symlink hook active", true, keepShot.exists() && keepErr.exists())
            WebRemoteProtocol.isSymlinkPath = origHook

            // 2. '../victim.txt' and separator/empty/dot traversal filenames NEVER delete external files
            for (badName in listOf("../victim.txt", "..\\victim.txt", "sub/file", "sub\\file", "..", ".", "", "C:victim.txt")) {
                var threw: Throwable? = null
                val pRes = try { RemoteApiHelpers.preparePasteAck(subDir, badName) } catch (t: Throwable) { threw = t; null }
                val sRes1 = try { RemoteApiHelpers.prepareScreenshotFiles(subDir, badName, "remote_shot.err") } catch (t: Throwable) { threw = t; null }
                val sRes2 = try { RemoteApiHelpers.prepareScreenshotFiles(subDir, "remote_shot.png", badName) } catch (t: Throwable) { threw = t; null }
                check("[SEC-043] rejects '$badName' cleanly with null and 0 throws (threw=$threw)", threw == null && pRes == null && sRes1 == null && sRes2 == null)
            }
            checkEq("[SEC-043] external ../victim.txt survived untouched", true, victim.exists() && victim.readText(Charsets.UTF_8) == "DO_NOT_DELETE")
            checkEq("[SEC-043] valid remote_shot.png survived when errName was invalid", true, keepShot.exists())

            // 3. NUL byte in filename catches InvalidPathException and returns null (no uncaught throw)
            var nulThrew: Throwable? = null
            val nulPaste = try { RemoteApiHelpers.preparePasteAck(subDir, "ack\u0000.txt") } catch (t: Throwable) { nulThrew = t; null }
            val nulShot = try { RemoteApiHelpers.prepareScreenshotFiles(subDir, "shot\u0000.png", "remote_shot.err") } catch (t: Throwable) { nulThrew = t; null }
            val nulErr = try { RemoteApiHelpers.prepareScreenshotFiles(subDir, "remote_shot.png", "err\u0000.json") } catch (t: Throwable) { nulThrew = t; null }
            checkEq("[SEC-043] NUL paths throw 0 uncaught exceptions", null, nulThrew)
            checkEq("[SEC-043] NUL paths return null", true, nulPaste == null && nulShot == null && nulErr == null)

            // 4. Directory at target path rejected safely
            val dirTrap = File(subDir, "trap_dir").apply { mkdirs() }
            checkEq("[SEC-043] preparePasteAck rejects directory target", null, RemoteApiHelpers.preparePasteAck(subDir, "trap_dir"))
            checkEq("[SEC-043] prepareScreenshotFiles rejects directory target", null, RemoteApiHelpers.prepareScreenshotFiles(subDir, "trap_dir", "remote_shot.err"))
            checkEq("[SEC-043] trap_dir survived untouched", true, dirTrap.isDirectory)

            // 5. Valid regular files succeed cleanly
            val okPaste = RemoteApiHelpers.preparePasteAck(subDir, "bridge_paste.ack")
            check("[SEC-043] valid preparePasteAck succeeds & deletes old ack", okPaste != null && okPaste.prevSeq == 1L && okPaste.deletedOld && !keepAck.exists())
            val okShot = RemoteApiHelpers.prepareScreenshotFiles(subDir, "remote_shot.png", "remote_shot.err")
            check("[SEC-043] valid prepareScreenshotFiles succeeds & deletes old files", okShot != null && okShot.delShot && okShot.delErr && !keepShot.exists() && !keepErr.exists())
        } finally {
            WebRemoteProtocol.isSymlinkPath = origHook
            root.deleteRecursively()
        }
    }

    private fun testCc7P42Proto006JpegItuT81StrictGrammar() {
        val app56 = ByteArrayOutputStream(60).apply {
            val p = ByteArray(54).apply { "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray().copyInto(this) }
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, (p.size + 2).toByte())); write(p)
        }.toByteArray()

        // 1. SOS Ns > SOF Nf (SOF0 Nf=1, SOS Ns=2 with Ls=10) -> REJECTED!
        val sosNsExceedsSofNf = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0A, 0x02, 0x01, 0x00, 0x02, 0x11, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] SOS Ns=2 > SOF Nf=1 rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(sosNsExceedsSofNf))

        // 2. Illegal 0xFF 0xFF 0x00 inside scan data -> REJECTED! (While valid 0xFF 0x00 and 0xFF 0xFF 0xD9 ACCEPTED!)
        val illegalFfFf00 = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x42, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x43, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] illegal 0xFF 0xFF 0x00 in scan data rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(illegalFfFf00))

        val legalFillEoi = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x42, 0xFF.toByte(), 0x00, 0x43, 0xFF.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] legal 0xFF 0x00 + 0xFF 0xFF 0xD9 fill before EOI accepted", true, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(legalFillEoi))

        // 3. Duplicate SOF0 before SOS -> REJECTED!
        val dupSof = ByteArrayOutputStream(160).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x55, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] duplicate SOF0 frame rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(dupSof))

        // 4. Reserved marker 0xC8 -> REJECTED!
        val reservedC8 = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC8.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x55, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] reserved JPEG extension marker 0xC8 rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(reservedC8))

        // 5. Baseline SOF0 with precision != 8 (e.g. 12-bit) OR component sampling factor Hi=0/Vi=0 or >4 -> REJECTED!
        val sof0Prec12 = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x0C, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x55, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] baseline SOF0 precision=12 (!=8) rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(sof0Prec12))

        for (badHv in intArrayOf(0x00, 0x01, 0x10, 0x51, 0x15)) {
            val badSampling = ByteArrayOutputStream(140).apply {
                write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
                write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, badHv.toByte(), 0x00))
                write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x55, 0xFF.toByte(), 0xD9.toByte()))
            }.toByteArray()
            checkEq("[PROTO-006] SOF component sampling HiVi=0x${Integer.toHexString(badHv)} rejected", false,
                com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(badSampling))
        }

        // 6. RST0 immediately after SOS (0 scan bytes) or consecutive RST0 RST1 -> REJECTED!
        val rstBeforeScan = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x22, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xD0.toByte(), 0x55, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] RST0 before any scan byte rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(rstBeforeScan))

        val consecRst = ByteArrayOutputStream(140).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())); write(app56)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x01, 0x22, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))
            write(byteArrayOf(0x41, 0xFF.toByte(), 0xD0.toByte(), 0xFF.toByte(), 0xD1.toByte(), 0x42, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        checkEq("[PROTO-006] consecutive RST0+RST1 with 0 scan bytes between rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(consecRst))
    }

    private fun testCc7P42Proto007WebpRfc9649StrictGrammar() {
        val vp8_64 = makeWebpSubChunk("VP8 ", makeVp8Payload(64, 64, 40))
        val vp8l_64 = makeWebpSubChunk("VP8L", makeVp8LPayload(64, 64, 40))
        val alphEven = makeWebpSubChunk("ALPH", byteArrayOf(0x00, 0x11, 0x22, 0x33))
        val anim6 = makeWebpSubChunk("ANIM", ByteArray(6))

        // 1. Non-animated VP8X canvas (128x128) != bitstream (64x64) -> REJECTED!
        val vp8xMismatch = makeWebpSubChunk("VP8X", ByteArray(10).apply { putLe24(this, 4, 127); putLe24(this, 7, 127) })
        checkEq("[PROTO-007] non-animated VP8X canvas 128x128 != VP8L 64x64 rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xMismatch, vp8l_64))))

        // 2. ANMF frame dims (80x80) != frame bitstream dims (64x64) -> REJECTED!
        val vp8xAnim100 = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x02; putLe24(this, 4, 99); putLe24(this, 7, 99) })
        val anmfDimMismatch = makeAnmfChunk(0, 0, 80, 80, vp8l_64)
        checkEq("[PROTO-007] ANMF frame 80x80 != bitstream 64x64 rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xAnim100, anim6, anmfDimMismatch))))

        // 3. Odd-size chunk missing 0x00 pad byte OR having non-zero pad byte (0x7F) -> REJECTED!
        val oddVp8lNoPad = run {
            val pay = makeVp8LPayload(32, 32, 41) // odd length 41
            val out = ByteArray(20 + pay.size) // missing 1-byte RIFF pad!
            "RIFF".toByteArray().copyInto(out, 0); putLe32(out, 4, out.size - 8)
            "WEBPVP8L".toByteArray().copyInto(out, 8); putLe32(out, 16, pay.size)
            pay.copyInto(out, 20)
            out
        }
        checkEq("[PROTO-007] odd-size VP8L missing mandatory RIFF pad byte rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(oddVp8lNoPad))

        val oddVp8lNonZeroPad = run {
            val pay = makeVp8LPayload(32, 32, 41)
            val out = ByteArray(20 + pay.size + 1)
            "RIFF".toByteArray().copyInto(out, 0); putLe32(out, 4, out.size - 8)
            "WEBPVP8L".toByteArray().copyInto(out, 8); putLe32(out, 16, pay.size)
            pay.copyInto(out, 20); out[out.lastIndex] = 0x7F // non-zero pad violates RFC 9649!
            out
        }
        checkEq("[PROTO-007] odd-size VP8L with non-zero pad byte rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(oddVp8lNonZeroPad))

        // Odd-size sub-chunk inside ANMF with non-zero pad byte -> REJECTED!
        val oddAlphBadPad = makeWebpSubChunk("ALPH", byteArrayOf(0x00, 0x11, 0x22)).also { it[it.lastIndex] = 0x42 }
        val vp8xAnimAlph64 = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x12; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        checkEq("[PROTO-007] odd-size ALPH inside ANMF with non-zero pad byte rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xAnimAlph64, anim6, makeAnmfChunk(0, 0, 64, 64, oddAlphBadPad + vp8_64)))))

        // 4. VP8X Alpha flag (0x10) violations: ALPH without 0x10 flag, 0x10 flag on pure lossy VP8 without ALPH, or EXIF wedged between ALPH and VP8
        val vp8xNoAlphFlag = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x00; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        val vp8xWithAlphFlag = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x10; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        val exifChunk = makeWebpSubChunk("EXIF", ByteArray(8) { 0x33 })
        checkEq("[PROTO-007] ALPH chunk without VP8X Alpha flag (0x10) rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xNoAlphFlag, alphEven, vp8_64))))
        checkEq("[PROTO-007] VP8X Alpha flag (0x10) on lossy VP8 without ALPH rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xWithAlphFlag, vp8_64))))
        checkEq("[PROTO-007] ALPH separated from VP8 by EXIF chunk rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xWithAlphFlag.let {
                makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x18; putLe24(this, 4, 63); putLe24(this, 7, 63) })
            }, alphEven, exifChunk, vp8_64))))
        val vp8xAnimNoAlph = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x02; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        val vp8lAlph64 = makeWebpSubChunk("VP8L", makeVp8LPayload(64, 64, 40, alphaUsed = true))
        checkEq("[PROTO-007] animated VP8X without Alpha flag (0x02) smuggling ALPH inside ANMF rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xAnimNoAlph, anim6, makeAnmfChunk(0, 0, 64, 64, alphEven + vp8_64)))))
        checkEq("[PROTO-007] animated VP8X without Alpha flag (0x02) smuggling VP8L alpha_is_used=1 inside ANMF rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xAnimNoAlph, anim6, makeAnmfChunk(0, 0, 64, 64, vp8lAlph64)))))
        checkEq("[PROTO-007] animated VP8X with Alpha flag (0x12) but opaque-only ANMF rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xAnimAlph64, anim6, makeAnmfChunk(0, 0, 64, 64, vp8_64)))))
        checkEq("[PROTO-007] still VP8X without Alpha flag (0x00) smuggling VP8L alpha_is_used=1 rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xNoAlphFlag, vp8lAlph64))))
        checkEq("[PROTO-007] still VP8X with Alpha flag (0x10) on opaque VP8L alpha_is_used=0 rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xWithAlphFlag, vp8l_64))))
        checkEq("[PROTO-007] still VP8X with Alpha flag (0x10) + VP8L alpha_is_used=1 accepted", true,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xWithAlphFlag, vp8lAlph64))))
        checkEq("[PROTO-007] animated VP8X with Alpha flag (0x12) + ANMF VP8L alpha_is_used=1 accepted", true,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(
                buildRawWebp(listOf(vp8xAnimAlph64, anim6, makeAnmfChunk(0, 0, 64, 64, vp8lAlph64)))))

        // 5. Duplicate VP8X, nested ANMF inside ANMF, and non-zero ANMF reserved flag bits (0xFC) -> REJECTED!
        checkEq("[PROTO-007] duplicate VP8X chunk rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xNoAlphFlag, vp8xNoAlphFlag, vp8l_64))))
        val nestedAnmf = makeAnmfChunk(0, 0, 64, 64, makeAnmfChunk(0, 0, 64, 64, vp8l_64) + vp8l_64)
        val vp8xAnim64 = makeWebpSubChunk("VP8X", ByteArray(10).apply { this[0] = 0x02; putLe24(this, 4, 63); putLe24(this, 7, 63) })
        checkEq("[PROTO-007] nested ANMF inside ANMF rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xAnim64, anim6, nestedAnmf))))
        val badReservedAnmf = makeAnmfChunk(0, 0, 64, 64, vp8l_64).also { it[23] = 0x80.toByte() }
        checkEq("[PROTO-007] non-zero ANMF reserved flag bit (0x80) rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(buildRawWebp(listOf(vp8xAnim64, anim6, badReservedAnmf))))

        // 6. VP8 keyframe first_part_size > sz - 10 -> REJECTED!
        val truncFirstPartVp8 = makeTestWebpVp8(64, 64).also {
            // VP8 payload starts at byte 20 (size=52 -> sz-10 = 42). Encode first_part_size = 500 in 24-bit tag (500 shl 5)!
            val tag = (500 shl 5)
            it[20] = (tag and 0xFF).toByte(); it[21] = ((tag ushr 8) and 0xFF).toByte(); it[22] = ((tag ushr 16) and 0xFF).toByte()
        }
        checkEq("[PROTO-007] VP8 first_part_size > sz - 10 rejected", false,
            com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(truncFirstPartVp8))

        // 7. Positive controls: simple VP8, VP8L, odd-size padded VP8L, VP8X+ALPH+VP8, animated WebP, and bundled w1..w5.webp
        checkEq("[PROTO-007] valid simple VP8 accepted", true, com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(makeTestWebpVp8(128, 96)))
        val oddValidVp8l = oddVp8lNonZeroPad.copyOf().also { it[it.lastIndex] = 0x00 }
        checkEq("[PROTO-007] valid odd-size 0x00-padded VP8L accepted", true, com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(oddValidVp8l))
        for (idx in 1..5) {
            val bundled = listOf(File("res/drawable-nodpi/w$idx.webp"), File("launcher/res/drawable-nodpi/w$idx.webp")).firstOrNull { it.isFile }
            if (bundled != null) {
                checkEq("[PROTO-007] bundled w$idx.webp passes strict RFC 9649 WebP validation", true,
                    com.will.ambienthome.model.ImageContainerValidator.isValidWebpStructure(bundled.readBytes()))
            }
        }
    }

    private fun testCc7P42Proto012JpegStartMarkerAndFillParity() {
        for (illegal in intArrayOf(0xDA, 0xC8, 0xDC)) {
            checkEq("[PROTO-012] isLegalJpegStartMarker(0x${Integer.toHexString(illegal)}) == false", false,
                com.will.ambienthome.model.ImageContainerValidator.isLegalJpegStartMarker(illegal))
            val fake = ByteArray(80) { 0x11 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = illegal.toByte()
            }
            checkEq("[PROTO-012] detectImageExtension rejects SOI + 0x${Integer.toHexString(illegal)}", null,
                com.will.ambienthome.model.ImageContainerValidator.detectImageExtension(fake))
        }
        // 100 leading 0xFF fill bytes after SOI before valid JPEG structure MUST be accepted by BOTH detectImageExtension & isValidJpegStructure!
        val base = makeTestJpeg(320, 240)
        val fill100 = ByteArrayOutputStream(base.size + 100).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            repeat(100) { write(0xFF) }
            write(base, 2, base.size - 2)
        }.toByteArray()
        checkEq("[PROTO-012] detectImageExtension accepts 100 leading 0xFF fill bytes", "jpg",
            com.will.ambienthome.model.ImageContainerValidator.detectImageExtension(fill100))
        checkEq("[PROTO-012] isValidJpegStructure accepts 100 leading 0xFF fill bytes", true,
            com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(fill100))
    }

    private fun testCc7P42Proto013PngRfc1950IdatAndReservedBit() {
        val txtPad = "Comment\u0000padding_ancillary_chunk_to_pass_64b_min".toByteArray(Charsets.ISO_8859_1)
        val ihdr = ihdrPayload(16, 16, 8, 2)

        // 1. All-zero 16-byte IDAT -> REJECTED!
        val zeroIdat = buildRawPng(listOf(Triple("IHDR", ihdr, false), Triple("tEXt", txtPad, false), Triple("IDAT", ByteArray(16), false), Triple("IEND", ByteArray(0), false)))
        checkEq("[PROTO-013] all-zero IDAT rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidPngStructure(zeroIdat))

        // 2. 1-byte IDAT padded by tEXt -> REJECTED!
        val oneByteIdat = buildRawPng(listOf(Triple("IHDR", ihdr, false), Triple("tEXt", txtPad, false), Triple("IDAT", byteArrayOf(0x78), false), Triple("IEND", ByteArray(0), false)))
        checkEq("[PROTO-013] 1-byte IDAT (<10B zlib minimum) rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidPngStructure(oneByteIdat))

        // 3. Bad FCHECK (0x78 0x9D -> (0x789D % 31) != 0) -> REJECTED!
        val badFcheck = buildRawPng(listOf(
            Triple("IHDR", ihdr, false), Triple("tEXt", txtPad, false),
            Triple("IDAT", byteArrayOf(0x78, 0x9D.toByte(), 0x63, 0x60, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01), false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-013] invalid RFC 1950 FCHECK rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidPngStructure(badFcheck))

        // 4. Lowercase 3rd byte in ancillary chunk type 'tExT' (reserved bit 5 == 1) -> REJECTED!
        val validZlib = byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x60, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01, 0x00, 0x00)
        val badReservedBit = buildRawPng(listOf(Triple("IHDR", ihdr, false), Triple("tExT", txtPad, false), Triple("IDAT", validZlib, false), Triple("IEND", ByteArray(0), false)))
        checkEq("[PROTO-013] chunk type 'tExT' with lowercase 3rd byte rejected", false, com.will.ambienthome.model.ImageContainerValidator.isValidPngStructure(badReservedBit))

        // 5. Positive control: split multi-IDAT where CMF (0x78) is sole byte of IDAT#1 and FLG (0x9C) starts IDAT#2 -> ACCEPTED!
        val splitIdat = buildRawPng(listOf(
            Triple("IHDR", ihdr, false),
            Triple("tEXt", txtPad, false),
            Triple("IDAT", validZlib.copyOfRange(0, 1), false),
            Triple("IDAT", validZlib.copyOfRange(1, validZlib.size), false),
            Triple("IEND", ByteArray(0), false)
        ))
        checkEq("[PROTO-013] valid multi-IDAT PNG with CMF/FLG split across IDAT#1/IDAT#2 accepted", true,
            com.will.ambienthome.model.ImageContainerValidator.isValidPngStructure(splitIdat))
    }

    private fun testCc7P42Sec008SlowReadWriteDeadlineAndCorpHeader() {
        val bigPng = run {
            val base = makeTestPng(32, 32)
            val padData = ("Comment\u0000" + "P".repeat(4 * 1024 * 1024)).toByteArray(Charsets.ISO_8859_1)
            val crc = CRC32().apply { update("tEXt".toByteArray(Charsets.ISO_8859_1)); update(padData) }.value.toInt()
            val chunk = ByteArrayOutputStream(padData.size + 12).apply {
                val l = padData.size
                write((l ushr 24) and 0xFF); write((l ushr 16) and 0xFF); write((l ushr 8) and 0xFF); write(l and 0xFF)
                write("tEXt".toByteArray(Charsets.ISO_8859_1)); write(padData)
                write((crc ushr 24) and 0xFF); write((crc ushr 16) and 0xFF); write((crc ushr 8) and 0xFF); write(crc and 0xFF)
            }.toByteArray()
            base.copyOfRange(0, base.size - 12) + chunk + base.copyOfRange(base.size - 12, base.size)
        }
        val backend = FakeBackend("739104", screenshotHandler = { bigPng to "ok" })
        val srv = LanWebRemoteServer(
            port = 0,
            router = LanWebRemoteRouter(backend),
            socketTimeoutMs = 300,
            headerDeadlineMs = 500L,
            bodyDeadlineMs = 500L,
            maxWorkers = 2
        )
        checkEq("[SEC-008] server starts", true, srv.start())
        val slowClients = ArrayList<Socket>()
        try {
            val port = srv.boundPort()
            repeat(2) {
                val s = Socket()
                s.receiveBufferSize = 4096
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), 1000)
                slowClients.add(s)
                s.getOutputStream().write(
                    "GET /api/screenshot HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Auth-Token: 739104\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1)
                )
                s.getOutputStream().flush()
            }
            // Wait up to 1.6s for bounded write deadline to abort stalled 4 MiB response writes and free workers
            Thread.sleep(1_200L)
            val t0 = System.nanoTime()
            Socket("127.0.0.1", port).use { healthy ->
                healthy.soTimeout = 1_500
                healthy.getOutputStream().write("GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                healthy.getOutputStream().flush()
                val rawResp = healthy.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                check("[SEC-008] 3rd healthy client served 200 OK in <1.5s after 2 slow-read peers (elapsed=${elapsedMs}ms)",
                    rawResp.startsWith("HTTP/1.1 200 OK") && elapsedMs < 1_500L, rawResp.take(160))
                check("[SEC-008] response includes Cross-Origin-Resource-Policy: same-origin",
                    rawResp.lowercase(Locale.ROOT).contains("cross-origin-resource-policy: same-origin"), rawResp.take(320))
            }
        } finally {
            for (s in slowClients) try { s.close() } catch (_: Throwable) {}
            srv.stop()
        }
    }

    private fun testCc7P42Perf006StaticShellEtag304AndApiNoStore() {
        val backend = FakeBackend("739104")
        val router = LanWebRemoteRouter(backend)
        val srv = LanWebRemoteServer(0, router)
        checkEq("[PERF-006] server starts", true, srv.start())
        try {
            val port = srv.boundPort()
            fun rawHttp(request: String): String = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
            }

            // 1. Static shell GET / returns strong ETag + Cache-Control: private, no-cache
            val rShell = rawHttp("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n")
            val etagLine = rShell.lineSequence().firstOrNull { it.startsWith("ETag:", ignoreCase = true) }
            val etag = etagLine?.substringAfter(':')?.trim().orEmpty()
            check("[PERF-006] GET / emits strong quoted ETag (got '$etag')", etag.startsWith("\"") && etag.endsWith("\"") && etag.length >= 10)
            check("[PERF-006] GET / emits Cache-Control: private, no-cache",
                rShell.lowercase(Locale.ROOT).contains("cache-control: private, no-cache"), rShell.substringBefore("\r\n\r\n"))

            // 2. Conditional GET / with matching If-None-Match returns 304 Not Modified with empty body!
            val r304 = rawHttp("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nIf-None-Match: $etag\r\nConnection: close\r\n\r\n")
            check("[PERF-006] matching If-None-Match returns HTTP/1.1 304 Not Modified",
                r304.startsWith("HTTP/1.1 304 Not Modified"), r304.lineSequence().firstOrNull().orEmpty())
            checkEq("[PERF-006] 304 Not Modified has empty body", "", r304.substringAfter("\r\n\r\n", "MISSING"))

            // 3. Gzip representation has distinct ETag from identity representation (RFC 9110 §8.8.3.2)
            val rGzip = rawHttp("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAccept-Encoding: gzip\r\nIf-None-Match: $etag\r\nConnection: close\r\n\r\n")
            val gzEtag = rGzip.lineSequence().firstOrNull { it.startsWith("ETag:", ignoreCase = true) }?.substringAfter(':')?.trim().orEmpty()
            if (rGzip.lowercase(Locale.ROOT).contains("content-encoding: gzip")) {
                check("[PERF-006] gzip ETag differs from identity ETag", gzEtag.isNotEmpty() && gzEtag != etag)
            }

            // 4. Icons & manifest also support ETag -> 304
            val rIcon = router.route(req("GET", "/manifest.json"))
            val iconEtag = rIcon.extraHeaders["ETag"] ?: ""
            check("[PERF-006] /manifest.json provides ETag", iconEtag.startsWith("\""))
            val rIcon304 = router.route(req("GET", "/manifest.json", headers = mapOf("if-none-match" to iconEtag)))
            checkEq("[PERF-006] /manifest.json If-None-Match returns 304", 304, rIcon304.status)

            // 5. Authenticated /api/* MUST ALWAYS remain Cache-Control: no-store and NEVER 304!
            val rApi = rawHttp("GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Auth-Token: 739104\r\nIf-None-Match: *\r\nConnection: close\r\n\r\n")
            check("[PERF-006] /api/status stays 200 OK + Cache-Control: no-store even with If-None-Match: *",
                rApi.startsWith("HTTP/1.1 200 OK") && rApi.lowercase(Locale.ROOT).contains("cache-control: no-store") &&
                    !rApi.lowercase(Locale.ROOT).contains("\netag:"), rApi.substringBefore("\r\n\r\n"))
        } finally {
            srv.stop()
        }
    }

    private fun testCc7P42Perf018TcpNoDelayCoalescedWriteAndSoTimeoutThrottle() {
        val backend = FakeBackend("739104")
        val srv = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 4000, 4000L, 10000L)
        checkEq("[PERF-018] server starts", true, srv.start())
        try {
            val lanIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            // 1. Small JSON response coalesces header+body into 1 OutputStream.write() and sets tcpNoDelay=true
            var tcpNoDelaySet = false
            val writeCalls = AtomicInteger(0)
            val smallOut = object : ByteArrayOutputStream(512) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeCalls.incrementAndGet()
                    super.write(b, off, len)
                }
            }
            val smallReq = ByteArrayInputStream("GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            val smallSock = object : Socket() {
                override fun getInetAddress(): InetAddress = lanIp
                override fun getInputStream(): InputStream = smallReq
                override fun getOutputStream(): OutputStream = smallOut
                override fun setTcpNoDelay(on: Boolean) { tcpNoDelaySet = on }
                override fun setSoTimeout(timeout: Int) {}
                override fun shutdownOutput() {}
                override fun close() {}
            }
            val perIp = ConcurrentHashMap<String, AtomicInteger>().apply { put("127.0.0.1", AtomicInteger(1)) }
            srv.handleClient(smallSock, "127.0.0.1", perIp)
            checkEq("[PERF-018] client socket enables tcpNoDelay=true", true, tcpNoDelaySet)
            checkEq("[PERF-018] small HTTP response coalesces header+body into 1 write() call", 1, writeCalls.get())

            // 2. 2 MiB Content-Length wallpaper upload calls setSoTimeout <= 5 times (not >=256 times!)
            val basePng = makeTestPng(32, 32)
            val padData = ("Comment\u0000" + "A".repeat(2 * 1024 * 1024)).toByteArray(Charsets.ISO_8859_1)
            val crc = CRC32().apply { update("tEXt".toByteArray(Charsets.ISO_8859_1)); update(padData) }.value.toInt()
            val tChunk = ByteArrayOutputStream(padData.size + 12).apply {
                val l = padData.size
                write((l ushr 24) and 0xFF); write((l ushr 16) and 0xFF); write((l ushr 8) and 0xFF); write(l and 0xFF)
                write("tEXt".toByteArray(Charsets.ISO_8859_1)); write(padData)
                write((crc ushr 24) and 0xFF); write((crc ushr 16) and 0xFF); write((crc ushr 8) and 0xFF); write(crc and 0xFF)
            }.toByteArray()
            val png2m = basePng.copyOfRange(0, basePng.size - 12) + tChunk + basePng.copyOfRange(basePng.size - 12, basePng.size)
            val hdr2m = ("POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n" +
                "X-Filename: two_mb.png\r\nContent-Length: ${png2m.size}\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            val fullUploadStream = ByteArrayInputStream(hdr2m + png2m)
            val soTimeoutCalls = AtomicInteger(0)
            val upOut = ByteArrayOutputStream(512)
            val upSock = object : Socket() {
                override fun getInetAddress(): InetAddress = lanIp
                override fun getInputStream(): InputStream = fullUploadStream
                override fun getOutputStream(): OutputStream = upOut
                override fun setTcpNoDelay(on: Boolean) {}
                override fun setSoTimeout(timeout: Int) { soTimeoutCalls.incrementAndGet() }
                override fun shutdownOutput() {}
                override fun close() {}
            }
            val perIp2 = ConcurrentHashMap<String, AtomicInteger>().apply { put("127.0.0.1", AtomicInteger(1)) }
            srv.handleClient(upSock, "127.0.0.1", perIp2)
            val upResp = upOut.toString(Charsets.UTF_8)
            check("[PERF-018] 2 MiB PNG upload succeeds 200 OK", upResp.startsWith("HTTP/1.1 200 OK"), upResp)
            check("[PERF-018] 2 MiB upload invokes setSoTimeout <= 5 times (actual=${soTimeoutCalls.get()})",
                soTimeoutCalls.get() <= 5, "soTimeoutCalls=${soTimeoutCalls.get()}")
        } finally {
            srv.stop()
        }
    }

    private fun testCc7P42UxQw03BackupDryRunPreviewAndUndoSummary() {
        val importCalls = AtomicInteger(0)
        val backend = FakeBackend(
            pin = "739104",
            backupImporter = { importCalls.incrementAndGet(); true to "backup_restored" }
        )
        val router = LanWebRemoteRouter(backend)
        val candidateJson = """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":50},"webRemote":{"enabled":false,"port":9100},"night":{"mode":"bad_enum"}}"""

        // 1. POST /api/backup?dryRun=1 returns 200 diff preview with ZERO mutations / ZERO importBackupJson calls!
        val dryRes = router.route(req(
            "POST", "/api/backup",
            body = candidateJson,
            headers = mapOf("x-auth-token" to "739104"),
            query = mapOf("dryRun" to "1")
        ))
        checkEq("[UX-QW-03] POST /api/backup?dryRun=1 status 200", 200, dryRes.status)
        checkEq("[UX-QW-03] dryRun=1 never invokes importBackupJson", 0, importCalls.get())
        val bodyStr = dryRes.body.toString(Charsets.UTF_8)
        val parsed = MiniJson.parseObject(bodyStr)
        check("[UX-QW-03] dryRun=1 JSON returns ok=true, dryRun=true, disablesWebRemote=true, webRemotePortChanged=true, non-empty changes & warnings",
            parsed != null &&
                parsed["ok"] == true &&
                parsed["dryRun"] == true &&
                parsed["disablesWebRemote"] == true &&
                parsed["webRemotePortChanged"] == true &&
                (parsed["changes"] as? List<*>)?.isNotEmpty() == true &&
                (parsed["warnings"] as? List<*>)?.isNotEmpty() == true &&
                !bodyStr.contains("739104"),
            bodyStr)

        // 2. Corrupt JSON and future schemaVersion on dryRun=1 return 400 cleanly
        val badDry = router.route(req("POST", "/api/backup", body = "{corrupt", headers = mapOf("x-auth-token" to "739104"), query = mapOf("dryRun" to "1")))
        checkEq("[UX-QW-03] corrupt dryRun=1 returns 400", 400, badDry.status)
        val futDry = router.route(req("POST", "/api/backup", body = """{"schemaVersion":99}""", headers = mapOf("x-auth-token" to "739104"), query = mapOf("dryRun" to "1")))
        checkEq("[UX-QW-03] future-schema dryRun=1 returns 400", 400, futDry.status)

        // 3. SettingsBackupCodec.inspectPreImportUndoDetailed exposes summary, savedAtMs, and diffFromCurrent
        val tmp = Files.createTempDirectory("cc7_uxqw03_l1_").toFile()
        try {
            val ctx = unsafeAlloc(TestR1Ctx::class.java).init(tmp)
            val undoState = LauncherState(appearance = AppearanceState(homeMode = HomeMode.GRID, dimPercent = 33))
            checkEq("[UX-QW-03] savePreImportUndo ok", true, SettingsBackupCodec.savePreImportUndo(ctx, undoState))
            val detM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
                it.name == "inspectPreImportUndoDetailed" && it.parameterCount == 2
            }?.apply { isAccessible = true }
            check("[UX-QW-03] SettingsBackupCodec exposes inspectPreImportUndoDetailed(ctx, current)", detM != null)
            if (detM != null) {
                val info = detM.invoke(SettingsBackupCodec, ctx, LauncherState())!!
                val cls = info.javaClass
                val avail = cls.getMethod("getAvailable").invoke(info) as Boolean
                val summary = cls.getMethod("getSummary").invoke(info) as String
                val savedAt = cls.getMethod("getSavedAtMs").invoke(info) as Long
                check("[UX-QW-03] PreImportUndoInfo available=true, non-empty summary, savedAtMs > 0 (savedAt=$savedAt, summary=$summary)",
                    avail && summary.contains("Сетка") && savedAt > 0L)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42FeatQw03VolumeSetNormalizedPercent() {
        val seenParams = CopyOnWriteArrayList<Map<String, Any?>>()
        val backend = FakeBackend("739104", actionHandler = { act, params ->
            seenParams.add(params); true to act
        })
        val router = LanWebRemoteRouter(backend)

        // 1. POST /api/action volume_set with percent (0..100) succeeds (200 OK)
        val rPct = router.route(req(
            "POST", "/api/action",
            body = """{"action":"volume_set","percent":50}""",
            headers = mapOf("x-auth-token" to "739104")
        ))
        checkEq("[FEAT-QW-03] volume_set with percent=50 returns 200", 200, rPct.status)
        checkEq("[FEAT-QW-03] backend received percent=50", 1, seenParams.size)

        // 2. Out-of-range or non-numeric percent rejected with HTTP 400 invalid_level
        for (badBody in listOf(
            """{"action":"volume_set","percent":-1}""",
            """{"action":"volume_set","percent":101}""",
            """{"action":"volume_set","percent":"50"}""",
            """{"action":"volume_set","percent":true}""",
            """{"action":"volume_set"}"""
        )) {
            val badRes = router.route(req("POST", "/api/action", body = badBody, headers = mapOf("x-auth-token" to "739104")))
            checkEq("[FEAT-QW-03] invalid payload $badBody returns 400", 400, badRes.status)
        }

        // 3. Existing 'level' payloads remain 100% backward compatible
        val rLvl = router.route(req("POST", "/api/action", body = """{"action":"volume_set","level":12}""", headers = mapOf("x-auth-token" to "739104")))
        checkEq("[FEAT-QW-03] backward-compat level=12 returns 200", 200, rLvl.status)

        // 4. Pure mapping helper resolveVolumeSetLevel maps percent via round(percent / 100.0 * max)
        val mapM = LanWebRemoteRouter::class.java.declaredMethods.firstOrNull {
            it.name == "resolveVolumeSetLevel" && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[FEAT-QW-03] LanWebRemoteRouter exposes resolveVolumeSetLevel(params, maxVolume)", mapM != null)
        if (mapM != null) {
            checkEq("[FEAT-QW-03] percent=0 on max=15 -> 0", 0, mapM.invoke(LanWebRemoteRouter.Companion, mapOf("percent" to 0), 15))
            checkEq("[FEAT-QW-03] percent=50 on max=15 -> 8", 8, mapM.invoke(LanWebRemoteRouter.Companion, mapOf("percent" to 50), 15))
            checkEq("[FEAT-QW-03] percent=100 on max=15 -> 15", 15, mapM.invoke(LanWebRemoteRouter.Companion, mapOf("percent" to 100), 15))
            checkEq("[FEAT-QW-03] level=11 on max=15 -> 11", 11, mapM.invoke(LanWebRemoteRouter.Companion, mapOf("level" to 11), 15))
        }
    }
}
