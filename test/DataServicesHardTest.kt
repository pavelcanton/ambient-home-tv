package com.will.ambienthome.data

import android.media.AudioDeviceInfo
import android.media.session.PlaybackState
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.DailyWallpaperMeta
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WallpaperWeatherHelpers
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherForecastMeta
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WeatherTimeCodec
import com.will.ambienthome.model.WebRemoteConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.spi.FileSystemProvider
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Standalone harsh JVM test suite for MODULE 2 (data services), ZERO dependency on ui/ or R:
 * - SleepTimerController: stale alarm generation replay, early deadline rejection, remainingSeconds overflow,
 *   negative monotonic clock arming, 90m tick convergence, 8-thread race fuzz, consumePendingBlackout single-use
 * - WeatherClient: real localhost 302 redirect rejection (0 hits to trap, 0 Stub! crashes), extreme Double bounds,
 *   HH:MM/daily/geocoding sanitization + 20-item cap, 8-thread concurrent multi-city churn
 * - OnlineWallpaperProvider: Turkish locale safety, CTL/protocol-relative/empty-port/query-ext URL hardening,
 *   InputStream close tracking across all 4 paths, 8_000B ghost-file atomic replace, 15m vs 12h throttle logic,
 *   orphan .tmp pruning, concurrent surrogate-safe captions.json
 * - SystemStatusHelper: Turkish locale thermal/GPU safety, MemTotal=0 invariant, parseUptimeSec edges,
 *   thermal_zone0 battery-type filter, formatWifiActionResult 4-branch matrix
 * - MediaSessionBridge: exact ':'-token grant parsing, PLAYING+BUFFERING toggle parity, metadata sanitization
 * - AudioDeviceObserver & AppRepository: USB volumeId injection/fallback/label hygiene, BT types, orderVisible & fullBleed bounds
 */
object DataServicesHardTest {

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

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        val hex = dig.joinToString("") { "%02x".format(it) }
        println("TEST_FILE=$fileName TEST_FILE_SHA256=$hex")
    }

    /** Builds a structurally valid baseline JPEG (SOI + APP0 + SOF0 + SOS + scan + EOI + optional post-EOI padding). */
    private fun makeValidJpeg(
        totalSize: Int,
        postEoiPadding: ByteArray = ByteArray(0),
        includeEoi: Boolean = true,
        progressiveTwoScans: Boolean = false
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(maxOf(totalSize, 128))
        // SOI
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // APP0 JFIF (len=16)
        out.write(byteArrayOf(
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00
        ))
        // SOF0 (0xC0) or SOF2 progressive (0xC2): len=17 (8 + 3*3), 8-bit, 1080x1920, 3 comps
        val sofMarker = if (progressiveTwoScans) 0xC2.toByte() else 0xC0.toByte()
        out.write(byteArrayOf(
            0xFF.toByte(), sofMarker, 0x00, 0x11, 0x08,
            0x04, 0x38, 0x07, 0x80.toByte(), 0x03,
            0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01
        ))
        // SOS #1 (len=12)
        out.write(byteArrayOf(
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C, 0x03,
            0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00
        ))
        if (progressiveTwoScans) {
            // Scan #1 with byte-stuffed FF 00 and RST0 (FF D0), then DHT + SOS #2
            out.write(byteArrayOf(0x12, 0xFF.toByte(), 0x00, 0x34, 0xFF.toByte(), 0xD0.toByte(), 0x56))
            out.write(byteArrayOf(0xFF.toByte(), 0xC4.toByte(), 0x00, 0x04, 0x00, 0x01))
            out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x01, 0x3F, 0x00))
        }
        val tailNeed = (if (includeEoi) 2 else 0) + postEoiPadding.size
        val padScan = (totalSize - out.size() - tailNeed).coerceAtLeast(1)
        out.write(ByteArray(padScan) { 0x42 })
        if (includeEoi) out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        if (postEoiPadding.isNotEmpty()) out.write(postEoiPadding)
        return out.toByteArray()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (onlyId != null) {
            printTestFileSha256("DataServicesHardTest.kt")
            when (onlyId) {
                "BUG-071" -> testCc7Bug071OnlineWallpaperEndToEndBudget()
                "BUG-072" -> testCc7Bug072InterruptSafeCaptionsAndFallbackCacheHit()
                "BUG-073" -> testCc7Bug073DynamicWeatherDatesCityTzAndDst()
                "CONCURRENCY-034" -> testCc7Concurrency034SlowDripHeaderDeadlineWatchdog()
                "CONCURRENCY-035" -> testCc7Concurrency035InterruptDoesNotPoisonBackoff()
                "PERF-008" -> testCc7Perf008SlowHeadersStalledBodyStrictBudget()
                "PROTO-016" -> testCc7Proto016StructuralJpegAndListCachedHardening()
                "BUG-024" -> testCc7Bug024TypedForecastFreshVsStaleFallback()
                "QW-UI-06" -> testCc7QwUi06ManualWeatherErrorStatesPreserveCache()
                "CONCURRENCY-003" -> testCc7Concurrency003DeadlineQueueEofAndErrorDelivery()
                "CONCURRENCY-048" -> testCc7Concurrency048EarlyClosePumpLeakAndReadAfterClose()
                "CONCURRENCY-049" -> testCc7Concurrency049TrackingSslLateAndMultiSocketAndInterrupt()
                "BUG-092" -> testCc7Bug092WeatherTimeCodecPrecipMetaCacheAndDeadRtc()
                "BUG-093" -> testCc7Bug093OverflowZeroReadSpinAndStrictUtf8()
                "MATH-003" -> testCc7Math003SaturatingTimeoutLongBytesAndZeroReadCap()
                "MATH-004" -> testCc7Math004FloorToLocalHourDstGapAndLordHowe()
                "MATH-005" -> testCc7Math005StrictIso8601OffsetsSecondsAndGarbage()
                "MATH-006" -> testCc7Math006DstNoCascadeAndUnixtimeAlignment()
                "PROTO-024" -> testCc7Proto024StreamingJpegBoundsFillSosAndParity()
                "SEC-049" -> testCc7Sec049UrlPortsTrailingDotLengthAndDnsCase()
                "BUG-090" -> testCc7Bug090FreshCacheNotPoisonedByManualFailBackoff()
                "BUG-091" -> testCc7Bug091ParseDailyBoundedScanAfterPastFilter()
                "PROTO-025" -> testCc7Proto025GeocodingStrictJsonAndInterrupt()
                "CONCURRENCY-050-PRE" -> testCc7PreConcurrency050WeatherClientInterruptiblePerCityIo()
                "CONCURRENCY-045" -> testCc7Concurrency045MidBatchInterruptFinalizesCommitted()
                "CONCURRENCY-046" -> testCc7Concurrency046TimSortSnapshotAndMtimeUnderLock()
                "CONCURRENCY-050" -> testCc7Concurrency050InterruptibleWeatherAndWallpaperShutdown()
                "LEGAL-003" -> testCc7Legal003WikimediaAttributionUserAgentAndBingCredit()
                "CC7-BUG-010" -> testCc7Bug010UsbReadOnlyPerItemIsolationDedupAndUuidCollision()
                "CC7-CONCURRENCY-005" -> testCc7Concurrency005AudioAndMediaObserverSystemServiceGuardsAndVolatile()
                "CC7-SEC-009" -> testCc7Sec009AudioDeviceObserverStrictVolumeIdAllowlist()
                "CC7-BUG-011" -> testCc7Bug011MediaSessionKeepAttachedAndNextCandidateFailover()
                "CC7-BUG-012" -> testCc7Bug012MediaPauseNullErrorStoppedHiddenNeverNoop()
                "CC7-BUG-013" -> testCc7Bug013SsotDispatchMediaActionSanitizedSnapshotAndFailover()
                "CC7-BUG-015" -> testCc7Bug015SystemStatusVpnFallbackRetainsWifiCaps()
                "CC7-PROTO-003" -> testCc7Proto003TorrServeNullCacheWrapHostLfAndUptimeStrict()
                "CC7-BUG-014" -> testCc7Bug014ExactAlarmRevokeRescheduleTickAndNotify()
                "CC7P42_BUG_013" -> testCc7P42Bug013WeatherSlowRtcMonotonicPastMidpoint()
                "CC7P42_MATH_001" -> testCc7P42Math001WeatherLaggingSkewMonotonicOracle()
                "CC7P42_PROTO_009" -> testCc7P42Proto009IsoOffsetStrict18HourBounds()
                "CC7P42_CONCURRENCY_005" -> testCc7P42Concurrency005HttpPumpPermitLifetimeAndJdkAbort()
                "CC7P42_CONCURRENCY_031" -> testCc7P42Concurrency031DeadlineQueueCurBufAndImmediateAbort()
                "CC7P42_CONCURRENCY_032" -> testCc7P42Concurrency032AsyncDisconnectWatchdogIsolation()
                "CC7P42_BUG_053" -> testCc7P42Bug053ClosedTrackedSslSocketUsesDeadlinePump()
                "CC7P42_BUG_061" -> testCc7P42Bug061TrackedSslSoTimeoutCappedByReadTimeout()
                "CC7P42_SEC_030" -> testCc7P42Sec030PostDnsSsrfGuardOnOutboundHttps()
                "CC7P42_CONCURRENCY_034" -> testCc7P42Concurrency034WeatherConcurrentMultiCityIsolation()
                "CC7P42_LEGAL_003" -> testCc7P42Legal003WeatherClientOpenMeteoAttributionConstants()
                "CC7P42_CONCURRENCY_035" -> testCc7P42Concurrency035AudioDeviceObserverLifecycleLockAndRollback()
                "CC7P42_SEC_028" -> testCc7P42Sec028SleepTimerDispatchFifoExceptionShield()
                "CC7P42_BUG_017" -> testCc7P42Bug017MediaSessionCandidateValidatedBeforeDetachingCurrent()
                "CC7P42_BUG_020" -> testCc7P42Bug020MediaSessionLongAndroidPackageNamesPreserved()
                else -> {
                    System.err.println("Unknown --only ID for DataServicesHardTest: $onlyId")
                    System.exit(2)
                }
            }
            println("DataServicesHardTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0 || passed == 0) System.exit(1)
            return
        }
        testSleepTimerStaleAlarmOverflowNegativeClockTickAndRaceFuzz()
        testWeatherRedirectHardeningExtremeDoublesAndConcurrency()
        testOnlineWallpaperTurkishLocaleCtlUrlsFdCloseGhostFileAndThrottle()
        testSystemStatusTurkishLocaleSysfsBoundsAndWifiFormat()
        testMediaSessionGrantParsingBufferingToggleAndSanitization()
        testAudioUsbVolumeSanitizationAndAppRepositoryInvariants()
        testStorageTorrServeProbeBackupPinAndDockOps()
        testWave41aManifestExactAlarmAndFgsContracts()
        testWave42aDataServicesSpecRegressions()
        testCc7Bug071OnlineWallpaperEndToEndBudget()
        testCc7Bug072InterruptSafeCaptionsAndFallbackCacheHit()
        testCc7Bug073DynamicWeatherDatesCityTzAndDst()
        testCc7Concurrency034SlowDripHeaderDeadlineWatchdog()
        testCc7Concurrency035InterruptDoesNotPoisonBackoff()
        testCc7Perf008SlowHeadersStalledBodyStrictBudget()
        testCc7Proto016StructuralJpegAndListCachedHardening()
        testCc7Bug024TypedForecastFreshVsStaleFallback()
        testCc7QwUi06ManualWeatherErrorStatesPreserveCache()
        testCc7Concurrency003DeadlineQueueEofAndErrorDelivery()
        testCc7Concurrency048EarlyClosePumpLeakAndReadAfterClose()
        testCc7Concurrency049TrackingSslLateAndMultiSocketAndInterrupt()
        testCc7Bug092WeatherTimeCodecPrecipMetaCacheAndDeadRtc()
        testCc7Bug093OverflowZeroReadSpinAndStrictUtf8()
        testCc7Math003SaturatingTimeoutLongBytesAndZeroReadCap()
        testCc7Math004FloorToLocalHourDstGapAndLordHowe()
        testCc7Math005StrictIso8601OffsetsSecondsAndGarbage()
        testCc7Math006DstNoCascadeAndUnixtimeAlignment()
        testCc7Proto024StreamingJpegBoundsFillSosAndParity()
        testCc7Sec049UrlPortsTrailingDotLengthAndDnsCase()
        testCc7Bug090FreshCacheNotPoisonedByManualFailBackoff()
        testCc7Bug091ParseDailyBoundedScanAfterPastFilter()
        testCc7Proto025GeocodingStrictJsonAndInterrupt()
        testCc7PreConcurrency050WeatherClientInterruptiblePerCityIo()
        testCc7Concurrency045MidBatchInterruptFinalizesCommitted()
        testCc7Concurrency046TimSortSnapshotAndMtimeUnderLock()
        testCc7Concurrency050InterruptibleWeatherAndWallpaperShutdown()
        testCc7Legal003WikimediaAttributionUserAgentAndBingCredit()
        testCc7Bug010UsbReadOnlyPerItemIsolationDedupAndUuidCollision()
        testCc7Concurrency005AudioAndMediaObserverSystemServiceGuardsAndVolatile()
        testCc7Sec009AudioDeviceObserverStrictVolumeIdAllowlist()
        testCc7Bug011MediaSessionKeepAttachedAndNextCandidateFailover()
        testCc7Bug012MediaPauseNullErrorStoppedHiddenNeverNoop()
        testCc7Bug013SsotDispatchMediaActionSanitizedSnapshotAndFailover()
        testCc7Bug015SystemStatusVpnFallbackRetainsWifiCaps()
        testCc7Proto003TorrServeNullCacheWrapHostLfAndUptimeStrict()
        testCc7Bug014ExactAlarmRevokeRescheduleTickAndNotify()
        testCc7P42Bug013WeatherSlowRtcMonotonicPastMidpoint()
        testCc7P42Math001WeatherLaggingSkewMonotonicOracle()
        testCc7P42Proto009IsoOffsetStrict18HourBounds()
        testCc7P42Concurrency005HttpPumpPermitLifetimeAndJdkAbort()
        testCc7P42Concurrency031DeadlineQueueCurBufAndImmediateAbort()
        testCc7P42Concurrency032AsyncDisconnectWatchdogIsolation()
        testCc7P42Bug053ClosedTrackedSslSocketUsesDeadlinePump()
        testCc7P42Bug061TrackedSslSoTimeoutCappedByReadTimeout()
        testCc7P42Sec030PostDnsSsrfGuardOnOutboundHttps()
        testCc7P42Concurrency034WeatherConcurrentMultiCityIsolation()
        testCc7P42Legal003WeatherClientOpenMeteoAttributionConstants()
        testCc7P42Concurrency035AudioDeviceObserverLifecycleLockAndRollback()
        testCc7P42Sec028SleepTimerDispatchFifoExceptionShield()
        testCc7P42Bug017MediaSessionCandidateValidatedBeforeDetachingCurrent()
        testCc7P42Bug020MediaSessionLongAndroidPackageNamesPreserved()

        println("DataServicesHardTest: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // -------------------------------------------------------------------------
    // 1. SleepTimerController: Stale Alarm Gen, Overflow, Negative Clock & Race Fuzz
    // -------------------------------------------------------------------------

    private fun testSleepTimerStaleAlarmOverflowNegativeClockTickAndRaceFuzz() {
        val st = SleepTriggerState()
        val (gen1, _) = st.arm(100_000L)
        val (gen2, _) = st.arm(1_900_000L)
        check("second arm increments generation", gen2 > gen1)

        // Stale Timer #1 broadcast arriving after Timer #2 armed MUST be rejected
        checkEq("stale alarm gen1 rejected", -1L, st.tryBeginSleep(expectedGen = gen1, nowElapsedMs = 1_900_000L))
        // Timer #2 arriving too early (30m before deadline) MUST be rejected
        checkEq("early alarm rejected (30m early)", -1L, st.tryBeginSleep(expectedGen = gen2, nowElapsedMs = 100_000L))
        checkEq("early alarm rejected (2001ms early)", -1L, st.tryBeginSleep(expectedGen = gen2, nowElapsedMs = 1_897_999L))
        // Timer #2 within 2000ms tolerance succeeds
        val fireGen = st.tryBeginSleep(expectedGen = gen2, nowElapsedMs = 1_898_000L)
        check("matching gen2 within tolerance succeeds", fireGen > gen2)
        // Replaying same gen2 after firing rejected
        checkEq("replayed gen2 rejected", -1L, st.tryBeginSleep(expectedGen = gen2, nowElapsedMs = 1_900_000L))

        // Overflow-safe remainingSeconds
        checkEq("remainingSeconds(Long.MAX_VALUE)", Int.MAX_VALUE, SleepTimerController.remainingSeconds(Long.MAX_VALUE))
        checkEq("remainingSeconds(Long.MAX_VALUE - 998)", Int.MAX_VALUE, SleepTimerController.remainingSeconds(Long.MAX_VALUE - 998L))
        val intWrapHazard = Int.MAX_VALUE.toLong() * 1000L + 5000L
        checkEq("remainingSeconds(Int.MAX_VALUE*1000+5000) never wraps", Int.MAX_VALUE, SleepTimerController.remainingSeconds(intWrapHazard))
        checkEq("remainingSeconds(1)", 1, SleepTimerController.remainingSeconds(1L))
        checkEq("remainingSeconds(1000)", 1, SleepTimerController.remainingSeconds(1000L))
        checkEq("remainingSeconds(1001)", 2, SleepTimerController.remainingSeconds(1001L))
        checkEq("remainingSeconds(0)", 0, SleepTimerController.remainingSeconds(0L))
        checkEq("remainingSeconds(-1)", 0, SleepTimerController.remainingSeconds(-1L))
        checkEq("remainingSeconds(Long.MIN_VALUE)", 0, SleepTimerController.remainingSeconds(Long.MIN_VALUE))

        // Negative monotonic clock origins & extreme Long boundaries
        for (dl in listOf(-5_000_000L, 0L, Long.MIN_VALUE + 60_000L)) {
            val negSt = SleepTriggerState()
            val (ng, _) = negSt.arm(dl)
            checkEq("negative clock deadline preserved [$dl]", dl, negSt.snapshotDeadline())
            checkEq("negative clock early rejected [$dl]", -1L, negSt.tryBeginSleep(expectedGen = ng, nowElapsedMs = dl - 5_000L))
            check("negative clock due accepted [$dl]", negSt.tryBeginSleep(expectedGen = ng, nowElapsedMs = dl) > ng)
            checkEq("negative clock unarmed after fire [$dl]", null, negSt.snapshotDeadline())
        }
        // Extreme cross-sign overflow check: now = Long.MIN_VALUE, deadline = Long.MAX_VALUE
        val extSt = SleepTriggerState()
        val (eg, _) = extSt.arm(Long.MAX_VALUE)
        checkEq("extreme cross-sign early rejected without overflow", -1L, extSt.tryBeginSleep(expectedGen = eg, nowElapsedMs = Long.MIN_VALUE))

        // 90-minute nextTickDelayMs convergence simulation & warning window hit
        var rem = 90L * 60_000L
        var ticks = 0
        var hitWarning = false
        while (rem > 0L && ticks < 250) {
            val sec = SleepTimerController.remainingSeconds(rem)
            if (sec in 1..15) hitWarning = true
            val delay = SleepTimerController.nextTickDelayMs(rem)
            check("tick#$ticks delay positive", delay > 0L)
            rem -= delay
            ticks++
        }
        check("90m countdown converged to <=0", rem <= 0L, "rem=$rem ticks=$ticks")
        check("90m countdown hit <=15s warning window", hitWarning)
        check("90m countdown bounded ticks (<=160)", ticks <= 160, "ticks=$ticks")
        check("nextTickDelayMs(Long.MAX_VALUE) > 0 no overflow", SleepTimerController.nextTickDelayMs(Long.MAX_VALUE) in 200L..60_050L)
        checkEq("nextTickDelayMs(Long.MIN_VALUE) == 0", 0L, SleepTimerController.nextTickDelayMs(Long.MIN_VALUE))

        // 8-thread 500-round race fuzz: at most 1 fire per arm, at most 1 volume restore per record
        val fuzzSt = SleepTriggerState()
        val fuzzErrors = CopyOnWriteArrayList<Throwable>()
        val totalFires = AtomicInteger(0)
        val totalRestores = AtomicInteger(0)
        val totalRecorded = AtomicInteger(0)
        var allSingleFire = true
        for (round in 0 until 500) {
            val (armGen, _) = fuzzSt.arm(100_000L)
            val start = CountDownLatch(1)
            val roundFires = AtomicInteger(0)
            val roundRestores = AtomicInteger(0)
            val threads = (0 until 8).map { tid ->
                Thread {
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) throw AssertionError("sleep fuzz start timeout")
                        when (tid % 4) {
                            0, 1 -> {
                                val fg = fuzzSt.tryBeginSleep(expectedGen = armGen, nowElapsedMs = 100_000L)
                                if (fg > 0L) {
                                    roundFires.incrementAndGet()
                                    totalFires.incrementAndGet()
                                    fuzzSt.recordOriginalVolume(fg, 12)
                                    totalRecorded.incrementAndGet()
                                    if (tid == 0) {
                                        fuzzSt.completeFade(fg)
                                        val v = fuzzSt.consumeSavedVolume(fg)
                                        if (v > 0) {
                                            roundRestores.incrementAndGet()
                                            totalRestores.incrementAndGet()
                                        }
                                    }
                                }
                            }
                            2 -> {
                                val (_, v) = fuzzSt.cancel()
                                if (v > 0) {
                                    roundRestores.incrementAndGet()
                                    totalRestores.incrementAndGet()
                                }
                            }
                            else -> {
                                // Replay stale generation MUST never fire
                                val stale = fuzzSt.tryBeginSleep(expectedGen = armGen - 1L, nowElapsedMs = 100_000L)
                                if (stale > 0L) throw AssertionError("Stale gen fired!")
                            }
                        }
                    } catch (t: Throwable) {
                        fuzzErrors.add(t)
                    }
                }.apply { isDaemon = true }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(5_000L) }
            if (threads.any { it.isAlive }) fuzzErrors.add(AssertionError("round=$round worker thread stuck alive"))
            if (roundFires.get() > 1 || roundRestores.get() > 1) {
                allSingleFire = false
            }
        }
        checkEq("8-thread 500-round sleep fuzz threw 0 errors", 0, fuzzErrors.size)
        check("8-thread 500-round sleep fuzz: <=1 fire & <=1 restore per arm", allSingleFire)
        check("8-thread 500-round restores <= recorded", totalRestores.get() <= totalRecorded.get())

        // consumePendingBlackout single-use token
        SleepTimerController.consumePendingBlackout() // normalize
        try {
            checkEq("consumePendingBlackout initially false", false, SleepTimerController.consumePendingBlackout())
            SleepTimerController.armPendingBlackoutForTest()
            checkEq("consumePendingBlackout returns true once", true, SleepTimerController.consumePendingBlackout())
            checkEq("consumePendingBlackout second call returns false", false, SleepTimerController.consumePendingBlackout())
        } finally {
            SleepTimerController.consumePendingBlackout()
        }
    }

    // -------------------------------------------------------------------------
    // 2. WeatherClient: Real Localhost 302 Redirect, Extreme Doubles & Concurrency
    // -------------------------------------------------------------------------

    private fun testWeatherRedirectHardeningExtremeDoublesAndConcurrency() {
        // Real localhost ServerSocket 302 -> trap server MUST get 0 hits, 500/EOF -> 0 Stub! crashes + 200 OK control
        val trapHits = AtomicInteger(0)
        val redirectHits = AtomicInteger(0)
        val trapErr = AtomicReference<Throwable?>(null)
        val redirErr = AtomicReference<Throwable?>(null)
        val trapServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val redirectServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        trapServer.soTimeout = 3000
        redirectServer.soTimeout = 3000
        val trapPort = trapServer.localPort
        val redirPort = redirectServer.localPort

        val trapThread = Thread {
            try {
                trapServer.accept().use { trapHits.incrementAndGet() }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (t: Throwable) {
                if (!trapServer.isClosed) trapErr.compareAndSet(null, t)
            }
        }.apply { isDaemon = true; start() }

        val redirThread = Thread {
            while (!redirectServer.isClosed) {
                try {
                    redirectServer.accept().use { s ->
                        redirectHits.incrementAndGet()
                        s.soTimeout = 1000
                        val buf = ByteArray(1024)
                        val n = try { s.getInputStream().read(buf) } catch (_: Throwable) { 0 }
                        val reqLine = if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1).substringBefore("\r\n") else ""
                        when {
                            reqLine.contains("/302 ") -> {
                                val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$trapPort/pwn\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                s.getOutputStream().flush()
                            }
                            reqLine.contains("/500 ") -> {
                                val resp = "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                s.getOutputStream().flush()
                            }
                            reqLine.contains("/eof ") -> {
                                // Abrupt EOF triggers IOException -> safeLogWarn (must NOT throw Stub!)
                            }
                            reqLine.contains("/ok ") -> {
                                val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                                s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                s.getOutputStream().flush()
                            }
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    break
                } catch (t: Throwable) {
                    if (!redirectServer.isClosed) redirErr.compareAndSet(null, t)
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val r302 = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/302", setOf("127.0.0.1"), requireHttps = false)
            val r500 = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/500", setOf("127.0.0.1"), requireHttps = false)
            val reof = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/eof", setOf("127.0.0.1"), requireHttps = false)
            val r200 = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/ok", setOf("127.0.0.1"), requireHttps = false)
            checkEq("WeatherClient 302 redirect rejected", null, r302)
            checkEq("WeatherClient 500 rejected without Stub!", null, r500)
            checkEq("WeatherClient abrupt EOF rejected without Stub!", null, reof)
            checkEq("WeatherClient 200 OK control succeeded", "{}", r200)
            check("WeatherClient redirect server received >=4 hits", redirectHits.get() >= 4, "hits=${redirectHits.get()}")
            Thread.sleep(60L)
            checkEq("WeatherClient 302 trap server received 0 hits", 0, trapHits.get())
            checkEq("WeatherClient redirect worker threw 0 errors", null, redirErr.get())
            checkEq("WeatherClient trap worker threw 0 errors", null, trapErr.get())
        } finally {
            try { redirectServer.close() } catch (_: Throwable) {}
            try { trapServer.close() } catch (_: Throwable) {}
            redirThread.join(1000L)
            trapThread.join(1000L)
        }
        check("WeatherClient localhost test threads exited cleanly", !redirThread.isAlive && !trapThread.isAlive)

        // Default HTTPS & host allowlist enforcement
        checkEq("WeatherClient rejects HTTP when requireHttps=true", null, WeatherClient.httpGetFrom("http://api.open-meteo.com/v1/forecast"))
        checkEq("WeatherClient rejects non-allowlisted HTTPS host", null, WeatherClient.httpGetFrom("https://evil.example.com/v1/forecast"))
        checkEq("WeatherClient rejects non-443 port", null, WeatherClient.httpGetFrom("https://api.open-meteo.com:8443/v1/forecast"))

        // Extreme finite Double rejection & clamping
        for (badTemp in listOf("1e20", "-1e20", "121.0", "-100.1", "100.1")) {
            val payload = """{"current":{"temperature_2m":$badTemp,"apparent_temperature":10.0,"weather_code":0,"wind_speed_10m":5.0}}"""
            checkEq("extreme temp $badTemp rejected -> null", null, WeatherClient.parseForecastJson(payload, "City", 1000L))
        }
        val extremeFieldsJson = """
        {
          "current": {"temperature_2m": 22.4, "apparent_temperature": 1e20, "weather_code": 0, "wind_speed_10m": 1e20},
          "hourly": {
            "time": ["\n\u0000!!", "x", "y", "2026-11-28T09:00", "x", "y", "2026-11-28T12:00"],
            "temperature_2m": [10.0, 0, 0, 1e20, 0, 0, 5.2],
            "weather_code": [0, 0, 0, 0, 0, 0, 3]
          },
          "daily": {
            "time": ["", "\u0000\r\n", "2026-11-30\n${"X".repeat(80)}", "2026-12-01"],
            "weather_code": [0, 1, 2, 3],
            "temperature_2m_max": [10.0, 12.0, 14.0, 1e20],
            "temperature_2m_min": [2.0, 3.0, 4.0, 0.0]
          }
        }
        """.trimIndent()
        val snap = WeatherClient.parseForecastJson(extremeFieldsJson, "Б".repeat(63) + "\uD83C\uDF0D\u202E", 1000L)
        check("extreme fields forecast parsed safely", snap != null)
        checkEq("feelsLike clamped <=120", 120, snap?.feelsLikeC)
        checkEq("windKmh clamped <=500", 500, snap?.windKmh)
        checkEq("cityName surrogate-safe <=64", "Б".repeat(63), snap?.cityName)
        check("cityName has 0 lone surrogates", snap != null && !hasLoneSurrogate(snap.cityName))
        checkEq("hourly skips invalid HH:MM and extreme temp -> 1 valid point", 1, snap?.hourly?.size)
        checkEq("hourly valid time", "12:00", snap?.hourly?.get(0)?.hourLabel)
        checkEq("daily skips extreme temp -> 3 valid days", 3, snap?.daily?.size)
        checkEq("daily blank day0 -> 'Сегодня' (no '()')", "Сегодня", snap?.daily?.get(0)?.dayLabel)
        checkEq("daily blank day1 -> 'Завтра' (no '()')", "Завтра", snap?.daily?.get(1)?.dayLabel)
        check("daily day2 capped <=16 & CTL-free", snap != null && snap.daily[2].dayLabel.length <= 16 && snap.daily[2].dayLabel.none { it.code < 0x20 })

        // Geocoding 200-item cap & surrogate safety
        val geoItems = (1..200).map { idx ->
            mapOf(
                "name" to ("Г".repeat(63) + "\uD83C\uDF0D$idx"),
                "admin1" to ("R\u0000\n" + "A".repeat(100)),
                "country" to "RU",
                "latitude" to 55.0,
                "longitude" to 37.0
            )
        }
        val geoJson = MiniJson.stringify(mapOf("results" to geoItems))
        val parsedGeo = WeatherClient.parseGeocodingJson(geoJson)
        checkEq("geocoding capped at 20 results", 20, parsedGeo.size)
        check("geocoding all names surrogate-safe <=64", parsedGeo.all { it.name.length <= 64 && !hasLoneSurrogate(it.name) })
        check("geocoding all regions CTL-free", parsedGeo.all { it.region.none { ch -> ch.code < 0x20 } })

        // 8-thread concurrent multi-city churn with negative clock origin
        val origClock = WeatherClient.elapsedClockMs
        val cityA = WeatherConfig("Москва", 55.7558, 37.6173)
        val cityB = WeatherConfig("Казань", 55.7961, 49.1064)
        val okJson = """{"current":{"temperature_2m":5.0,"apparent_temperature":3.0,"weather_code":0,"wind_speed_10m":10.0}}"""
        var clockNow = -50_000_000L
        try {
            WeatherClient.elapsedClockMs = { clockNow }
            WeatherClient.clearCacheForTest()
            val errors = CopyOnWriteArrayList<Throwable>()
            val start = CountDownLatch(1)
            val threads = (0 until 8).map { tid ->
                Thread {
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) throw AssertionError("weather churn start timeout")
                        val rng = Random(1000L + tid)
                        for (i in 0 until 400) {
                            val cfg = if ((i + tid) % 2 == 0) cityA else cityB
                            if (tid < 2) {
                                val fail = rng.nextBoolean()
                                WeatherClient.fetchForecastWith(cfg, force = true) { if (fail) null else okJson }
                            } else {
                                WeatherClient.isStale(cfg, clockNow + (i * 100L))
                                WeatherClient.isInFailureBackoff(cfg, clockNow + (i * 100L))
                                WeatherClient.getCached(cfg)
                            }
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }.apply { isDaemon = true }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(10_000L) }
            check("8-thread weather churn exited with 0 errors", errors.isEmpty() && threads.none { it.isAlive }, "errors=${errors.size}")
            WeatherClient.clearCacheForTest()
        } finally {
            WeatherClient.elapsedClockMs = origClock
        }
    }

    // -------------------------------------------------------------------------
    // 3. OnlineWallpaperProvider: Turkish Locale, CTL URLs, FD Close, Ghost File & Throttle
    // -------------------------------------------------------------------------

    private fun testOnlineWallpaperTurkishLocaleCtlUrlsFdCloseGhostFileAndThrottle() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            checkEq("tr_TR accepts WWW.BING.COM", true, OnlineWallpaperProvider.isAllowedImageHost("https://WWW.BING.COM/th?id=a.jpg"))
            checkEq("tr_TR rejects trailing-dot WWW.BING.COM.", false, OnlineWallpaperProvider.isAllowedImageHost("https://WWW.BING.COM./th?id=a.jpg"))
            checkEq("tr_TR accepts UPLOAD.WIKIMEDIA.ORG", true, OnlineWallpaperProvider.isAllowedImageHost("https://UPLOAD.WIKIMEDIA.ORG/a.jpg"))
        } finally {
            Locale.setDefault(prevLocale)
        }

        // Hostile URLs: empty port, C1, CTL-before-trim, protocol-relative, query .jpg
        for (bad in listOf(
            "https://www.bing.com:/a.jpg",
            "https://www.bing.com/a.jpg\u0085",
            "https://www.bing.com/a.jpg\u009F",
            "https://www.bing.com/a.jpg\r\n"
        )) {
            checkEq("isAllowedImageHost rejects [$bad]", false, OnlineWallpaperProvider.isAllowedImageHost(bad))
        }
        val hostileBing = """{"images":[
            {"startdate":"20261128","url":"//evil.com/x.jpg","title":"ProtoRel"},
            {"startdate":"20261128","url":"/th?id=a.jpg\r\n","title":"CtlTail"},
            {"startdate":"20261128","url":"\t/th?id=b.jpg","title":"TabHead"},
            {"startdate":"20261128","url":"https://www.bing.com:/c.jpg","title":"EmptyPort"}
        ]}"""
        checkEq("parseBingJson rejects proto-rel/CTL/empty-port -> 0", 0, OnlineWallpaperProvider.parseBingJson(hostileBing).size)

        val hostileWiki = """{"query":{"pages":{
            "1":{"title":"File:Svg.svg","imageinfo":[{"thumburl":"https://upload.wikimedia.org/wikipedia/commons/a.svg?x=.jpg"}]},
            "2":{"title":"File:Ctl.jpg","imageinfo":[{"thumburl":"https://upload.wikimedia.org/wikipedia/commons/a.jpg\n"}]}
        }}}"""
        checkEq("parseWikimediaJson rejects query-.jpg and trailing-CTL -> 0", 0, OnlineWallpaperProvider.parseWikimediaJson(hostileWiki).size)

        // Tracking InputStream proves streamWithMagicCheck closes stream on ALL 4 paths
        val tmpRoot = Files.createTempDirectory("ambient_online_wp_hard").toFile()
        val origClock = OnlineWallpaperProvider.elapsedClockMs
        try {
            class TrackingStream(private val inner: InputStream) : InputStream() {
                var closed = false
                override fun read(): Int = inner.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
                override fun close() {
                    closed = true
                    inner.close()
                }
            }
            val validJpg8001 = makeValidJpeg(8001)
            val shortJpg8000 = makeValidJpeg(8000)
            val pngBytes = ByteArray(9000) { 0x33 }.apply {
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).copyInto(this, 0)
            }
            val hugeStream = object : InputStream() {
                var closed = false
                var sent = 0
                override fun read(): Int = 0x42
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (sent == 0 && len >= 3) {
                        b[off] = 0xFF.toByte(); b[off + 1] = 0xD8.toByte(); b[off + 2] = 0xFF.toByte()
                        sent += 3
                        return 3
                    }
                    val chunk = minOf(len, 16384)
                    sent += chunk
                    return chunk
                }
                override fun close() { closed = true }
            }

            val sOk = TrackingStream(ByteArrayInputStream(validJpg8001))
            checkEq("streamWithMagicCheck valid 8001B ok", true, OnlineWallpaperProvider.streamWithMagicCheck(sOk, File(tmpRoot, "p1.tmp")))
            checkEq("streamWithMagicCheck closes stream on ok path", true, sOk.closed)

            val sBadMagic = TrackingStream(ByteArrayInputStream(pngBytes))
            checkEq("streamWithMagicCheck PNG rejected", false, OnlineWallpaperProvider.streamWithMagicCheck(sBadMagic, File(tmpRoot, "p2.tmp")))
            checkEq("streamWithMagicCheck closes stream on bad-magic path", true, sBadMagic.closed)

            checkEq("streamWithMagicCheck >10MB rejected", false, OnlineWallpaperProvider.streamWithMagicCheck(hugeStream, File(tmpRoot, "p3.tmp")))
            checkEq("streamWithMagicCheck closes stream on >10MB path", true, hugeStream.closed)

            val sShort = TrackingStream(ByteArrayInputStream(shortJpg8000))
            checkEq("streamWithMagicCheck 8000B rejected", false, OnlineWallpaperProvider.streamWithMagicCheck(sShort, File(tmpRoot, "p4.tmp")))
            checkEq("streamWithMagicCheck closes stream on <=8000B path", true, sShort.closed)

            // 8_000B ghost-file replacement + 0 .tmp leftovers
            val cacheDir = File(tmpRoot, "wp_daily").apply { mkdirs() }
            val ghost = File(cacheDir, "daily_20261127.jpg").apply { writeBytes(shortJpg8000) }
            checkEq("8000B ghost file invisible to listCachedInDir", 0, OnlineWallpaperProvider.listCachedInDir(cacheDir).size)

            var nowMs = 1_000_000L
            OnlineWallpaperProvider.elapsedClockMs = { nowMs }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()

            val metaGhost = listOf(DailyWallpaperMeta("https://www.bing.com/a.jpg", "A".repeat(119) + "\uD83C\uDF04", "20261127"))
            val replaced = OnlineWallpaperProvider.refreshInDir(
                dir = cacheDir,
                force = false,
                fetchMetas = { metaGhost },
                downloader = { _, target -> OnlineWallpaperProvider.saveStreamAsJpeg(ByteArrayInputStream(validJpg8001), target) }
            )
            checkEq("8000B ghost file re-downloaded & replaced", true, replaced)
            checkEq("ghost file upgraded to 8001B", 8001L, ghost.length())
            checkEq("listCachedInDir now sees 1 valid file", 1, OnlineWallpaperProvider.listCachedInDir(cacheDir).size)
            checkEq("caption emoji boundary 119 safe", "A".repeat(119), OnlineWallpaperProvider.listCachedInDir(cacheDir)[0].caption)
            checkEq("0 .tmp leftovers after atomic replace", 0, cacheDir.listFiles().orEmpty().count { it.name.endsWith(".tmp") })

            // Stale cache + all new downloads FAIL -> 15m backoff, NOT 12h lockout!
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            nowMs = 10_000_000L
            val newMetas = listOf(
                DailyWallpaperMeta("https://www.bing.com/n1.jpg", "New1", "20261128"),
                DailyWallpaperMeta("https://www.bing.com/n2.jpg", "New2", "20261129")
            )
            val failRes = OnlineWallpaperProvider.refreshInDir(
                dir = cacheDir,
                force = false,
                fetchMetas = {
                    nowMs += 5_000L
                    newMetas
                },
                downloader = { _, _ -> false }
            )
            checkEq("all downloads failed returns false", false, failRes)
            checkEq("during 15m backoff retry blocked", false, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 10L * 60_000L, hasCache = true, force = false))
            checkEq("after 16m retry ALLOWED (no 12h false-success lockout!)", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 16L * 60_000L, hasCache = true, force = false))

            // 0 missing downloads (meta already cached >8000B) -> 12h cooldown!
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            nowMs = 20_000_000L
            val noMissingRes = OnlineWallpaperProvider.refreshInDir(
                dir = cacheDir,
                force = false,
                fetchMetas = { metaGhost },
                downloader = { _, _ -> throw AssertionError("Should not re-download existing >8000B file") }
            )
            checkEq("0 missing downloads returns false (no new file)", false, noMissingRes)
            checkEq("0 missing downloads activates 12h cooldown", false, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 16L * 60_000L, hasCache = true, force = false))
            checkEq("12h cooldown expires at exact 12h", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + OnlineWallpaperProvider.REFRESH_INTERVAL_MS, hasCache = true, force = false))

            // pruneOldCache removes excess .jpg AND orphan *.tmp files
            val pruneDir = File(tmpRoot, "prune_dir").apply { mkdirs() }
            val nowWall = System.currentTimeMillis()
            repeat(4) { i ->
                File(pruneDir, "daily_2026112$i.jpg").apply {
                    writeBytes(validJpg8001)
                    setLastModified(nowWall - (4 - i) * 60_000L)
                }
            }
            val orphanTmp = File(pruneDir, ".daily_orphan.jpg.123.tmp").apply { writeText("junk") }
            val capsMap = mutableMapOf("daily_20261120.jpg" to "Old")
            OnlineWallpaperProvider.pruneOldCache(pruneDir, capsMap)
            checkEq("pruneOldCache deleted orphan .tmp", false, orphanTmp.exists())
            checkEq("pruneOldCache evicted oldest .jpg", false, File(pruneDir, "daily_20261120.jpg").exists())
            checkEq("pruneOldCache kept 3 newest .jpg", 3, pruneDir.listFiles().orEmpty().count { it.extension == "jpg" })

            // Concurrent captions.json surrogate safety + 4-thread race
            val capDir = File(tmpRoot, "cap_race").apply { mkdirs() }
            val capErrors = CopyOnWriteArrayList<Throwable>()
            val start = CountDownLatch(1)
            val threads = (0 until 4).map { tid ->
                Thread {
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) throw AssertionError("captions race start timeout")
                        for (i in 0 until 40) {
                            if (tid < 2) {
                                OnlineWallpaperProvider.writeCaptionsInDir(
                                    capDir,
                                    mapOf("daily_$i.jpg" to ("К".repeat(119) + "\uD83C\uDF0D$tid-$i"))
                                )
                            } else {
                                val m = OnlineWallpaperProvider.readCaptionsInDir(capDir)
                                for (v in m.values) {
                                    if (hasLoneSurrogate(v) || v.length > 120) {
                                        throw AssertionError("Corrupt caption read: len=${v.length}")
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        capErrors.add(t)
                    }
                }.apply { isDaemon = true }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(10_000L) }
            check("4-thread captions.json race exited with 0 errors", capErrors.isEmpty() && threads.none { it.isAlive }, "errors=${capErrors.size}")
            checkEq("captions.json race left 0 .tmp files", 0, capDir.listFiles().orEmpty().count { it.name.endsWith(".tmp") })
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
        } finally {
            OnlineWallpaperProvider.elapsedClockMs = origClock
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. SystemStatusHelper: Turkish Locale, Sysfs Bounds & Wifi Format Matrix
    // -------------------------------------------------------------------------

    private fun testSystemStatusTurkishLocaleSysfsBoundsAndWifiFormat() {
        val tmpRoot = Files.createTempDirectory("ambient_sys_tr_hard").toFile()
        val prevLocale = Locale.getDefault()
        try {
            try {
                Locale.setDefault(Locale("tr", "TR"))
                val thm = File(tmpRoot, "thermal_tr").apply { mkdirs() }
                File(thm, "thermal_zone0").apply { mkdirs(); File(this, "type").writeText("PMIC\n"); File(this, "temp").writeText("90000\n") }
                File(thm, "thermal_zone1").apply { mkdirs(); File(this, "type").writeText("WIFI\n"); File(this, "temp").writeText("85000\n") }
                File(thm, "thermal_zone2").apply { mkdirs(); File(this, "type").writeText("SKIN\n"); File(this, "temp").writeText("80000\n") }
                File(thm, "thermal_zone3").apply { mkdirs(); File(this, "type").writeText("ROCKCHIP-SOC\n"); File(this, "temp").writeText("52500\n") }
                checkEq("tr_TR skips PMIC/WIFI/SKIN and reads ROCKCHIP-SOC", 52.5f, SystemStatusHelper.readSocTempCFrom(thm))

                val devf = File(tmpRoot, "devfreq_tr").apply { mkdirs() }
                File(devf, "ff700000.MALI").apply { mkdirs(); File(this, "cur_freq").writeText("600000000\n") }
                checkEq("tr_TR detects ff700000.MALI at 600 MHz", 600, SystemStatusHelper.readGpuFreqMhzFrom(devf))
            } finally {
                Locale.setDefault(prevLocale)
            }

            // MemTotal: 0 with non-zero MemAvailable -> (0, 0)
            val memZero = File(tmpRoot, "mem_zero.txt").apply {
                writeText("MemTotal:       0 kB\nMemAvailable:   500000 kB\n")
            }
            checkEq("MemTotal=0 returns (0,0)", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(memZero))

            val memOverflow = File(tmpRoot, "mem_ovf.txt").apply {
                writeText("MemTotal:       99999999999999999999999 kB\nMemAvailable:   500000 kB\n")
            }
            checkEq("MemTotal Long overflow returns (0,0)", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(memOverflow))

            // parseUptimeSec edge cases
            checkEq("parseUptimeSec normal", 12345L, SystemStatusHelper.parseUptimeSec("12345.67 89012.34"))
            checkEq("parseUptimeSec tab delimited", 4321L, SystemStatusHelper.parseUptimeSec("4321.9\t999.1"))
            checkEq("parseUptimeSec negative -> 0", 0L, SystemStatusHelper.parseUptimeSec("-100.5 0.0"))
            checkEq("parseUptimeSec NaN -> 0", 0L, SystemStatusHelper.parseUptimeSec("NaN 0.0"))
            checkEq("parseUptimeSec overflow -> 0", 0L, SystemStatusHelper.parseUptimeSec("99999999999999999999999.0 0.0"))
            checkEq("parseUptimeSec null -> 0", 0L, SystemStatusHelper.parseUptimeSec(null))

            // SELinux non-listable thermalDir fallback respects thermal_zone0/type skip-list
            val selinuxThm = File(tmpRoot, "selinux_thm").apply { mkdirs() }
            val tz0 = File(selinuxThm, "thermal_zone0").apply { mkdirs() }
            File(tz0, "type").writeText("battery\n")
            File(tz0, "temp").writeText("36000\n")
            val nonListableDir = object : File(selinuxThm.absolutePath) {
                override fun listFiles(filter: FileFilter?): Array<File>? = null
            }
            checkEq("SELinux thermal_zone0 fallback rejects battery type", null, SystemStatusHelper.readSocTempCFrom(nonListableDir))
            File(tz0, "type").writeText("soc-thermal\n")
            File(tz0, "temp").writeText("51200\n")
            checkEq("SELinux thermal_zone0 fallback accepts soc-thermal", 51.2f, SystemStatusHelper.readSocTempCFrom(nonListableDir))

            // formatWifiActionResult 4-branch matrix
            val stConn = SystemStatus(wifiConnected = true, ssid = "Living5G", ip = "10.0.0.5")
            val stConnNoSsid = SystemStatus(wifiConnected = true, ssid = "", ip = "10.0.0.5")
            val stConnNoIp = SystemStatus(wifiConnected = true, ssid = "", ip = "")
            val stOff = SystemStatus(wifiConnected = false)

            val b1 = SystemStatusHelper.formatWifiActionResult(reconnOk = true, scanOk = false, st = stConn)
            check("wifi branch 1 (reconnOk) success=true", b1.success)
            val b2 = SystemStatusHelper.formatWifiActionResult(reconnOk = false, scanOk = true, st = stOff)
            check("wifi branch 2 (scanOk) success=true", b2.success)
            val b3a = SystemStatusHelper.formatWifiActionResult(reconnOk = false, scanOk = false, st = stConn)
            check("wifi branch 3a (connected w/ SSID) success=false & mentions SSID", !b3a.success && b3a.message.contains("Living5G"))
            val b3b = SystemStatusHelper.formatWifiActionResult(reconnOk = false, scanOk = false, st = stConnNoSsid)
            check("wifi branch 3b (connected w/ IP) mentions IP", !b3b.success && b3b.message.contains("10.0.0.5"))
            val b3c = SystemStatusHelper.formatWifiActionResult(reconnOk = false, scanOk = false, st = stConnNoIp)
            check("wifi branch 3c (connected no IP) mentions без IP", !b3c.success && b3c.message.contains("без IP"))
            val b4 = SystemStatusHelper.formatWifiActionResult(reconnOk = false, scanOk = false, st = stOff)
            check("wifi branch 4 (disconnected rejected) success=false", !b4.success)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. MediaSessionBridge: Exact ':'-Token Grant, Buffering Toggle & Sanitization
    // -------------------------------------------------------------------------

    private fun testMediaSessionGrantParsingBufferingToggleAndSanitization() {
        val full = "com.will.ambienthome/com.will.ambienthome.data.AmbientNotificationListener"
        val short = "com.will.ambienthome/.data.AmbientNotificationListener"

        checkEq("grant exact full match", true, MediaSessionBridge.isListenerGrantedInFlat(full, full, short))
        checkEq("grant exact short match", true, MediaSessionBridge.isListenerGrantedInFlat(short, full, short))
        checkEq("grant multi-entry middle match", true, MediaSessionBridge.isListenerGrantedInFlat("com.a/.A:$short:com.b/.B", full, short))

        // Spoofing & malformed token rejections
        checkEq("grant rejects prefix spoof", false, MediaSessionBridge.isListenerGrantedInFlat("evil.$full", full, short))
        checkEq("grant rejects suffix spoof", false, MediaSessionBridge.isListenerGrantedInFlat("${short}2", full, short))
        checkEq("grant rejects leading space", false, MediaSessionBridge.isListenerGrantedInFlat(" $short", full, short))
        checkEq("grant rejects trailing newline", false, MediaSessionBridge.isListenerGrantedInFlat("$short\n", full, short))
        checkEq("grant rejects embedded NUL", false, MediaSessionBridge.isListenerGrantedInFlat("$short\u0000", full, short))
        checkEq("grant rejects empty/null", false, MediaSessionBridge.isListenerGrantedInFlat(null, full, short) || MediaSessionBridge.isListenerGrantedInFlat("", full, short))

        // Toggle parity: PLAYING & BUFFERING both pause; PAUSED/STOPPED/NONE/null play
        checkEq("shouldPauseOnToggle STATE_PLAYING -> true", true, MediaSessionBridge.shouldPauseOnToggle(PlaybackState.STATE_PLAYING))
        checkEq("shouldPauseOnToggle STATE_BUFFERING -> true", true, MediaSessionBridge.shouldPauseOnToggle(PlaybackState.STATE_BUFFERING))
        checkEq("shouldPauseOnToggle STATE_PAUSED -> false", false, MediaSessionBridge.shouldPauseOnToggle(PlaybackState.STATE_PAUSED))
        checkEq("shouldPauseOnToggle STATE_STOPPED -> false", false, MediaSessionBridge.shouldPauseOnToggle(PlaybackState.STATE_STOPPED))
        checkEq("shouldPauseOnToggle STATE_NONE -> false", false, MediaSessionBridge.shouldPauseOnToggle(PlaybackState.STATE_NONE))
        checkEq("shouldPauseOnToggle null -> false", false, MediaSessionBridge.shouldPauseOnToggle(null))

        // Metadata sanitization: CTL, BiDi, surrogate boundary & cap
        val badTitle = "\u202ETrack\u0000\n" + "T".repeat(90) + "\uD83C\uDFB5"
        val cleanTitle = MediaSessionBridge.sanitizeMediaField(badTitle, 96)
        check("media title <=96, 0 CTL, 0 lone surrogates", cleanTitle.length <= 96 && !hasLoneSurrogate(cleanTitle) && cleanTitle.none { it.code < 0x20 })
        val boundaryTitle = MediaSessionBridge.sanitizeMediaField("X".repeat(95) + "\uD83C\uDFB5", 96)
        checkEq("media title emoji boundary cut to 95", "X".repeat(95), boundaryTitle)
        checkEq("media null -> empty", "", MediaSessionBridge.sanitizeMediaField(null, 64))
    }

    // -------------------------------------------------------------------------
    // 6. AudioDeviceObserver USB Hygiene & AppRepository Invariants
    // -------------------------------------------------------------------------

    private fun testAudioUsbVolumeSanitizationAndAppRepositoryInvariants() {
        // USB volume sanitization & RootBridgeClient.isValidVolumeId enforcement
        val okVol = AudioDeviceObserver.sanitizeUsbVolume("public:8,1", "ABCD-1234", "  Samsung USB  ")
        checkEq("valid USB volume id", "public:8,1", okVol?.id)
        checkEq("valid USB volume label", "Samsung USB", okVol?.label)

        // Injected voldId rejected -> falls back cleanly to valid public:$uuid
        val fallbackVol = AudioDeviceObserver.sanitizeUsbVolume("public:8,1;id", "ABCD-1234", "Movies")
        checkEq("injected voldId falls back to public:uuid", "public:ABCD-1234", fallbackVol?.id)
        checkEq("injected voldId fallback label preserved", "Movies", fallbackVol?.label)

        // CTL before trim on voldId & uuid rejected
        checkEq("voldId trailing LF + null uuid -> null", null, AudioDeviceObserver.sanitizeUsbVolume("public:8,1\n", null, "Disk"))
        checkEq("voldId traversal + bad uuid -> null", null, AudioDeviceObserver.sanitizeUsbVolume("public:8..1", "bad;uuid", "Disk"))
        checkEq("both empty -> null", null, AudioDeviceObserver.sanitizeUsbVolume("", "", "Disk"))

        // No "USB ()" when description & uuid blank
        val noDescNoUuid = AudioDeviceObserver.sanitizeUsbVolume("public:8,1", "", "")
        checkEq("empty desc & uuid -> 'USB' (never 'USB ()')", "USB", noDescNoUuid?.label)
        val noDescWithUuid = AudioDeviceObserver.sanitizeUsbVolume(null, "1234-ABCD", "  ")
        checkEq("empty desc w/ uuid -> 'USB (1234-ABCD)'", "USB (1234-ABCD)", noDescWithUuid?.label)

        // Hostile FAT label CTL/BiDi/surrogate cap <= 48
        val hostileLabel = AudioDeviceObserver.sanitizeUsbVolume("public:8,1", null, "\u202E" + "F".repeat(47) + "\uD83D\uDCBE\u0000\n")
        checkEq("hostile FAT label surrogate-safe <=48", "F".repeat(47), hostileLabel?.label)
        check("hostile FAT label 0 lone surrogates", hostileLabel != null && !hasLoneSurrogate(hostileLabel.label))

        // Bluetooth audio device type classification
        checkEq("BT A2DP true", true, AudioDeviceObserver.isBluetoothAudioType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        checkEq("BT SCO true", true, AudioDeviceObserver.isBluetoothAudioType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        checkEq("BLE Headset (26) true", true, AudioDeviceObserver.isBluetoothAudioType(26))
        checkEq("BLE Speaker (27) true", true, AudioDeviceObserver.isBluetoothAudioType(27))
        checkEq("HDMI false", false, AudioDeviceObserver.isBluetoothAudioType(AudioDeviceInfo.TYPE_HDMI))
        checkEq("Builtin Speaker false", false, AudioDeviceObserver.isBluetoothAudioType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))

        // AppRepository.orderVisible invariants (dedup, pinned, hidden, virtual WoL)
        val apps = listOf(
            AppEntry("com.z.app", "Z", "Zeta", true, 1L),
            AppEntry("org.smarttube.stable", "ST", "SmartTube", true, 1L),
            AppEntry("org.smarttube.stable", "ST2", "SmartTube Dup", true, 2L),
            AppEntry("com.hidden.app", "H", "Hidden", true, 1L),
            AppEntry(CustomShortcuts.WOL_PACKAGE, CustomShortcuts.WOL_CLASS, "MyPC", true, 1L, isVirtual = true)
        )
        val layout = AppsLayoutState(
            dockOrder = listOf("com.z.app", "org.smarttube.stable"),
            pinnedPackages = listOf(CustomShortcuts.WOL_PACKAGE),
            hiddenPackages = setOf("com.hidden.app")
        )
        val ordered = AppRepository.orderVisible(apps, layout)
        checkEq(
            "orderVisible dedups, pins virtual WoL first, hides hidden, respects dockOrder",
            listOf(CustomShortcuts.WOL_PACKAGE, "com.z.app", "org.smarttube.stable"),
            ordered.map { it.packageName }
        )

        // AppRepository.isValidFullBleedSize bounds
        checkEq("fullBleed 192x192 valid", true, AppRepository.isValidFullBleedSize(192, 192))
        checkEq("fullBleed 5x5 valid", true, AppRepository.isValidFullBleedSize(5, 5))
        checkEq("fullBleed 4x100 rejected", false, AppRepository.isValidFullBleedSize(4, 100))
        checkEq("fullBleed 100x4 rejected", false, AppRepository.isValidFullBleedSize(100, 4))
        checkEq("fullBleed 0x0 rejected", false, AppRepository.isValidFullBleedSize(0, 0))
        checkEq("fullBleed -5x10 rejected", false, AppRepository.isValidFullBleedSize(-5, 10))
    }

    // -------------------------------------------------------------------------
    // 7. v3.2.0: Storage StatFs Math, TorrServe Local Probe, Backup PIN & Dock Ops
    // -------------------------------------------------------------------------

    private fun testStorageTorrServeProbeBackupPinAndDockOps() {
        // Storage bytes -> MB clamping & overflow safety
        val gb = 1024L * 1024L * 1024L
        checkEq("storageBytesToMb 6GB/16GB", 6144L to 16384L, SystemStatusHelper.storageBytesToMb(6L * gb, 16L * gb))
        checkEq("storageBytesToMb avail>total clamped", 4096L to 4096L, SystemStatusHelper.storageBytesToMb(9L * gb, 4L * gb))
        checkEq("storageBytesToMb negative avail -> 0", 0L to 4096L, SystemStatusHelper.storageBytesToMb(-100L, 4L * gb))
        checkEq("storageBytesToMb zero total -> 0,0", 0L to 0L, SystemStatusHelper.storageBytesToMb(1024L, 0L))
        val jvmStorage = SystemStatusHelper.readStorageMb(".")
        check("readStorageMb never throws on JVM", jvmStorage.first >= 0L && jvmStorage.second >= jvmStorage.first)
        val diagWithFlash = DiagnosticsSnapshot(50.0f, 1024L, 4096L, 3600L, "interactive", 408, 0, SystemStatus(), 6144L, 12288L, true)
        check("DiagnosticsSnapshot formats Flash GB", diagWithFlash.formatHardwareLine().contains("Flash: 6.0/12.0 ГБ"))

        // TorrServe local loopback probe against real ephemeral ServerSocket (200 -> true, 500 -> false, closed -> false, non-loopback -> null)
        checkEq("probeTorrServeUp blocks non-loopback host", null, SystemStatusHelper.probeTorrServeUp("8.8.8.8", 8090, 100))
        checkEq("probeTorrServeUp rejects invalid port", null, SystemStatusHelper.probeTorrServeUp("127.0.0.1", 0, 100))

        val okSrv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        okSrv.soTimeout = 2000
        val okPort = okSrv.localPort
        val okThread = Thread {
            try {
                okSrv.accept().use { s ->
                    s.soTimeout = 500
                    s.getInputStream().read(ByteArray(256))
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nMatriX.152".toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().flush()
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        try {
            checkEq("probeTorrServeUp HTTP 200 -> true", true, SystemStatusHelper.probeTorrServeUp("127.0.0.1", okPort, 500))
        } finally {
            okSrv.close(); okThread.join(1000)
        }

        val errSrv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        errSrv.soTimeout = 2000
        val errPort = errSrv.localPort
        val errThread = Thread {
            try {
                errSrv.accept().use { s ->
                    s.soTimeout = 500
                    s.getInputStream().read(ByteArray(256))
                    s.getOutputStream().write("HTTP/1.1 503 Unavailable\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().flush()
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        try {
            checkEq("probeTorrServeUp HTTP 503 -> false", false, SystemStatusHelper.probeTorrServeUp("127.0.0.1", errPort, 500))
        } finally {
            errSrv.close(); errThread.join(1000)
        }
        checkEq("probeTorrServeUp closed port -> false", false, SystemStatusHelper.probeTorrServeUp("127.0.0.1", errPort, 150))

        // SettingsBackupCodec round-trip PIN safety
        val deviceState = LauncherState(features = FeatureState(webRemote = WebRemoteConfig(true, 8765, "654321")))
        val exported = SettingsBackupCodec.encode(deviceState)
        check("backup export omits PIN", !exported.contains("654321") && !exported.contains("\"pin\""))
        val imported = SettingsBackupCodec.decode(exported, fallback = LauncherState(features = FeatureState(webRemote = WebRemoteConfig(true, 8765, "112233"))))
        checkEq("backup import preserves active device PIN", "112233", imported?.features?.webRemote?.pin)

        // AppOrdering.applyDockOp
        val vis = listOf("org.a.one", "org.b.two", "org.c.three")
        val initLayout = AppsLayoutState(dockOrder = vis, pinnedPackages = listOf("org.a.one"))
        val pinned = AppOrdering.applyDockOp(initLayout, "pin", "org.c.three", "", vis)
        checkEq("dock op pin adds pkg", listOf("org.a.one", "org.c.three"), pinned?.pinnedPackages)
        val unpinned = AppOrdering.applyDockOp(initLayout, "unpin", "org.a.one", "", vis)
        checkEq("dock op unpin removes pkg", emptyList<String>(), unpinned?.pinnedPackages)
        val movedUp = AppOrdering.applyDockOp(initLayout, "move", "org.c.three", "up", vis)
        checkEq("dock op move up shifts unpinned", listOf("org.a.one", "org.c.three", "org.b.two"), movedUp?.dockOrder)
        val edgeMove = AppOrdering.applyDockOp(initLayout, "move", "org.a.one", "up", vis)
        checkEq("dock op move at boundary idempotent", initLayout, edgeMove)
        checkEq("dock op move unknown pkg -> null", null, AppOrdering.applyDockOp(initLayout, "move", "org.missing.app", "up", vis))
        checkEq("dock op hide self refused -> null", null, AppOrdering.applyDockOp(initLayout, "hide", "com.will.ambienthome", "", vis))
        val hidden = AppOrdering.applyDockOp(initLayout, "hide", "org.b.two", "", vis)
        checkEq("dock op hide adds pkg", setOf("org.b.two"), hidden?.hiddenPackages)
        checkEq("dock op pin hidden refused (V-04)", null, AppOrdering.applyDockOp(hidden!!, "pin", "org.b.two", "", vis))
        checkEq("dock op move hidden refused (V-04)", null, AppOrdering.applyDockOp(hidden, "move", "org.b.two", "up", vis))
        checkEq("dock op reset preserves hidden by default (T1-1.8)", AppsLayoutState(hiddenPackages = setOf("org.b.two")), AppOrdering.applyDockOp(hidden, "reset", "", "", vis))
        checkEq("dock op reset(includeHidden=true) clears hidden", AppsLayoutState(), AppOrdering.applyDockOp(hidden, "reset", "", "", vis, includeHidden = true))
        val unhidden = AppOrdering.applyDockOp(hidden, "unhide", "org.b.two", "", vis)
        checkEq("dock op unhide removes pkg", emptySet<String>(), unhidden?.hiddenPackages)
        checkEq("dock op reset clears layout", AppsLayoutState(), AppOrdering.applyDockOp(initLayout, "reset", "", "", vis))

        // V-11 & T1-1.2: WeatherClient.parseForecastJson 22:00 hourly shift across midnight + is_day/humidity/precip/sunrise
        val nightForecastJson = """
        {
          "current": {
            "time": "2026-12-02T22:15",
            "temperature_2m": -4.2,
            "apparent_temperature": -8.1,
            "weather_code": 0,
            "wind_speed_10m": 12.4,
            "is_day": 0,
            "relative_humidity_2m": 82,
            "precipitation_probability": 15
          },
          "hourly": {
            "time": [
              "2026-12-02T00:00","2026-12-02T03:00","2026-12-02T21:00",
              "2026-12-02T22:00","2026-12-02T23:00","2026-12-03T00:00",
              "2026-12-03T01:00","2026-12-03T02:00","2026-12-03T03:00","2026-12-03T04:00"
            ],
            "temperature_2m": [1,2,-3,-4,-5,-6,-7,-8,-9,-10],
            "weather_code": [0,0,0,0,2,2,3,61,61,71],
            "is_day": [0,0,0,0,0,0,0,0,0,0],
            "precipitation_probability": [0,0,5,10,15,20,35,60,70,80]
          },
          "daily": {
            "time": ["2026-12-02","2026-12-03","2026-12-04"],
            "weather_code": [0,61,71],
            "temperature_2m_max": [-1,2,-3],
            "temperature_2m_min": [-9,-5,-12],
            "precipitation_probability_max": [15,65,80],
            "sunrise": ["2026-12-02T08:34","2026-12-03T08:36","2026-12-04T08:37"],
            "sunset": ["2026-12-02T15:58","2026-12-03T15:57","2026-12-04T15:56"]
          }
        }
        """.trimIndent()
        val snapNight = WeatherClient.parseForecastJson(nightForecastJson, "Москва", fetchedAtMs = 1_700_000_000_000L)
        check("parseForecastJson parses enriched night payload", snapNight != null)
        if (snapNight != null) {
            checkEq("is_day=0 -> isDay=false", false, snapNight.isDay)
            checkEq("humidityPct parsed", 82, snapNight.humidityPct)
            checkEq("precipProb parsed from current hour (22:00)", 10, snapNight.precipProb)
            checkEq("sunrise HH:mm extracted", "08:34", snapNight.sunrise)
            checkEq("sunset HH:mm extracted", "15:58", snapNight.sunset)
            check("hourly at 22:15 skips morning 00:00 and starts >= 22:00", snapNight.hourly.isNotEmpty() && snapNight.hourly.first().hourLabel == "22:00")
            check("hourly spans into next day (01:00)", snapNight.hourly.any { it.hourLabel == "01:00" && !it.isDay && it.precipProb == 35 })
            checkEq("daily[0] compact label Сегодня", "Сегодня", snapNight.daily.getOrNull(0)?.dayLabel)
            checkEq("daily[1] compact label Завтра", "Завтра", snapNight.daily.getOrNull(1)?.dayLabel)
            checkEq("daily[1] precipProb", 65, snapNight.daily.getOrNull(1)?.precipProb)
        }

        // V-22: OnlineWallpaperProvider JPEG EOI & Content-Length truncation rejection + orphan captions prune
        val tmpWp = Files.createTempDirectory("ambient_w4_online_wp").toFile()
        try {
            val truncatedJpg = makeValidJpeg(9000, includeEoi = false)
            checkEq("JPEG without FF D9 EOI rejected (V-22)", false, OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(truncatedJpg), File(tmpWp, "trunc.jpg")))
            val okJpg = makeValidJpeg(9000, includeEoi = true)
            checkEq("JPEG with mismatched expectedContentLength rejected (V-22)", false, OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(okJpg), File(tmpWp, "len.jpg"), expectedContentLength = 9500L))
            checkEq("JPEG with exact expectedContentLength & FF D9 accepted", true, OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(okJpg), File(tmpWp, "ok.jpg"), expectedContentLength = 9000L))

            val cacheDir = File(tmpWp, "cache").apply { mkdirs() }
            File(cacheDir, "keep.jpg").writeBytes(okJpg)
            val capsMap = linkedMapOf("keep.jpg" to "Kept", "orphan.jpg" to "Stale")
            OnlineWallpaperProvider.pruneOldCache(cacheDir, capsMap)
            checkEq("pruneOldCache removes orphan captions (V-22)", mapOf("keep.jpg" to "Kept"), capsMap)

            // Court #115 P2: refreshInDir stamps fresh downloads strictly newer than existing cache in ready[0] > ready[1] > ready[2] order
            val mtimeDir = File(tmpWp, "mtime_cache").apply { mkdirs() }
            val futureOld = File(mtimeDir, "daily_20250101.jpg").apply {
                writeBytes(okJpg)
                setLastModified(System.currentTimeMillis() + 60_000L)
            }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val metas = listOf(
                DailyWallpaperMeta("https://www.bing.com/a.jpg", "Today", "20261203"),
                DailyWallpaperMeta("https://www.bing.com/b.jpg", "Yesterday", "20261202"),
                DailyWallpaperMeta("https://www.bing.com/c.jpg", "Earlier", "20261201")
            )
            val refreshed = OnlineWallpaperProvider.refreshInDir(mtimeDir, force = true, fetchMetas = { metas }) { _, target ->
                target.writeBytes(okJpg); true
            }
            checkEq("refreshInDir downloaded fresh batch", true, refreshed)
            val listed = OnlineWallpaperProvider.listCachedInDir(mtimeDir)
            checkEq("listCachedInDir strictly newest-first ready[0]>ready[1]>ready[2]", listOf("daily_20261203.jpg", "daily_20261202.jpg", "daily_20261201.jpg"), listed.map { it.file.name })
            check("old future-skewed file pruned below fresh batch", !futureOld.exists())
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
        } finally {
            tmpWp.deleteRecursively()
        }

        // T1-2.5: TorrServe 10s TTL probe cache
        SystemStatusHelper.clearTorrServeCacheForTest()
        try {
            var probeCalls = 0
            val firstProbe = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { probeCalls++; true }
            val secondProbe = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { probeCalls++; false }
            val forcedProbe = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = true) { probeCalls++; false }
            checkEq("probeTorrServeUpCached caches within 10s TTL", true, firstProbe == true && secondProbe == true && forcedProbe == false && probeCalls == 2)
        } finally {
            SystemStatusHelper.clearTorrServeCacheForTest()
        }

        // Wave 5 P1 regression: Wikimedia thumb.wikimedia.org live format + fallback to info["url"]
        val liveThumb = "https://thumb.wikimedia.org/wikipedia/commons/thumb/a/ab/Alps.jpg/1920px-Alps.jpg"
        val liveUpload = "https://upload.wikimedia.org/wikipedia/commons/a/ab/Alps.jpg"
        checkEq("isAllowedImageHost accepts thumb.wikimedia.org", true, OnlineWallpaperProvider.isAllowedImageHost(liveThumb))
        checkEq("isAllowedImageHost rejects subdomain of thumb.wikimedia.org", false, OnlineWallpaperProvider.isAllowedImageHost("https://evil.thumb.wikimedia.org/a.jpg"))
        val liveWikiJson = """{"query":{"pages":{"101":{"title":"File:Swiss Alps.jpg","imageinfo":[{"thumburl":"$liveThumb","url":"$liveUpload"}]}}}}"""
        val liveMetas = OnlineWallpaperProvider.parseWikimediaJson(liveWikiJson)
        checkEq("parseWikimediaJson accepts live thumb.wikimedia.org URL", listOf(liveThumb), liveMetas.map { it.url })
        checkEq("parseWikimediaJson strips File: and extension", "Swiss Alps", liveMetas.firstOrNull()?.caption)

        val fallbackNonJpgThumb = """{"query":{"pages":{"102":{"title":"File:Glacier.jpeg","imageinfo":[{"thumburl":"https://thumb.wikimedia.org/a/1920px-Glacier.webp","url":"$liveUpload"}]}}}}"""
        checkEq("parseWikimediaJson falls back to info.url when thumburl is non-JPEG", listOf(liveUpload), OnlineWallpaperProvider.parseWikimediaJson(fallbackNonJpgThumb).map { it.url })

        val fallbackBadHostThumb = """{"query":{"pages":{"103":{"title":"File:Fjord.jpg","imageinfo":[{"thumburl":"https://evil.example.com/1920px-Fjord.jpg","url":"$liveUpload"}]}}}}"""
        checkEq("parseWikimediaJson falls back to info.url when thumburl host disallowed", listOf(liveUpload), OnlineWallpaperProvider.parseWikimediaJson(fallbackBadHostThumb).map { it.url })

        val bothBadWiki = """{"query":{"pages":{"104":{"title":"File:Vector.svg","imageinfo":[{"thumburl":"https://evil.example.com/a.jpg","url":"https://upload.wikimedia.org/a.svg"}]}}}}"""
        checkEq("parseWikimediaJson skips entry when both thumburl and url invalid", 0, OnlineWallpaperProvider.parseWikimediaJson(bothBadWiki).size)
    }

    private fun testWave41aManifestExactAlarmAndFgsContracts() {
        val manifestFile = listOf(
            File("AndroidManifest.xml"),
            File("launcher/AndroidManifest.xml"),
            File("../AndroidManifest.xml")
        ).firstOrNull { it.isFile }
        check("[PROTO-001][PROTO-010] AndroidManifest.xml located", manifestFile != null)
        if (manifestFile != null) {
            val xml = manifestFile.readText(Charsets.UTF_8)
            check("[PROTO-001] AndroidManifest declares SCHEDULE_EXACT_ALARM", xml.contains("android.permission.SCHEDULE_EXACT_ALARM"))
            check("[PROTO-001] AndroidManifest forbids Play-restricted USE_EXACT_ALARM", !xml.contains("android.permission.USE_EXACT_ALARM"))
            check("[PROTO-010] AndroidManifest declares POST_NOTIFICATIONS", xml.contains("android.permission.POST_NOTIFICATIONS"))
        }

        val sleepFile = listOf(
            File("src/com/will/ambienthome/data/SleepTimerController.kt"),
            File("launcher/src/com/will/ambienthome/data/SleepTimerController.kt")
        ).firstOrNull { it.isFile }
        check("[PROTO-001] SleepTimerController.kt located", sleepFile != null)
        if (sleepFile != null) {
            val src = sleepFile.readText(Charsets.UTF_8)
            check("[PROTO-001] SleepTimerController guards setExactAndAllowWhileIdle with canScheduleExactAlarms", src.contains("canScheduleExactAlarms()") && src.contains("Build.VERSION.SDK_INT"))
        }

        val helper = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("shouldUseExactAlarm") && it.parameterCount == 2 }
        check("[PROTO-001] SleepTimerController exposes shouldUseExactAlarm guard helper", helper != null)
        if (helper != null) {
            helper.isAccessible = true
            checkEq("[PROTO-001] API 30 uses exact alarm without API 31 check", true, helper.invoke(SleepTimerController, 30, { false }))
            checkEq("[PROTO-001] API 31 denied falls back to inexact alarm", false, helper.invoke(SleepTimerController, 31, { false }))
            checkEq("[PROTO-001] API 33 granted uses exact alarm", true, helper.invoke(SleepTimerController, 33, { true }))
            checkEq("[PROTO-001] API 33 SecurityException falls back safely", false, helper.invoke(SleepTimerController, 33, { throw SecurityException("denied") }))
        }

        val fgsFile = listOf(
            File("src/com/will/ambienthome/LanWebRemoteService.kt"),
            File("launcher/src/com/will/ambienthome/LanWebRemoteService.kt")
        ).firstOrNull { it.isFile }
        check("[PROTO-010] LanWebRemoteService.kt located", fgsFile != null)
        if (fgsFile != null) {
            val src = fgsFile.readText(Charsets.UTF_8)
            val startFgBlock = src.substringAfter("private fun startSilentForeground", "").substringBefore("private fun safeStopForeground", "")
            check("[PROTO-010] startSilentForeground calls stopSelf() and clears isServerRunning on startForeground failure", startFgBlock.contains("stopSelf()") && startFgBlock.contains("isServerRunning = false"))
        }
    }

    private fun testWave42aDataServicesSpecRegressions() {
        val validJpg = makeValidJpeg(9_000)
        val tmpRoot = Files.createTempDirectory("ambient_w42a_hard").toFile()
        try {
            // [BUG-020] pruneOldCache deletes <=8000B ghost .jpg files FIRST and keeps valid >8KB jpgs
            val ghostDir = File(tmpRoot, "ghosts").apply { mkdirs() }
            val nowWall = System.currentTimeMillis()
            val validFiles = (1..5).map { i ->
                File(ghostDir, "daily_valid_$i.jpg").apply { writeBytes(validJpg); setLastModified(nowWall - (100 - i) * 1000L) }
            }
            val ghostFiles = (1..10).map { i ->
                File(ghostDir, "daily_ghost_$i.jpg").apply { writeBytes(ByteArray(128) { 0x11 }); setLastModified(nowWall + i * 10_000L) }
            }
            val ghostCaps = mutableMapOf("daily_valid_5.jpg" to "V5", "daily_ghost_10.jpg" to "Ghost")
            OnlineWallpaperProvider.pruneOldCache(ghostDir, ghostCaps)
            checkEq("[BUG-020] all 10 newer 128B ghost jpgs deleted", 0, ghostFiles.count { it.exists() })
            checkEq("[BUG-020] 3 newest valid >8KB jpgs retained", 3, validFiles.count { it.exists() })
            check("[BUG-020] valid_3/4/5 kept", validFiles[2].exists() && validFiles[3].exists() && validFiles[4].exists())
            checkEq("[BUG-020] ghost caption purged, valid kept", mapOf("daily_valid_5.jpg" to "V5"), ghostCaps)

            // [BUG-020] downloadMissing excludes <=8000B future ghost from maxExistingMtime
            val mtimeGhostDir = File(tmpRoot, "ghost_mtime").apply { mkdirs() }
            val farFuture = nowWall + 3_600_000L
            File(mtimeGhostDir, "daily_future_ghost.jpg").apply { writeBytes(ByteArray(128)); setLastModified(farFuture) }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            OnlineWallpaperProvider.refreshInDir(
                mtimeGhostDir, force = true,
                fetchMetas = { listOf(DailyWallpaperMeta("https://www.bing.com/a.jpg", "Ok", "20261206")) },
                downloader = { _, target -> target.writeBytes(validJpg); true }
            )
            val savedFresh = File(mtimeGhostDir, "daily_20261206.jpg")
            check("[BUG-020] fresh download mtime not skewed by future 128B ghost", savedFresh.exists() && savedFresh.lastModified() < farFuture - 60_000L, "mtime=${savedFresh.lastModified()} farFuture=$farFuture")

            // [BUG-024][BUG-048] Bing CDN fail -> Wikimedia fallback, failure budget, safeName dedup
            val dedupDir = File(tmpRoot, "dedup").apply { mkdirs() }
            var dlCalls = 0
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val dupMetas = listOf(
                DailyWallpaperMeta("https://www.bing.com/1.jpg", "First Caption", "2026-12-01"),
                DailyWallpaperMeta("https://www.bing.com/2.jpg", "Overwrite Attempt", "2026/12/01"),
                DailyWallpaperMeta("https://www.bing.com/3.jpg", "Second", "2026-12-02")
            )
            OnlineWallpaperProvider.refreshInDir(dedupDir, force = true, fetchMetas = { dupMetas }) { _, t ->
                dlCalls++; t.writeBytes(validJpg); true
            }
            checkEq("[BUG-048] duplicate sanitized dateKey downloaded once", 2, dlCalls)
            checkEq("[BUG-048] first caption preserved on dateKey collision", "First Caption", OnlineWallpaperProvider.readCaptionsInDir(dedupDir)["daily_20261201.jpg"])

            val budgetDir = File(tmpRoot, "budget").apply { mkdirs() }
            var failAttempts = 0
            val sevenBing = (1..7).map { DailyWallpaperMeta("https://www.bing.com/f$it.jpg", "C$it", "2026120$it") }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            OnlineWallpaperProvider.refreshInDir(budgetDir, force = true, fetchMetas = { sevenBing }) { _, _ -> failAttempts++; false }
            check("[BUG-024] consecutive Bing CDN failures bounded (<7)", failAttempts in 1..3, "attempts=$failAttempts")

            val fbMethod = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("refreshInDir") && !it.name.contains("\$default") && it.parameterCount == 5
            }?.apply { isAccessible = true }
            check("[BUG-024] refreshInDir supports fallback metas provider", fbMethod != null)
            if (fbMethod != null) {
                val fbDir = File(tmpRoot, "fallback").apply { mkdirs() }
                var wikiCalled = false
                val wikiMeta = listOf(DailyWallpaperMeta("https://upload.wikimedia.org/w.jpg", "Wiki", "wiki_7"))
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
                val ok = fbMethod.invoke(
                    OnlineWallpaperProvider, fbDir, true,
                    { sevenBing },
                    { url: String, t: File -> if (url.contains("wikimedia")) { t.writeBytes(validJpg); true } else false },
                    { wikiCalled = true; wikiMeta }
                ) as Boolean
                checkEq("[BUG-024] Wikimedia fallback invoked when Bing CDN fails", true, wikiCalled)
                checkEq("[BUG-024] Wikimedia fallback succeeds", true, ok)
                checkEq("[BUG-024] Wikimedia image cached", true, File(fbDir, "daily_wiki_7.jpg").exists())
            }

            // [PROTO-022][LEGAL-003] WIKI_API requests filtered extmetadata for CC BY-SA attribution (never unbounded extmetadata)
            val wikiApiField = OnlineWallpaperProvider::class.java.getDeclaredField("WIKI_API").apply { isAccessible = true }
            val wikiApiVal = wikiApiField.get(null) as String
            check("[PROTO-022][LEGAL-003] WIKI_API requests filtered extmetadata", wikiApiVal.contains("extmetadata") && wikiApiVal.contains("iiextmetadatafilter="), wikiApiVal)
            check("[PROTO-022] WIKI_API retains iiprop=url", wikiApiVal.contains("iiprop=url"), wikiApiVal)

            // [SEC-016] Exact Bing host allowlist + httpGetStringFrom pre/post guard
            checkEq("[SEC-016] www.bing.com allowed", true, OnlineWallpaperProvider.isAllowedImageHost("https://www.bing.com/a.jpg"))
            checkEq("[SEC-016] th.bing.com allowed", true, OnlineWallpaperProvider.isAllowedImageHost("https://th.bing.com/a.jpg"))
            checkEq("[SEC-016] bing.com allowed", true, OnlineWallpaperProvider.isAllowedImageHost("https://bing.com/a.jpg"))
            checkEq("[SEC-016] arbitrary *.bing.com rejected", false, OnlineWallpaperProvider.isAllowedImageHost("https://arbitrary-unlisted.sub.bing.com/a.jpg"))
            checkEq("[SEC-016] cn.bing.com unlisted rejected", false, OnlineWallpaperProvider.isAllowedImageHost("https://cn.bing.com/a.jpg"))
            val badBingJson = """{"images":[{"url":"https://unlisted.sub.bing.com/a.jpg","startdate":"20261206","title":"X"}]}"""
            checkEq("[SEC-016] parseBingJson rejects unlisted subdomain", 0, OnlineWallpaperProvider.parseBingJson(badBingJson).size)
            val httpGetStrM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("httpGetStringFrom") && !it.name.contains("\$default") && it.parameterCount == 4
            }?.apply { isAccessible = true }
            check("[SEC-016] OnlineWallpaperProvider exposes httpGetStringFrom allowlist guard", httpGetStrM != null)
            if (httpGetStrM != null) {
                val trapHits = AtomicInteger(0)
                ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                    val t = Thread { try { ss.accept().use { trapHits.incrementAndGet() } } catch (_: Throwable) {} }.apply { isDaemon = true; start() }
                    val res = httpGetStrM.invoke(OnlineWallpaperProvider, "http://127.0.0.1:${ss.localPort}/x", setOf("www.bing.com"), false, 300L)
                    checkEq("[SEC-016] httpGetStringFrom blocks disallowed host", null, res)
                    checkEq("[SEC-016] 0 TCP hits to disallowed host", 0, trapHits.get())
                    ss.close(); t.join(200)
                }
            }

            // [BUG-025][SEC-014] Slow-drip monotonic total transfer deadline, interruption check & helper bounds
            checkEq("[SEC-014] readBoundedUtf8 maxBytes=0 -> null", null, try { OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream("a".toByteArray()), 0) } catch (t: Throwable) { "THREW:${t.javaClass.simpleName}" })
            checkEq("[SEC-014] readBoundedUtf8 maxBytes=-5 -> null", null, try { OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream("a".toByteArray()), -5) } catch (t: Throwable) { "THREW:${t.javaClass.simpleName}" })
            checkEq("[SEC-014] streamWithMagicCheck expectedContentLength>MAX rejected", false,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(validJpg), File(tmpRoot, "over.jpg"), 20_000_000L))
            val readTimedM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("readBoundedUtf8") && !it.name.contains("\$default") && it.parameterCount == 3
            }?.apply { isAccessible = true }
            check("[BUG-025] readBoundedUtf8 supports monotonic totalTimeoutMs", readTimedM != null)
            if (readTimedM != null) {
                val drip = object : InputStream() {
                    private var left = 40
                    override fun read(): Int { if (left-- <= 0) return -1; Thread.sleep(25); return 'a'.code }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val c = read(); if (c < 0) return -1; b[off] = c.toByte(); return 1
                    }
                }
                val t0 = System.nanoTime()
                val res = readTimedM.invoke(OnlineWallpaperProvider, drip, 4096, 90L)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[BUG-025] slow-drip readBoundedUtf8 returns null on deadline", null, res)
                check("[BUG-025] slow-drip readBoundedUtf8 bounded (<450ms)", elapsedMs < 450L, "elapsedMs=$elapsedMs")
                Thread.currentThread().interrupt()
                val intRes = try {
                    readTimedM.invoke(OnlineWallpaperProvider, ByteArrayInputStream("hello".toByteArray()), 4096, 5000L)
                } finally { Thread.interrupted() }
                checkEq("[BUG-025] interrupted readBoundedUtf8 aborts with null", null, intRes)
            }
            val weatherTimedM = WeatherClient::class.java.declaredMethods.firstOrNull {
                !it.isSynthetic && it.name.startsWith("httpGetFrom") && !it.name.contains("\$default") && !it.name.contains("\$lambda") && it.parameterCount == 6
            }?.apply { isAccessible = true }
            check("[BUG-025] WeatherClient.httpGetFrom supports monotonic totalTimeoutMs", weatherTimedM != null)
            if (weatherTimedM != null) {
                ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                    val srvThread = Thread {
                        try {
                            ss.accept().use { s ->
                                s.soTimeout = 500
                                try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                                val out = s.getOutputStream()
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 40\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                                repeat(40) { out.write('x'.code); out.flush(); Thread.sleep(30) }
                            }
                        } catch (_: Throwable) {}
                    }.apply { isDaemon = true; start() }
                    val t0 = System.nanoTime()
                    val body = weatherTimedM.invoke(WeatherClient, "http://127.0.0.1:${ss.localPort}/v1", setOf("127.0.0.1"), false, 500, 500, 120L)
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    checkEq("[BUG-025] WeatherClient slow-drip returns null on total deadline", null, body)
                    check("[BUG-025] WeatherClient slow-drip bounded (<600ms)", ms < 600L, "ms=$ms")
                    ss.close(); srvThread.join(300)
                }
            }

            // [SEC-012][SEC-014] WeatherClient dual URI/URL SSRF guard (0 TCP hits for userinfo/backslash/multidot)
            val ssrfHits = AtomicInteger(0)
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                val srvThread = Thread {
                    while (!ss.isClosed) {
                        try { ss.accept().use { s -> ssrfHits.incrementAndGet(); s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray()) } } catch (_: Throwable) { break }
                    }
                }.apply { isDaemon = true; start() }
                val uRes = WeatherClient.httpGetFrom("http://user:secret@127.0.0.1:${ss.localPort}/forecast", setOf("127.0.0.1"), requireHttps = false)
                checkEq("[SEC-012][SEC-014] userinfo URL rejected", null, uRes)
                val mdRes = WeatherClient.httpGetFrom("http://127.0.0.1....:${ss.localPort}/forecast", setOf("127.0.0.1"), requireHttps = false)
                checkEq("[SEC-012] multi-dot trailing host rejected", null, mdRes)
                checkEq("[SEC-012][SEC-014] 0 outbound TCP hits on hostile weather URLs", 0, ssrfHits.get())
                ss.close(); srvThread.join(200)
            }
            val allowWeatherM = WeatherClient::class.java.declaredMethods.firstOrNull {
                !it.isSynthetic && it.name.startsWith("isAllowedWeatherUrl") && !it.name.contains("\$default") && !it.name.contains("\$lambda") && it.parameterCount == 3 && it.parameterTypes[0] == String::class.java
            }?.apply { isAccessible = true }
            check("[SEC-012] WeatherClient exposes String dual-parse isAllowedWeatherUrl", allowWeatherM != null)
            if (allowWeatherM != null) {
                val hosts = setOf("api.open-meteo.com")
                for (bad in listOf(
                    "https://user:pass@api.open-meteo.com/v1",
                    "https://evil.com\\@api.open-meteo.com/v1",
                    "https://api.open-meteo.com..../v1",
                    "https://api.open-meteo.com:8443/v1",
                    "http://api.open-meteo.com/v1",
                    "https://api.open-meteo.com/v1\r\nX: 1"
                )) {
                    checkEq("[SEC-012][SEC-014] isAllowedWeatherUrl rejects '$bad'", false, allowWeatherM.invoke(WeatherClient, bad, hosts, true))
                }
                checkEq("[SEC-012][SEC-049] isAllowedWeatherUrl rejects trailing dot host", false, allowWeatherM.invoke(WeatherClient, "https://api.open-meteo.com./v1", hosts, true))
            }

            // [BUG-021][BUG-035][BUG-041] probeTorrServeUp monotonic deadline + strict HTTP status line + single-flight/epoch cache
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                val t = Thread {
                    try {
                        ss.accept().use { s ->
                            val out = s.getOutputStream()
                            val payload = "HTTP/1.1 200 OK\r\n\r\n".toByteArray()
                            for (b in payload) { out.write(b.toInt()); out.flush(); Thread.sleep(25) }
                        }
                    } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }
                val t0 = System.nanoTime()
                val res = SystemStatusHelper.probeTorrServeUp("127.0.0.1", ss.localPort, 80)
                val ms = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[BUG-021][BUG-041] slow-drip TorrServe probe times out -> false", false, res)
                check("[BUG-021][BUG-041] slow-drip TorrServe probe bounded (<350ms, not 475ms+)", ms < 350L, "ms=$ms")
                ss.close(); t.join(500)
            }
            for ((line, exp) in listOf(
                "HTTP/1.0 200 OK" to true,
                "HTTP/1.1 204 No Content" to true,
                "HTTP/1.1 302 Found" to true,
                "HTTP/1.1 404 Not Found" to true,
                "HTTP/1.1 500 Error" to false,
                "HTTP/1.9 200 OK" to false,
                "HTTP/1.x 200 OK" to false,
                "HTTP/2.0 200 OK" to false,
                "HTTP/1.1 0200 OK" to false
            )) {
                ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                    val t = Thread {
                        try {
                            ss.accept().use { s ->
                                s.soTimeout = 500
                                try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                                s.getOutputStream().write("$line\r\n\r\n".toByteArray())
                                s.getOutputStream().flush()
                                try { s.shutdownOutput() } catch (_: Throwable) {}
                            }
                        } catch (_: Throwable) {}
                    }.apply { isDaemon = true; start() }
                    checkEq("[BUG-021][BUG-041] probeTorrServeUp '$line'", exp, SystemStatusHelper.probeTorrServeUp("127.0.0.1", ss.localPort, 400))
                    ss.close(); t.join(200)
                }
            }
            SystemStatusHelper.clearTorrServeCacheForTest()
            try {
                val herdCalls = AtomicInteger(0)
                val herdStart = CountDownLatch(1); val herdDone = CountDownLatch(6)
                val herdResults = CopyOnWriteArrayList<Boolean?>()
                val herdErr = AtomicReference<Throwable?>(null)
                val herdThreads = (0 until 6).map {
                    Thread {
                        try {
                            if (!herdStart.await(5, TimeUnit.SECONDS)) throw AssertionError("herdStart timeout")
                            herdResults.add(SystemStatusHelper.probeTorrServeUpCached(null, force = false) {
                                herdCalls.incrementAndGet(); Thread.sleep(80); true
                            })
                        } catch (t: Throwable) {
                            herdErr.compareAndSet(null, t)
                        } finally {
                            herdDone.countDown()
                        }
                    }.apply { isDaemon = true; start() }
                }
                herdStart.countDown()
                check("[BUG-035] thundering-herd workers completed in time", herdDone.await(5, TimeUnit.SECONDS))
                herdThreads.forEach { it.join(1_000L) }
                check("[BUG-035] thundering-herd workers exited with 0 errors", herdErr.get() == null && herdThreads.none { it.isAlive }, "err=${herdErr.get()}")
                checkEq("[BUG-021][BUG-035][BUG-041] thundering-herd executes probeFn exactly once", 1, herdCalls.get())
                checkEq("[BUG-035] all 6 callers receive true", List(6) { true }, herdResults.toList())
                SystemStatusHelper.clearTorrServeCacheForTest()
                val inProbe = CountDownLatch(1); val finishProbe = CountDownLatch(1); val slowDone = CountDownLatch(1)
                val slowErr = AtomicReference<Throwable?>(null)
                val slowThread = Thread {
                    try {
                        SystemStatusHelper.probeTorrServeUpCached(null, force = false) {
                            inProbe.countDown()
                            if (!finishProbe.await(2, TimeUnit.SECONDS)) slowErr.compareAndSet(null, AssertionError("finishProbe timeout"))
                            true
                        }
                    } catch (t: Throwable) {
                        slowErr.compareAndSet(null, t)
                    } finally {
                        slowDone.countDown()
                    }
                }.apply { isDaemon = true; start() }
                check("[BUG-035] slow probe entered", inProbe.await(2, TimeUnit.SECONDS))
                SystemStatusHelper.clearTorrServeCacheForTest()
                finishProbe.countDown()
                check("[BUG-035] slow probe completed", slowDone.await(2, TimeUnit.SECONDS))
                slowThread.join(1_000L)
                check("[BUG-035] slow probe exited cleanly", !slowThread.isAlive && slowErr.get() == null, "err=${slowErr.get()}")
                val afterClearCalls = AtomicInteger(0)
                val freshAfterClear = SystemStatusHelper.probeTorrServeUpCached(null, force = false) { afterClearCalls.incrementAndGet(); false }
                checkEq("[BUG-035] invalidated mid-flight probe does not poison cache", 1, afterClearCalls.get())
                checkEq("[BUG-035] fresh probe returns false after invalidation", false, freshAfterClear)
            } finally {
                SystemStatusHelper.clearTorrServeCacheForTest()
            }

            // [BUG-023][BUG-033] MediaSessionBridge failover, null-token rebind, artist fallback, pkg sanitize
            val msComp = MediaSessionBridge.Companion::class.java
            val resolveArtistM = msComp.declaredMethods.firstOrNull { it.name.startsWith("resolveArtist") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[BUG-033] MediaSessionBridge exposes resolveArtist", resolveArtistM != null)
            if (resolveArtistM != null) {
                checkEq("[BUG-033] blank ARTIST falls back to ALBUM_ARTIST", "Album Band", resolveArtistM.invoke(MediaSessionBridge.Companion, "   ", "Album Band"))
                checkEq("[BUG-033] control-only ARTIST falls back to ALBUM_ARTIST", "Album Band", resolveArtistM.invoke(MediaSessionBridge.Companion, "\u0000\u202E", "Album Band"))
                checkEq("[BUG-033] valid ARTIST preferred", "Main Artist", resolveArtistM.invoke(MediaSessionBridge.Companion, "Main Artist", "Album Band"))
            }
            val rebindM = msComp.declaredMethods.firstOrNull { it.name.startsWith("shouldRebindSession") && it.parameterCount == 4 }?.apply { isAccessible = true }
            check("[BUG-033] MediaSessionBridge exposes shouldRebindSession", rebindM != null)
            if (rebindM != null) {
                checkEq("[BUG-033] null tokens with distinct ref triggers rebind", true, rebindM.invoke(MediaSessionBridge.Companion, true, false, null, null))
                checkEq("[BUG-033] null tokens with same ref skips rebind", false, rebindM.invoke(MediaSessionBridge.Companion, true, true, null, null))
            }
            val lblM = msComp.declaredMethods.firstOrNull { it.name.startsWith("resolveFallbackAppLabel") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[BUG-033] MediaSessionBridge exposes resolveFallbackAppLabel", lblM != null)
            if (lblM != null) {
                checkEq("[BUG-033] fallback pkg label sanitized against BiDi/CTL", "org.evil.app", lblM.invoke(MediaSessionBridge.Companion, "org.evil\u202E\u0085.app", "   "))
            }
            val failM = msComp.declaredMethods.firstOrNull { it.name.startsWith("selectFailoverSessionIndex") && it.parameterCount == 4 }?.apply { isAccessible = true }
            check("[BUG-023] MediaSessionBridge exposes selectFailoverSessionIndex", failM != null)
            if (failM != null) {
                val states = listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING)
                val titles = listOf("Old", "Paused Song", "Live Stream")
                val pkgs = listOf("org.a", "org.b", "org.c")
                checkEq("[BUG-023] failover skips stopped active(0) and picks PLAYING(2)", 2, failM.invoke(MediaSessionBridge.Companion, 0, states, titles, pkgs))
                checkEq("[BUG-023] failover skips destroyed(2) and picks PAUSED(1) with title", 1, failM.invoke(MediaSessionBridge.Companion, 2, states, titles, pkgs))
                checkEq("[BUG-023] failover returns -1 when none active", -1, failM.invoke(MediaSessionBridge.Companion, 0, listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE), listOf("A", "B"), listOf("p1", "p2")))
            }
            val msSrc = listOf(File("src/com/will/ambienthome/data/MediaSessionBridge.kt"), File("launcher/src/com/will/ambienthome/data/MediaSessionBridge.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            check("[BUG-033] MediaSessionBridge fallback KeyEvent uses SystemClock.uptimeMillis()", msSrc.contains("SystemClock.uptimeMillis()"))
            check("[BUG-023] MediaSessionBridge detaches inactive controller in refreshFromController", msSrc.substringAfter("fun refreshFromController(").substringBefore("fun detachController(").contains("detachController()"))

            // [SEC-013] SystemStatusHelper sanitizes C0/C1, BiDi override, U+2028/2029, lone surrogates
            val ssidM = SystemStatusHelper::class.java.declaredMethods.firstOrNull { it.name.startsWith("cleanWifiSsid") && it.parameterCount == 1 }?.apply { isAccessible = true }
            val govM = SystemStatusHelper::class.java.declaredMethods.firstOrNull { it.name.startsWith("cleanCpuGovernor") && it.parameterCount == 1 }?.apply { isAccessible = true }
            check("[SEC-013] SystemStatusHelper exposes cleanWifiSsid & cleanCpuGovernor", ssidM != null && govM != null)
            if (ssidM != null && govM != null) {
                checkEq("[SEC-013] cleanWifiSsid strips BiDi/C1/U+2028/lone surrogate", "HomeWiFiTest", ssidM.invoke(SystemStatusHelper, "\"HomeWiFi\u202E\u0085\u2028\uD800Test\""))
                checkEq("[SEC-013] cleanCpuGovernor strips BiDi/C1/lone surrogate", "schedutil", govM.invoke(SystemStatusHelper, "schedutil\u202E\u0085\uD800"))
            }

            // [BUG-038] AppRepository does not poison lightAppCache on partial PM failure + Boolean settings launchers
            val cacheGuardM = AppRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("shouldUpdateLightCache") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[BUG-038] AppRepository exposes shouldUpdateLightCache", cacheGuardM != null)
            if (cacheGuardM != null) {
                checkEq("[BUG-038] partial tv-only failure skipped", false, cacheGuardM.invoke(AppRepository, true, false))
                checkEq("[BUG-038] partial std-only failure skipped", false, cacheGuardM.invoke(AppRepository, false, true))
                checkEq("[BUG-038] complete query updates cache", true, cacheGuardM.invoke(AppRepository, true, true))
            }
            checkEq("[BUG-038] openAndroidSettings returns Boolean", Boolean::class.javaPrimitiveType,
                AppRepository::class.java.getMethod("openAndroidSettings", android.content.Context::class.java).returnType)
            checkEq("[BUG-038] openWifiSettings returns Boolean", Boolean::class.javaPrimitiveType,
                AppRepository::class.java.getMethod("openWifiSettings", android.content.Context::class.java).returnType)
            val appRepoSrc = listOf(File("src/com/will/ambienthome/data/AppRepository.kt"), File("launcher/src/com/will/ambienthome/data/AppRepository.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            check("[BUG-038] loadAll no longer caches on partial queryComplete || rawEntries.isNotEmpty()", !appRepoSrc.contains("queryComplete || rawEntries.isNotEmpty()"))

            // [BUG-039] AudioDeviceObserver.start error rollback unregisters callback and guards fallback callback
            val audioSrc = listOf(File("src/com/will/ambienthome/data/AudioDeviceObserver.kt"), File("launcher/src/com/will/ambienthome/data/AudioDeviceObserver.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            val startBlock = audioSrc.substringAfter("fun start()").substringBefore("fun stop()")
            check("[BUG-039] AudioDeviceObserver.start unregisters callback on failure", startBlock.contains("unregisterAudioDeviceCallback") && startBlock.contains("callback = null"))
            val audioGuardM = AudioDeviceObserver.Companion::class.java.declaredMethods.firstOrNull { it.name.startsWith("startWithGuards") && it.parameterCount == 4 }?.apply { isAccessible = true }
            check("[BUG-039] AudioDeviceObserver exposes startWithGuards", audioGuardM != null)
            if (audioGuardM != null) {
                var unregCalled = false; var notifyCalls = 0
                val ok = audioGuardM.invoke(
                    AudioDeviceObserver.Companion,
                    { /* register ok */ },
                    { unregCalled = true },
                    { throw IllegalStateException("initial refresh boom") },
                    { _: Boolean -> notifyCalls++; throw IllegalStateException("listener boom") }
                ) as Boolean
                checkEq("[BUG-039] failed initial refresh returns false without throwing", false, ok)
                checkEq("[BUG-039] failed initial refresh unregisters leaked callback", true, unregCalled)
                checkEq("[BUG-039] fallback listener exception swallowed safely", 1, notifyCalls)
            }

            // [BUG-043][BUG-049] WeatherClient.searchCityDetailedWith classifies captive-portal HTML & truncated JSON as networkError=true
            val searchWithM = WeatherClient::class.java.declaredMethods.firstOrNull {
                !it.isSynthetic && it.name.startsWith("searchCityDetailedWith") && !it.name.contains("\$default") && !it.name.contains("\$lambda") && it.parameterCount == 2 && it.parameterTypes[0] == String::class.java
            }?.apply { isAccessible = true }
            check("[BUG-043][BUG-049] WeatherClient exposes searchCityDetailedWith", searchWithM != null)
            if (searchWithM != null) {
                for ((label, payload, expNetErr) in listOf(
                    Triple("captive HTML 200", "<html><body>Sign in to Wi-Fi</body></html>", true),
                    Triple("truncated JSON 200", "{\"results\":[{\"name\":\"Moscow\"", true),
                    Triple("valid empty results", "{\"results\":[]}", false),
                    Triple("valid Open-Meteo no-match", "{\"generationtime_ms\":0.15}", false)
                )) {
                    ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { ss ->
                        val t = Thread {
                            try {
                                ss.accept().use { s ->
                                    s.soTimeout = 500
                                    try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                                    val bytes = payload.toByteArray(Charsets.UTF_8)
                                    val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                                    s.getOutputStream().write(hdr.toByteArray() + bytes); s.getOutputStream().flush()
                                    try { s.shutdownOutput() } catch (_: Throwable) {}
                                }
                            } catch (_: Throwable) {}
                        }.apply { isDaemon = true; start() }
                        val res = searchWithM.invoke(WeatherClient, "Moscow", { _: String ->
                            WeatherClient.httpGetFrom("http://127.0.0.1:${ss.localPort}/search", setOf("127.0.0.1"), requireHttps = false)
                        }) as WeatherClient.CitySearchResult
                        checkEq("[BUG-043][BUG-049] $label networkError", expNetErr, res.networkError)
                        checkEq("[BUG-043][BUG-049] $label empty results", emptyList<Any>(), res.results)
                        ss.close(); t.join(200)
                    }
                }
            }

            // [ARCH-002] Dead WeatherClient.searchCity & unreachable WallpaperRepository lastBmp branch removed
            checkEq("[ARCH-002] dead WeatherClient.searchCity() removed", false,
                WeatherClient::class.java.declaredMethods.any { it.name == "searchCity" && it.parameterCount == 1 })
            val wpSrc = listOf(File("src/com/will/ambienthome/data/WallpaperRepository.kt"), File("launcher/src/com/will/ambienthome/data/WallpaperRepository.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            check("[ARCH-002] unreachable lastBmp.recycle() branch removed from WallpaperRepository", !wpSrc.contains("if (lastBmp != null && !lastBmp.isRecycled)"))

            // [MATH-003][MATH-004][BUG-032] SleepTriggerState generation wrap, overflow-safe snooze/deadline, receiver extra & cancelAlarm
            val st = SleepTriggerState()
            val rGen = st.restore(5000L, Long.MAX_VALUE)
            check("[MATH-003] restore clamps Long.MAX_VALUE strictly positive < MAX_VALUE", rGen in 1L until Long.MAX_VALUE, "rGen=$rGen")
            val bGen = st.tryBeginSleep(expectedGen = rGen, nowElapsedMs = 5000L)
            check("[MATH-003] tryBeginSleep after MAX_VALUE never returns negative", bGen > 0L, "bGen=$bGen")
            checkEq("[MATH-003] completeFade succeeds (not deadlocked fading=true)", true, st.completeFade(bGen))
            val armWrap = st.arm(6000L).first
            check("[MATH-003] arm wraps from Long.MAX_VALUE cleanly to >= 1L", armWrap >= 1L, "armWrap=$armWrap")

            val prefsOverflow = object : android.content.SharedPreferences {
                private val m = mapOf("boot_id" to "b1", "deadline_ms" to Long.MAX_VALUE, "gen" to Long.MAX_VALUE)
                override fun getAll(): MutableMap<String, *> = m.toMutableMap()
                override fun getString(k: String?, d: String?): String? = m[k] as? String ?: d
                override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
                override fun getInt(k: String?, d: Int): Int = d
                override fun getLong(k: String?, d: Long): Long = m[k] as? Long ?: d
                override fun getFloat(k: String?, d: Float): Float = d
                override fun getBoolean(k: String?, d: Boolean): Boolean = d
                override fun contains(k: String?): Boolean = m.containsKey(k)
                override fun edit(): android.content.SharedPreferences.Editor = throw UnsupportedOperationException()
                override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
                override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            }
            checkEq("[MATH-004] readPersistedDeadline(MAX_VALUE, -MAX_VALUE) rejects without Long wrap", null,
                SleepTimerController.readPersistedDeadline(prefsOverflow, "b1", -Long.MAX_VALUE))
            val nearMax = SleepTimerController.readPersistedDeadline(prefsOverflow, "b1", Long.MAX_VALUE - 1000L)
            check("[MATH-003] readPersistedDeadline clamps gen=MAX_VALUE to <= MAX_VALUE-1", nearMax != null && nearMax.second in 1L until Long.MAX_VALUE, "nearMax=$nearMax")

            val snoozeM = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("computeSnoozeTargetMinutes") && it.parameterCount == 3 }?.apply { isAccessible = true }
            check("[MATH-004] SleepTimerController exposes computeSnoozeTargetMinutes", snoozeM != null)
            if (snoozeM != null) {
                checkEq("[MATH-004] snooze Int.MAX_VALUE + 15 clamps to 240 (no Int wrap)", 240, snoozeM.invoke(SleepTimerController, true, Int.MAX_VALUE, 15))
                checkEq("[MATH-004] snooze Int.MAX_VALUE + Int.MAX_VALUE clamps to 240", 240, snoozeM.invoke(SleepTimerController, true, Int.MAX_VALUE, Int.MAX_VALUE))
                checkEq("[MATH-004] snooze 61s + 15m -> 17m", 17, snoozeM.invoke(SleepTimerController, true, 61, 15))
            }
            val satAddM = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("saturatingAdd") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[MATH-004][BUG-032] SleepTimerController exposes saturatingAdd", satAddM != null)
            if (satAddM != null) {
                checkEq("[MATH-004][BUG-032] saturatingAdd clamps near Long.MAX_VALUE", Long.MAX_VALUE, satAddM.invoke(SleepTimerController, Long.MAX_VALUE - 5L, 60_000L))
            }
            val parseGenM = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("parseReceiverGeneration") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[BUG-032] SleepTimerController exposes parseReceiverGeneration", parseGenM != null)
            if (parseGenM != null) {
                checkEq("[BUG-032] missing EXTRA_GENERATION rejected", null, parseGenM.invoke(SleepTimerController, false, 1L))
                checkEq("[BUG-032] gen=0 rejected", null, parseGenM.invoke(SleepTimerController, true, 0L))
                checkEq("[BUG-032] gen=-5 rejected", null, parseGenM.invoke(SleepTimerController, true, -5L))
                checkEq("[BUG-032] gen=7 accepted", 7L, parseGenM.invoke(SleepTimerController, true, 7L))
            }
            val sleepSrc = listOf(File("src/com/will/ambienthome/data/SleepTimerController.kt"), File("launcher/src/com/will/ambienthome/data/SleepTimerController.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            val cancelBlock = sleepSrc.substringAfter("private fun cancelAlarm(").substringBefore("private fun alarmPendingIntent(")
            check("[BUG-032] cancelAlarm uses FLAG_NO_CREATE and pi.cancel()", cancelBlock.contains("FLAG_NO_CREATE") && cancelBlock.contains(".cancel()"))

            // [MATH-005] parseHourly rejects past fallback & non-ISO hijack
            val pastHourlyJson = """{"current":{"temperature_2m":10.0,"time":"2026-12-04T23:30"},"hourly":{"time":["2026-12-04T00:00","2026-12-04T03:00"],"temperature_2m":[5.0,6.0],"weather_code":[0,0]}}"""
            checkEq("[MATH-005] parseHourly returns empty when all hours < current.time", 0, WeatherClient.parseForecastJson(pastHourlyJson, "Test", 1L)?.hourly?.size)
            val hijackJson = """{"current":{"temperature_2m":10.0,"time":"2026-12-04T15:00"},"hourly":{"time":["not-a-date-0000","2026-12-04T09:00","2026-12-04T12:00","2026-12-04T18:00"],"temperature_2m":[1.0,2.0,3.0,4.0],"weather_code":[0,0,0,0]}}"""
            checkEq("[MATH-005] non-ISO hourly string cannot hijack startIdx", listOf("18:00"), WeatherClient.parseForecastJson(hijackJson, "Test", 1L)?.hourly?.map { it.hourLabel })

            // [MATH-006][SEC-014] extractIsoTime rejects impossible wall-clock times (99:99, 25:70, 24:00, 12:60)
            val badTimeJson = """{"current":{"temperature_2m":10.0,"time":"2026-12-04T10:00"},"hourly":{"time":["2026-12-04T24:00","2026-12-04T12:60","2026-12-04T99:99","2026-12-04T23:59"],"temperature_2m":[1.0,2.0,3.0,4.0],"weather_code":[0,0,0,0]},"daily":{"time":["2026-12-04"],"temperature_2m_max":[12.0],"temperature_2m_min":[4.0],"weather_code":[0],"sunrise":["2026-12-04T99:99"],"sunset":["2026-12-04T25:70"]}}"""
            val badTimeSnap = WeatherClient.parseForecastJson(badTimeJson, "Test", 1L)
            checkEq("[MATH-006][SEC-014] sunrise 99:99 rejected -> empty", "", badTimeSnap?.sunrise)
            checkEq("[MATH-006][SEC-014] sunset 25:70 rejected -> empty", "", badTimeSnap?.sunset)
            checkEq("[MATH-006] invalid hourly 24:00 skipped, valid 23:59 kept", listOf("23:59"), badTimeSnap?.hourly?.map { it.hourLabel })

            // [MATH-007] parseDaily normalizes inverted min>max & snap.precipProb never leaks tomorrow when daily[0] skipped
            val invDailyJson = """{"current":{"temperature_2m":10.0},"daily":{"time":["2026-12-04","2026-12-05"],"temperature_2m_max":[5.0,12.0],"temperature_2m_min":[15.0,3.0],"weather_code":[0,0],"precipitation_probability_max":[20,80]}}"""
            val invSnap = WeatherClient.parseForecastJson(invDailyJson, "Test", 1L)
            check("[MATH-007] daily[0] satisfies tempMinC <= tempMaxC", invSnap != null && invSnap.daily[0].tempMinC == 5 && invSnap.daily[0].tempMaxC == 15, "d0=${invSnap?.daily?.firstOrNull()}")
            val skipDay0Json = """{"current":{"temperature_2m":10.0},"daily":{"time":["2026-12-04","2026-12-05"],"temperature_2m_max":[null,12.0],"temperature_2m_min":[2.0,3.0],"weather_code":[0,0],"precipitation_probability_max":[0,85]}}"""
            checkEq("[MATH-007] skipped daily[0] keeps today precipProb=0 (not tomorrow 85)", 0, WeatherClient.parseForecastJson(skipDay0Json, "Test", 1L)?.precipProb)
            val skipDay0NullJson = """{"current":{"temperature_2m":10.0},"daily":{"time":["2026-12-04","2026-12-05"],"temperature_2m_max":[null,12.0],"temperature_2m_min":[2.0,3.0],"weather_code":[0,0],"precipitation_probability_max":[null,85]}}"""
            checkEq("[MATH-007] skipped daily[0] with null precip returns -1 (not tomorrow 85)", -1, WeatherClient.parseForecastJson(skipDay0NullJson, "Test", 1L)?.precipProb)

            // [MATH-008] formatCompactIsoDate pinned to UTC (Pacific/Apia skipped date 2011-12-30)
            val origTz = java.util.TimeZone.getDefault()
            try {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
                val utcLbl = WeatherClient.formatDayLabel(2, "2011-12-30")
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Apia"))
                val apiaLbl = WeatherClient.formatDayLabel(2, "2011-12-30")
                checkEq("[MATH-008] Pacific/Apia matches UTC on 2011-12-30", utcLbl, apiaLbl)
                check("[MATH-008] formatted label is not raw 2011-12-30", apiaLbl != "2011-12-30", apiaLbl)
            } finally {
                java.util.TimeZone.setDefault(origTz)
            }

            // [BUG-128] WeatherClient geocoding timeout budget cleanly <= 10s (strictly below 15s PWA /api/config timeout)
            val geoTimeoutFld = WeatherClient::class.java.declaredFields.firstOrNull { it.name == "GEOCODE_TOTAL_TIMEOUT_MS" }
                ?.apply { isAccessible = true }
            val geoTimeoutVal = (geoTimeoutFld?.get(null) as? Long) ?: -1L
            check("[BUG-128] WeatherClient.GEOCODE_TOTAL_TIMEOUT_MS defined and <= 10000ms", geoTimeoutVal in 1000L..10_000L, "val=$geoTimeoutVal")

            // [ARCH-009] SleepTimerController eliminates data->root MainActivity layer inversion via package-scoped CATEGORY_HOME intent
            val buildBlackoutM = SleepTimerController::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("buildBlackoutHomeIntent") && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
            }
            check("[ARCH-009] SleepTimerController.buildBlackoutHomeIntent(String) exists", buildBlackoutM != null)
            val sleepNoComments = sleepSrc
                .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
                .replace(Regex("//.*"), "")
            check("[ARCH-009] SleepTimerController has ZERO references to MainActivity (0 data->root inversion)", !sleepNoComments.contains("MainActivity"))
            check("[ARCH-009] SleepTimerController uses CATEGORY_HOME + setPackage + EXTRA_SLEEP_BLACKOUT",
                sleepNoComments.contains("Intent.CATEGORY_HOME") &&
                    sleepNoComments.contains("setPackage(") &&
                    sleepNoComments.contains("EXTRA_SLEEP_BLACKOUT"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // CC7 Wave 4.2B Regression Tests (M9 Online Wallpaper & Weather + BUG-024 + QW-UI-06)
    // -------------------------------------------------------------------------

    private fun testCc7Bug071OnlineWallpaperEndToEndBudget() {
        val budgetedM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("refreshInDirBudgeted") && !it.name.contains("\$default") &&
                !it.isSynthetic && it.parameterCount == 6 && it.returnType == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        val dlFromM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("downloadJpegFrom") && !it.name.contains("\$default") && it.parameterCount == 5
        }?.apply { isAccessible = true }
        check("[BUG-071] OnlineWallpaperProvider exposes refreshInDirBudgeted", budgetedM != null)
        check("[BUG-071] OnlineWallpaperProvider exposes downloadJpegFrom(totalTimeoutMs)", dlFromM != null)
        if (budgetedM == null || dlFromM == null) return

        val tmpRoot = Files.createTempDirectory("cc7_bug071_").toFile()
        try {
            // 1. Single overall deadline spans primary + fallback phases and passes shrinking remMs into downloader
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val dir = File(tmpRoot, "budget_all").apply { mkdirs() }
            val observedBudgets = CopyOnWriteArrayList<Long>()
            var fallbackInvoked = false
            val metas = listOf(
                DailyWallpaperMeta("https://www.bing.com/a.jpg", "A", "20261210"),
                DailyWallpaperMeta("https://www.bing.com/b.jpg", "B", "20261211")
            )
            val t0 = System.nanoTime()
            val ok = budgetedM.invoke(
                OnlineWallpaperProvider,
                dir,
                true,
                220L,
                { _: Long -> Thread.sleep(100); metas },
                { _: String, _: File, remMs: Long ->
                    observedBudgets.add(remMs)
                    Thread.sleep(160)
                    false
                },
                { _: Long -> fallbackInvoked = true; metas }
            ) as Boolean
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            checkEq("[BUG-071] exhausted overall budget returns false", false, ok)
            check("[BUG-071] downloader received remaining budget strictly < totalBudgetMs (220ms)", observedBudgets.isNotEmpty() && observedBudgets[0] in 1L..160L, "budgets=$observedBudgets")
            checkEq("[BUG-071] second download skipped once overall budget expired", 1, observedBudgets.size)
            checkEq("[BUG-071] fallback phase skipped when overall budget exhausted", false, fallbackInvoked)
            check("[BUG-071] total elapsed strictly bounded (<700ms)", elapsedMs < 700L, "elapsedMs=$elapsedMs")

            // 2. downloadJpegFrom enforces passed remainingBudgetMs against slow-drip localhost server
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
                val srvThread = Thread {
                    try {
                        ss.accept().use { s ->
                            s.soTimeout = 1000
                            try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                            val out = s.getOutputStream()
                            val jpg = makeValidJpeg(9_000)
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${jpg.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            for (i in 0 until 80) {
                                out.write(jpg[i].toInt() and 0xFF)
                                out.flush()
                                Thread.sleep(25)
                            }
                        }
                    } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }
                val target = File(tmpRoot, "slow_dl.jpg")
                val d0 = System.nanoTime()
                val dlOk = dlFromM.invoke(
                    OnlineWallpaperProvider,
                    "http://127.0.0.1:${ss.localPort}/img.jpg",
                    target,
                    setOf("127.0.0.1"),
                    false,
                    180L
                ) as Boolean
                val dlMs = (System.nanoTime() - d0) / 1_000_000L
                checkEq("[BUG-071] slow download aborted at remaining budget", false, dlOk)
                check("[BUG-071] slow download finished within budget (<750ms, not 25s)", dlMs < 750L, "dlMs=$dlMs")
                ss.close(); srvThread.join(500)
            }
        } finally {
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug072InterruptSafeCaptionsAndFallbackCacheHit() {
        val tmpRoot = Files.createTempDirectory("cc7_bug072_").toFile()
        val origClock = OnlineWallpaperProvider.elapsedClockMs
        try {
            val validJpg = makeValidJpeg(9_000)
            var nowMs = 50_000_000L
            OnlineWallpaperProvider.elapsedClockMs = { nowMs }

            // 1. Thread interruption during downloadMissing MUST NOT wipe captions.json OR lock out refresh for 12h
            val intDir = File(tmpRoot, "interrupt_case").apply { mkdirs() }
            File(intDir, "daily_20261201.jpg").writeBytes(validJpg)
            OnlineWallpaperProvider.writeCaptionsInDir(intDir, mapOf("daily_20261201.jpg" to "Northern Lights"))
            OnlineWallpaperProvider.resetRefreshThrottleForTest()

            val metasNew = listOf(DailyWallpaperMeta("https://www.bing.com/new.jpg", "New", "20261202"))
            val intRes = try {
                OnlineWallpaperProvider.refreshInDir(
                    dir = intDir,
                    force = false,
                    fetchMetas = {
                        Thread.currentThread().interrupt()
                        metasNew
                    },
                    downloader = { _, _ -> throw AssertionError("downloader must not run when interrupted") }
                )
            } finally {
                Thread.interrupted()
            }
            checkEq("[BUG-072] interrupted refreshInDir returns false", false, intRes)
            checkEq("[BUG-072] interrupted refreshInDir preserves captions.json intact", mapOf("daily_20261201.jpg" to "Northern Lights"), OnlineWallpaperProvider.readCaptionsInDir(intDir))
            checkEq("[BUG-072] interrupted refreshInDir does NOT trigger 12h lockout or 15m backoff", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 1_000L, hasCache = true, force = false))

            // 2. Interrupted inside downloader also preserves captions.json and throttle
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val intDlRes = try {
                OnlineWallpaperProvider.refreshInDir(
                    dir = intDir,
                    force = false,
                    fetchMetas = { metasNew },
                    downloader = { _, _ -> Thread.currentThread().interrupt(); false }
                )
            } finally {
                Thread.interrupted()
            }
            checkEq("[BUG-072] interrupt during download returns false", false, intDlRes)
            checkEq("[BUG-072] interrupt during download preserves captions.json", mapOf("daily_20261201.jpg" to "Northern Lights"), OnlineWallpaperProvider.readCaptionsInDir(intDir))
            checkEq("[BUG-072] interrupt during download does NOT poison throttle", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 1_000L, hasCache = true, force = false))

            // 3. Fallback cache-hit (primary fails with attempted>0 & readyCount=0; fallback meta already cached with attempted==0 & readyCount>0) -> SUCCESS (12h cooldown, NOT 15m failure loop)
            val fbDir = File(tmpRoot, "fb_cache_hit").apply { mkdirs() }
            File(fbDir, "daily_wiki_42.jpg").writeBytes(validJpg)
            OnlineWallpaperProvider.writeCaptionsInDir(fbDir, mapOf("daily_wiki_42.jpg" to "Wiki Cached"))
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            nowMs = 80_000_000L
            val fbMethod = OnlineWallpaperProvider::class.java.declaredMethods.first {
                it.name.startsWith("refreshInDir") && !it.name.contains("\$default") && it.parameterCount == 5
            }.apply { isAccessible = true }
            val primaryBing = listOf(
                DailyWallpaperMeta("https://www.bing.com/p1.jpg", "P1", "20261210"),
                DailyWallpaperMeta("https://www.bing.com/p2.jpg", "P2", "20261211")
            )
            val fallbackWiki = listOf(DailyWallpaperMeta("https://upload.wikimedia.org/w42.jpg", "Wiki Cached", "wiki_42"))
            val fbRes = fbMethod.invoke(
                OnlineWallpaperProvider,
                fbDir,
                false,
                { primaryBing },
                { _: String, _: File -> false },
                { fallbackWiki }
            ) as Boolean
            checkEq("[BUG-072] fallback cache-hit returns false (no new file)", false, fbRes)
            checkEq("[BUG-072] fallback cache-hit activates 12h cooldown (still blocked at +16m, not 15m failure loop)", false, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 16L * 60_000L, hasCache = true, force = false))
            checkEq("[BUG-072] fallback cache-hit cooldown expires at 12h", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + OnlineWallpaperProvider.REFRESH_INTERVAL_MS, hasCache = true, force = false))

            // 4. Budget exhausted with attempted==0 && readyCount==0 when stale old file exists -> FAILURE (15m backoff, NOT 12h lockout)
            val budgetedM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("refreshInDirBudgeted") && !it.name.contains("\$default") &&
                    !it.isSynthetic && it.parameterCount == 6 && it.returnType == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }
            if (budgetedM != null) {
                val staleDir = File(tmpRoot, "stale_budget").apply { mkdirs() }
                File(staleDir, "daily_20250101.jpg").writeBytes(validJpg)
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
                nowMs = 95_000_000L
                budgetedM.invoke(
                    OnlineWallpaperProvider,
                    staleDir,
                    false,
                    50L,
                    { _: Long -> Thread.sleep(80); primaryBing },
                    { _: String, _: File, _: Long -> false },
                    null
                )
                checkEq("[BUG-072] zero-ready stale-only failure uses 15m backoff (allowed at +16m, not 12h lockout)", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 16L * 60_000L, hasCache = true, force = false))
            }

            // 5. [BUG-072][PROTO-016 R3] Pre-existing >8KB corrupt file MUST NOT count as ready, MUST NOT suppress Wikimedia fallback, and MUST be pruned!
            val corruptDir = File(tmpRoot, "corrupt_primary_fb").apply { mkdirs() }
            val corruptPrimary = File(corruptDir, "daily_20261215.jpg").apply { writeBytes("<html>corrupt-not-jpeg</html>".repeat(400).toByteArray()) }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            nowMs = 110_000_000L
            var fbCalledOnCorrupt = false
            val corruptPrimaryMeta = listOf(DailyWallpaperMeta("https://www.bing.com/bad15.jpg", "Corrupt Bing", "20261215"))
            val goodFallbackMeta = listOf(DailyWallpaperMeta("https://upload.wikimedia.org/good77.jpg", "Good Wiki", "wiki_77"))
            val fbCorruptRes = fbMethod.invoke(
                OnlineWallpaperProvider,
                corruptDir,
                true,
                { corruptPrimaryMeta },
                { url: String, target: File ->
                    if (url.contains("wikimedia")) OnlineWallpaperProvider.saveStreamAsJpeg(ByteArrayInputStream(validJpg), target)
                    else false
                },
                { fbCalledOnCorrupt = true; goodFallbackMeta }
            ) as Boolean
            checkEq("[BUG-072] >8KB corrupt primary file does NOT suppress Wikimedia fallback", true, fbCalledOnCorrupt)
            checkEq("[BUG-072] fallback succeeds after >8KB corrupt primary download failure", true, fbCorruptRes)
            checkEq("[BUG-072] >8KB corrupt file pruned from cache dir", false, corruptPrimary.exists())
            checkEq("[BUG-072] corrupt primary caption NOT written to captions.json", false, OnlineWallpaperProvider.readCaptionsInDir(corruptDir).containsKey("daily_20261215.jpg"))
            checkEq("[BUG-072] listCachedInDir returns only valid fallback JPEG", listOf("daily_wiki_77.jpg"), OnlineWallpaperProvider.listCachedInDir(corruptDir).map { it.file.name })
        } finally {
            OnlineWallpaperProvider.elapsedClockMs = origClock
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug073DynamicWeatherDatesCityTzAndDst() {
        val codecCls = try { Class.forName("com.will.ambienthome.model.WeatherTimeCodec") } catch (_: Throwable) { null }
        check("[BUG-073] WeatherTimeCodec exists in com.will.ambienthome.model", codecCls != null)

        val origTz = TimeZone.getDefault()
        try {
            // Pin device TZ to UTC while city is Europe/Moscow (UTC+3) to expose device-vs-city TZ mixing
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

            // 1. Midnight rollover: fetched at 2026-12-02T20:45Z (23:45 Moscow); 20 min later is 2026-12-02T21:05Z (00:05 Dec 3 Moscow!)
            val fetchMs = Instant.parse("2026-12-02T20:45:00Z").toEpochMilli()
            val afterMidnightCityMs = Instant.parse("2026-12-02T21:05:00Z").toEpochMilli()
            val moscowJson = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-02T23:45", "temperature_2m": -3.0, "weather_code": 0},
              "hourly": {
                "time": ["2026-12-02T23:00","2026-12-03T00:00","2026-12-03T01:00","2026-12-03T02:00","2026-12-03T03:00","2026-12-03T05:00"],
                "temperature_2m": [-3,-4,-5,-6,-7,-8],
                "weather_code": [0,0,0,0,0,0]
              },
              "daily": {
                "time": ["2026-12-02","2026-12-03","2026-12-04","2026-12-05"],
                "weather_code": [0,1,2,3],
                "temperature_2m_max": [0,2,4,6],
                "temperature_2m_min": [-5,-3,-1,1],
                "sunrise": ["2026-12-02T08:34","2026-12-03T08:36","2026-12-04T08:38","2026-12-05T08:40"],
                "sunset": ["2026-12-02T15:58","2026-12-03T15:57","2026-12-04T15:56","2026-12-05T15:55"]
              }
            }
            """.trimIndent()
            val snap = WeatherClient.parseForecastJson(moscowJson, "Москва", fetchMs)
            check("[BUG-073] parsed Moscow payload", snap != null)
            if (snap != null && codecCls != null) {
                val codecInst = codecCls.getDeclaredField("INSTANCE").get(null)
                val resolveSnapM = codecCls.getMethod("resolveDynamicSnapshot", com.will.ambienthome.model.WeatherSnapshot::class.java, Long::class.javaPrimitiveType)
                val metaM = codecCls.getMethod("resolveSnapshotMeta", com.will.ambienthome.model.WeatherSnapshot::class.java)

                val meta = metaM.invoke(codecInst, snap)
                check("[BUG-073] WeatherSnapshot retains metadata with ISO dates & utcOffsetSeconds", meta != null)
                if (meta != null) {
                    val dates = meta.javaClass.getMethod("getDailyIsoDates").invoke(meta) as List<*>
                    val offset = meta.javaClass.getMethod("getUtcOffsetSeconds").invoke(meta) as Int?
                    checkEq("[BUG-073] retained dailyIsoDates exact", listOf("2026-12-02", "2026-12-03", "2026-12-04", "2026-12-05"), dates)
                    checkEq("[BUG-073] retained utcOffsetSeconds=10800", 10800, offset)
                }

                // After city midnight (still Dec 2 in UTC device TZ!) -> Dec 3 becomes 'Сегодня', Dec 4 becomes 'Завтра', sunrise/sunset advance, 23:00 omitted!
                val rolled = resolveSnapM.invoke(codecInst, snap, afterMidnightCityMs) as com.will.ambienthome.model.WeatherSnapshot
                checkEq("[BUG-073] post-midnight daily[0] dynamically rolls to 'Сегодня' (Dec 3 max=2)", "Сегодня", rolled.daily.getOrNull(0)?.dayLabel)
                checkEq("[BUG-073] post-midnight daily[0] is Dec 3 data (max=2)", 2, rolled.daily.getOrNull(0)?.tempMaxC)
                checkEq("[BUG-073] post-midnight daily[1] dynamically rolls to 'Завтра' (Dec 4 max=4)", "Завтра", rolled.daily.getOrNull(1)?.dayLabel)
                checkEq("[BUG-073] post-midnight sunrise dynamically updates to Dec 3 (08:36)", "08:36", rolled.sunrise)
                checkEq("[BUG-073] post-midnight sunset dynamically updates to Dec 3 (15:57)", "15:57", rolled.sunset)
                check("[BUG-073] post-midnight omits elapsed 23:00 hourly slot", rolled.hourly.none { it.hourLabel == "23:00" }, "hourly=${rolled.hourly.map { it.hourLabel }}")
            }

            // 2. Null day-0 row in parseDaily: Dec 3 MUST remain 'Завтра' (not mislabeled 'Сегодня' or dropped)
            val nullDay0Json = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-02T12:00", "temperature_2m": 1.0, "weather_code": 0},
              "daily": {
                "time": ["2026-12-02","2026-12-03","2026-12-04"],
                "weather_code": [0,1,2],
                "temperature_2m_max": [null, 5.0, 7.0],
                "temperature_2m_min": [-2.0, 0.0, 2.0]
              }
            }
            """.trimIndent()
            val nullDay0Snap = WeatherClient.parseForecastJson(nullDay0Json, "Москва", fetchMs)
            checkEq("[BUG-073] null day-0 keeps Dec 3 labeled 'Завтра' (not falsely 'Сегодня')", "Завтра", nullDay0Snap?.daily?.getOrNull(0)?.dayLabel)

            // 3. Past day-0 (daily[0] is yesterday relative to current.time): today gets 'Сегодня'
            val staleDay0Json = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-03T00:15", "temperature_2m": 1.0, "weather_code": 0},
              "daily": {
                "time": ["2026-12-02","2026-12-03","2026-12-04"],
                "weather_code": [0,1,2],
                "temperature_2m_max": [0.0, 5.0, 7.0],
                "temperature_2m_min": [-2.0, 0.0, 2.0],
                "sunrise": ["2026-12-02T08:34","2026-12-03T08:36","2026-12-04T08:38"],
                "sunset": ["2026-12-02T15:58","2026-12-03T15:57","2026-12-04T15:56"]
              }
            }
            """.trimIndent()
            val staleDay0Snap = WeatherClient.parseForecastJson(staleDay0Json, "Москва", afterMidnightCityMs)
            checkEq("[BUG-073] stale daily[0] skipped so Dec 3 is 'Сегодня'", "Сегодня", staleDay0Snap?.daily?.getOrNull(0)?.dayLabel)
            checkEq("[BUG-073] stale daily[0] uses Dec 3 sunrise 08:36", "08:36", staleDay0Snap?.sunrise)

            // 4. DST Fall-Back (Europe/Berlin 2026-10-25): repeated 02:00 (CEST UTC+2 then CET UTC+1)
            // Current time is SECOND 02:15 (utc_offset_seconds=3600 CET): MUST skip elapsed first 02:00 (15C), pick second 02:00 (8C), then +3 real hours = 05:00 (5C), NOT 04:00!
            val dstFallBackJson = """
            {
              "timezone": "Europe/Berlin",
              "utc_offset_seconds": 3600,
              "current": {"time": "2026-10-25T02:15", "temperature_2m": 8.0, "weather_code": 0},
              "hourly": {
                "time": [
                  "2026-10-25T00:00",
                  "2026-10-25T01:00",
                  "2026-10-25T02:00",
                  "2026-10-25T02:00",
                  "2026-10-25T03:00",
                  "2026-10-25T04:00",
                  "2026-10-25T05:00"
                ],
                "temperature_2m": [17.0, 16.0, 15.0, 8.0, 7.0, 6.0, 5.0],
                "weather_code": [0, 0, 0, 0, 0, 0, 0]
              }
            }
            """.trimIndent()
            val dstFbSnap = WeatherClient.parseForecastJson(dstFallBackJson, "Berlin", Instant.parse("2026-10-25T01:15:00Z").toEpochMilli())
            checkEq("[BUG-073] DST fall-back picks SECOND 02:00 CET (temp=8, omits elapsed CEST 15)", 8, dstFbSnap?.hourly?.getOrNull(0)?.tempC)
            checkEq("[BUG-073] DST fall-back second slot is +3 real hours -> 05:00 (not 04:00)", "05:00", dstFbSnap?.hourly?.getOrNull(1)?.hourLabel)
            checkEq("[BUG-073] DST fall-back second slot temp=5", 5, dstFbSnap?.hourly?.getOrNull(1)?.tempC)

            // 5. DST Spring-Forward (Europe/Berlin 2026-03-29): 02:00 skipped (01:00 CET = 00:00Z, 03:00 CEST = 01:00Z, +3 real hours = 03:00Z = 05:00 CEST!)
            val dstSpringJson = """
            {
              "timezone": "Europe/Berlin",
              "utc_offset_seconds": 3600,
              "current": {"time": "2026-03-29T01:15", "temperature_2m": 4.0, "weather_code": 0},
              "hourly": {
                "time": ["2026-03-29T01:00","2026-03-29T03:00","2026-03-29T04:00","2026-03-29T05:00"],
                "temperature_2m": [4.0, 3.0, 2.0, 1.0],
                "weather_code": [0, 0, 0, 0]
              }
            }
            """.trimIndent()
            val dstSpSnap = WeatherClient.parseForecastJson(dstSpringJson, "Berlin", Instant.parse("2026-03-29T00:15:00Z").toEpochMilli())
            checkEq("[BUG-073] DST spring-forward starts at 01:00", "01:00", dstSpSnap?.hourly?.getOrNull(0)?.hourLabel)
            checkEq("[BUG-073] DST spring-forward +3 real hours picks 05:00 CEST (temp=1)", "05:00", dstSpSnap?.hourly?.getOrNull(1)?.hourLabel)

            // 6. [BUG-073 R3] Backward past timestamps (15:00, 09:00, 09:00, 09:00 at current=17:00) MUST NEVER be promoted into the future
            val backwardPastJson = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-04T17:00", "temperature_2m": 0.0, "weather_code": 0},
              "hourly": {
                "time": ["2026-12-04T15:00", "2026-12-04T09:00", "2026-12-04T09:00", "2026-12-04T09:00"],
                "temperature_2m": [1.0, 2.0, 3.0, 4.0],
                "weather_code": [0, 0, 0, 0]
              }
            }
            """.trimIndent()
            val backwardSnap = WeatherClient.parseForecastJson(backwardPastJson, "Москва", Instant.parse("2026-12-04T14:00:00Z").toEpochMilli())
            checkEq("[BUG-073] backward past timestamps never promoted into future (>=17:00)", 0, backwardSnap?.hourly?.size)

            if (codecCls != null) {
                val codecInst = codecCls.getDeclaredField("INSTANCE").get(null)
                val parseEpochM = codecCls.getMethod("parseCityEpochMs", String::class.java, java.time.ZoneId::class.java, Integer::class.java, Long::class.javaPrimitiveType)
                val resolveSnapM = codecCls.getMethod("resolveDynamicSnapshot", com.will.ambienthome.model.WeatherSnapshot::class.java, Long::class.javaPrimitiveType)
                val fixedPlus3 = java.time.ZoneOffset.ofHours(3)
                val e15 = parseEpochM.invoke(codecInst, "2026-12-04T15:00", fixedPlus3, null, Long.MIN_VALUE) as Long
                val e09Plain = parseEpochM.invoke(codecInst, "2026-12-04T09:00", fixedPlus3, null, Long.MIN_VALUE) as Long
                val e09After15 = parseEpochM.invoke(codecInst, "2026-12-04T09:00", fixedPlus3, null, e15) as Long
                checkEq("[BUG-073] parseCityEpochMs never promotes strictly earlier timestamp (09:00 after 15:00)", e09Plain, e09After15)
                val berlinZone = ZoneId.of("Europe/Berlin")
                val e02First = parseEpochM.invoke(codecInst, "2026-10-25T02:00", berlinZone, null, Long.MIN_VALUE) as Long
                val e02Repeat = parseEpochM.invoke(codecInst, "2026-10-25T02:00", berlinZone, null, e02First) as Long
                val e02Third = parseEpochM.invoke(codecInst, "2026-10-25T02:00", berlinZone, null, e02Repeat) as Long
                checkEq("[BUG-073] parseCityEpochMs disambiguates exact DST overlap repeat (+1h)", e02First + 3_600_000L, e02Repeat)
                checkEq("[BUG-073] parseCityEpochMs does not cascade a 3rd repeat (+2h)", e02Repeat, e02Third)

                // 7. [BUG-073 R3] Android TV RTC-1970 -> NTP-2026 jump MUST NOT add ~56 years (year 2082) and drop hourly/daily!
                val rtcSnap = WeatherClient.parseForecastJson(moscowJson, "Москва", 5_000L)
                check("[BUG-073] parsed Moscow payload with dead RTC fetchedAtMs=5000", rtcSnap != null)
                if (rtcSnap != null) {
                    // Still stuck in 1970 (+10m -> city 23:55 Dec 2): uses baseCityEpochMs + deltaMs
                    val stillRtc = resolveSnapM.invoke(codecInst, rtcSnap, 605_000L) as com.will.ambienthome.model.WeatherSnapshot
                    checkEq("[BUG-073] dead RTC +10m preserves all 4 daily entries", 4, stillRtc.daily.size)
                    checkEq("[BUG-073] dead RTC +10m keeps Dec 2 as 'Сегодня'", "Сегодня", stillRtc.daily.getOrNull(0)?.dayLabel)
                    checkEq("[BUG-073] dead RTC +10m preserves 23:00 hourly slot", true, stillRtc.hourly.any { it.hourLabel == "23:00" })

                    // NTP jumps clock to real 2026-12-02T20:55Z (23:55 Moscow): MUST use nowEpochMs directly, NOT year 2082!
                    val ntpBeforeMidnightMs = Instant.parse("2026-12-02T20:55:00Z").toEpochMilli()
                    val afterNtp = resolveSnapM.invoke(codecInst, rtcSnap, ntpBeforeMidnightMs) as com.will.ambienthome.model.WeatherSnapshot
                    checkEq("[BUG-073] RTC-1970->NTP-2026 jump preserves all 4 daily entries (not dropped to 2082)", 4, afterNtp.daily.size)
                    checkEq("[BUG-073] RTC-1970->NTP-2026 keeps Dec 2 as 'Сегодня' (max=0)", 0, afterNtp.daily.getOrNull(0)?.tempMaxC)
                    check("[BUG-073] RTC-1970->NTP-2026 preserves hourly forecast entries", afterNtp.hourly.size >= 3, "hourly=${afterNtp.hourly.map { it.hourLabel }}")

                    // NTP jumps clock to 2026-12-02T21:05Z (00:05 Dec 3 Moscow): rolls Dec 3 to 'Сегодня' cleanly
                    val afterNtpMidnight = resolveSnapM.invoke(codecInst, rtcSnap, afterMidnightCityMs) as com.will.ambienthome.model.WeatherSnapshot
                    checkEq("[BUG-073] RTC-1970->NTP-2026 post-midnight keeps 3 daily entries", 3, afterNtpMidnight.daily.size)
                    checkEq("[BUG-073] RTC-1970->NTP-2026 post-midnight rolls Dec 3 to 'Сегодня'", "Сегодня", afterNtpMidnight.daily.getOrNull(0)?.dayLabel)
                    checkEq("[BUG-073] RTC-1970->NTP-2026 post-midnight drops elapsed 23:00 and keeps future hours", listOf("02:00", "05:00"), afterNtpMidnight.hourly.map { it.hourLabel })
                }
            }
        } finally {
            TimeZone.setDefault(origTz)
        }
    }

    private fun testCc7Concurrency034SlowDripHeaderDeadlineWatchdog() {
        val tmpRoot = Files.createTempDirectory("cc7_conc034_").toFile()
        try {
            // Localhost server dripping HTTP response headers 1 byte per 45ms (~2.5s total)
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
                ss.soTimeout = 4000
                val srvThread = Thread {
                    while (!ss.isClosed) {
                        try {
                            ss.accept().use { s ->
                                s.soTimeout = 1000
                                try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                                val out = s.getOutputStream()
                                val slowHdr = ("HTTP/1.1 200 OK\r\nX-Drip: " + "a".repeat(32) + "\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}").toByteArray(Charsets.ISO_8859_1)
                                for (b in slowHdr) {
                                    out.write(b.toInt() and 0xFF)
                                    out.flush()
                                    Thread.sleep(45)
                                }
                            }
                        } catch (_: Throwable) {
                            if (ss.isClosed) break
                        }
                    }
                }.apply { isDaemon = true; start() }

                val url = "http://127.0.0.1:${ss.localPort}/slowhdr"

                val t0 = System.nanoTime()
                val wRes = WeatherClient.httpGetFrom(url, setOf("127.0.0.1"), requireHttps = false, connectTimeoutMs = 3000, readTimeoutMs = 3000, totalTimeoutMs = 250L)
                val wMs = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[CONCURRENCY-034] WeatherClient aborts slow-drip headers -> null", null, wRes)
                check("[CONCURRENCY-034] WeatherClient slow-drip headers bounded (<850ms)", wMs < 850L, "wMs=$wMs")
                checkEq("[CONCURRENCY-034] WeatherClient watchdog does not poison caller interrupt flag", false, Thread.currentThread().isInterrupted)

                val t1 = System.nanoTime()
                val oRes = OnlineWallpaperProvider.httpGetStringFrom(url, setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 250L)
                val oMs = (System.nanoTime() - t1) / 1_000_000L
                checkEq("[CONCURRENCY-034] OnlineWallpaperProvider.httpGetStringFrom aborts slow-drip headers -> null", null, oRes)
                check("[CONCURRENCY-034] OnlineWallpaperProvider.httpGetStringFrom slow-drip bounded (<850ms)", oMs < 850L, "oMs=$oMs")

                val dlFromM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("downloadJpegFrom") && !it.name.contains("\$default") && it.parameterCount == 5
                }?.apply { isAccessible = true }
                check("[CONCURRENCY-034] OnlineWallpaperProvider exposes downloadJpegFrom", dlFromM != null)
                if (dlFromM != null) {
                    val t2 = System.nanoTime()
                    val dRes = dlFromM.invoke(OnlineWallpaperProvider, url, File(tmpRoot, "hdr.jpg"), setOf("127.0.0.1"), false, 250L) as Boolean
                    val dMs = (System.nanoTime() - t2) / 1_000_000L
                    checkEq("[CONCURRENCY-034] downloadJpegFrom aborts slow-drip headers -> false", false, dRes)
                    check("[CONCURRENCY-034] downloadJpegFrom slow-drip bounded (<850ms)", dMs < 850L, "dMs=$dMs")
                }

                ss.close(); srvThread.join(1000)
            }
            verifyHttpDeadlineGuardPumpSaturationAndSslCreateSocket("CONCURRENCY-034")
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun verifyHttpDeadlineGuardPumpSaturationAndSslCreateSocket(tag: String) {
        val guardCls = try { Class.forName("com.will.ambienthome.model.WallpaperWeatherHelpers\$HttpDeadlineGuard") } catch (_: Throwable) { null }
        check("[$tag] HttpDeadlineGuard class exists", guardCls != null)
        if (guardCls == null) return
        val guardCtor = guardCls.getDeclaredConstructor(java.net.HttpURLConnection::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val wrapM = guardCls.getDeclaredMethod("wrapStream", InputStream::class.java).apply { isAccessible = true }
        val closeM = guardCls.getDeclaredMethod("close").apply { isAccessible = true }

        class TrackingHttpConn(u: java.net.URL) : java.net.HttpURLConnection(u) {
            val disconnects = AtomicInteger(0)
            override fun disconnect() { disconnects.incrementAndGet() }
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }

        // 1. Saturate all 6 PUMP_EXEC threads -> 7th wrapStream throws RejectedExecutionException, MUST close raw stream AND disconnect conn!
        val blockerCount = 6
        val enteredLatch = CountDownLatch(blockerCount)
        val releaseLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(blockerCount)
        val blockerGuards = ArrayList<Any>(blockerCount)
        val blockerStreams = ArrayList<InputStream>(blockerCount)
        val dummyUrl = java.net.URL("http://127.0.0.1:80/sat")
        try {
            for (i in 0 until blockerCount) {
                val g = guardCtor.newInstance(TrackingHttpConn(dummyUrl), 10_000L)
                blockerGuards.add(g)
                val rawBlocker = object : InputStream() {
                    override fun read(): Int = read(ByteArray(1), 0, 1)
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        enteredLatch.countDown()
                        val released = try { releaseLatch.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
                        if (!released) return -1
                        return -1
                    }
                    override fun close() { closedLatch.countDown() }
                }
                val wrapped = wrapM.invoke(g, rawBlocker) as InputStream
                blockerStreams.add(wrapped)
            }
            check("[$tag] all $blockerCount PUMP_EXEC worker threads deterministically occupied", enteredLatch.await(5, TimeUnit.SECONDS))

            val conn7 = TrackingHttpConn(dummyUrl)
            val raw7Closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val raw7 = object : InputStream() {
                override fun read(): Int = -1
                override fun close() { raw7Closed.set(true) }
            }
            val guard7 = guardCtor.newInstance(conn7, 5_000L)
            var rejected = false
            try {
                wrapM.invoke(guard7, raw7)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                rejected = ite.cause is java.util.concurrent.RejectedExecutionException
            } finally {
                closeM.invoke(guard7)
            }
            checkEq("[$tag] 7th wrapStream under PUMP_EXEC saturation throws RejectedExecutionException", true, rejected)
            checkEq("[$tag] raw stream closed immediately on RejectedExecutionException (no stream leak)", true, raw7Closed.get())
            check("[$tag] HttpDeadlineGuard.close() calls conn.disconnect() on RejectedExecutionException (no socket leak)", conn7.disconnects.get() >= 1, "disconnects=${conn7.disconnects.get()}")
        } finally {
            releaseLatch.countDown()
            for (s in blockerStreams) try { s.close() } catch (_: Throwable) {}
            for (g in blockerGuards) try { closeM.invoke(g) } catch (_: Throwable) {}
            check("[$tag] saturation blocker pump threads drained cleanly", closedLatch.await(5, TimeUnit.SECONDS))
        }

        // 2. TrackingSslSocketFactory MUST override 0-arg createSocket() and track the returned Socket for close/abort
        val trackedSockets = CopyOnWriteArrayList<java.net.Socket>()
        val fakeFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(): java.net.Socket = java.net.Socket().also { trackedSockets.add(it) }
            override fun createSocket(s: java.net.Socket, h: String, p: Int, a: Boolean): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int, lh: InetAddress, lp: Int): java.net.Socket = createSocket()
            override fun createSocket(h: InetAddress, p: Int): java.net.Socket = createSocket()
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): java.net.Socket = createSocket()
        }
        val fakeHttps = object : javax.net.ssl.HttpsURLConnection(java.net.URL("https://127.0.0.1:443/ssl")) {
            override fun getCipherSuite(): String = ""
            override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
            override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }.apply { sslSocketFactory = fakeFactory }
        val sslGuard = guardCtor.newInstance(fakeHttps, 5_000L)
        var createdZeroArg: java.net.Socket? = null
        try {
            createdZeroArg = try { fakeHttps.sslSocketFactory.createSocket() } catch (_: Throwable) { null }
            check("[$tag] TrackingSslSocketFactory 0-arg createSocket() succeeds", createdZeroArg != null && !createdZeroArg.isClosed)
        } finally {
            closeM.invoke(sslGuard)
            for (s in trackedSockets) try { s.close() } catch (_: Throwable) {}
        }
        check("[$tag] TrackingSslSocketFactory tracks 0-arg createSocket() so guard.close() closes it", createdZeroArg != null && createdZeroArg.isClosed)
    }

    private fun testCc7Concurrency035InterruptDoesNotPoisonBackoff() {
        val origClock = WeatherClient.elapsedClockMs
        val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
        val okJson = """{"current":{"temperature_2m":7.0,"apparent_temperature":5.0,"weather_code":0,"wind_speed_10m":6.0}}"""
        var nowMs = 10_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()

            var fetchCalls = 0
            val cancelledSnap = try {
                WeatherClient.fetchForecastWith(cfg, force = true) {
                    fetchCalls++
                    Thread.currentThread().interrupt()
                    null
                }
            } finally {
                Thread.interrupted()
            }
            checkEq("[CONCURRENCY-035] interrupted fetch returns null when uncached", null, cancelledSnap)
            checkEq("[CONCURRENCY-035] interrupted fetch does NOT poison 15m failure backoff", false, WeatherClient.isInFailureBackoff(cfg, nowMs + 1_000L))
            checkEq("[CONCURRENCY-035] interrupted fetch leaves city stale for immediate retry", true, WeatherClient.isStale(cfg, nowMs + 1_000L))

            // Non-forced fetch on recreated Activity succeeds immediately (not locked out 15m!)
            val recovered = WeatherClient.fetchForecastWith(cfg, force = false) {
                fetchCalls++
                okJson
            }
            check("[CONCURRENCY-035] immediate non-forced retry succeeds after interrupt", recovered != null && recovered.tempC == 7)
            checkEq("[CONCURRENCY-035] retry actually invoked fetcher", 2, fetchCalls)
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }
    }

    private fun testCc7Perf008SlowHeadersStalledBodyStrictBudget() {
        val tmpRoot = Files.createTempDirectory("cc7_perf008_").toFile()
        try {
            // Server waits 480ms before headers, then sends headers and STALLS body for 2500ms.
            // With totalTimeoutMs=700L, remaining body budget is ~220ms; untightened readTimeout overshoots to 480+700=1180ms+!
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
                ss.soTimeout = 5000
                val srvThread = Thread {
                    while (!ss.isClosed) {
                        try {
                            ss.accept().use { s ->
                                s.soTimeout = 1000
                                try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                                Thread.sleep(480)
                                val out = s.getOutputStream()
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 9000\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                                out.flush()
                                Thread.sleep(2500)
                            }
                        } catch (_: Throwable) {
                            if (ss.isClosed) break
                        }
                    }
                }.apply { isDaemon = true; start() }

                val url = "http://127.0.0.1:${ss.localPort}/stallbody"

                val t0 = System.nanoTime()
                val wRes = WeatherClient.httpGetFrom(url, setOf("127.0.0.1"), requireHttps = false, connectTimeoutMs = 2500, readTimeoutMs = 2500, totalTimeoutMs = 700L)
                val wMs = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[PERF-008] WeatherClient stalled body returns null", null, wRes)
                check("[PERF-008] WeatherClient slow headers + stalled body does NOT overshoot totalTimeoutMs (<950ms)", wMs < 950L, "wMs=$wMs")

                val t1 = System.nanoTime()
                val oRes = OnlineWallpaperProvider.httpGetStringFrom(url, setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 700L)
                val oMs = (System.nanoTime() - t1) / 1_000_000L
                checkEq("[PERF-008] OnlineWallpaperProvider.httpGetStringFrom stalled body returns null", null, oRes)
                check("[PERF-008] OnlineWallpaperProvider.httpGetStringFrom does NOT overshoot (<950ms)", oMs < 950L, "oMs=$oMs")

                val dlFromM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("downloadJpegFrom") && !it.name.contains("\$default") && it.parameterCount == 5
                }?.apply { isAccessible = true }
                check("[PERF-008] OnlineWallpaperProvider exposes downloadJpegFrom", dlFromM != null)
                if (dlFromM != null) {
                    val t2 = System.nanoTime()
                    val dRes = dlFromM.invoke(OnlineWallpaperProvider, url, File(tmpRoot, "stall.jpg"), setOf("127.0.0.1"), false, 700L) as Boolean
                    val dMs = (System.nanoTime() - t2) / 1_000_000L
                    checkEq("[PERF-008] downloadJpegFrom stalled body returns false", false, dRes)
                    check("[PERF-008] downloadJpegFrom does NOT overshoot (<950ms)", dMs < 950L, "dMs=$dMs")
                }

                ss.close(); srvThread.join(1000)
            }
            verifyHttpDeadlineGuardPumpSaturationAndSslCreateSocket("PERF-008")
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Proto016StructuralJpegAndListCachedHardening() {
        val tmpRoot = Files.createTempDirectory("cc7_proto016_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            // 1. Corrupt/polyglot 4th bytes (0x00, 0xFF, 0xD8, 0xD9, 0x42) rejected even with FF D9 tail
            for (badMarker in listOf(0x00, 0xFF, 0xD8, 0xD9, 0x42, 0xD0)) {
                val poly = ByteArray(9_000) { 0x11 }.apply {
                    this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte()
                    this[3] = badMarker.toByte()
                    this[size - 2] = 0xFF.toByte(); this[size - 1] = 0xD9.toByte()
                }
                checkEq("[PROTO-016] rejects illegal 4th-byte marker 0x${badMarker.toString(16)}", false,
                    OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(poly), File(tmpRoot, "bad_$badMarker.tmp")))
            }

            // 2. Valid 4th byte (APP0 0xE0) but missing SOF/SOS -> rejected
            val noSofSos = ByteArray(9_000) { 0x11 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0xE0.toByte()
                this[4] = 0x00; this[5] = 0x10
                this[size - 2] = 0xFF.toByte(); this[size - 1] = 0xD9.toByte()
            }
            checkEq("[PROTO-016] rejects APP0 payload lacking SOF+SOS framing", false,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(noSofSos), File(tmpRoot, "nosof.tmp")))

            // 3. Valid SOS without preceding SOF -> rejected
            val sosNoSof = ByteArray(9_000) { 0x42 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0xDA.toByte()
                this[4] = 0x00; this[5] = 0x08
                this[size - 2] = 0xFF.toByte(); this[size - 1] = 0xD9.toByte()
            }
            checkEq("[PROTO-016] rejects SOS without preceding SOF", false,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(sosNoSof), File(tmpRoot, "sosnosof.tmp")))

            // 4. Byte-stuffed FF 00 D9 (NOT an EOI) -> rejected
            val stuffedNoEoi = makeValidJpeg(9_000, includeEoi = false).apply {
                this[size - 3] = 0xFF.toByte(); this[size - 2] = 0x00; this[size - 1] = 0xD9.toByte()
            }
            checkEq("[PROTO-016] rejects byte-stuffed FF 00 D9 without true EOI", false,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(stuffedNoEoi), File(tmpRoot, "stuffed.tmp")))

            // 5. Valid baseline JPEG with 256B legal post-EOI padding (zeros/MPF/XMP >16B) -> ACCEPTED!
            val postEoiPad = ByteArray(256) { if (it < 128) 0x00 else 0x58 }
            val paddedValid = makeValidJpeg(9_256, postEoiPadding = postEoiPad)
            checkEq("[PROTO-016] accepts valid JPEG with 256B legal post-EOI padding", true,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(paddedValid), File(tmpRoot, "padded.tmp")))

            // 6. Valid progressive JPEG (SOF2 + 2 SOS scans + RST0 + 64B post-EOI padding) -> ACCEPTED!
            val progValid = makeValidJpeg(9_064, postEoiPadding = ByteArray(64) { 0x00 }, progressiveTwoScans = true)
            checkEq("[PROTO-016] accepts valid multi-scan progressive JPEG with post-EOI padding", true,
                OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(progValid), File(tmpRoot, "prog.tmp")))

            // 7. 1-byte chunked valid padded JPEG -> ACCEPTED!
            val oneByte = object : InputStream() {
                private var pos = 0
                override fun read(): Int = if (pos < paddedValid.size) paddedValid[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= paddedValid.size) return -1
                    b[off] = paddedValid[pos++]
                    return 1
                }
            }
            checkEq("[PROTO-016] accepts 1-byte chunked padded JPEG", true,
                OnlineWallpaperProvider.streamWithMagicCheck(oneByte, File(tmpRoot, "chunk1.tmp")))

            // 8. listCachedInDir enforces symlink + valid JPEG header checks
            val cacheDir = File(tmpRoot, "daily_cache").apply { mkdirs() }
            File(cacheDir, "daily_valid.jpg").writeBytes(paddedValid)
            File(cacheDir, "daily_fake_txt.jpg").writeBytes("NOT A JPEG AT ALL ".repeat(600).toByteArray())
            val bad4th = ByteArray(9_000) { 0x11 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0x00
            }
            File(cacheDir, "daily_bad4th.jpg").writeBytes(bad4th)
            val listed = OnlineWallpaperProvider.listCachedInDir(cacheDir)
            checkEq("[PROTO-016] listCachedInDir filters out non-JPEG and FF D8 FF 00 files", listOf("daily_valid.jpg"), listed.map { it.file.name })

            // Symlinked file skipped
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "daily_valid.jpg" }
            checkEq("[PROTO-016] listCachedInDir skips symlinked .jpg file", 0, OnlineWallpaperProvider.listCachedInDir(cacheDir).size)

            // Symlinked cache directory rejected
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "daily_cache" }
            checkEq("[PROTO-016] listCachedInDir rejects symlinked cache directory", 0, OnlineWallpaperProvider.listCachedInDir(cacheDir).size)
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            // 9. [PROTO-016 R3] pruneOldCache deletes >8KB corrupt .jpg files so they cannot occupy MAX_CACHED_IMAGES=3 slots or evict valid JPEGs!
            val pruneCorruptDir = File(tmpRoot, "prune_corrupt").apply { mkdirs() }
            val tNow = System.currentTimeMillis()
            val v1 = File(pruneCorruptDir, "daily_v1.jpg").apply { writeBytes(paddedValid); setLastModified(tNow - 500_000L) }
            val v2 = File(pruneCorruptDir, "daily_v2.jpg").apply { writeBytes(paddedValid); setLastModified(tNow - 400_000L) }
            val v3 = File(pruneCorruptDir, "daily_v3.jpg").apply { writeBytes(paddedValid); setLastModified(tNow - 300_000L) }
            val cTxt = File(pruneCorruptDir, "daily_corrupt_txt.jpg").apply { writeBytes("NOT A JPEG ".repeat(900).toByteArray()); setLastModified(tNow - 200_000L) }
            val cBad4 = File(pruneCorruptDir, "daily_corrupt_ff00.jpg").apply { writeBytes(bad4th); setLastModified(tNow - 100_000L) }
            val pruneCaps = mutableMapOf(v1.name to "V1", v2.name to "V2", v3.name to "V3", cTxt.name to "BadTxt", cBad4.name to "Bad4")
            OnlineWallpaperProvider.pruneOldCache(pruneCorruptDir, pruneCaps)
            checkEq("[PROTO-016] pruneOldCache deletes >8KB non-JPEG text file", false, cTxt.exists())
            checkEq("[PROTO-016] pruneOldCache deletes >8KB FF D8 FF 00 corrupt file", false, cBad4.exists())
            checkEq("[PROTO-016] pruneOldCache removes corrupt file captions", false, pruneCaps.containsKey(cTxt.name) || pruneCaps.containsKey(cBad4.name))
            check("[PROTO-016] pruneOldCache preserves all 3 valid JPEGs (corrupt newer files cannot evict them)", v1.exists() && v2.exists() && v3.exists())
            checkEq("[PROTO-016] pruneOldCache retains captions for all 3 valid JPEGs", setOf(v1.name, v2.name, v3.name), pruneCaps.keys)

            // 10. [PROTO-016 R3] downloadMissing rejects >8KB corrupt/symlink target when downloader fails or leaves invalid bytes
            val dlBadDir = File(tmpRoot, "dl_bad_primary").apply { mkdirs() }
            File(dlBadDir, "daily_20261216.jpg").writeBytes(bad4th)
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val fb5M = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("refreshInDir") && !it.name.contains("\$default") && it.parameterCount == 5
            }?.apply { isAccessible = true }
            check("[PROTO-016] OnlineWallpaperProvider exposes 5-arg refreshInDir", fb5M != null)
            if (fb5M != null) {
                var fbTriggered = false
                val r = fb5M.invoke(
                    OnlineWallpaperProvider,
                    dlBadDir,
                    true,
                    { listOf(DailyWallpaperMeta("https://www.bing.com/bad16.jpg", "Bad16", "20261216")) },
                    { url: String, target: File ->
                        if (url.contains("wikimedia")) OnlineWallpaperProvider.saveStreamAsJpeg(ByteArrayInputStream(paddedValid), target)
                        else false
                    },
                    { fbTriggered = true; listOf(DailyWallpaperMeta("https://upload.wikimedia.org/ok16.jpg", "Ok16", "wiki_16")) }
                ) as Boolean
                checkEq("[PROTO-016] >8KB FF D8 FF 00 file does NOT count as ready and triggers fallback", true, fbTriggered)
                checkEq("[PROTO-016] fallback download succeeds after FF D8 FF 00 primary fails", true, r)
                checkEq("[PROTO-016] FF D8 FF 00 file deleted by prune after fallback", false, File(dlBadDir, "daily_20261216.jpg").exists())
                checkEq("[PROTO-016] only valid fallback remains in cache", listOf("daily_wiki_16.jpg"), OnlineWallpaperProvider.listCachedInDir(dlBadDir).map { it.file.name })

                // Also verify downloader returning true while leaving invalid bytes does NOT mark item ready or suppress fallback
                val dlLiarDir = File(tmpRoot, "dl_liar_primary").apply { mkdirs() }
                File(dlLiarDir, "daily_20261217.jpg").writeBytes(bad4th)
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
                var fbTriggeredLiar = false
                val rLiar = fb5M.invoke(
                    OnlineWallpaperProvider,
                    dlLiarDir,
                    true,
                    { listOf(DailyWallpaperMeta("https://www.bing.com/liar17.jpg", "Liar17", "20261217")) },
                    { url: String, target: File ->
                        if (url.contains("wikimedia")) OnlineWallpaperProvider.saveStreamAsJpeg(ByteArrayInputStream(paddedValid), target)
                        else true // returns true without writing valid JPEG!
                    },
                    { fbTriggeredLiar = true; listOf(DailyWallpaperMeta("https://upload.wikimedia.org/ok17.jpg", "Ok17", "wiki_17")) }
                ) as Boolean
                checkEq("[PROTO-016] lying downloader leaving corrupt >8KB file still triggers fallback", true, fbTriggeredLiar)
                checkEq("[PROTO-016] fallback succeeds after lying primary downloader", true, rLiar)
                checkEq("[PROTO-016] corrupt file removed and not in captions", false, File(dlLiarDir, "daily_20261217.jpg").exists() || OnlineWallpaperProvider.readCaptionsInDir(dlLiarDir).containsKey("daily_20261217.jpg"))
            }
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug024TypedForecastFreshVsStaleFallback() {
        val collidingLambdas = WeatherClient::class.java.declaredMethods.count {
            it.name.startsWith("fetchForecastDetailedWith\$lambda")
        }
        checkEq("[BUG-024] WeatherClient has zero colliding fetchForecastDetailedWith lambda methods", 0, collidingLambdas)
        val detailedM = WeatherClient::class.java.declaredMethods.firstOrNull {
            !it.isSynthetic && it.name.startsWith("fetchForecastDetailedWith") &&
                !it.name.contains("\$default") && !it.name.contains("\$lambda") &&
                it.parameterCount == 3 && it.parameterTypes[0] == WeatherConfig::class.java
        }?.apply { isAccessible = true }
        check("[BUG-024] WeatherClient exposes fetchForecastDetailedWith", detailedM != null)
        if (detailedM == null) return

        val origClock = WeatherClient.elapsedClockMs
        val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
        val okJson1 = """{"current":{"temperature_2m":11.0,"apparent_temperature":9.0,"weather_code":0,"wind_speed_10m":5.0}}"""
        var nowMs = 1_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()

            // 1. Fresh network success -> isFresh=true, fromCache=false, failureReason=NONE
            val r1 = detailedM.invoke(WeatherClient, cfg, false, { _: String -> okJson1 })
            val snap1 = r1.javaClass.getMethod("getSnapshot").invoke(r1) as com.will.ambienthome.model.WeatherSnapshot?
            val fresh1 = r1.javaClass.getMethod("isFresh").invoke(r1) as Boolean
            val fromCache1 = r1.javaClass.getMethod("getFromCache").invoke(r1) as Boolean
            val reason1 = (r1.javaClass.getMethod("getFailureReason").invoke(r1) as Enum<*>).name
            check("[BUG-024] fresh fetch returns non-null snapshot", snap1 != null && snap1.tempC == 11)
            checkEq("[BUG-024] fresh fetch sets isFresh=true", true, fresh1)
            checkEq("[BUG-024] fresh fetch sets fromCache=false", false, fromCache1)
            checkEq("[BUG-024] fresh fetch sets failureReason=NONE", "NONE", reason1)

            // 2. Within 45m TTL (not stale) -> cached hit, isFresh=false, fromCache=true, failureReason=NONE
            var calls = 0
            val rHit = detailedM.invoke(WeatherClient, cfg, false, { _: String -> calls++; okJson1 })
            checkEq("[BUG-024] non-stale cache hit skips network", 0, calls)
            checkEq("[BUG-024] non-stale cache hit isFresh=false", false, rHit.javaClass.getMethod("isFresh").invoke(rHit))
            checkEq("[BUG-024] non-stale cache hit fromCache=true", true, rHit.javaClass.getMethod("getFromCache").invoke(rHit))
            checkEq("[BUG-024] non-stale cache hit failureReason=NONE", "NONE", (rHit.javaClass.getMethod("getFailureReason").invoke(rHit) as Enum<*>).name)

            // 3. Advance past 45m TTL, network fails -> preserves stale snapshot, isFresh=false, failureReason=NETWORK, 15m backoff armed!
            nowMs += WeatherClient.REFRESH_TTL_MS + 1_000L
            val rFail = detailedM.invoke(WeatherClient, cfg, false, { _: String -> null })
            val snapFail = rFail.javaClass.getMethod("getSnapshot").invoke(rFail) as com.will.ambienthome.model.WeatherSnapshot?
            check("[BUG-024] network failure preserves stale cached snapshot", snapFail != null && snapFail.tempC == 11)
            checkEq("[BUG-024] stale fallback on network failure sets isFresh=false", false, rFail.javaClass.getMethod("isFresh").invoke(rFail))
            checkEq("[BUG-024] stale fallback on network failure sets fromCache=true", true, rFail.javaClass.getMethod("getFromCache").invoke(rFail))
            checkEq("[BUG-024] stale fallback on network failure sets failureReason=NETWORK", "NETWORK", (rFail.javaClass.getMethod("getFailureReason").invoke(rFail) as Enum<*>).name)
            checkEq("[BUG-024] network failure arms 15m backoff", true, WeatherClient.isInFailureBackoff(cfg, nowMs + 1_000L))

            // 4. Advance past 15m backoff, malformed JSON -> preserves stale snapshot, isFresh=false, failureReason=PARSE
            nowMs += WeatherClient.FAILURE_BACKOFF_MS + 1_000L
            val rParse = detailedM.invoke(WeatherClient, cfg, false, { _: String -> "{broken" })
            val snapParse = rParse.javaClass.getMethod("getSnapshot").invoke(rParse) as com.will.ambienthome.model.WeatherSnapshot?
            check("[BUG-024] parse failure preserves stale cached snapshot", snapParse != null && snapParse.tempC == 11)
            checkEq("[BUG-024] parse failure sets isFresh=false", false, rParse.javaClass.getMethod("isFresh").invoke(rParse))
            checkEq("[BUG-024] parse failure sets failureReason=PARSE", "PARSE", (rParse.javaClass.getMethod("getFailureReason").invoke(rParse) as Enum<*>).name)

            // 5. Backward-compatible fetchForecast(config, force) signature preserved
            val compatM = WeatherClient::class.java.getMethod("fetchForecast", WeatherConfig::class.java, Boolean::class.javaPrimitiveType)
            checkEq("[BUG-024] legacy fetchForecast return type preserved", com.will.ambienthome.model.WeatherSnapshot::class.java, compatM.returnType)
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }
    }

    private fun testCc7QwUi06ManualWeatherErrorStatesPreserveCache() {
        val detailedM = WeatherClient::class.java.declaredMethods.firstOrNull {
            !it.isSynthetic && it.name.startsWith("fetchForecastDetailedWith") &&
                !it.name.contains("\$default") && !it.name.contains("\$lambda") &&
                it.parameterCount == 3 && it.parameterTypes[0] == WeatherConfig::class.java
        }?.apply { isAccessible = true }
        val publicDetailedM = WeatherClient::class.java.declaredMethods.firstOrNull {
            it.name == "fetchForecastDetailed" && it.parameterCount == 2
        }
        check("[QW-UI-06] WeatherClient exposes public fetchForecastDetailed(config, force)", publicDetailedM != null)
        check("[QW-UI-06] WeatherClient exposes fetchForecastDetailedWith", detailedM != null)
        if (detailedM == null) return

        val origClock = WeatherClient.elapsedClockMs
        val cfg = WeatherConfig("Казань", 55.7961, 49.1064)
        val okJson = """{"current":{"temperature_2m":14.0,"apparent_temperature":12.0,"weather_code":1,"wind_speed_10m":8.0}}"""
        val hasCyrillic = Regex("[А-Яа-яЁё]")
        var nowMs = 2_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()

            // Seed cache
            val seeded = detailedM.invoke(WeatherClient, cfg, true, { _: String -> okJson })
            checkEq("[QW-UI-06] seed fresh=true", true, seeded.javaClass.getMethod("isFresh").invoke(seeded))
            checkEq("[QW-UI-06] success errorMessageRu is empty", "", seeded.javaClass.getMethod("getErrorMessageRu").invoke(seeded))

            // 1. Manual force=true network error preserves cached 14C and yields distinct Russian error message
            val netFail = detailedM.invoke(WeatherClient, cfg, true, { _: String -> null })
            val netSnap = netFail.javaClass.getMethod("getSnapshot").invoke(netFail) as com.will.ambienthome.model.WeatherSnapshot?
            val netMsg = netFail.javaClass.getMethod("getErrorMessageRu").invoke(netFail) as String
            checkEq("[QW-UI-06] manual network fail isFresh=false", false, netFail.javaClass.getMethod("isFresh").invoke(netFail))
            checkEq("[QW-UI-06] manual network fail preserves cached tempC=14", 14, netSnap?.tempC)
            checkEq("[QW-UI-06] getCached still holds 14C un-clobbered", 14, WeatherClient.getCached(cfg)?.tempC)
            check("[QW-UI-06] network fail produces Russian errorMessageRu", netMsg.isNotBlank() && hasCyrillic.containsMatchIn(netMsg), "msg='$netMsg'")

            // 2. Manual force=true parse error (captive portal HTML) preserves cache and yields distinct Russian message
            val parseFail = detailedM.invoke(WeatherClient, cfg, true, { _: String -> "<html>Sign in</html>" })
            val parseSnap = parseFail.javaClass.getMethod("getSnapshot").invoke(parseFail) as com.will.ambienthome.model.WeatherSnapshot?
            val parseMsg = parseFail.javaClass.getMethod("getErrorMessageRu").invoke(parseFail) as String
            checkEq("[QW-UI-06] manual parse fail isFresh=false", false, parseFail.javaClass.getMethod("isFresh").invoke(parseFail))
            checkEq("[QW-UI-06] manual parse fail preserves cached tempC=14", 14, parseSnap?.tempC)
            check("[QW-UI-06] parse fail Russian message distinct from network fail", parseMsg.isNotBlank() && hasCyrillic.containsMatchIn(parseMsg) && parseMsg != netMsg, "parse='$parseMsg' net='$netMsg'")

            // 3. Backoff state (force=false while cache is STALE and in backoff) exposes BACKOFF reason + distinct Russian message
            nowMs += WeatherClient.REFRESH_TTL_MS + 1_000L
            detailedM.invoke(WeatherClient, cfg, false, { _: String -> null })
            val backoffRes = detailedM.invoke(WeatherClient, cfg, false, { _: String -> okJson })
            val backoffReason = (backoffRes.javaClass.getMethod("getFailureReason").invoke(backoffRes) as Enum<*>).name
            val backoffMsg = backoffRes.javaClass.getMethod("getErrorMessageRu").invoke(backoffRes) as String
            checkEq("[QW-UI-06] backoff state reports BACKOFF", "BACKOFF", backoffReason)
            check("[QW-UI-06] backoff Russian message distinct", backoffMsg.isNotBlank() && hasCyrillic.containsMatchIn(backoffMsg) && backoffMsg != netMsg && backoffMsg != parseMsg, "backoff='$backoffMsg'")

            // 4. Unconfigured WeatherConfig reports NOT_CONFIGURED + Russian message
            val uncfgRes = detailedM.invoke(WeatherClient, WeatherConfig(), true, { _: String -> okJson })
            checkEq("[QW-UI-06] unconfigured reports NOT_CONFIGURED", "NOT_CONFIGURED", (uncfgRes.javaClass.getMethod("getFailureReason").invoke(uncfgRes) as Enum<*>).name)
            val uncfgMsg = uncfgRes.javaClass.getMethod("getErrorMessageRu").invoke(uncfgRes) as String
            check("[QW-UI-06] unconfigured has Russian message", uncfgMsg.isNotBlank() && hasCyrillic.containsMatchIn(uncfgMsg), "uncfg='$uncfgMsg'")
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }
    }

    private fun makeStubHttpConn(urlStr: String = "http://127.0.0.1:80/test", onDisconnect: () -> Unit = {}): HttpURLConnection =
        object : HttpURLConnection(URL(urlStr)) {
            override fun disconnect() { onDisconnect() }
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }

    private fun testCc7Concurrency003DeadlineQueueEofAndErrorDelivery() {
        // 1. Direct 32 KiB (4 full 8 KiB chunks) and 64 KiB payload with 60ms delayed consumer -> MUST NOT drop EOF or hang until timeout!
        for (sz in listOf(32_768, 65_536)) {
            val payload = ByteArray(sz) { (it % 251).toByte() }
            val conn = makeStubHttpConn("http://127.0.0.1:80/eof_$sz")
            WallpaperWeatherHelpers.HttpDeadlineGuard(conn, 900L).use { guard ->
                val wrapped = guard.wrapStream(ByteArrayInputStream(payload))
                Thread.sleep(60L) // Let pump fill all 4 ArrayBlockingQueue slots before consumer starts!
                val t0 = System.nanoTime()
                val out = ByteArrayOutputStream(sz)
                var caught: Throwable? = null
                try {
                    wrapped.use { s ->
                        val b = ByteArray(4096)
                        while (true) {
                            val n = s.read(b)
                            if (n < 0) break
                            out.write(b, 0, n)
                        }
                    }
                } catch (t: Throwable) {
                    caught = t
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[CONCURRENCY-003] ${sz}B stream throws no error", null, caught)
                checkEq("[CONCURRENCY-003] ${sz}B stream reads exact byte count", sz, out.size())
                check("[CONCURRENCY-003] ${sz}B payload matches byte-for-byte", out.toByteArray().contentEquals(payload))
                check("[CONCURRENCY-003] ${sz}B stream finishes promptly (<400ms, not 900ms timeout)", elapsedMs < 400L, "elapsedMs=$elapsedMs")
            }
        }

        // 2. Real localhost TCP HTTP 200 48 KiB response with 30ms consumer delay -> reads cleanly without timing out
        val bigBody = ("{\"k\":\"" + "A".repeat(48_000) + "\"}").toByteArray(Charsets.UTF_8)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            ss.soTimeout = 4000
            val srv = Thread {
                try {
                    ss.accept().use { s ->
                        s.soTimeout = 1000
                        try { s.getInputStream().read(ByteArray(1024)) } catch (_: Throwable) {}
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${bigBody.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                        s.getOutputStream().write(hdr); s.getOutputStream().write(bigBody); s.getOutputStream().flush()
                    }
                } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            val conn = (URL("http://127.0.0.1:${ss.localPort}/big48k").openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 1000; readTimeout = 1000
            }
            WallpaperWeatherHelpers.HttpDeadlineGuard(conn, 900L).use { guard ->
                checkEq("[CONCURRENCY-003] real TCP 48KB HTTP 200", 200, conn.responseCode)
                val wrapped = guard.wrapStream(conn.inputStream)
                Thread.sleep(40L)
                val t0 = System.nanoTime()
                val body = WallpaperWeatherHelpers.readBoundedUtf8(wrapped, 65_536, guard.remainingMs())
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                checkEq("[CONCURRENCY-003] real TCP 48KB full body read", bigBody.size, body?.length)
                check("[CONCURRENCY-003] real TCP 48KB finished promptly (<400ms)", elapsedMs < 400L, "elapsedMs=$elapsedMs")
            }
            ss.close(); srv.join(1000)
        }

        // 3. 4-chunk (32 KiB) stream followed immediately by upstream IOException -> propagates upstream error promptly (not timeout!)
        val errStream = object : InputStream() {
            private var chunksLeft = 4
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (chunksLeft > 0) {
                    chunksLeft--
                    val n = minOf(len, 8192)
                    for (i in 0 until n) b[off + i] = 'x'.code.toByte()
                    return n
                }
                throw IOException("upstream_boom_4chunks")
            }
        }
        WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), 900L).use { guard ->
            val wrapped = guard.wrapStream(errStream)
            Thread.sleep(60L) // Pump fills 4 chunks then throws upstream_boom_4chunks!
            val t0 = System.nanoTime()
            var caught: IOException? = null
            var totalRead = 0
            try {
                wrapped.use { s ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        totalRead += n
                    }
                }
            } catch (e: IOException) {
                caught = e
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            checkEq("[CONCURRENCY-003] read all 4 buffered chunks before error", 32_768, totalRead)
            check("[CONCURRENCY-003] upstream IOException propagated (not dropped/timeout)", caught != null && caught.cause?.message == "upstream_boom_4chunks", "caught=$caught cause=${caught?.cause}")
            check("[CONCURRENCY-003] upstream IOException delivered promptly (<400ms, not 900ms timeout)", elapsedMs < 400L, "elapsedMs=$elapsedMs")
        }
    }

    private fun testCc7Concurrency048EarlyClosePumpLeakAndReadAfterClose() {
        // 1. 6 early-aborted slow HTTP streams MUST cancel/unblock pumps & NOT exhaust PUMP_EXEC on 7th healthy request!
        val rawClosedCount = AtomicInteger(0)
        val connDisconnectCount = AtomicInteger(0)
        val pumpDoneLatch = CountDownLatch(6)
        val neverRelease = CountDownLatch(1)
        try {
            for (i in 0 until 6) {
                val entered = CountDownLatch(1)
                val conn = makeStubHttpConn("http://127.0.0.1:80/slow_$i") { connDisconnectCount.incrementAndGet() }
                val raw = object : InputStream() {
                    private val closedFlag = AtomicBoolean(false)
                    override fun read(): Int = read(ByteArray(1), 0, 1)
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown()
                        try { neverRelease.await(5, TimeUnit.SECONDS) } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("aborted", e)
                        }
                        return -1
                    }
                    override fun close() {
                        if (closedFlag.compareAndSet(false, true)) {
                            rawClosedCount.incrementAndGet()
                            pumpDoneLatch.countDown()
                        }
                    }
                }
                val g = WallpaperWeatherHelpers.HttpDeadlineGuard(conn, 10_000L)
                val w = g.wrapStream(raw)
                check("[CONCURRENCY-048] pump $i entered raw.read()", entered.await(2, TimeUnit.SECONDS))
                // Early abort while pump is actively blocked inside raw.read()!
                w.close()
                g.close()
            }
            check("[CONCURRENCY-048] all 6 early-closed pumps exited promptly (<1s)", pumpDoneLatch.await(1, TimeUnit.SECONDS), "remaining=${pumpDoneLatch.count}")
            check("[CONCURRENCY-048] all 6 raw streams closed on early abort", rawClosedCount.get() == 6, "rawClosed=${rawClosedCount.get()}")
            check("[CONCURRENCY-048] all 6 HttpURLConnections disconnected on early abort", connDisconnectCount.get() >= 6, "disconnects=${connDisconnectCount.get()}")

            // 7th healthy request MUST succeed immediately without RejectedExecutionException!
            val healthyOk = try {
                WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), 2_000L).use { g ->
                    val w = g.wrapStream(ByteArrayInputStream("healthy-7th".toByteArray(Charsets.UTF_8)))
                    WallpaperWeatherHelpers.readBoundedUtf8(w, 1024, g.remainingMs())
                }
            } catch (t: Throwable) { "THREW:${t.javaClass.simpleName}" }
            checkEq("[CONCURRENCY-048] 7th healthy request succeeds after 6 early-aborted streams", "healthy-7th", healthyOk)
        } finally {
            neverRelease.countDown()
        }

        // 2. read() and read(buf, off, len) after close() MUST throw IOException("Stream closed") immediately!
        val blockingRaw = object : InputStream() {
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                try { Thread.sleep(5_000L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                return -1
            }
        }
        WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), 1_500L).use { g ->
            val w = g.wrapStream(blockingRaw)
            w.close()
            val t0 = System.nanoTime()
            var ex1: IOException? = null
            try { w.read() } catch (e: IOException) { ex1 = e }
            val ms1 = (System.nanoTime() - t0) / 1_000_000L
            check("[CONCURRENCY-048] read() after close() throws IOException('Stream closed') immediately",
                ex1 != null && ex1.message?.contains("Stream closed") == true && ms1 < 150L, "ex=$ex1 ms=$ms1")
            var ex2: IOException? = null
            try { w.read(ByteArray(16), 0, 16) } catch (e: IOException) { ex2 = e }
            check("[CONCURRENCY-048] read(b,off,len) after close() throws IOException('Stream closed')",
                ex2 != null && ex2.message?.contains("Stream closed") == true, "ex=$ex2")
        }

        // 3. wrapStream() on closed or timed-out guard MUST reject and close passed stream!
        val closedGuard = WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), 2_000L)
        closedGuard.close()
        val closedArgStreamClosed = AtomicBoolean(false)
        val closedArgStream = object : InputStream() {
            override fun read(): Int = -1
            override fun close() { closedArgStreamClosed.set(true) }
        }
        var closedWrapEx: Throwable? = null
        try { closedGuard.wrapStream(closedArgStream) } catch (t: Throwable) { closedWrapEx = t }
        check("[CONCURRENCY-048] wrapStream on closed guard rejects with IOException", closedWrapEx is IOException, "ex=$closedWrapEx")
        checkEq("[CONCURRENCY-048] wrapStream on closed guard closes passed stream", true, closedArgStreamClosed.get())

        val expiredGuard = WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), 30L)
        try {
            Thread.sleep(90L)
            val expArgClosed = AtomicBoolean(false)
            val expArgStream = object : InputStream() {
                override fun read(): Int = -1
                override fun close() { expArgClosed.set(true) }
            }
            var expWrapEx: Throwable? = null
            try { expiredGuard.wrapStream(expArgStream) } catch (t: Throwable) { expWrapEx = t }
            check("[CONCURRENCY-048] wrapStream on timed-out guard rejects with IOException", expWrapEx is IOException, "ex=$expWrapEx")
            checkEq("[CONCURRENCY-048] wrapStream on timed-out guard closes passed stream", true, expArgClosed.get())
        } finally {
            expiredGuard.close()
        }
    }

    private fun testCc7Concurrency049TrackingSslLateAndMultiSocketAndInterrupt() {
        val createdSockets = CopyOnWriteArrayList<java.net.Socket>()
        val fakeFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(): java.net.Socket = java.net.Socket().also { createdSockets.add(it) }
            override fun createSocket(s: java.net.Socket, h: String, p: Int, a: Boolean): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int, lh: InetAddress, lp: Int): java.net.Socket = createSocket()
            override fun createSocket(h: InetAddress, p: Int): java.net.Socket = createSocket()
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): java.net.Socket = createSocket()
        }
        fun makeFakeHttps() = object : javax.net.ssl.HttpsURLConnection(URL("https://127.0.0.1:443/tls")) {
            override fun getCipherSuite(): String = ""
            override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
            override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }.apply { sslSocketFactory = fakeFactory }

        try {
            // 1. Multiple sockets per guard (e.g. retries/redirects): ALL sockets MUST be closed on abort/close!
            val httpsMulti = makeFakeHttps()
            val gMulti = WallpaperWeatherHelpers.HttpDeadlineGuard(httpsMulti, 5_000L)
            val s1 = httpsMulti.sslSocketFactory.createSocket()
            val s2 = httpsMulti.sslSocketFactory.createSocket()
            val s3 = httpsMulti.sslSocketFactory.createSocket()
            gMulti.close()
            check("[CONCURRENCY-049] multi-socket guard closes ALL 3 sockets (s1,s2,s3)", s1.isClosed && s2.isClosed && s3.isClosed, "s1=${s1.isClosed} s2=${s2.isClosed} s3=${s3.isClosed}")

            // 2. Late createSocket() AFTER timeout MUST be rejected/closed (never returns open socket)!
            val httpsLate = makeFakeHttps()
            val gLate = WallpaperWeatherHelpers.HttpDeadlineGuard(httpsLate, 30L)
            try {
                Thread.sleep(100L)
                checkEq("[CONCURRENCY-049] guard timed out", true, gLate.isTimedOut())
                var lateSock: java.net.Socket? = null
                var lateEx: Throwable? = null
                try {
                    lateSock = httpsLate.sslSocketFactory.createSocket()
                } catch (t: Throwable) {
                    lateEx = t
                }
                check("[CONCURRENCY-049] late createSocket after timeout rejected or closed",
                    lateEx is IOException || (lateSock != null && lateSock.isClosed),
                    "lateEx=$lateEx lateSockClosed=${lateSock?.isClosed}")
            } finally {
                gLate.close()
            }

            // 3. Caller Thread.interrupt() cancels blocking HTTP read promptly (<450ms, NOT 3000ms timeout)!
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
                ss.soTimeout = 4000
                val accepted = CountDownLatch(1)
                val srv = Thread {
                    try {
                        ss.accept().use { s ->
                            accepted.countDown()
                            Thread.sleep(4000)
                        }
                    } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }
                val resRef = AtomicReference<String?>("UNSET")
                val elapsedRef = AtomicReference<Long>(-1L)
                val interruptedAfterRef = AtomicBoolean(false)
                val worker = Thread {
                    val t0 = System.nanoTime()
                    val r = WeatherClient.httpGetFrom("http://127.0.0.1:${ss.localPort}/hang", setOf("127.0.0.1"), requireHttps = false, connectTimeoutMs = 3000, readTimeoutMs = 3000, totalTimeoutMs = 3000L)
                    elapsedRef.set((System.nanoTime() - t0) / 1_000_000L)
                    resRef.set(r)
                    interruptedAfterRef.set(Thread.currentThread().isInterrupted)
                }.apply { isDaemon = true; start() }
                check("[CONCURRENCY-049] server accepted stalled HTTP request", accepted.await(2, TimeUnit.SECONDS))
                Thread.sleep(50L)
                worker.interrupt()
                worker.join(2000L)
                checkEq("[CONCURRENCY-049] interrupted HTTP worker exited", false, worker.isAlive)
                checkEq("[CONCURRENCY-049] interrupted httpGetFrom returned null", null, resRef.get())
                checkEq("[CONCURRENCY-049] interrupted worker preserves Thread.isInterrupted", true, interruptedAfterRef.get())
                check("[CONCURRENCY-049] Thread.interrupt() aborted stalled HTTP read promptly (<500ms, not 3000ms)",
                    elapsedRef.get() in 0L..500L, "elapsedMs=${elapsedRef.get()}")
                ss.close(); srv.join(500L)
            }
        } finally {
            for (s in createdSockets) try { s.close() } catch (_: Throwable) {}
        }
    }

    private fun testCc7Bug092WeatherTimeCodecPrecipMetaCacheAndDeadRtc() {
        val origTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            WeatherTimeCodec.clearMetaCacheForTest()

            // 1. Strict ISO datetime validation (no blind .take(16))
            val moscow = ZoneId.of("Europe/Moscow")
            checkEq("[BUG-092] trailing garbage rejected", null, WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00GARBAGE", moscow))
            checkEq("[BUG-092] explicit UTC Z honors UTC (not Moscow-3h)", Instant.parse("2026-12-20T12:00:00Z").toEpochMilli(), WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00Z", moscow))

            // 2. Midnight rollover updates precipProb from stale 95 -> 5!
            val fetchMs = Instant.parse("2026-12-20T20:45:00Z").toEpochMilli() // 23:45 Moscow
            val afterMidMs = Instant.parse("2026-12-20T21:15:00Z").toEpochMilli() // 00:15 Dec 21 Moscow
            val precipJson = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-20T23:45", "temperature_2m": 1.0, "weather_code": 61},
              "hourly": {
                "time": ["2026-12-20T23:00", "2026-12-21T02:00"],
                "temperature_2m": [1.0, 2.0],
                "weather_code": [61, 0],
                "precipitation_probability": [95, 5]
              },
              "daily": {
                "time": ["2026-12-20", "2026-12-21"],
                "weather_code": [61, 0],
                "temperature_2m_max": [2.0, 4.0],
                "temperature_2m_min": [-1.0, 0.0],
                "precipitation_probability_max": [95, 5]
              }
            }
            """.trimIndent()
            val pSnap = WeatherClient.parseForecastJson(precipJson, "Москва", fetchMs)
            checkEq("[BUG-092] initial precipProb=95", 95, pSnap?.precipProb)
            val rolled = pSnap?.let { WeatherTimeCodec.resolveDynamicSnapshot(it, afterMidMs) }
            checkEq("[BUG-092] midnight rollover updates precipProb 95 -> 5", 5, rolled?.precipProb)

            // 3. Identity-keyed metaCache: structurally EQUAL Tokyo & NY snapshots NEVER collide, and >32 snapshots do not evict live Tokyo!
            val tMs = Instant.parse("2026-12-20T12:00:00Z").toEpochMilli()
            val tokyoSnap = WeatherSnapshot("City", 10, 10, 5, WeatherIcon.CLEAR, "Ясно", fetchedAtMs = tMs)
            val nySnap = WeatherSnapshot("City", 10, 10, 5, WeatherIcon.CLEAR, "Ясно", fetchedAtMs = tMs)
            checkEq("[BUG-092] precondition: structural equality holds", true, tokyoSnap == nySnap)
            WeatherTimeCodec.attachMeta(tokyoSnap, WeatherForecastMeta("Asia/Tokyo", 32400, emptyList(), emptyMap(), emptyList(), tMs, true))
            checkEq("[BUG-092] tokyo formatted before NY attach = 21:00", "21:00", WeatherTimeCodec.formatUpdatedTime(tokyoSnap))
            WeatherTimeCodec.attachMeta(nySnap, WeatherForecastMeta("America/New_York", -18000, emptyList(), emptyMap(), emptyList(), tMs, true))
            checkEq("[BUG-092] tokyo NEVER collides with structurally equal NY (still 21:00)", "21:00", WeatherTimeCodec.formatUpdatedTime(tokyoSnap))
            checkEq("[BUG-092] NY formatted = 07:00", "07:00", WeatherTimeCodec.formatUpdatedTime(nySnap))
            // Allocate 60 additional live snapshots -> must not evict live tokyoSnap from 32-entry LRU!
            val extras = (0 until 60).map { i ->
                WeatherSnapshot("Other$i", i, i, 1, WeatherIcon.CLEAR, "Ясно", fetchedAtMs = tMs).also { s ->
                    WeatherTimeCodec.attachMeta(s, WeatherForecastMeta("UTC", 0, emptyList(), emptyMap(), emptyList(), tMs, true))
                }
            }
            checkEq("[BUG-092] live tokyoSnap survives 60 other attachments (still 21:00, not UTC 12:00)", "21:00", WeatherTimeCodec.formatUpdatedTime(tokyoSnap))
            check("[BUG-092] kept extras alive (${extras.size})", extras.size == 60)

            // 4. Dead RTC (fetchedAtMs=5000, 1970) and 12h skewed RTC fall back to baseCityEpochMs!
            val deadRtcJson = """
            {
              "timezone": "Asia/Tokyo",
              "utc_offset_seconds": 32400,
              "current": {"time": "2026-12-20T21:15", "temperature_2m": 8.0, "weather_code": 0},
              "hourly": {
                "time": ["2026-12-20T21:00", "2026-12-21T00:00"],
                "temperature_2m": [8.0, 6.0],
                "weather_code": [0, 0]
              },
              "daily": {
                "time": ["2026-12-20", "2026-12-21"],
                "weather_code": [0, 0],
                "temperature_2m_max": [10.0, 11.0],
                "temperature_2m_min": [4.0, 5.0]
              }
            }
            """.trimIndent()
            val deadSnap = WeatherClient.parseForecastJson(deadRtcJson, "Токио", 5_000L)
            checkEq("[BUG-092] dead RTC formatUpdatedTime uses baseCityEpochMs 21:15 (NOT 1970 09:00)", "21:15", deadSnap?.let { WeatherTimeCodec.formatUpdatedTime(it) })

            // 12h forward skewed RTC (< 48h!) must NOT wipe hourly slots on resolveDynamicSnapshot(+1m)
            val realTokyoMs = Instant.parse("2026-12-20T12:15:00Z").toEpochMilli()
            val skewed12hMs = realTokyoMs + 12L * 3_600_000L
            val skewedSnap = WeatherClient.parseForecastJson(deadRtcJson, "Токио", skewed12hMs)
            val skewedResolved = skewedSnap?.let { WeatherTimeCodec.resolveDynamicSnapshot(it, skewed12hMs + 60_000L) }
            checkEq("[BUG-092] 12h skewed RTC preserves both hourly slots [21:00, 00:00]", listOf("21:00", "00:00"), skewedResolved?.hourly?.map { it.hourLabel })
            checkEq("[BUG-092] 12h skewed RTC formatUpdatedTime falls back to 21:15", "21:15", skewedSnap?.let { WeatherTimeCodec.formatUpdatedTime(it) })

            // 5. Cross-domain RTC/CMOS -> NTP sync (> 2h later!) MUST NOT add cross-domain delta or wipe out forecast!
            val rtcMatrixJson = """
            {
              "timezone": "Europe/Moscow",
              "utc_offset_seconds": 10800,
              "current": {"time": "2026-12-20T12:15", "temperature_2m": 3.0, "weather_code": 61},
              "hourly": {
                "time": ["2026-12-20T12:00", "2026-12-20T15:00", "2026-12-20T18:00", "2026-12-20T21:00"],
                "temperature_2m": [3.0, 2.0, 1.0, 0.0],
                "weather_code": [61, 3, 2, 0],
                "precipitation_probability": [80, 20, 10, 5]
              },
              "daily": {
                "time": ["2026-12-20", "2026-12-21", "2026-12-22"],
                "weather_code": [61, 3, 0],
                "temperature_2m_max": [4.0, 3.0, 2.0],
                "temperature_2m_min": [-1.0, -2.0, -3.0],
                "precipitation_probability_max": [80, 30, 10]
              }
            }
            """.trimIndent()
            val baseMs = Instant.parse("2026-12-20T09:15:00Z").toEpochMilli() // 12:15 Moscow
            val threeHoursMs = 3L * 3_600_000L
            val cmos2023Ms = Instant.parse("2023-01-01T00:00:00Z").toEpochMilli()

            // Case 1: Healthy fetch & healthy render (+3h later) -> effectiveNow == base + 3h
            val m1 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", baseMs)!!
            val r1 = WeatherTimeCodec.resolveDynamicSnapshot(m1, baseMs + threeHoursMs)
            checkEq("[BUG-092] Case1 healthy +3h daily.size=3", 3, r1.daily.size)
            checkEq("[BUG-092] Case1 healthy +3h hourly.size=3", 3, r1.hourly.size)
            checkEq("[BUG-092] Case1 healthy +3h hourly labels", listOf("15:00", "18:00", "21:00"), r1.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case1 healthy +3h precipProb=20", 20, r1.precipProb)

            // Case 2: Dead 1970 RTC (fetchedAtMs=5000L) -> NTP synced before render (now = base + 3h) -> ZERO year-2083 wipeout!
            val m2 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", 5_000L)!!
            val r2 = WeatherTimeCodec.resolveDynamicSnapshot(m2, baseMs + threeHoursMs)
            checkEq("[BUG-092] Case2 dead1970->NTP +3h daily.size=3 (no 2083 wipeout)", 3, r2.daily.size)
            checkEq("[BUG-092] Case2 dead1970->NTP +3h hourly.size=3", 3, r2.hourly.size)
            checkEq("[BUG-092] Case2 dead1970->NTP +3h hourly labels", listOf("15:00", "18:00", "21:00"), r2.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case2 dead1970->NTP +3h precipProb=20", 20, r2.precipProb)

            // Case 3: 2023 CMOS (fetchedAtMs=2023-01-01T00:00Z) -> NTP synced before render (now = base + 3h)
            val m3 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", cmos2023Ms)!!
            val r3 = WeatherTimeCodec.resolveDynamicSnapshot(m3, baseMs + threeHoursMs)
            checkEq("[BUG-092] Case3 cmos2023->NTP +3h daily.size=3 (no 2030 wipeout)", 3, r3.daily.size)
            checkEq("[BUG-092] Case3 cmos2023->NTP +3h hourly.size=3", 3, r3.hourly.size)
            checkEq("[BUG-092] Case3 cmos2023->NTP +3h hourly labels", listOf("15:00", "18:00", "21:00"), r3.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case3 cmos2023->NTP +3h precipProb=20", 20, r3.precipProb)

            // Case 4: Negative skew (-10h at fetch) -> NTP synced (now = base + 3h)
            val m4 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", baseMs - 10L * 3_600_000L)!!
            val r4 = WeatherTimeCodec.resolveDynamicSnapshot(m4, baseMs + threeHoursMs)
            checkEq("[BUG-092] Case4 negSkew-10h->NTP +3h daily.size=3", 3, r4.daily.size)
            checkEq("[BUG-092] Case4 negSkew-10h->NTP +3h hourly.size=3", 3, r4.hourly.size)
            checkEq("[BUG-092] Case4 negSkew-10h->NTP +3h hourly labels", listOf("15:00", "18:00", "21:00"), r4.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case4 negSkew-10h->NTP +3h precipProb=20", 20, r4.precipProb)

            // Case 5: Dead 1970 RTC at BOTH fetch (5000L) and render (5000L + 3h) -> effectiveNow == base + 3h
            val m5 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", 5_000L)!!
            val r5 = WeatherTimeCodec.resolveDynamicSnapshot(m5, 5_000L + threeHoursMs)
            checkEq("[BUG-092] Case5 persistent dead1970 +3h daily.size=3", 3, r5.daily.size)
            checkEq("[BUG-092] Case5 persistent dead1970 +3h hourly.size=3", 3, r5.hourly.size)
            checkEq("[BUG-092] Case5 persistent dead1970 +3h hourly labels", listOf("15:00", "18:00", "21:00"), r5.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case5 persistent dead1970 +3h precipProb=20", 20, r5.precipProb)

            // Case 6: Persistent +5h skewed RTC at BOTH fetch (base + 5h) and render (base + 5h + 30m) -> effectiveNow == base + 30m
            val skew5hMs = baseMs + 5L * 3_600_000L
            val m6 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", skew5hMs)!!
            val r6 = WeatherTimeCodec.resolveDynamicSnapshot(m6, skew5hMs + 30L * 60_000L)
            checkEq("[BUG-092] Case6 persistent +5h skew +30m daily.size=3", 3, r6.daily.size)
            checkEq("[BUG-092] Case6 persistent +5h skew +30m hourly.size=4 (12:00 preserved)", 4, r6.hourly.size)
            checkEq("[BUG-092] Case6 persistent +5h skew +30m hourly labels", listOf("12:00", "15:00", "18:00", "21:00"), r6.hourly.map { it.hourLabel })
            checkEq("[BUG-092] Case6 persistent +5h skew +30m precipProb=80", 80, r6.precipProb)

            // Case 7: Positive skew (+10h at fetch) -> NTP synced back to real time (now = base + 3h) -> effectiveNow == base + 3h (not clamped to base!)
            val m7 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", baseMs + 10L * 3_600_000L)!!
            val r7 = WeatherTimeCodec.resolveDynamicSnapshot(m7, baseMs + threeHoursMs)
            checkEq("[BUG-092] Case7 posSkew+10h->NTP +3h daily.size=3", 3, r7.daily.size)
            checkEq("[BUG-092] Case7 posSkew+10h->NTP +3h hourly.size=3", 3, r7.hourly.size)
            checkEq("[BUG-092] Case7 posSkew+10h->NTP +3h precipProb=20", 20, r7.precipProb)

            // Case 8: Healthy fetch -> dead 1970 RTC at render -> effectiveNow == base (clamped delta=0, no 1970 display)
            val m8 = WeatherClient.parseForecastJson(rtcMatrixJson, "Москва", baseMs)!!
            val r8 = WeatherTimeCodec.resolveDynamicSnapshot(m8, 5_000L)
            checkEq("[BUG-092] Case8 healthy->dead1970 daily.size=3", 3, r8.daily.size)
            checkEq("[BUG-092] Case8 healthy->dead1970 hourly.size=4", 4, r8.hourly.size)
            checkEq("[BUG-092] Case8 healthy->dead1970 precipProb=80", 80, r8.precipProb)
        } finally {
            WeatherTimeCodec.clearMetaCacheForTest()
            TimeZone.setDefault(origTz)
        }
    }

    private fun testCc7Bug093OverflowZeroReadSpinAndStrictUtf8() {
        // 1. Long.MAX_VALUE timeout saturates (no negative remainingMs underflow!)
        WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), Long.MAX_VALUE).use { g ->
            check("[BUG-093] HttpDeadlineGuard(Long.MAX_VALUE) remainingMs > 0 (no overflow)", g.remainingMs() > 1_000_000L, "rem=${g.remainingMs()}")
        }
        checkEq("[BUG-093] readBoundedUtf8(Long.MAX_VALUE) reads valid UTF-8 cleanly", "ok-utf8",
            WallpaperWeatherHelpers.readBoundedUtf8(ByteArrayInputStream("ok-utf8".toByteArray(Charsets.UTF_8)), 1024, Long.MAX_VALUE))

        // 2. Zero-byte read stream capped by MAX_ZERO_READS (no ~1M CPU spin!)
        val zeroCalls = AtomicInteger(0)
        val zeroSpinStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                zeroCalls.incrementAndGet()
                return 0
            }
        }
        val zeroRes = WallpaperWeatherHelpers.readBoundedUtf8(zeroSpinStream, 1024, 500L)
        checkEq("[BUG-093] zero-read spinning stream returns null", null, zeroRes)
        check("[BUG-093] zero-read spin bounded <= 32 calls (not 1M)", zeroCalls.get() in 1..32, "calls=${zeroCalls.get()}")

        // Legitimate stream with 3 zero-reads before valid data still succeeds!
        val fewZeros = object : InputStream() {
            private var z = 3; private var done = false
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (z > 0) { z--; return 0 }
                if (done) return -1
                done = true; b[off] = 'Z'.code.toByte(); return 1
            }
        }
        checkEq("[BUG-093] 3 transient zero-reads before valid byte still succeeds", "Z",
            WallpaperWeatherHelpers.readBoundedUtf8(fewZeros, 1024, 500L))

        // 3. Invalid UTF-8 bytes return null (NEVER U+FFFD silent corruption!)
        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())
        checkEq("[BUG-093] invalid UTF-8 bytes return null (not U+FFFD)", null,
            WallpaperWeatherHelpers.readBoundedUtf8(ByteArrayInputStream(badUtf8), 1024, 500L))
        val truncUtf8 = byteArrayOf(0xE2.toByte(), 0x82.toByte()) // truncated 3-byte UTF-8
        checkEq("[BUG-093] truncated multi-byte UTF-8 returns null", null,
            WallpaperWeatherHelpers.readBoundedUtf8(ByteArrayInputStream(truncUtf8), 1024, 500L))
        val validUtf8 = "Привет 🌍"
        checkEq("[BUG-093] valid Cyrillic+emoji UTF-8 accepted", validUtf8,
            WallpaperWeatherHelpers.readBoundedUtf8(ByteArrayInputStream(validUtf8.toByteArray(Charsets.UTF_8)), 1024, 500L))
    }

    private fun makeZeroReadFileProxy(realFile: File, zeroCountBeforeData: Int, callCounter: AtomicInteger): File {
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
                override fun read(): Int = if (pos < realBytes.size) realBytes[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    callCounter.incrementAndGet()
                    if (zerosLeft > 0) { zerosLeft--; return 0 }
                    if (pos >= realBytes.size) return -1
                    val n = minOf(len, realBytes.size - pos)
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

    private fun testCc7Math003SaturatingTimeoutLongBytesAndZeroReadCap() {
        // 1. Saturating ms->ns conversion on extreme positive timeouts
        for (bigTimeout in listOf(Long.MAX_VALUE, Long.MAX_VALUE / 1000L, 10_000_000_000_000L)) {
            WallpaperWeatherHelpers.HttpDeadlineGuard(makeStubHttpConn(), bigTimeout).use { g ->
                check("[MATH-003] guard($bigTimeout) remainingMs > 0", g.remainingMs() > 0L, "rem=${g.remainingMs()}")
            }
            checkEq("[MATH-003] readBoundedUtf8($bigTimeout) succeeds", "ok",
                WallpaperWeatherHelpers.readBoundedUtf8(ByteArrayInputStream("ok".toByteArray()), 64, bigTimeout))
        }

        // 2. MAX_ZERO_READS cap in BOTH readBoundedUtf8 and readBoundedFileBytes
        val uCalls = AtomicInteger(0)
        val uStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                return if (uCalls.incrementAndGet() <= 50_000) 0 else -1
            }
        }
        checkEq("[MATH-003] readBoundedUtf8 aborts on 50k zero-reads -> null", null,
            WallpaperWeatherHelpers.readBoundedUtf8(uStream, 1024, 5_000L))
        check("[MATH-003] readBoundedUtf8 stopped after <= 20 zero reads", uCalls.get() in 1..20, "uCalls=${uCalls.get()}")

        val tmpDir = Files.createTempDirectory("cc7_math003_").toFile()
        try {
            val f = File(tmpDir, "data.json").apply { writeBytes("{\"ok\":1}".toByteArray()) }
            val stuckCalls = AtomicInteger(0)
            val stuckFile = makeZeroReadFileProxy(f, zeroCountBeforeData = 50_000, callCounter = stuckCalls)
            checkEq("[MATH-003] readBoundedFileBytes aborts on 50k zero-reads -> null", null,
                WallpaperWeatherHelpers.readBoundedFileBytes(stuckFile, 2L, 1024))
            check("[MATH-003] readBoundedFileBytes stopped after <= 20 zero reads", stuckCalls.get() in 1..20, "stuckCalls=${stuckCalls.get()}")

            val transientCalls = AtomicInteger(0)
            val transientFile = makeZeroReadFileProxy(f, zeroCountBeforeData = 2, callCounter = transientCalls)
            val okBytes = WallpaperWeatherHelpers.readBoundedFileBytes(transientFile, 2L, 1024)
            checkEq("[MATH-003] readBoundedFileBytes survives 2 transient zero reads", "{\"ok\":1}", okBytes?.toString(Charsets.UTF_8))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Math004FloorToLocalHourDstGapAndLordHowe() {
        // 1. Golden spring-forward gap: Europe/Berlin 2026-03-29T02:30 -> resolves to 03:30+02:00 -> floor is 03:00+02:00 (01:00Z), NOT 01:00+01:00 (00:00Z)!
        val berlin = ZoneId.of("Europe/Berlin")
        val expectedGapFloor = Instant.parse("2026-03-29T01:00:00Z").toEpochMilli()
        val actualGapFloor = WeatherTimeCodec.floorToLocalHourEpochMs("2026-03-29T02:30", berlin, null)
        checkEq("[MATH-004] Europe/Berlin spring-forward gap 02:30 floors to 03:00+02:00 (01:00Z)", expectedGapFloor, actualGapFloor)

        // End-to-end WeatherClient: elapsed 01:00+01:00 MUST NOT appear when current.time is in spring-forward gap 02:30!
        val gapJson = """
        {
          "timezone": "Europe/Berlin",
          "utc_offset_seconds": 3600,
          "current": {"time": "2026-03-29T02:30", "temperature_2m": 5.0, "weather_code": 0},
          "hourly": {
            "time": ["2026-03-29T01:00", "2026-03-29T03:00", "2026-03-29T06:00"],
            "temperature_2m": [99.0, 5.0, 7.0],
            "weather_code": [0, 0, 0]
          }
        }
        """.trimIndent()
        val gapSnap = WeatherClient.parseForecastJson(gapJson, "Berlin", Instant.parse("2026-03-29T01:30:00Z").toEpochMilli())
        checkEq("[MATH-004] spring-forward gap excludes elapsed 01:00 slot (starts at 03:00)", "03:00", gapSnap?.hourly?.firstOrNull()?.hourLabel)

        // 2. Golden half-hour DST fall-back: Australia/Lord_Howe 2026-04-05T01:45 (+10:30 = 37800s) -> floor is 01:00+11:00 (2026-04-04T14:00:00Z), NOT 01:30+11:00 (14:30Z)!
        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        val expectedLhFloor = Instant.parse("2026-04-04T14:00:00Z").toEpochMilli()
        val actualLhFloor = WeatherTimeCodec.floorToLocalHourEpochMs("2026-04-05T01:45", lordHowe, 37800)
        checkEq("[MATH-004] Australia/Lord_Howe 2026-04-05T01:45+10:30 floors to 01:00+11:00 (14:00Z, not +30m shift)", expectedLhFloor, actualLhFloor)

        // 3. Full-hour DST fall-back overlap preserves exact offset (+01:00 CET vs +02:00 CEST)
        val fbCet = WeatherTimeCodec.floorToLocalHourEpochMs("2026-10-25T02:15", berlin, 3600)
        val fbCest = WeatherTimeCodec.floorToLocalHourEpochMs("2026-10-25T02:15", berlin, 7200)
        checkEq("[MATH-004] Berlin fall-back 02:15 CET floors to 02:00+01:00 (01:00Z)", Instant.parse("2026-10-25T01:00:00Z").toEpochMilli(), fbCet)
        checkEq("[MATH-004] Berlin fall-back 02:15 CEST floors to 02:00+02:00 (00:00Z)", Instant.parse("2026-10-25T00:00:00Z").toEpochMilli(), fbCest)
    }

    private fun testCc7Math005StrictIso8601OffsetsSecondsAndGarbage() {
        val moscow = ZoneId.of("Europe/Moscow")
        // 1. Explicit 'Z' and '±HH:MM' parsed via OffsetDateTime/Instant (NOT truncated & shifted by Moscow +03:00!)
        checkEq("[MATH-005] 2026-12-20T12:00Z -> exact UTC instant", Instant.parse("2026-12-20T12:00:00Z").toEpochMilli(),
            WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00Z", moscow))
        checkEq("[MATH-005] 2026-12-20T12:00:00Z -> exact UTC instant", Instant.parse("2026-12-20T12:00:00Z").toEpochMilli(),
            WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00:00Z", moscow))
        checkEq("[MATH-005] 2026-12-20T12:00+00:00 -> exact UTC instant", Instant.parse("2026-12-20T12:00:00Z").toEpochMilli(),
            WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00+00:00", moscow))
        checkEq("[MATH-005] 2026-12-20T12:00:00+09:00 -> 03:00Z", Instant.parse("2026-12-20T03:00:00Z").toEpochMilli(),
            WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00:00+09:00", moscow))
        checkEq("[MATH-005] floorToLocalHourEpochMs('2026-12-20T12:15Z', Moscow) -> 12:00Z (15:00+03)",
            Instant.parse("2026-12-20T12:00:00Z").toEpochMilli(),
            WeatherTimeCodec.floorToLocalHourEpochMs("2026-12-20T12:15Z", moscow))

        // 2. Optional ':SS' preserved in naive local datetime
        checkEq("[MATH-005] optional :45 seconds preserved in parseCityEpochMs",
            Instant.parse("2026-12-20T09:00:45Z").toEpochMilli(),
            WeatherTimeCodec.parseCityEpochMs("2026-12-20T12:00:45", moscow))
        checkEq("[MATH-005] optional :45 seconds floors to 09:00:00Z",
            Instant.parse("2026-12-20T09:00:00Z").toEpochMilli(),
            WeatherTimeCodec.floorToLocalHourEpochMs("2026-12-20T12:00:45", moscow))

        // 3. Any malformed trailing garbage or impossible calendar date -> null!
        for (bad in listOf(
            "2026-12-20T12:00GARBAGE",
            "2026-12-20T12:00:00EXTRA",
            "2026-12-20T12:00+03:00X",
            "2026-12-20T12:00Z!",
            "2026-02-29T12:00",
            "2026-12-20T24:00",
            "2026-12-20T12:00:60"
        )) {
            checkEq("[MATH-005] parseCityEpochMs rejects '$bad'", null, WeatherTimeCodec.parseCityEpochMs(bad, moscow))
            checkEq("[MATH-005] floorToLocalHourEpochMs rejects '$bad'", null, WeatherTimeCodec.floorToLocalHourEpochMs(bad, moscow))
        }
    }

    private fun testCc7Math006DstNoCascadeAndUnixtimeAlignment() {
        // 1. Europe/Berlin 2026-03-29 spring-forward sequence 00:00..08:00 MUST have 0 min cascading drift!
        val berlin = ZoneId.of("Europe/Berlin")
        var prev = Long.MIN_VALUE
        for (h in 0..8) {
            val s = "2026-03-29T%02d:00".format(Locale.US, h)
            val parsed = WeatherTimeCodec.parseCityEpochMs(s, berlin, null, prev)!!
            val expected = ZonedDateTime.of(2026, 3, 29, h, 0, 0, 0, berlin).toInstant().toEpochMilli()
            checkEq("[MATH-006] Berlin spring-forward $s zero drift", expected, parsed)
            prev = parsed
        }

        // 2. America/New_York 2026-03-08 spring-forward sequence 00:00..08:00 MUST have 0 min cascading drift!
        val ny = ZoneId.of("America/New_York")
        prev = Long.MIN_VALUE
        for (h in 0..8) {
            val s = "2026-03-08T%02d:00".format(Locale.US, h)
            val parsed = WeatherTimeCodec.parseCityEpochMs(s, ny, null, prev)!!
            val expected = ZonedDateTime.of(2026, 3, 8, h, 0, 0, 0, ny).toInstant().toEpochMilli()
            checkEq("[MATH-006] New_York spring-forward $s zero drift", expected, parsed)
            prev = parsed
        }

        // 3. Fixed offset does NOT synthesize +1h on duplicate timestamps (restricted strictly to fall-back overlap!)
        val fixedPlus1 = ZoneOffset.ofHours(1)
        val f1 = WeatherTimeCodec.parseCityEpochMs("2026-10-25T02:00", fixedPlus1, null, Long.MIN_VALUE)!!
        val f2 = WeatherTimeCodec.parseCityEpochMs("2026-10-25T02:00", fixedPlus1, null, f1)!!
        checkEq("[MATH-006] fixed offset duplicate timestamp has 0 +1h drift", f1, f2)

        // 4. WeatherClient requests timeformat=unixtime AND decodes Open-Meteo unixtime across Berlin & NY DST transitions!
        var requestedUrl = ""
        val origClock = WeatherClient.elapsedClockMs
        try {
            WeatherClient.clearCacheForTest()
            WeatherClient.fetchForecastDetailedWith(WeatherConfig("Berlin", 52.52, 13.405), force = true) { u ->
                requestedUrl = u; null
            }
            check("[MATH-006] WeatherClient forecast URL requests timeformat=unixtime", requestedUrl.contains("timeformat=unixtime"), "url=$requestedUrl")
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }

        // Golden Open-Meteo timeformat=unixtime Spring-Forward Europe/Berlin 2026-03-29 (01:00 CET = 1774742400, +1h = 03:00 CEST = 1774746000, +3h = 05:00 CEST = 1774753200)
        val berlinSpringUnix = """
        {
          "timezone": "Europe/Berlin",
          "utc_offset_seconds": 3600,
          "current": {"time": 1774743300, "temperature_2m": 4.0, "weather_code": 0},
          "hourly": {
            "time": [1774738800, 1774742400, 1774746000, 1774749600, 1774753200, 1774756800, 1774760400, 1774764000],
            "temperature_2m": [5.0, 4.0, 3.0, 2.0, 1.0, 6.0, 7.0, 8.0],
            "weather_code": [0, 0, 0, 0, 0, 0, 0, 0]
          },
          "daily": {
            "time": [1774738800, 1774825200],
            "weather_code": [0, 1],
            "temperature_2m_max": [12.0, 14.0],
            "temperature_2m_min": [2.0, 4.0],
            "sunrise": [1774760400, 1774846680],
            "sunset": [1774805880, 1774892400]
          }
        }
        """.trimIndent()
        val bSpSnap = WeatherClient.parseForecastJson(berlinSpringUnix, "Berlin", 1774743300_000L)
        checkEq("[MATH-006] Berlin unixtime spring-forward hourly labels [01:00, 05:00, 08:00]",
            listOf("01:00", "05:00", "08:00"), bSpSnap?.hourly?.map { it.hourLabel })
        checkEq("[MATH-006] Berlin unixtime spring-forward daily[0]='Сегодня', daily[1]='Завтра'",
            listOf("Сегодня", "Завтра"), bSpSnap?.daily?.map { it.dayLabel })

        // Golden Open-Meteo timeformat=unixtime Fall-Back America/New_York 2026-11-01
        // 2026-11-01T00:00 EDT (-04) = 04:00Z = 1793505600; 01:00 EDT = 05:00Z = 1793509200; 01:00 EST (-05) = 06:00Z = 1793512800; 04:00 EST = 09:00Z = 1793523600
        val nyFallUnix = """
        {
          "timezone": "America/New_York",
          "utc_offset_seconds": -14400,
          "current": {"time": 1793513700, "temperature_2m": 9.0, "weather_code": 0},
          "hourly": {
            "time": [1793505600, 1793509200, 1793512800, 1793516400, 1793520000, 1793523600],
            "temperature_2m": [12.0, 11.0, 9.0, 8.0, 7.0, 6.0],
            "weather_code": [0, 0, 0, 0, 0, 0]
          }
        }
        """.trimIndent()
        val nyFbSnap = WeatherClient.parseForecastJson(nyFallUnix, "New York", 1793513700_000L)
        checkEq("[MATH-006] NY unixtime fall-back picks 2nd 01:00 EST (temp=9) then +3 real hrs = 04:00 EST (temp=6)",
            listOf("01:00" to 9, "04:00" to 6), nyFbSnap?.hourly?.map { it.hourLabel to it.tempC })
    }

    private fun testCc7Proto024StreamingJpegBoundsFillSosAndParity() {
        val sample = makeValidJpeg(128)
        // 1. Overflow-safe (off, len) bounds checks fail-closed (no ArrayIndexOutOfBoundsException, no silent true!)
        for ((lbl, pair) in listOf(
            "negOff" to (-1 to 4),
            "negLen" to (0 to -1),
            "ovfEnd" to (1 to Int.MAX_VALUE),
            "offPastSize" to (sample.size + 1 to 0),
            "lenPastEnd" to (sample.size - 2 to 4)
        )) {
            val v = WallpaperWeatherHelpers.StreamingJpegValidator()
            val ok = try { v.feed(sample, pair.first, pair.second) } catch (t: Throwable) {
                check("[PROTO-024] feed($lbl) must not throw ${t.javaClass.simpleName}", false, t.toString()); true
            }
            checkEq("[PROTO-024] feed($lbl) fails closed -> false", false, ok)
            checkEq("[PROTO-024] after invalid $lbl, isCompleteValid=false", false, v.isCompleteValid())
        }

        // 2. Skip 0xFF fill bytes in state 3 (after SOI)
        val withFill = ByteArrayOutputStream(sample.size + 3).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            write(sample, 2, sample.size - 2)
        }.toByteArray()
        val vFillWhole = WallpaperWeatherHelpers.StreamingJpegValidator()
        checkEq("[PROTO-024] StreamingJpegValidator accepts 0xFF fill bytes after SOI (whole)", true,
            vFillWhole.feed(withFill, 0, withFill.size) && vFillWhole.isCompleteValid())

        // 3. Reject illegal 2-byte SOS (FF DA 00 02), bad Ns/Ls mismatch, and valid SOS with 0 scan bytes before EOI!
        val sosLen2 = ByteArrayOutputStream(128).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        val vSos2 = WallpaperWeatherHelpers.StreamingJpegValidator()
        checkEq("[PROTO-024] StreamingJpegValidator rejects 2-byte SOS", false, vSos2.feed(sosLen2, 0, sosLen2.size) && vSos2.isCompleteValid())

        val sosZeroScan = ByteArrayOutputStream(128).apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        val vZeroScan = WallpaperWeatherHelpers.StreamingJpegValidator()
        checkEq("[PROTO-024] StreamingJpegValidator rejects SOS with 0 scan bytes before EOI", false,
            vZeroScan.feed(sosZeroScan, 0, sosZeroScan.size) && vZeroScan.isCompleteValid())

        // 4. Streaming parity with WebRemoteProtocol.hasValidImageUpload across 1-byte and 7-byte chunk splits!
        val prog = makeValidJpeg(200, progressiveTwoScans = true)
        val cases = listOf("baseline" to sample, "fill" to withFill, "progressive" to prog, "sos2" to sosLen2, "zeroScan" to sosZeroScan)
        for ((lbl, bytes) in cases) {
            val expected = com.will.ambienthome.model.WebRemoteProtocol.hasValidImageUpload(bytes, "$lbl.jpg")
            for (chunkSz in listOf(1, 7, bytes.size)) {
                val sv = WallpaperWeatherHelpers.StreamingJpegValidator()
                var ok = true
                var pos = 0
                while (pos < bytes.size && ok) {
                    val n = minOf(chunkSz, bytes.size - pos)
                    ok = sv.feed(bytes, pos, n)
                    pos += n
                }
                val streamValid = ok && sv.isCompleteValid()
                checkEq("[PROTO-024] parity ($lbl chunk=$chunkSz) matches WebRemoteProtocol", expected, streamValid)
            }
        }
    }

    private fun testCc7Sec049UrlPortsTrailingDotLengthAndDnsCase() {
        val hosts = setOf("api.open-meteo.com", "127.0.0.1")
        // 1. Invalid explicit ports (0, 99999, 65536) rejected even when requireHttps=false!
        checkEq("[SEC-049] port 0 rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("http://127.0.0.1:0/v1", hosts, false))
        checkEq("[SEC-049] port 99999 rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("http://127.0.0.1:99999/v1", hosts, false))
        checkEq("[SEC-049] port 65536 rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("http://127.0.0.1:65536/v1", hosts, false))
        checkEq("[SEC-049] https port 0 rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("https://api.open-meteo.com:0/v1", hosts, true))
        checkEq("[SEC-049] valid http port 8080 accepted", true, WallpaperWeatherHelpers.isAllowedHttpUrl("http://127.0.0.1:8080/v1", hosts, false))

        // 2. Trailing-dot hostnames rejected!
        checkEq("[SEC-049] trailing-dot host rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("https://api.open-meteo.com./v1", hosts, true))
        checkEq("[SEC-049] trailing-dot http host rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl("http://api.open-meteo.com./v1", hosts, false))

        // 3. URL length capped at <= 4096 chars (200 KB rejected; 4096 accepted; 4097 rejected!)
        val prefix = "https://api.open-meteo.com/"
        val exact4096 = prefix + "a".repeat(4096 - prefix.length)
        val over4097 = prefix + "a".repeat(4097 - prefix.length)
        val huge200k = prefix + "a".repeat(200_000)
        checkEq("[SEC-049] 4096-char URL accepted", true, WallpaperWeatherHelpers.isAllowedHttpUrl(exact4096, hosts, true))
        checkEq("[SEC-049] 4097-char URL rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl(over4097, hosts, true))
        checkEq("[SEC-049] 200 KB URL rejected", false, WallpaperWeatherHelpers.isAllowedHttpUrl(huge200k, hosts, true))

        // 4. Public isValidDnsHost accepts uppercase ASCII (Turkish-locale safe!) and rejects trailing dot
        val prevLoc = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            checkEq("[SEC-049] isValidDnsHost accepts uppercase API.OPEN-METEO.COM (tr_TR)", true, WallpaperWeatherHelpers.isValidDnsHost("API.OPEN-METEO.COM"))
            checkEq("[SEC-049] isValidDnsHost rejects trailing dot", false, WallpaperWeatherHelpers.isValidDnsHost("API.OPEN-METEO.COM."))
        } finally {
            Locale.setDefault(prevLoc)
        }
    }

    private fun testCc7Bug090FreshCacheNotPoisonedByManualFailBackoff() {
        val origClock = WeatherClient.elapsedClockMs
        val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
        val okJson = """{"current":{"temperature_2m":12.0,"apparent_temperature":10.0,"weather_code":0,"wind_speed_10m":4.0}}"""
        var nowMs = 5_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()
            val r1 = WeatherClient.fetchForecastDetailedWith(cfg, force = false) { okJson }
            checkEq("[BUG-090] initial fetch fresh", true, r1.isFresh)

            // 20s later (well within 45m TTL), manual force=true refresh fails!
            nowMs += 20_000L
            val r2 = WeatherClient.fetchForecastDetailedWith(cfg, force = true) { null }
            checkEq("[BUG-090] manual force=true failure reports NETWORK", WeatherClient.ForecastFailureReason.NETWORK, r2.failureReason)

            // Subsequent force=false while cache is STILL FRESH must report NONE (NOT BACKOFF)!
            nowMs += 1_000L
            var calls = 0
            val r3 = WeatherClient.fetchForecastDetailedWith(cfg, force = false) { calls++; okJson }
            checkEq("[BUG-090] fresh cache hit skips network", 0, calls)
            checkEq("[BUG-090] fresh cache hit returns fromCache=true", true, r3.fromCache)
            checkEq("[BUG-090] fresh cache NOT poisoned by BACKOFF after manual failure", WeatherClient.ForecastFailureReason.NONE, r3.failureReason)
            checkEq("[BUG-090] fresh cache errorMessageRu is empty", "", r3.errorMessageRu)

            // Once cache becomes STALE and fails, backoff DOES apply!
            nowMs += WeatherClient.REFRESH_TTL_MS + 1_000L
            val r4 = WeatherClient.fetchForecastDetailedWith(cfg, force = false) { null }
            checkEq("[BUG-090] stale cache network failure reports NETWORK", WeatherClient.ForecastFailureReason.NETWORK, r4.failureReason)
            nowMs += 1_000L
            val r5 = WeatherClient.fetchForecastDetailedWith(cfg, force = false) { okJson }
            checkEq("[BUG-090] stale cache in failure window reports BACKOFF", WeatherClient.ForecastFailureReason.BACKOFF, r5.failureReason)
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }
    }

    private fun testCc7Bug091ParseDailyBoundedScanAfterPastFilter() {
        // 5 daily entries where entry 0 is yesterday (2026-12-19) -> MUST return all 4 upcoming days [20..23] + sunTimes for 2026-12-23!
        val json5 = """
        {
          "timezone": "Europe/Moscow",
          "utc_offset_seconds": 10800,
          "current": {"time": "2026-12-20T01:00", "temperature_2m": -2.0, "weather_code": 0},
          "daily": {
            "time": ["2026-12-19", "2026-12-20", "2026-12-21", "2026-12-22", "2026-12-23"],
            "weather_code": [0, 1, 2, 3, 61],
            "temperature_2m_max": [-5.0, 0.0, 2.0, 4.0, 6.0],
            "temperature_2m_min": [-9.0, -4.0, -2.0, 0.0, 1.0],
            "sunrise": ["2026-12-19T08:56", "2026-12-20T08:57", "2026-12-21T08:58", "2026-12-22T08:58", "2026-12-23T08:59"],
            "sunset": ["2026-12-19T15:57", "2026-12-20T15:57", "2026-12-21T15:58", "2026-12-22T15:58", "2026-12-23T15:59"]
          }
        }
        """.trimIndent()
        val snap = WeatherClient.parseForecastJson(json5, "Москва", Instant.parse("2026-12-19T22:00:00Z").toEpochMilli())
        check("[BUG-091] parsed 5-day payload with yesterday at index 0", snap != null)
        checkEq("[BUG-091] returns all 4 upcoming days [20..23]", 4, snap?.daily?.size)
        checkEq("[BUG-091] 4th day maxTemp is 6C (Dec 23)", 6, snap?.daily?.getOrNull(3)?.tempMaxC)
        val meta = snap?.let { WeatherTimeCodec.resolveSnapshotMeta(it) }
        checkEq("[BUG-091] dailyIsoDates exact [20..23]", listOf("2026-12-20", "2026-12-21", "2026-12-22", "2026-12-23"), meta?.dailyIsoDates)
        checkEq("[BUG-091] sunTimes includes 4th upcoming day 2026-12-23", "08:59" to "15:59", meta?.dailySunTimes?.get("2026-12-23"))

        // Corrupt day at index 1 + yesterday at index 0 -> still yields 4 valid days from 6 entries!
        val json6 = """
        {
          "timezone": "Europe/Moscow",
          "utc_offset_seconds": 10800,
          "current": {"time": "2026-12-20T01:00", "temperature_2m": -2.0, "weather_code": 0},
          "daily": {
            "time": ["2026-12-19", "2026-12-20", "2026-12-21", "2026-12-22", "2026-12-23", "2026-12-24"],
            "weather_code": [0, 1, 2, 3, 61, 71],
            "temperature_2m_max": [-5.0, null, 2.0, 4.0, 6.0, 8.0],
            "temperature_2m_min": [-9.0, -4.0, -2.0, 0.0, 1.0, 2.0]
          }
        }
        """.trimIndent()
        val snap6 = WeatherClient.parseForecastJson(json6, "Москва", Instant.parse("2026-12-19T22:00:00Z").toEpochMilli())
        checkEq("[BUG-091] skipping yesterday + corrupt day still returns 4 valid days", 4, snap6?.daily?.size)
        checkEq("[BUG-091] 4th valid day is Dec 24 (max=8)", 8, snap6?.daily?.getOrNull(3)?.tempMaxC)
    }

    private fun testCc7Proto025GeocodingStrictJsonAndInterrupt() {
        // 1. Non-boolean error & unexpected proxy JSON objects MUST return null (networkError=true)
        for ((lbl, payload) in listOf(
            "string error" to """{"error":"rate_limited"}""",
            "numeric error" to """{"error":503}""",
            "object error" to """{"error":{"code":429}}""",
            "boolean error" to """{"error":true,"reason":"bad"}""",
            "error with generationtime_ms" to """{"error":"quota","generationtime_ms":0.2}""",
            "proxy status 503" to """{"status":503}""",
            "empty object" to """{}""",
            "null results without generationtime_ms" to """{"results":null}"""
        )) {
            checkEq("[PROTO-025] parseGeocodingJsonStrict($lbl) -> null", null, WeatherClient.parseGeocodingJsonStrict(payload))
            val res = WeatherClient.searchCityDetailedWith("Moscow") { payload }
            checkEq("[PROTO-025] searchCityDetailedWith($lbl) networkError=true", true, res.networkError)
        }

        // 2. Genuine Open-Meteo zero-match responses still return emptyList() & networkError=false
        for (okEmpty in listOf("""{"generationtime_ms":0.1}""", """{"results":[]}""", """{"results":null,"generationtime_ms":0.1}""")) {
            checkEq("[PROTO-025] parseGeocodingJsonStrict($okEmpty) -> emptyList", emptyList<Any>(), WeatherClient.parseGeocodingJsonStrict(okEmpty))
            val res = WeatherClient.searchCityDetailedWith("NowhereCity") { okEmpty }
            checkEq("[PROTO-025] searchCityDetailedWith($okEmpty) networkError=false", false, res.networkError)
        }

        // 3. Thread interruption checked & preserved in searchCityDetailedWith (0 fetcher calls, networkError=false, isInterrupted=true!)
        var fetcherCalls = 0
        Thread.currentThread().interrupt()
        val preIntRes = try {
            val r = WeatherClient.searchCityDetailedWith("Moscow") { fetcherCalls++; """{"results":[]}""" }
            checkEq("[PROTO-025] pre-interrupted searchCityDetailedWith preserves interrupt flag", true, Thread.currentThread().isInterrupted)
            r
        } finally {
            Thread.interrupted()
        }
        checkEq("[PROTO-025] pre-interrupted searchCityDetailedWith skips fetcher", 0, fetcherCalls)
        checkEq("[PROTO-025] pre-interrupted searchCityDetailedWith networkError=false", false, preIntRes.networkError)

        val midIntRes = try {
            val r = WeatherClient.searchCityDetailedWith("Moscow") { Thread.currentThread().interrupt(); null }
            checkEq("[PROTO-025] mid-fetch interrupted searchCityDetailedWith preserves interrupt flag", true, Thread.currentThread().isInterrupted)
            r
        } finally {
            Thread.interrupted()
        }
        checkEq("[PROTO-025] mid-fetch interrupted searchCityDetailedWith networkError=false", false, midIntRes.networkError)
    }

    private fun testCc7PreConcurrency050WeatherClientInterruptiblePerCityIo() {
        // Pre-req for CONCURRENCY-050: City B fetch does NOT head-of-line block behind slow City A fetch,
        // and an interrupted thread waiting on same-city fetch aborts promptly!
        val origClock = WeatherClient.elapsedClockMs
        val cityA = WeatherConfig("Москва", 55.7558, 37.6173)
        val cityB = WeatherConfig("Казань", 55.7961, 49.1064)
        val okA = """{"current":{"temperature_2m":1.0,"weather_code":0}}"""
        val okB = """{"current":{"temperature_2m":2.0,"weather_code":0}}"""
        val enteredA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        try {
            WeatherClient.clearCacheForTest()
            val tA = Thread {
                WeatherClient.fetchForecastDetailedWith(cityA, force = true) {
                    enteredA.countDown()
                    val released = releaseA.await(2, TimeUnit.SECONDS)
                    if (released) okA else null
                }
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-050-PRE] City A entered network I/O", enteredA.await(2, TimeUnit.SECONDS))

            // City B MUST complete immediately (<150ms) while City A is still blocked in I/O!
            val t0 = System.nanoTime()
            val resB = WeatherClient.fetchForecastDetailedWith(cityB, force = true) { okB }
            val bMs = (System.nanoTime() - t0) / 1_000_000L
            checkEq("[CONCURRENCY-050-PRE] City B succeeded fresh", true, resB.isFresh)
            check("[CONCURRENCY-050-PRE] City B not blocked behind City A (<150ms)", bMs < 150L, "bMs=$bMs")

            // Interrupted second thread requesting same City A aborts promptly (<150ms) with CANCELLED!
            val resA2Ref = AtomicReference<WeatherClient.ForecastFetchResult?>()
            val a2Elapsed = AtomicReference<Long>(-1L)
            val tA2 = Thread {
                val ts = System.nanoTime()
                resA2Ref.set(WeatherClient.fetchForecastDetailedWith(cityA, force = true) { okA })
                a2Elapsed.set((System.nanoTime() - ts) / 1_000_000L)
            }.apply { isDaemon = true; start() }
            Thread.sleep(40L)
            tA2.interrupt()
            tA2.join(1000L)
            checkEq("[CONCURRENCY-050-PRE] interrupted waiter exited promptly", false, tA2.isAlive)
            checkEq("[CONCURRENCY-050-PRE] interrupted waiter reports CANCELLED", WeatherClient.ForecastFailureReason.CANCELLED, resA2Ref.get()?.failureReason)
            check("[CONCURRENCY-050-PRE] interrupted waiter unblocked in <200ms", a2Elapsed.get() in 0L..200L, "a2Ms=${a2Elapsed.get()}")

            releaseA.countDown()
            tA.join(2000L)
        } finally {
            releaseA.countDown()
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
        }
    }

    private fun testCc7Concurrency045MidBatchInterruptFinalizesCommitted() {
        val tmpDir = Files.createTempDirectory("cc7_conc045_").toFile()
        val origClock = OnlineWallpaperProvider.elapsedClockMs
        var nowMs = 50_000_000L
        try {
            OnlineWallpaperProvider.elapsedClockMs = { nowMs }
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val validJpg = makeValidJpeg(9000)
            val wallNow = System.currentTimeMillis()
            for (i in 1..3) {
                File(tmpDir, "daily_old$i.jpg").apply {
                    writeBytes(validJpg)
                    setLastModified(wallNow - (4 - i) * 10_000L)
                }
            }
            OnlineWallpaperProvider.writeCaptionsInDir(
                tmpDir,
                mapOf("daily_old1.jpg" to "Old1", "daily_old2.jpg" to "Old2", "daily_old3.jpg" to "Old3")
            )
            val metas = listOf(
                DailyWallpaperMeta("https://www.bing.com/new1.jpg", "Fresh Morning", "20261220"),
                DailyWallpaperMeta("https://www.bing.com/new2.jpg", "Second Image", "20261221")
            )
            var dlCalls = 0
            val wasInterruptedAfter = try {
                OnlineWallpaperProvider.refreshInDirBudgeted(
                    dir = tmpDir,
                    force = true,
                    totalBudgetMs = 10_000L,
                    fetchMetas = { metas },
                    downloader = { _, target, _ ->
                        dlCalls++
                        val ok = OnlineWallpaperProvider.saveStreamAsJpeg(ByteArrayInputStream(validJpg), target)
                        Thread.currentThread().interrupt()
                        ok
                    },
                    fetchFallbackMetas = null
                )
                Thread.currentThread().isInterrupted
            } finally {
                Thread.interrupted()
            }
            checkEq("[CONCURRENCY-045] downloader stopped after 1st committed JPEG on interrupt", 1, dlCalls)
            checkEq("[CONCURRENCY-045] interrupt status preserved on return", true, wasInterruptedAfter)
            val jpgs = tmpDir.listFiles().orEmpty().filter { it.extension.equals("jpg", ignoreCase = true) }
            check("[CONCURRENCY-045] pruneOldCache kept <= 3 JPEGs after mid-batch interrupt (got ${jpgs.size})", jpgs.size <= 3, "files=${jpgs.map { it.name }}")
            val cached = OnlineWallpaperProvider.listCachedInDir(tmpDir)
            checkEq("[CONCURRENCY-045] listCachedInDir size == 3", 3, cached.size)
            checkEq("[CONCURRENCY-045] newly committed JPEG normalized to newest (#0)", "daily_20261220.jpg", cached.firstOrNull()?.file?.name)
            checkEq("[CONCURRENCY-045] newly committed JPEG caption persisted", "Fresh Morning", cached.firstOrNull()?.caption)
            val caps = OnlineWallpaperProvider.readCaptionsInDir(tmpDir)
            checkEq("[CONCURRENCY-045] captions.json contains new caption", "Fresh Morning", caps["daily_20261220.jpg"])
            checkEq("[CONCURRENCY-045] captions.json pruned evicted old1", false, caps.containsKey("daily_old1.jpg"))
            checkEq("[CONCURRENCY-045] captions.json preserved surviving old3", "Old3", caps["daily_old3.jpg"])
            checkEq("[CONCURRENCY-045] mid-batch interrupt avoids 15m failure cooldown", true, OnlineWallpaperProvider.shouldAttemptRefresh(nowMs + 10_000L, hasCache = true, force = false))
        } finally {
            Thread.interrupted()
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            OnlineWallpaperProvider.elapsedClockMs = origClock
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Concurrency046TimSortSnapshotAndMtimeUnderLock() {
        val owpSrc = listOf(
            File("src/com/will/ambienthome/data/OnlineWallpaperProvider.kt"),
            File("launcher/src/com/will/ambienthome/data/OnlineWallpaperProvider.kt")
        ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[CONCURRENCY-046] OnlineWallpaperProvider.kt located", owpSrc.isNotEmpty())
        check("[CONCURRENCY-046] no live File.lastModified() comparator in sortedWith", !owpSrc.contains("compareByDescending<File> { it.lastModified() }"))
        val setLastModIdx = owpSrc.indexOf(".setLastModified(")
        check("[CONCURRENCY-046] setLastModified present in downloadMissing", setLastModIdx > 0)
        if (setLastModIdx > 0) {
            val beforeSetMod = owpSrc.substring(maxOf(0, setLastModIdx - 400), setLastModIdx)
            check("[CONCURRENCY-046] setLastModified executed under synchronized(cacheIoLock)", beforeSetMod.contains("synchronized(cacheIoLock)"))
        }

        val tmpDir = Files.createTempDirectory("cc7_conc046_").toFile()
        try {
            val validJpg = makeValidJpeg(9000)
            val files = (0 until 36).map { i ->
                File(tmpDir, "daily_%02d.jpg".format(Locale.US, i)).apply {
                    writeBytes(validJpg)
                    setLastModified(1_700_000_000_000L + i * 1_000L)
                }
            }
            val stop = AtomicBoolean(false)
            val err = AtomicReference<Throwable?>(null)
            val writers = (0 until 2).map { w ->
                Thread {
                    val rng = Random(0x46_000L + w)
                    var step = 0L
                    while (!stop.get()) {
                        val f = files[rng.nextInt(files.size)]
                        f.setLastModified(1_700_000_000_000L + (step++ % 50L) * 1_000L)
                    }
                }.apply { isDaemon = true; start() }
            }
            val readers = (0 until 2).map {
                Thread {
                    try {
                        repeat(35) {
                            if (err.get() != null) return@Thread
                            val list = OnlineWallpaperProvider.listCachedInDir(tmpDir)
                            if (list.size > 3) throw AssertionError("list size ${list.size} > 3")
                        }
                    } catch (t: Throwable) {
                        err.compareAndSet(null, t)
                    }
                }.apply { isDaemon = true; start() }
            }
            readers.forEach { it.join(15_000L) }
            stop.set(true)
            writers.forEach { it.join(5_000L) }
            checkEq("[CONCURRENCY-046] concurrent mtime churn + listCachedInDir threw 0 TimSort errors", null, err.get())
            check("[CONCURRENCY-046] all reader/writer threads exited cleanly", readers.none { it.isAlive } && writers.none { it.isAlive })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Concurrency050InterruptibleWeatherAndWallpaperShutdown() {
        val origWClock = WeatherClient.elapsedClockMs
        val origOClock = OnlineWallpaperProvider.elapsedClockMs
        val tmpDir = Files.createTempDirectory("cc7_conc050_").toFile()
        val stallSockets = CopyOnWriteArrayList<java.net.Socket>()
        val stallServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val serverStop = AtomicBoolean(false)
        val acceptThread = Thread {
            while (!serverStop.get()) {
                try {
                    val s = stallServer.accept()
                    stallSockets.add(s)
                } catch (_: Throwable) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val port = stallServer.localPort
            val stallUrl = "http://127.0.0.1:$port/stall"

            // 1. WeatherClient: City B does not head-of-line block behind City A + netIo.shutdownNow() <= 1s
            WeatherClient.clearCacheForTest()
            val cityA = WeatherConfig("Москва", 55.7558, 37.6173)
            val cityB = WeatherConfig("Казань", 55.7961, 49.1064)
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            val releaseAOk = AtomicBoolean(true)
            val tCityA = Thread {
                WeatherClient.fetchForecastDetailedWith(cityA, force = true) {
                    enteredA.countDown()
                    if (!releaseA.await(2, TimeUnit.SECONDS)) releaseAOk.set(false)
                    """{"current":{"temperature_2m":1.0,"weather_code":0}}"""
                }
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-050] WeatherClient City A entered I/O", enteredA.await(2, TimeUnit.SECONDS))
            val tB0 = System.nanoTime()
            val resB = WeatherClient.fetchForecastDetailedWith(cityB, force = true) { """{"current":{"temperature_2m":2.0,"weather_code":0}}""" }
            val bMs = (System.nanoTime() - tB0) / 1_000_000L
            check("[CONCURRENCY-050] WeatherClient City B finished in <150ms while City A stalled (bMs=$bMs)", resB.isFresh && bMs < 150L)
            releaseA.countDown()
            tCityA.join(2_000L)
            checkEq("[CONCURRENCY-050] WeatherClient City A released cleanly", true, releaseAOk.get())

            val weatherExec = Executors.newSingleThreadExecutor { r -> Thread(r, "cc7-weather-shutdown").apply { isDaemon = true } }
            val wStarted = CountDownLatch(1)
            weatherExec.submit {
                wStarted.countDown()
                WeatherClient.httpGetFrom(stallUrl, setOf("127.0.0.1"), requireHttps = false, connectTimeoutMs = 12_000, readTimeoutMs = 12_000, totalTimeoutMs = 12_000L)
            }
            check("[CONCURRENCY-050] stalled WeatherClient HTTP task started", wStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(60L)
            val wShut0 = System.nanoTime()
            weatherExec.shutdownNow()
            val wTerm = weatherExec.awaitTermination(1_500L, TimeUnit.MILLISECONDS)
            val wShutMs = (System.nanoTime() - wShut0) / 1_000_000L
            check("[CONCURRENCY-050] WeatherClient netIo.shutdownNow() terminated in <1s (ms=$wShutMs)", wTerm && wShutMs < 1_000L)

            // 2. OnlineWallpaperProvider: refreshLock MUST be interruptible (Thread 2 unblocks <250ms while Thread 1 holds lock!)
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val t1Entered = CountDownLatch(1)
            val t1Release = CountDownLatch(1)
            val t1ReleaseOk = AtomicBoolean(true)
            val t1 = Thread {
                OnlineWallpaperProvider.refreshInDirBudgeted(
                    dir = tmpDir,
                    force = true,
                    totalBudgetMs = 5_000L,
                    fetchMetas = {
                        t1Entered.countDown()
                        if (!t1Release.await(1_500L, TimeUnit.MILLISECONDS)) t1ReleaseOk.set(false)
                        emptyList()
                    },
                    downloader = { _, _, _ -> false },
                    fetchFallbackMetas = null
                )
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-050] OWP Thread 1 entered refreshInDirBudgeted", t1Entered.await(2, TimeUnit.SECONDS))

            val t2InterruptedPreserved = AtomicBoolean(false)
            val t2Ms = AtomicReference<Long>(-1L)
            val t2 = Thread {
                val ts = System.nanoTime()
                OnlineWallpaperProvider.refreshInDirBudgeted(
                    dir = tmpDir,
                    force = true,
                    totalBudgetMs = 5_000L,
                    fetchMetas = { emptyList() },
                    downloader = { _, _, _ -> false },
                    fetchFallbackMetas = null
                )
                t2Ms.set((System.nanoTime() - ts) / 1_000_000L)
                t2InterruptedPreserved.set(Thread.currentThread().isInterrupted)
            }.apply { isDaemon = true; start() }
            Thread.sleep(50L)
            t2.interrupt()
            t2.join(400L)
            val t2ExitedPromptly = !t2.isAlive && t2Ms.get() in 0L..350L
            check("[CONCURRENCY-050] OWP Thread 2 interrupted on refreshLock exited in <350ms (alive=${t2.isAlive} ms=${t2Ms.get()})", t2ExitedPromptly)
            checkEq("[CONCURRENCY-050] OWP Thread 2 preserved interrupt flag", true, t2InterruptedPreserved.get())
            t1Release.countDown()
            t1.join(2_000L)
            t2.join(2_000L)

            // 3. OnlineWallpaperProvider: netIo.shutdownNow() aborts stalled httpGetStringFrom AND downloadJpegFrom in <1s!
            val owpExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "cc7-owp-shutdown").apply { isDaemon = true } }
            val oStarted = CountDownLatch(2)
            owpExec.submit {
                oStarted.countDown()
                OnlineWallpaperProvider.httpGetStringFrom(stallUrl, setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 12_000L)
            }
            owpExec.submit {
                oStarted.countDown()
                OnlineWallpaperProvider.downloadJpegFrom(stallUrl, File(tmpDir, "aborted.jpg"), setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 25_000L)
            }
            check("[CONCURRENCY-050] stalled OWP HTTP tasks started", oStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(60L)
            val oShut0 = System.nanoTime()
            owpExec.shutdownNow()
            val oTerm = owpExec.awaitTermination(1_500L, TimeUnit.MILLISECONDS)
            val oShutMs = (System.nanoTime() - oShut0) / 1_000_000L
            check("[CONCURRENCY-050] OWP netIo.shutdownNow() terminated stalled GET+DL in <1s (ms=$oShutMs)", oTerm && oShutMs < 1_000L)
        } finally {
            serverStop.set(true)
            try { stallServer.close() } catch (_: Throwable) {}
            for (s in stallSockets) try { s.close() } catch (_: Throwable) {}
            acceptThread.join(1_000L)
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origWClock
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            OnlineWallpaperProvider.elapsedClockMs = origOClock
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Legal003WikimediaAttributionUserAgentAndBingCredit() {
        // 1. WIKI_API MUST request extmetadata and remain a valid RFC 3986 HTTPS URL accepted by isAllowedHttpUrl
        val wikiField = OnlineWallpaperProvider::class.java.getDeclaredField("WIKI_API").apply { isAccessible = true }
        val wikiUrl = wikiField.get(null) as String
        check("[LEGAL-003] WIKI_API requests iiprop=url|extmetadata (encoded %7C)", wikiUrl.contains("iiprop=url%7Cextmetadata") || wikiUrl.contains("iiprop=url|extmetadata"), wikiUrl)
        checkEq("[LEGAL-003] WIKI_API passes strict isAllowedHttpUrl (valid URI)", true, OnlineWallpaperProvider.isAllowedHttpUrl(wikiUrl, setOf("commons.wikimedia.org"), requireHttps = true))

        // 2. parseWikimediaJson extracts & sanitizes HTML/control-char extmetadata (Artist + LicenseShortName)
        val wikiExtJson = """{
          "query": {
            "pages": {
              "701": {
                "title": "File:Lake Baikal Winter.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/a/a1/Baikal.jpg/1920px-Baikal.jpg",
                  "extmetadata": {
                    "Artist": {"value": "<a href=\"//commons.wikimedia.org/wiki/User:Jane_Doe\" title=\"User:Jane Doe\">Jane &amp; John</a><script>alert(1)</script>\u202E\u0007"},
                    "LicenseShortName": {"value": "<b>CC BY-SA 4.0</b>\n\u0085"}
                  }
                }]
              }
            }
          }
        }"""
        val wikiMetas = OnlineWallpaperProvider.parseWikimediaJson(wikiExtJson)
        checkEq("[LEGAL-003] parseWikimediaJson parsed 1 extmetadata entry", 1, wikiMetas.size)
        val wCap = wikiMetas.firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] Wikimedia caption preserves sanitized Artist 'Jane & John' (got: $wCap)", wCap.contains("Jane & John"))
        check("[LEGAL-003] Wikimedia caption preserves LicenseShortName 'CC BY-SA 4.0' (got: $wCap)", wCap.contains("CC BY-SA 4.0"))
        check("[LEGAL-003] Wikimedia caption stripped HTML tags/script/BiDi/CTL (got: $wCap)",
            !wCap.contains('<') && !wCap.contains('>') && !wCap.contains("script", ignoreCase = true) &&
                !wCap.contains("alert", ignoreCase = true) && !wCap.contains('\u202E') && !wCap.contains('\u0007') && !wCap.contains('\u0085'))
        check("[LEGAL-003] Wikimedia caption length <= 120 (got ${wCap.length})", wCap.length <= 120)

        // Long 140-char filename MUST NOT truncate away CC BY-SA author + license attribution
        val longTitle = "Alpine Mountain Panorama View Across Frozen Valley Summit ".repeat(3).trim()
        val wikiLongJson = """{
          "query": {
            "pages": {
              "702": {
                "title": "File:$longTitle.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/b/b2/Long.jpg/1920px-Long.jpg",
                  "extmetadata": {
                    "Artist": {"value": "<span>A. Photographer</span>"},
                    "LicenseShortName": {"value": "CC BY-SA 4.0"}
                  }
                }]
              }
            }
          }
        }"""
        val longCap = OnlineWallpaperProvider.parseWikimediaJson(wikiLongJson).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] long Wikimedia title still preserves author + CC BY-SA 4.0 within <=120 chars (got: $longCap)",
            longCap.length <= 120 && longCap.contains("A. Photographer") && longCap.contains("CC BY-SA 4.0"))

        // 2b. Empty HTML wrapper in Artist MUST fall back to Attribution / Credit AFTER stripping HTML!
        val wikiEmptyArtistJson = """{
          "query": {
            "pages": {
              "703": {
                "title": "File:Altai Peaks.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/c/c3/Altai.jpg/1920px-Altai.jpg",
                  "extmetadata": {
                    "Artist": {"value": "<span class=\"fn\">  </span>"},
                    "Attribution": {"value": "<b>Jane Photographer</b>"},
                    "LicenseShortName": {"value": "CC BY-SA 4.0"}
                  }
                }]
              },
              "704": {
                "title": "File:Karelia Lake.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/d/d4/Karelia.jpg/1920px-Karelia.jpg",
                  "extmetadata": {
                    "Artist": {"value": "<div>\u0007 </div>"},
                    "Attribution": {"value": "<span>   </span>"},
                    "Credit": {"value": "<i>Credit Author</i>"},
                    "LicenseShortName": {"value": "CC BY 4.0"}
                  }
                }]
              },
              "705": {
                "title": "File:Historic View.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/e/e5/Historic.jpg/1920px-Historic.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Old Master"},
                    "LicenseShortName": {"value": "Public domain"}
                  }
                }]
              },
              "706": {
                "title": "File:Open Nature.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/f/f6/Open.jpg/1920px-Open.jpg",
                  "extmetadata": {
                    "Artist": {"value": "CC0 Creator"},
                    "LicenseShortName": {"value": "CC0 1.0"}
                  }
                }]
              }
            }
          }
        }"""
        val extFallbackMap = OnlineWallpaperProvider.parseWikimediaJson(wikiEmptyArtistJson).associateBy { it.dateKey }
        val cap703 = extFallbackMap["wiki_703"]?.caption.orEmpty()
        check("[LEGAL-003] empty HTML Artist falls back to Attribution (got: $cap703)",
            cap703.contains("Jane Photographer") && cap703.contains("CC BY-SA 4.0"))
        val cap704 = extFallbackMap["wiki_704"]?.caption.orEmpty()
        check("[LEGAL-003] empty HTML Artist+Attribution falls back to Credit (got: $cap704)",
            cap704.contains("Credit Author") && cap704.contains("CC BY 4.0"))
        val cap705 = extFallbackMap["wiki_705"]?.caption.orEmpty()
        check("[LEGAL-003] Public domain omits copyright symbol (got: $cap705)",
            cap705.contains("Old Master") && cap705.contains("Public domain") && !cap705.contains("©"))
        val cap706 = extFallbackMap["wiki_706"]?.caption.orEmpty()
        check("[LEGAL-003] CC0 1.0 omits copyright symbol (got: $cap706)",
            cap706.contains("CC0 Creator") && cap706.contains("CC0 1.0") && !cap706.contains("©"))

        // 2c. Long ZWJ emoji cluster truncated below cluster size MUST NOT leave stray leading "· "!
        val hugeZwj = ("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66\u200D").repeat(12) + "\uD83D\uDC66"
        val zwjJson = """{
          "query": {
            "pages": {
              "707": {
                "title": "File:$hugeZwj.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/a/a7/Zwj.jpg/1920px-Zwj.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Jane Doe"},
                    "LicenseShortName": {"value": "CC BY-SA 4.0"}
                  }
                }]
              }
            }
          }
        }"""
        val zwjCap = OnlineWallpaperProvider.parseWikimediaJson(zwjJson).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] ZWJ emoji truncation produces zero stray leading middot (got: $zwjCap)",
            zwjCap.contains("Jane Doe") && zwjCap.contains("CC BY-SA 4.0") && !zwjCap.startsWith("·") && !zwjCap.startsWith(" ·"))

        // 3. parseBingJson preserves Bing copyright credit '(© ...)' instead of stripping before ' ('
        val bingJson = """{"images":[
          {"startdate":"20261220","url":"/th?id=OHR.Baikal_1920x1080.jpg","title":"Зимний Байкал","copyright":"Озеро Байкал, Россия (© Ivan Petrov/Getty Images)"}
        ]}"""
        val bingCap = OnlineWallpaperProvider.parseBingJson(bingJson).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] parseBingJson preserves copyright credit (© Ivan Petrov/Getty Images) (got: $bingCap)",
            bingCap.contains("© Ivan Petrov/Getty Images") && bingCap.length <= 120)

        val longBingJson = """{"images":[
          {"startdate":"20261221","url":"/th?id=OHR.Long_1920x1080.jpg","title":"Очень длинное название прекрасного горного пейзажа в Сибири","copyright":"Очень длинное описание потрясающего горного пейзажа зимой на рассвете (© Author/Agency)"}
        ]}"""
        val longBingCap = OnlineWallpaperProvider.parseBingJson(longBingJson).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] long Bing caption still preserves (© Author/Agency) within <=120 chars (got: $longBingCap)",
            longBingCap.contains("© Author/Agency") && longBingCap.length <= 120)

        // 4. Live local HTTP capture verifies compliant User-Agent with repository contact URL on BOTH GET JSON & download JPEG
        val capturedUAs = CopyOnWriteArrayList<String>()
        val validJpg = makeValidJpeg(9000)
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val srvThread = Thread {
            repeat(2) { idx ->
                try {
                    srv.accept().use { sock ->
                        sock.soTimeout = 3000
                        val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        var ua = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("User-Agent:", ignoreCase = true)) ua = line.substringAfter(':').trim()
                        }
                        capturedUAs.add(ua)
                        val body = if (idx == 0) """{"ok":true}""".toByteArray(Charsets.UTF_8) else validJpg
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.write(body)
                        out.flush()
                    }
                } catch (_: Throwable) {}
            }
        }.apply { isDaemon = true; start() }
        val tmpDir = Files.createTempDirectory("cc7_legal003_").toFile()
        try {
            val port = srv.localPort
            val jsonResp = OnlineWallpaperProvider.httpGetStringFrom("http://127.0.0.1:$port/api", setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 4_000L)
            checkEq("[LEGAL-003] local GET JSON succeeded", """{"ok":true}""", jsonResp)
            val dlOk = OnlineWallpaperProvider.downloadJpegFrom("http://127.0.0.1:$port/img.jpg", File(tmpDir, "potd.jpg"), setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 4_000L)
            checkEq("[LEGAL-003] local JPEG download succeeded", true, dlOk)
            srvThread.join(3_000L)
            checkEq("[LEGAL-003] captured 2 live HTTP User-Agent headers", 2, capturedUAs.size)
            for ((idx, ua) in capturedUAs.withIndex()) {
                check("[LEGAL-003] request #$idx sends Wikimedia-compliant User-Agent with GitHub contact URL (got: $ua)",
                    ua.startsWith("AmbientHome/") && ua.contains("https://github.com/pavelcanton/ambient-home-tv"))
            }

            // [W5-8] Same-host HTTP 302 redirect MUST NOT be followed (instanceFollowRedirects=false) on both httpGetStringFrom and downloadJpegFrom
            val redirHits = AtomicInteger(0)
            val followedHits = AtomicInteger(0)
            val redirSrv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val redirPort = redirSrv.localPort
            val redirThread = Thread {
                while (!redirSrv.isClosed) {
                    try {
                        redirSrv.accept().use { sock ->
                            sock.soTimeout = 3000
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val l = reader.readLine() ?: break
                                if (l.isEmpty()) break
                            }
                            val path = reqLine.split(' ').getOrNull(1) ?: "/"
                            val out = sock.getOutputStream()
                            if (path.startsWith("/redir")) {
                                redirHits.incrementAndGet()
                                val targetPath = if (path.contains("img")) "/followed.jpg" else "/followed.json"
                                out.write(
                                    ("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$redirPort$targetPath\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                        .toByteArray(Charsets.ISO_8859_1)
                                )
                            } else {
                                followedHits.incrementAndGet()
                                val body = if (path.endsWith(".jpg")) validJpg else """{"leaked":true}""".toByteArray(Charsets.UTF_8)
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                                out.write(body)
                            }
                            out.flush()
                        }
                    } catch (_: Throwable) {
                        if (redirSrv.isClosed) break
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                val rJson = OnlineWallpaperProvider.httpGetStringFrom("http://127.0.0.1:$redirPort/redir-api", setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 4_000L)
                checkEq("[W5-8] httpGetStringFrom refuses same-host 302 redirect -> null", null, rJson)
                val rDl = OnlineWallpaperProvider.downloadJpegFrom("http://127.0.0.1:$redirPort/redir-img", File(tmpDir, "redir.jpg"), setOf("127.0.0.1"), requireHttps = false, totalTimeoutMs = 4_000L)
                checkEq("[W5-8] downloadJpegFrom refuses same-host 302 redirect -> false", false, rDl)
                checkEq("[W5-8] 302 redirect endpoint hit exactly twice", 2, redirHits.get())
                checkEq("[W5-8] redirect destination hit 0 times (instanceFollowRedirects=false)", 0, followedHits.get())
            } finally {
                try { redirSrv.close() } catch (_: Throwable) {}
                redirThread.join(1_000L)
            }
        } finally {
            try { srv.close() } catch (_: Throwable) {}
            srvThread.join(1_000L)
            tmpDir.deleteRecursively()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> dshUnsafeAlloc(cls: Class<T>): T {
        val uCls = Class.forName("sun.misc.Unsafe")
        val f = uCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val u = f.get(null)
        return uCls.getMethod("allocateInstance", Class::class.java).invoke(u, cls) as T
    }

    private fun dshFindMethod(cls: Class<*>, prefix: String, paramCount: Int): java.lang.reflect.Method? =
        cls.declaredMethods.firstOrNull {
            !it.isSynthetic && !it.name.contains("\$lambda\$") && !it.name.endsWith("\$default") &&
                (it.name == prefix || it.name.startsWith("$prefix\$")) && it.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun dshReadSource(relPath: String): String {
        val f = listOf(File(relPath), File("launcher/$relPath"), File("../$relPath")).firstOrNull { it.isFile }
            ?: error("Source file not found: $relPath")
        return f.readText(Charsets.UTF_8)
    }

    private fun testCc7Bug010UsbReadOnlyPerItemIsolationDedupAndUuidCollision() {
        // 1. UUID colliding with STRICT_PUBLIC_VOL_REGEX MUST prefix 'uuid:' and NEVER emit 'public:1234_5678'
        val colliding = AudioDeviceObserver.sanitizeUsbVolume(null, "1234_5678", "USB Drive")
        check("[BUG-010] sanitizeUsbVolume(null, '1234_5678') never misroutes as public:1234_5678",
            colliding == null || !colliding.id.startsWith("public:"), "got=$colliding")
        val fmtUuidM = dshFindMethod(AudioDeviceObserver.Companion::class.java, "formatFallbackUuidVolumeId", 1)
        check("[BUG-010] AudioDeviceObserver exposes formatFallbackUuidVolumeId(1)", fmtUuidM != null)
        if (fmtUuidM != null) {
            checkEq("[BUG-010] colliding UUID '1234_5678' gets uuid: prefix", "uuid:1234_5678", fmtUuidM.invoke(AudioDeviceObserver.Companion, "1234_5678"))
            checkEq("[BUG-010] colliding UUID '8,1' gets uuid: prefix", "uuid:8,1", fmtUuidM.invoke(AudioDeviceObserver.Companion, "8,1"))
            checkEq("[BUG-010] standard FAT UUID 'ABCD-1234' keeps public: prefix", "public:ABCD-1234", fmtUuidM.invoke(AudioDeviceObserver.Companion, "ABCD-1234"))
        }

        // 2. MEDIA_MOUNTED_READ_ONLY MUST be accepted alongside MEDIA_MOUNTED
        val stateM = dshFindMethod(AudioDeviceObserver.Companion::class.java, "isMountedExternalVolumeState", 1)
        check("[BUG-010] AudioDeviceObserver exposes isMountedExternalVolumeState(1)", stateM != null)
        if (stateM != null) {
            checkEq("[BUG-010] MEDIA_MOUNTED accepted", true, stateM.invoke(AudioDeviceObserver.Companion, android.os.Environment.MEDIA_MOUNTED))
            checkEq("[BUG-010] MEDIA_MOUNTED_READ_ONLY accepted", true, stateM.invoke(AudioDeviceObserver.Companion, android.os.Environment.MEDIA_MOUNTED_READ_ONLY))
            checkEq("[BUG-010] MEDIA_UNMOUNTED rejected", false, stateM.invoke(AudioDeviceObserver.Companion, android.os.Environment.MEDIA_UNMOUNTED))
            checkEq("[BUG-010] null state rejected", false, stateM.invoke(AudioDeviceObserver.Companion, null))
        }

        // 3. Per-item exception isolation + dedup + read-only mount via collectExternalUsbVolumes
        val collectM = dshFindMethod(AudioDeviceObserver.Companion::class.java, "collectExternalUsbVolumes", 2)
        check("[BUG-010] AudioDeviceObserver exposes collectExternalUsbVolumes(2)", collectM != null)
        if (collectM != null) {
            data class FakeVol(val removable: Boolean, val primary: Boolean, val state: String, val voldId: String?, val uuid: String?, val desc: String?, val throwOnInspect: Boolean = false)
            val vols = listOf(
                FakeVol(true, false, android.os.Environment.MEDIA_MOUNTED_READ_ONLY, "public:8,1", "ABCD-1234", "ReadOnly USB"),
                FakeVol(true, false, android.os.Environment.MEDIA_MOUNTED, "public:8,2", "EF01-2345", "Boom USB", throwOnInspect = true),
                FakeVol(true, false, android.os.Environment.MEDIA_MOUNTED, "public:8,1", "ABCD-1234", "Duplicate 8,1"),
                FakeVol(true, false, android.os.Environment.MEDIA_MOUNTED, null, "CAFE-BABE", "Healthy Drive 2"),
                FakeVol(true, false, android.os.Environment.MEDIA_MOUNTED, null, "cafe-babe", "Case Dup Drive 2"),
                FakeVol(true, true, android.os.Environment.MEDIA_MOUNTED, "public:8,9", "1111-2222", "Primary Skipped")
            )
            val extractor: (FakeVol) -> com.will.ambienthome.model.UsbVolumeInfo? = { v ->
                if (v.throwOnInspect) throw RuntimeException("simulated broken StorageVolume getter")
                if (!v.removable || v.primary) null
                else if (stateM?.invoke(AudioDeviceObserver.Companion, v.state) != true) null
                else AudioDeviceObserver.sanitizeUsbVolume(v.voldId, v.uuid, v.desc)
            }
            @Suppress("UNCHECKED_CAST")
            val res = collectM.invoke(AudioDeviceObserver.Companion, vols, extractor) as List<com.will.ambienthome.model.UsbVolumeInfo>
            checkEq("[BUG-010] read-only kept, throwing item isolated, duplicates deduped (got $res)",
                listOf("public:8,1", "public:CAFE-BABE"), res.map { it.id })
        }

        val adoSrc = dshReadSource("src/com/will/ambienthome/data/AudioDeviceObserver.kt")
        check("[BUG-010] listExternalUsbVolumes handles MEDIA_MOUNTED_READ_ONLY", adoSrc.contains("MEDIA_MOUNTED_READ_ONLY"))
    }

    private class DshFakeCtx : android.content.ContextWrapper(null) {
        var throwOnService: Boolean = false
        override fun getSystemService(name: String): Any? {
            if (throwOnService) throw RuntimeException("Simulated Binder DeadSystemException")
            return null
        }
        override fun getPackageName(): String = "com.will.ambienthome"
    }

    private fun dshAllocMediaBridge(ctx: android.content.Context, onState: (com.will.ambienthome.model.NowPlayingState?) -> Unit): MediaSessionBridge {
        val bridge = dshUnsafeAlloc(MediaSessionBridge::class.java)
        fun setF(n: String, v: Any?) {
            MediaSessionBridge::class.java.getDeclaredField(n).apply { isAccessible = true }.set(bridge, v)
        }
        setF("appContext", ctx)
        setF("mainHandler", dshUnsafeAlloc(android.os.Handler::class.java))
        setF("onStateChanged", onState)
        setF("cachedLabelPkg", "")
        setF("cachedLabelValue", "")
        return bridge
    }

    private fun testCc7Concurrency005AudioAndMediaObserverSystemServiceGuardsAndVolatile() {
        // 1. AudioDeviceObserver lifecycle fields @Volatile
        val adoCbFld = AudioDeviceObserver::class.java.getDeclaredField("callback").apply { isAccessible = true }
        val adoLastFld = AudioDeviceObserver::class.java.getDeclaredField("lastConnected").apply { isAccessible = true }
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.callback is @Volatile", true, java.lang.reflect.Modifier.isVolatile(adoCbFld.modifiers))
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.lastConnected is @Volatile", true, java.lang.reflect.Modifier.isVolatile(adoLastFld.modifiers))

        // 2. AudioDeviceObserver.start() catches throwing getSystemService & resets stale lastConnected on null AudioManager
        val throwingCtx = dshUnsafeAlloc(DshFakeCtx::class.java).apply { throwOnService = true }
        val btEvents1 = CopyOnWriteArrayList<Boolean>()
        val adoThrow = AudioDeviceObserver(throwingCtx, dshUnsafeAlloc(android.os.Handler::class.java)) { btEvents1.add(it) }
        adoLastFld.setBoolean(adoThrow, true)
        var startThrew = false
        try { adoThrow.start() } catch (_: Throwable) { startThrew = true }
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.start() never crashes on throwing getSystemService", false, startThrew)
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.start() resets stale lastConnected on throwing service", false, adoLastFld.getBoolean(adoThrow))
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.start() notifies false on throwing service", listOf(false), btEvents1.toList())

        val nullAmCtx = dshUnsafeAlloc(DshFakeCtx::class.java).apply { throwOnService = false }
        val btEvents2 = CopyOnWriteArrayList<Boolean>()
        val adoNull = AudioDeviceObserver(nullAmCtx, dshUnsafeAlloc(android.os.Handler::class.java)) { btEvents2.add(it) }
        adoLastFld.setBoolean(adoNull, true)
        adoNull.start()
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.start() resets stale lastConnected on null AudioManager", false, adoLastFld.getBoolean(adoNull))
        checkEq("[CONCURRENCY-005] AudioDeviceObserver.start() notifies onBtAudioChanged(false) on null AudioManager", listOf(false), btEvents2.toList())

        // 3. AudioDeviceObserver throwing onBtAudioChanged does NOT poison lastConnected dedup state!
        val notifyBtM = dshFindMethod(AudioDeviceObserver::class.java, "notifyBtState", 1)
        check("[CONCURRENCY-005] AudioDeviceObserver exposes notifyBtState(1)", notifyBtM != null)
        if (notifyBtM != null) {
            var shouldThrow = true
            val delivered = CopyOnWriteArrayList<Boolean>()
            val adoPoison = AudioDeviceObserver(nullAmCtx, dshUnsafeAlloc(android.os.Handler::class.java)) { v ->
                if (shouldThrow) throw IllegalStateException("UI callback boom")
                delivered.add(v)
            }
            try { notifyBtM.invoke(adoPoison, true) } catch (_: Throwable) {}
            checkEq("[CONCURRENCY-005] throwing onBtAudioChanged leaves lastConnected unpoisoned (false)", false, adoLastFld.getBoolean(adoPoison))
            shouldThrow = false
            notifyBtM.invoke(adoPoison, true)
            checkEq("[CONCURRENCY-005] retry after callback throw delivers true cleanly", listOf(true), delivered.toList())
            checkEq("[CONCURRENCY-005] lastConnected updated to true after successful callback", true, adoLastFld.getBoolean(adoPoison))
        }

        // 4. MediaSessionBridge lifecycle fields @Volatile
        for (fname in listOf("sessionListener", "activeController", "controllerCallback", "lastEmitted", "started")) {
            val fld = MediaSessionBridge::class.java.getDeclaredField(fname)
            checkEq("[CONCURRENCY-005] MediaSessionBridge.$fname is @Volatile", true, java.lang.reflect.Modifier.isVolatile(fld.modifiers))
        }

        // 5. MediaSessionBridge.emit() throwing onStateChanged MUST NOT poison lastEmitted!
        val msLastFld = MediaSessionBridge::class.java.getDeclaredField("lastEmitted").apply { isAccessible = true }
        val msEmitM = dshFindMethod(MediaSessionBridge::class.java, "emit", 1)!!
        var throwMs = true
        val msDelivered = CopyOnWriteArrayList<com.will.ambienthome.model.NowPlayingState?>()
        val msBridge = dshAllocMediaBridge(throwingCtx) { st ->
            if (throwMs) throw IllegalStateException("listener boom")
            msDelivered.add(st)
        }
        val sampleNp = com.will.ambienthome.model.NowPlayingState("com.demo", "Demo", "Track", "Artist", true)
        try { msEmitM.invoke(msBridge, sampleNp) } catch (_: Throwable) {}
        checkEq("[CONCURRENCY-005] MediaSessionBridge.emit throw does NOT poison lastEmitted", null, msLastFld.get(msBridge))
        throwMs = false
        msEmitM.invoke(msBridge, sampleNp)
        checkEq("[CONCURRENCY-005] MediaSessionBridge.emit retry delivers state after throw", listOf<com.will.ambienthome.model.NowPlayingState?>(sampleNp), msDelivered.toList())
        checkEq("[CONCURRENCY-005] MediaSessionBridge.lastEmitted updated after successful emit", sampleNp, msLastFld.get(msBridge))

        // 6. MediaSessionBridge.getSystemService(MEDIA_SESSION_SERVICE) throwing never crashes start/failover/dispatch/readNowPlaying!
        val safeMsmM = dshFindMethod(MediaSessionBridge.Companion::class.java, "safeMediaSessionManager", 1)
        check("[CONCURRENCY-005] MediaSessionBridge exposes safeMediaSessionManager(1)", safeMsmM != null)
        if (safeMsmM != null) {
            checkEq("[CONCURRENCY-005] safeMediaSessionManager swallows Binder exception -> null", null, safeMsmM.invoke(MediaSessionBridge.Companion, throwingCtx))
        }
        var dispatchThrew = false
        try { MediaSessionBridge.dispatchMediaAction(throwingCtx, "media_pause") } catch (_: Throwable) { dispatchThrew = true }
        checkEq("[CONCURRENCY-005] dispatchMediaAction never throws on throwing getSystemService", false, dispatchThrew)
        var readNpThrew = false
        try { MediaSessionBridge.readNowPlaying(throwingCtx) } catch (_: Throwable) { readNpThrew = true }
        checkEq("[CONCURRENCY-005] readNowPlaying never throws on throwing getSystemService", false, readNpThrew)

        // 7. Register-after-publish ordering checks (prevent dropping synchronous callbacks)
        val adoSrc = dshReadSource("src/com/will/ambienthome/data/AudioDeviceObserver.kt")
        val adoRegBlock = adoSrc.substringAfter("register = {").substringBefore("unregister = {")
        check("[CONCURRENCY-005] AudioDeviceObserver publishes callback BEFORE registerAudioDeviceCallback",
            adoRegBlock.indexOf("callback = cb") in 0 until adoRegBlock.indexOf("registerAudioDeviceCallback"))

        val msSrc = dshReadSource("src/com/will/ambienthome/data/MediaSessionBridge.kt")
        val msStartBlock = msSrc.substringAfter("fun start()").substringBefore("fun stop()")
        check("[CONCURRENCY-005] MediaSessionBridge publishes sessionListener & started BEFORE addOnActiveSessionsChangedListener",
            msStartBlock.indexOf("sessionListener = listener") in 0 until msStartBlock.indexOf("addOnActiveSessionsChangedListener") &&
                msStartBlock.indexOf("started = true") in 0 until msStartBlock.indexOf("addOnActiveSessionsChangedListener"))
    }

    private fun testCc7Sec009AudioDeviceObserverStrictVolumeIdAllowlist() {
        val bypassTokens = listOf(
            "public:12345678901_12345678901",
            "public:8_1_2",
            "public:____",
            "public:-force",
            "public:---",
            "public:.",
            "public:emulated_0",
            "public:private_1",
            "uuid:-rf",
            "uuid:.",
            "uuid:emulated_0",
            "public:-h",
            "uuid:-help",
            "public:stub_0",
            "uuid:private_1",
            "public:disk-0",
            "public:asec",
            "uuid:obb",
            "public:a-",
            "uuid:1234_5678"
        )
        for (tok in bypassTokens) {
            checkEq("[SEC-009] AudioDeviceObserver rejects bypass token '$tok'", false, AudioDeviceObserver.isValidExternalVolumeId(tok))
            checkEq("[SEC-009] RootBridgeClient parity rejects '$tok'", false, RootBridgeClient.isValidVolumeId(tok))
        }
        val validTokens = listOf(
            "public:8,1", "public:8_1", "public:179_1", "public:1234567890,1234567890",
            "public:ABCD-1234", "uuid:ABCD-1234", "public:A", "uuid:A",
            "ABCD-1234", "0123456789ABCDEF", "12345678-1234-1234-1234-123456789abc"
        )
        for (tok in validTokens) {
            checkEq("[SEC-009] AudioDeviceObserver accepts valid token '$tok'", true, AudioDeviceObserver.isValidExternalVolumeId(tok))
            checkEq("[SEC-009] RootBridgeClient parity accepts '$tok'", true, RootBridgeClient.isValidVolumeId(tok))
        }
    }

    private fun testCc7Bug011MediaSessionKeepAttachedAndNextCandidateFailover() {
        // 1. Preserve callback attachment for sessions still present in controllers under FAILOVER_OR_HIDE_KEEP_ATTACHED
        val keepM = dshFindMethod(MediaSessionBridge.Companion::class.java, "shouldKeepAttachedWhenUnranked", 5)
        check("[BUG-011] MediaSessionBridge exposes shouldKeepAttachedWhenUnranked(5)", keepM != null)
        if (keepM != null) {
            checkEq("[BUG-011] keeps active STATE_STOPPED session when still in controllers", true,
                keepM.invoke(MediaSessionBridge.Companion, true, true, PlaybackState.STATE_STOPPED, "com.spotify.tv", "Song"))
            checkEq("[BUG-011] keeps active blank-title STATE_PAUSED session when still in controllers", true,
                keepM.invoke(MediaSessionBridge.Companion, true, true, PlaybackState.STATE_PAUSED, "com.spotify.tv", ""))
            checkEq("[BUG-011] detaches STATE_STOPPED session when removed from controllers", false,
                keepM.invoke(MediaSessionBridge.Companion, true, false, PlaybackState.STATE_STOPPED, "com.spotify.tv", "Song"))
            checkEq("[BUG-011] detaches STATE_ERROR session even if still in controllers", false,
                keepM.invoke(MediaSessionBridge.Companion, true, true, PlaybackState.STATE_ERROR, "com.spotify.tv", "Song"))
            checkEq("[BUG-011] detaches null-state session even if still in controllers", false,
                keepM.invoke(MediaSessionBridge.Companion, true, true, null, "com.spotify.tv", "Song"))
        }

        // 2. Trying next ranked candidate when refreshFromController immediately detaches bound!
        val bindRefreshM = dshFindMethod(MediaSessionBridge.Companion::class.java, "bindFirstActiveCandidate", 3)
        check("[BUG-011] MediaSessionBridge exposes bindFirstActiveCandidate(3)", bindRefreshM != null)
        if (bindRefreshM != null) {
            val tried = CopyOnWriteArrayList<String>()
            val winner = bindRefreshM.invoke(
                MediaSessionBridge.Companion,
                listOf("dead_cand_0", "healthy_cand_1"),
                { cand: String -> tried.add("bind:$cand"); true },
                { cand: String ->
                    tried.add("refresh:$cand")
                    if (cand == "dead_cand_0") MediaSessionBridge.RefreshAction.DETACH_AND_FAILOVER
                    else MediaSessionBridge.RefreshAction.EMIT_STATE
                }
            )
            checkEq("[BUG-011] immediate detach on cand_0 fails over to cand_1", "healthy_cand_1", winner)
            checkEq("[BUG-011] tried cand_0 then cand_1 in order",
                listOf("bind:dead_cand_0", "refresh:dead_cand_0", "bind:healthy_cand_1", "refresh:healthy_cand_1"), tried.toList())
        }
    }

    private fun testCc7Bug012MediaPauseNullErrorStoppedHiddenNeverNoop() {
        // 1. decideTransportOp NEVER returns "noop" for media_pause when state is null, STATE_ERROR, STATE_STOPPED, STATE_NONE!
        checkEq("[BUG-012] decideTransportOp(media_pause, null) != noop (returns '' for global key fallback)", "",
            MediaSessionBridge.decideTransportOp("media_pause", null))
        checkEq("[BUG-012] decideTransportOp(media_pause, STATE_ERROR) != noop (returns '' for global key fallback)", "",
            MediaSessionBridge.decideTransportOp("media_pause", PlaybackState.STATE_ERROR))
        checkEq("[BUG-012] decideTransportOp(media_pause, STATE_STOPPED) == pause (attempts transport pause)", "pause",
            MediaSessionBridge.decideTransportOp("media_pause", PlaybackState.STATE_STOPPED))
        checkEq("[BUG-012] decideTransportOp(media_pause, STATE_NONE) == pause (attempts transport pause)", "pause",
            MediaSessionBridge.decideTransportOp("media_pause", PlaybackState.STATE_NONE))
        checkEq("[BUG-012] decideTransportOp(media_pause, STATE_PAUSED) stays idempotent noop", "noop",
            MediaSessionBridge.decideTransportOp("media_pause", PlaybackState.STATE_PAUSED))

        // 2. routeMediaAction on null/ERROR falls back to KEYCODE_MEDIA_PAUSE (127); on STOPPED/NONE calls transport pause (or fallback on failure)
        for ((label, st) in listOf("null" to null, "STATE_ERROR" to PlaybackState.STATE_ERROR)) {
            val ops = ArrayList<String>(); val keys = ArrayList<Int>()
            val ok = MediaSessionBridge.routeMediaAction("media_pause", st, true, { ops.add(it); true }, { keys.add(it); true })
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) succeeds via fallback key", true, ok)
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) skips dead transport", emptyList<String>(), ops)
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) sends KEYCODE_MEDIA_PAUSE", listOf(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE), keys)
        }
        for ((label, st) in listOf("STATE_STOPPED" to PlaybackState.STATE_STOPPED, "STATE_NONE" to PlaybackState.STATE_NONE)) {
            val ops = ArrayList<String>(); val keys = ArrayList<Int>()
            val ok = MediaSessionBridge.routeMediaAction("media_pause", st, true, { ops.add(it); true }, { keys.add(it); true })
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) executes transport pause (never 0-action noop)", listOf("pause"), ops)
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) ok", true, ok)

            val keysFb = ArrayList<Int>()
            val okFb = MediaSessionBridge.routeMediaAction("media_pause", st, true, { false }, { keysFb.add(it); true })
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) failing transport falls back to KEYCODE_MEDIA_PAUSE",
                listOf(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE), keysFb)
            checkEq("[BUG-012] routeMediaAction(media_pause, $label) fallback ok", true, okFb)
        }

        // 3. Dead activeController (null playbackState) detached on pause()!
        val ctx = dshUnsafeAlloc(DshFakeCtx::class.java).apply { throwOnService = false }
        val bridge = dshAllocMediaBridge(ctx) {}
        val activeFld = MediaSessionBridge::class.java.getDeclaredField("activeController").apply { isAccessible = true }
        activeFld.set(bridge, dshUnsafeAlloc(android.media.session.MediaController::class.java))
        bridge.pause()
        checkEq("[BUG-012] pause() detaches dead activeController with null playbackState", null, activeFld.get(bridge))
    }

    private fun testCc7Bug013SsotDispatchMediaActionSanitizedSnapshotAndFailover() {
        // 1. rankCandidateIndices sanitizes BOTH packageName AND title (rejects BiDi/control-only pkg and title!)
        val ranked = MediaSessionBridge.rankCandidateIndices(
            states = listOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_PAUSED),
            titles = listOf("Valid Title", "\u202E \u0000 ", "Real Song"),
            packages = listOf("\u202E \u0000 ", "com.bidi.title", "com.real.player"),
            excludeIdx = -1
        )
        checkEq("[BUG-013] rankCandidateIndices rejects BiDi-only pkg (0) and BiDi-only paused title (1), selects (2)",
            listOf(2), ranked)

        // 2. selectNowPlayingFromSnapshots sanitizes packageName against control/BiDi/oversized leaks
        val dirtyPkg = "\u202Ecom.evil." + "a".repeat(280) + "\u0000"
        val np = MediaSessionBridge.selectNowPlayingFromSnapshots(
            listOf(MediaSessionBridge.SessionSnapshot(dirtyPkg, PlaybackState.STATE_PLAYING, "Track", "Artist", null))
        ) { it }
        check("[BUG-013] selectNowPlayingFromSnapshots sanitizes packageName (no control/BiDi, len <= 256, got=${np?.packageName})",
            np != null && np.packageName.length <= 256 && !np.packageName.contains('\u202E') && !np.packageName.contains('\u0000'))

        // 3. dispatchRankedMediaAction iterates ranked candidates on transport failure before global key fallback!
        val dispM = dshFindMethod(MediaSessionBridge.Companion::class.java, "dispatchRankedMediaAction", 5)
        check("[BUG-013] MediaSessionBridge exposes dispatchRankedMediaAction(5)", dispM != null)
        if (dispM != null) {
            val snaps = listOf(
                MediaSessionBridge.SessionSnapshot("com.paused.app", PlaybackState.STATE_PAUSED, "Paused Track", null, null),
                MediaSessionBridge.SessionSnapshot("com.playing.dead", PlaybackState.STATE_PLAYING, "Live 1", null, null),
                MediaSessionBridge.SessionSnapshot("com.playing.ok", PlaybackState.STATE_PLAYING, "Live 2", null, null)
            )
            val attempted = ArrayList<String>()
            val fbKeys = ArrayList<Int>()
            val ok = dispM.invoke(
                MediaSessionBridge.Companion,
                "media_pause",
                listOf("c0", "c1", "c2"),
                snaps,
                { cand: String, op: String -> attempted.add("$cand:$op"); cand == "c2" },
                { k: Int -> fbKeys.add(k); true }
            ) as Boolean
            checkEq("[BUG-013] dispatchRankedMediaAction failed over from c1 to c2", true, ok)
            checkEq("[BUG-013] tried ranked playing c1 then c2 (0 fallback keys)", listOf("c1:pause", "c2:pause"), attempted)
            checkEq("[BUG-013] 0 fallback keys when failover candidate succeeded", emptyList<Int>(), fbKeys)

            // When all ranked candidates fail -> falls back to global key
            val fbKeys2 = ArrayList<Int>()
            val ok2 = dispM.invoke(
                MediaSessionBridge.Companion,
                "media_next",
                listOf("c0", "c1", "c2"),
                snaps,
                { _: String, _: String -> false },
                { k: Int -> fbKeys2.add(k); true }
            ) as Boolean
            checkEq("[BUG-013] falls back to global key when all ranked candidates fail", true, ok2)
            checkEq("[BUG-013] global fallback sent KEYCODE_MEDIA_NEXT", listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT), fbKeys2)
        }

        // 4. Both SleepTimerController AND LanWebRemoteBackend wire through SSOT MediaSessionBridge.dispatchMediaAction!
        val sleepSrc = dshReadSource("src/com/will/ambienthome/data/SleepTimerController.kt")
        val backendSrc = dshReadSource("src/com/will/ambienthome/LanWebRemoteBackend.kt")
        check("[BUG-013] SleepTimerController routes sleep-pause via MediaSessionBridge.dispatchMediaAction",
            sleepSrc.contains("MediaSessionBridge.dispatchMediaAction(") && !sleepSrc.contains("KEYCODE_MEDIA_PAUSE"))
        check("[BUG-013] LanWebRemoteBackend routes media_* via MediaSessionBridge.dispatchMediaAction (no duplicate dispatchViaMediaController)",
            backendSrc.contains("MediaSessionBridge.dispatchMediaAction(") && !backendSrc.contains("fun dispatchViaMediaController("))
    }

    private fun testCc7Bug015SystemStatusVpnFallbackRetainsWifiCaps() {
        val fbIdxM = dshFindMethod(SystemStatusHelper::class.java, "selectVpnFallbackNetworkIndex", 1)
        check("[BUG-015] SystemStatusHelper exposes selectVpnFallbackNetworkIndex(1)", fbIdxM != null)
        if (fbIdxM != null) {
            val cands = listOf(
                SystemStatusHelper.NetworkCandidate(isActive = false, hasWifi = false, hasEthernet = false, isVpn = false, hasNotVpn = true),
                SystemStatusHelper.NetworkCandidate(isActive = true, hasWifi = true, hasEthernet = false, isVpn = true, hasNotVpn = false, interfaceName = "tun0")
            )
            checkEq("[BUG-015] selectVpnFallbackNetworkIndex locates active VPN-over-Wi-Fi index 1", 1, fbIdxM.invoke(SystemStatusHelper, cands))
        }
        val src = dshReadSource("src/com/will/ambienthome/data/SystemStatusHelper.kt")
        val readBody = src.substringAfter("fun readSystemStatus(").substringBefore("internal fun resolveSystemStatusFromSnapshots(")
        check("[BUG-015] readSystemStatus tracks fallbackIdx and passes effective index to capsByIdx.getOrNull",
            readBody.contains("fallbackIdx") && !readBody.contains("readWifiMeta(ctx, capsByIdx.getOrNull(chosenIdx))"))
    }

    private fun testCc7Proto003TorrServeNullCacheWrapHostLfAndUptimeStrict() {
        val origClock = SystemStatusHelper.elapsedClockMs
        try {
            // 1. Do NOT cache null probe results!
            SystemStatusHelper.clearTorrServeCacheForTest()
            var nowMs = 50_000L
            SystemStatusHelper.elapsedClockMs = { nowMs }
            var calls = 0
            val r1 = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { calls++; null }
            val r2 = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { calls++; true }
            checkEq("[PROTO-003] first null probe returned null", null, r1)
            checkEq("[PROTO-003] second probe after null re-probed (null not cached)", true, r2)
            checkEq("[PROTO-003] null probe was not cached (calls==2)", 2, calls)

            // 2. Guard cache TTL against signed wrap & negative elapsed deltas!
            SystemStatusHelper.clearTorrServeCacheForTest()
            nowMs = Long.MAX_VALUE - 5L
            var wrapCalls = 0
            checkEq("[PROTO-003] prime cache near Long.MAX_VALUE", true,
                SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { wrapCalls++; true })
            nowMs = Long.MIN_VALUE + 10L // wraps around signed 64-bit!
            checkEq("[PROTO-003] clock wrap MUST NOT false-hit cache", false,
                SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { wrapCalls++; false })
            checkEq("[PROTO-003] clock wrap triggered fresh probe (wrapCalls==2)", 2, wrapCalls)

            SystemStatusHelper.clearTorrServeCacheForTest()
            nowMs = 100_000L
            var backCalls = 0
            checkEq("[PROTO-003] prime cache at 100s", true,
                SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { backCalls++; true })
            nowMs = 99_999L
            checkEq("[PROTO-003] negative delta MUST NOT false-hit cache", false,
                SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { backCalls++; false })
            checkEq("[PROTO-003] negative delta triggered fresh probe (backCalls==2)", 2, backCalls)

            // 3. Host header includes explicit port when port != 80, omits when port == 80, and brackets ::1
            val hostFmtM = dshFindMethod(SystemStatusHelper::class.java, "formatProbeHostHeader", 2)
            check("[PROTO-003] SystemStatusHelper exposes formatProbeHostHeader(2)", hostFmtM != null)
            if (hostFmtM != null) {
                checkEq("[PROTO-003] Host 127.0.0.1:8090", "127.0.0.1:8090", hostFmtM.invoke(SystemStatusHelper, "127.0.0.1", 8090))
                checkEq("[PROTO-003] Host 127.0.0.1 port 80 omits :80", "127.0.0.1", hostFmtM.invoke(SystemStatusHelper, "127.0.0.1", 80))
                checkEq("[PROTO-003] Host [::1]:8090", "[::1]:8090", hostFmtM.invoke(SystemStatusHelper, "::1", 8090))
                checkEq("[PROTO-003] Host [::1] port 80", "[::1]", hostFmtM.invoke(SystemStatusHelper, "::1", 80))
            }

            // Live loopback probe: verify exact wire Host header AND LF-terminated status line requirement!
            val capturedReq = AtomicReference<String>("")
            ServerSocket(0, 5, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { ss ->
                val port = ss.localPort
                val t = Thread {
                    try {
                        // Connection 1: valid CRLF status line -> captures Host header
                        ss.accept().use { s ->
                            s.soTimeout = 1000
                            val buf = ByteArray(512)
                            val n = s.getInputStream().read(buf)
                            if (n > 0) capturedReq.set(String(buf, 0, n, Charsets.ISO_8859_1))
                            s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                        }
                        // Connection 2: truncated EOF without LF -> MUST be rejected (false)!
                        ss.accept().use { s ->
                            s.soTimeout = 1000
                            try { s.getInputStream().read(ByteArray(512)) } catch (_: Throwable) {}
                            s.getOutputStream().write("HTTP/1.1 200 OK".toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                        }
                        // Connection 3: >256 bytes without LF -> MUST be rejected (false)!
                        ss.accept().use { s ->
                            s.soTimeout = 1000
                            try { s.getInputStream().read(ByteArray(512)) } catch (_: Throwable) {}
                            s.getOutputStream().write(("HTTP/1.1 200 " + "A".repeat(300)).toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                        }
                    } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }

                checkEq("[PROTO-003] valid CRLF HTTP 200 accepted", true, SystemStatusHelper.probeTorrServeUp("127.0.0.1", port, 500))
                check("[PROTO-003] request sends explicit Host: 127.0.0.1:$port (got: ${capturedReq.get().replace("\r\n", "\\r\\n")})",
                    capturedReq.get().contains("Host: 127.0.0.1:$port\r\n"))
                checkEq("[PROTO-003] truncated non-LF EOF rejected", false, SystemStatusHelper.probeTorrServeUp("127.0.0.1", port, 500))
                checkEq("[PROTO-003] >256B line without LF rejected", false, SystemStatusHelper.probeTorrServeUp("127.0.0.1", port, 500))
                t.join(1_500L)
            }

            // 4. parseUptimeSec strictly validates fractional digits!
            for (bad in listOf("123.garbage", "123.4.5", "123.", "999...garbage", ".5", "123.4a", "-5.0")) {
                checkEq("[PROTO-003] parseUptimeSec rejects malformed '$bad'", 0L, SystemStatusHelper.parseUptimeSec(bad))
            }
            checkEq("[PROTO-003] parseUptimeSec accepts valid fractional '123.45 67.89'", 123L, SystemStatusHelper.parseUptimeSec("123.45 67.89"))
            checkEq("[PROTO-003] parseUptimeSec accepts valid integer '456 789'", 456L, SystemStatusHelper.parseUptimeSec("456 789"))

            // 5. No raw DNS InetSocketAddress(host, port) in probeTorrServeUp
            val src = dshReadSource("src/com/will/ambienthome/data/SystemStatusHelper.kt")
            val probeBody = src.substringAfter("fun probeTorrServeUp(").substringBefore("private fun remainingDeadlineMs(")
            check("[PROTO-003] probeTorrServeUp avoids DNS lookup via InetAddress numeric/loopback",
                !probeBody.contains("InetSocketAddress(host,") && probeBody.contains("getLoopbackAddress"))
        } finally {
            SystemStatusHelper.elapsedClockMs = origClock
            SystemStatusHelper.clearTorrServeCacheForTest()
        }
    }

    private class DshMemPrefs : android.content.SharedPreferences {
        private val map = java.util.concurrent.ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, def: String?): String? = map[k] as? String ?: def
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(k: String?, def: MutableSet<String>?): MutableSet<String>? = (map[k] as? Set<String>)?.toMutableSet() ?: def
        override fun getInt(k: String?, def: Int): Int = (map[k] as? Int) ?: def
        override fun getLong(k: String?, def: Long): Long = (map[k] as? Long) ?: def
        override fun getFloat(k: String?, def: Float): Float = (map[k] as? Float) ?: def
        override fun getBoolean(k: String?, def: Boolean): Boolean = (map[k] as? Boolean) ?: def
        override fun contains(k: String?): Boolean = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
            private val up = LinkedHashMap<String, Any?>()
            private val rm = HashSet<String>()
            private var clr = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) { rm.remove(k); up[k] = v } }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) { rm.remove(k); up[k] = v?.toSet() } }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) { rm.remove(k); up[k] = v } }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) { rm.remove(k); up[k] = v } }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) { rm.remove(k); up[k] = v } }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) { rm.remove(k); up[k] = v } }
            override fun remove(k: String?) = apply { if (k != null) { up.remove(k); rm.add(k) } }
            override fun clear() = apply { clr = true; up.clear(); rm.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clr) map.clear()
                for (r in rm) map.remove(r)
                for ((k, v) in up) if (v == null) map.remove(k) else map[k] = v
            }
        }
    }

    private class DshSleepCtx : android.content.ContextWrapper(null) {
        private var dir: File? = null
        private var sp: android.content.SharedPreferences = DshMemPrefs()
        var startedIntent: android.content.Intent? = null
        var throwOnStart: Boolean = false
        fun init(d: File, prefs: android.content.SharedPreferences = DshMemPrefs()): DshSleepCtx { dir = d; sp = prefs; return this }
        override fun getFilesDir(): File = dir!!
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getApplicationContext(): android.content.Context = this
        override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = sp
        override fun getSystemService(name: String): Any? = null
        override fun startActivity(intent: android.content.Intent?) {
            startedIntent = intent
            if (throwOnStart) throw android.content.ActivityNotFoundException("No TV exact alarm settings")
        }
    }

    private fun testCc7Bug014ExactAlarmRevokeRescheduleTickAndNotify() {
        // 1. Pure handleExactAlarmPermissionChanged MUST reschedule future armed timer on REVOKE (exactGranted=false) too!
        val handlePermM = dshFindMethod(SleepTimerController::class.java, "handleExactAlarmPermissionChanged", 6)
        check("[BUG-014] SleepTimerController exposes handleExactAlarmPermissionChanged(6)", handlePermM != null)
        if (handlePermM != null) {
            var resched: Pair<Long, Long>? = null
            val revokedRes = handlePermM.invoke(
                SleepTimerController, false, 700_000L to 9L, 100_000L,
                { dl: Long, g: Long -> resched = dl to g }, { _: Long -> Unit }, { Unit }
            )
            checkEq("[BUG-014] exactGranted=false (revoked) reschedules future armed timer via inexact fallback", true, revokedRes)
            checkEq("[BUG-014] exactGranted=false passes exact deadline & gen to scheduleFn", 700_000L to 9L, resched)

            // Verify granted=true still reschedules, overdue triggers onOverdue, expired triggers onExpired
            resched = null
            val grantedRes = handlePermM.invoke(
                SleepTimerController, true, 700_000L to 9L, 100_000L,
                { dl: Long, g: Long -> resched = dl to g }, { _: Long -> Unit }, { Unit }
            )
            checkEq("[BUG-014] exactGranted=true still reschedules future armed timer", true, grantedRes)
            checkEq("[BUG-014] exactGranted=true passes deadline & gen", 700_000L to 9L, resched)

            var overdueGen = -1L
            handlePermM.invoke(SleepTimerController, false, 100_000L to 5L, 120_000L, { _: Long, _: Long -> Unit }, { g: Long -> overdueGen = g }, { Unit })
            checkEq("[BUG-014] revoked overdue-within-grace invokes onOverdue(5)", 5L, overdueGen)

            var expiredHits = 0
            handlePermM.invoke(SleepTimerController, false, 100_000L to 6L, 500_000L, { _: Long, _: Long -> Unit }, { _: Long -> Unit }, { expiredHits++ })
            checkEq("[BUG-014] revoked expired past grace invokes onExpired", 1, expiredHits)
        }

        // 2. API 26-30 settings guard: supportsExactAlarmSettings(sdkInt) returns false on API 26..30, true on API 31+
        val supportsM = dshFindMethod(SleepTimerController::class.java, "supportsExactAlarmSettings", 1)
        check("[BUG-014][LEGAL-002] SleepTimerController exposes supportsExactAlarmSettings(sdkInt)", supportsM != null)
        if (supportsM != null) {
            for (sdk in intArrayOf(26, 28, 29, 30)) {
                checkEq("[LEGAL-002] API $sdk does not support ACTION_REQUEST_SCHEDULE_EXACT_ALARM", false, supportsM.invoke(SleepTimerController, sdk))
            }
            for (sdk in intArrayOf(31, 33, 34, 35)) {
                checkEq("[LEGAL-002] API $sdk supports ACTION_REQUEST_SCHEDULE_EXACT_ALARM", true, supportsM.invoke(SleepTimerController, sdk))
            }
        }

        // 3. End-to-end onExactAlarmPermissionChangedWithFinisher when SCHEDULE_EXACT_ALARM is REVOKED:
        //    (a) rehydrates/preserves armed timer & reschedules OS alarm via inexact setAndAllowWhileIdle path,
        //    (b) restarts tickTask on Main when stateListener is attached,
        //    (c) notifies attached exact-alarm permission listener with exact=false!
        val setPermListenerM = dshFindMethod(SleepTimerController::class.java, "setExactAlarmPermissionListener", 1)
        val exactHookField = try { SleepTimerController::class.java.getDeclaredField("exactAlarmCheckHook").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
        check("[BUG-014][LEGAL-002] SleepTimerController exposes setExactAlarmPermissionListener & exactAlarmCheckHook",
            setPermListenerM != null && exactHookField != null)

        val tmpDir = Files.createTempDirectory("cc7_bug014_").toFile()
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
            val sp = DshMemPrefs()
            val ctx = dshUnsafeAlloc(DshSleepCtx::class.java).init(tmpDir, sp)
            val nowMs = 200_000L
            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-bug014" }
            SleepTimerController.ioDispatcher = { r -> r() }
            SleepTimerController.postHook = { r -> r.run(); true }
            SleepTimerController.postDelayedHook = { _, _ -> true }
            SleepTimerController.removeCallbackHook = { }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.cancel(ctx)

            val scheduledAlarms = CopyOnWriteArrayList<Pair<Long, Long>>()
            val delayedTicks = AtomicInteger(0)
            val emittedStates = CopyOnWriteArrayList<com.will.ambienthome.model.SleepTimerState>()
            val permUpdates = CopyOnWriteArrayList<Boolean>()

            SleepTimerController.alarmSchedulerHook = { _, dl, gen -> scheduledAlarms.add(dl to gen) }
            SleepTimerController.postDelayedHook = { _, _ -> delayedTicks.incrementAndGet(); true }

            // Attach UI stateListener BEFORE revoking permission, and persist a future armed timer (rehydrate path)
            SleepTimerController.attachListeners(onState = { emittedStates.add(it) }, onBlackout = { })
            setPermListenerM?.invoke(SleepTimerController, { g: Boolean -> permUpdates.add(g); Unit })
            exactHookField?.set(SleepTimerController, { _: android.content.Context -> false })

            // Simulate process/timer rehydrate on revoke (no in-memory timer yet, persisted deadline at +10 min)
            SleepTimerController.persistDeadline(sp, nowMs + 600_000L, "boot-bug014", 7L)
            scheduledAlarms.clear(); delayedTicks.set(0); emittedStates.clear(); permUpdates.clear()

            var finCalled = 0
            SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { finCalled++ }

            checkEq("[BUG-014] onExactAlarmPermissionChanged(revoked) finishes PendingResult once", 1, finCalled)
            checkEq("[BUG-014] onExactAlarmPermissionChanged(revoked) reschedules future timer (never orphans)", 1, scheduledAlarms.size)
            checkEq("[BUG-014] rescheduled deadline preserved at +10 min", nowMs + 600_000L, scheduledAlarms.firstOrNull()?.first)
            check("[BUG-014] onExactAlarmPermissionChanged(revoked) restarts tickTask when attached (delayedTicks=${delayedTicks.get()}, emitted=${emittedStates.size})",
                delayedTicks.get() >= 1 && emittedStates.any { it.active && it.remainingSec == 600 })
            checkEq("[BUG-014][LEGAL-002] exact-alarm permission listener notified with false on revoke", listOf(false), permUpdates.toList())

            // Verify live-armed timer (already in memory) ALSO reschedules & restarts tickTask on revoke!
            scheduledAlarms.clear(); delayedTicks.set(0); emittedStates.clear(); permUpdates.clear()
            SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { }
            checkEq("[BUG-014] already-armed timer reschedules via inexact fallback on revoke", 1, scheduledAlarms.size)
            check("[BUG-014] already-armed timer restarts tickTask when attached", delayedTicks.get() >= 1 && emittedStates.any { it.active })
            checkEq("[BUG-014] permission listener receives false", listOf(false), permUpdates.toList())

            // Verify shouldUseExactAlarm(34) { false } routes to inexact setAndAllowWhileIdle in scheduleAlarm
            val sleepSrc = dshReadSource("src/com/will/ambienthome/data/SleepTimerController.kt")
            val schedBody = sleepSrc.substringAfter("private fun scheduleAlarm(").substringBefore("private fun cancelAlarm(")
            check("[BUG-014] scheduleAlarm falls back to setAndAllowWhileIdle when exact denied",
                schedBody.contains("shouldUseExactAlarm(") && schedBody.contains("setAndAllowWhileIdle("))
            checkEq("[BUG-014] Android 14 (API 34) revoked routes to inexact alarm (shouldUseExactAlarm=false)",
                false, SleepTimerController.shouldUseExactAlarm(34) { false })

            // openExactAlarmSettings on throwing TV Settings returns false without crashing
            ctx.throwOnStart = true
            checkEq("[LEGAL-002] openExactAlarmSettings returns false gracefully on ActivityNotFoundException",
                false, SleepTimerController.openExactAlarmSettings(ctx))
        } finally {
            try { setPermListenerM?.invoke(SleepTimerController, null) } catch (_: Throwable) {}
            try { exactHookField?.set(SleepTimerController, null) } catch (_: Throwable) {}
            SleepTimerController.detachListeners()
            SleepTimerController.cancel(dshUnsafeAlloc(DshSleepCtx::class.java).init(tmpDir, DshMemPrefs()))
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7P42Bug013WeatherSlowRtcMonotonicPastMidpoint() {
        val origTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            WeatherTimeCodec.clearMetaCacheForTest()
            val json = """
            {
              "timezone": "UTC",
              "utc_offset_seconds": 0,
              "current": {"time": "2026-12-27T00:15", "temperature_2m": -4.0, "weather_code": 0},
              "hourly": {
                "time": ["2026-12-27T00:00", "2026-12-27T03:00", "2026-12-27T06:00", "2026-12-27T09:00"],
                "temperature_2m": [-4.0, -5.0, -6.0, -7.0],
                "weather_code": [0, 0, 0, 0]
              },
              "daily": {
                "time": ["2026-12-26", "2026-12-27", "2026-12-28"],
                "temperature_2m_min": [-10.0, -11.0, -12.0],
                "temperature_2m_max": [-2.0, -3.0, -4.0],
                "weather_code": [0, 0, 0]
              }
            }
            """.trimIndent()
            val baseMs = Instant.parse("2026-12-27T00:15:00Z").toEpochMilli()
            val fetchedSlowRtc = baseMs - 3L * 3_600_000L // 2026-12-26T21:15Z (3h behind across midnight!)
            val snap = WeatherClient.parseForecastJson(json, "UTC City", fetchedSlowRtc)!!

            // At +89m, +90m (exact midpoint!), and +120m (past midpoint, raw RTC = 2026-12-26T23:15Z < baseMs!),
            // day labels MUST NEVER regress back to 2026-12-26 (yesterday)!
            val s89 = WeatherTimeCodec.resolveDynamicSnapshot(snap, fetchedSlowRtc + 89L * 60_000L)
            val s90 = WeatherTimeCodec.resolveDynamicSnapshot(snap, fetchedSlowRtc + 90L * 60_000L)
            val s120 = WeatherTimeCodec.resolveDynamicSnapshot(snap, fetchedSlowRtc + 120L * 60_000L)
            checkEq("[BUG-013] +89m excludes yesterday 2026-12-26 (daily.size == 2)", 2, s89.daily.size)
            checkEq("[BUG-013] +90m midpoint does NOT regress to yesterday (daily.size == 2)", 2, s90.daily.size)
            checkEq("[BUG-013] +120m past midpoint does NOT regress to yesterday (daily.size == 2)", 2, s120.daily.size)
            checkEq("[BUG-013] +120m hourly advances to 03:00 (>= base + 2h)", "03:00", s120.hourly.firstOrNull()?.hourLabel)

            // Once NTP jumps clock forward to real 2026-12-27T03:30Z (>= baseMs), raw nowEpochMs is adopted!
            val sNtp = WeatherTimeCodec.resolveDynamicSnapshot(snap, Instant.parse("2026-12-27T03:30:00Z").toEpochMilli())
            checkEq("[BUG-013] post-NTP jump adopts real 03:30Z (hourly starts at 03:00)", "03:00", sNtp.hourly.firstOrNull()?.hourLabel)
        } finally {
            WeatherTimeCodec.clearMetaCacheForTest()
            TimeZone.setDefault(origTz)
        }
    }

    private fun testCc7P42Math001WeatherLaggingSkewMonotonicOracle() {
        WeatherTimeCodec.clearMetaCacheForTest()
        try {
            val effM = WeatherTimeCodec::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("resolveEffectiveNowMs") && it.parameterCount == 3
            }?.apply { isAccessible = true }
            check("[MATH-001] WeatherTimeCodec exposes resolveEffectiveNowMs(meta, fetchedAtMs, nowEpochMs)", effM != null)
            if (effM == null) return

            val baseMs = Instant.parse("2026-12-27T01:00:00Z").toEpochMilli()
            val fetchedLag3h = baseMs - 3L * 3_600_000L
            val json = """
            {
              "timezone": "UTC",
              "utc_offset_seconds": 0,
              "current": {"time": "2026-12-27T01:00", "temperature_2m": 1.0, "weather_code": 0}
            }
            """.trimIndent()
            val snap = WeatherClient.parseForecastJson(json, "Test", fetchedLag3h)!!
            val metaM = WeatherTimeCodec::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("lookupMeta") && it.parameterCount == 1
            }?.apply { isAccessible = true }
            val meta = metaM?.invoke(WeatherTimeCodec, snap)
            check("[MATH-001] lookupMeta found meta", meta != null)
            if (meta == null) return

            var prevEff = Long.MIN_VALUE
            for (mins in intArrayOf(0, 60, 89, 90, 91, 120, 170)) {
                val nowRtc = fetchedLag3h + mins * 60_000L
                val eff = effM.invoke(WeatherTimeCodec, meta, fetchedLag3h, nowRtc) as Long
                val expected = baseMs + mins * 60_000L
                checkEq("[MATH-001] +${mins}m effectiveNow == base + ${mins}m", expected, eff)
                check("[MATH-001] +${mins}m strictly monotonic ($eff >= $prevEff)", eff >= prevEff)
                prevEff = eff
            }
            // Forward NTP jump to base + 4h adopts raw nowEpochMs!
            val ntp4h = baseMs + 4L * 3_600_000L
            val effNtp = effM.invoke(WeatherTimeCodec, meta, fetchedLag3h, ntp4h) as Long
            checkEq("[MATH-001] NTP jump to base+4h adopts raw nowEpochMs", ntp4h, effNtp)
        } finally {
            WeatherTimeCodec.clearMetaCacheForTest()
        }
    }

    private fun testCc7P42Proto009IsoOffsetStrict18HourBounds() {
        for (bad in listOf(
            "2026-12-26T12:00+18:01",
            "2026-12-26T12:00-18:01",
            "2026-12-26T12:00-19:30",
            "2026-12-26T12:00+23:59"
        )) {
            checkEq("[PROTO-009] extractIsoTime rejects '$bad'", "", WeatherTimeCodec.extractIsoTime(bad))
            checkEq("[PROTO-009] extractIsoDate rejects '$bad'", "", WeatherTimeCodec.extractIsoDate(bad))
            checkEq("[PROTO-009] parseCityEpochMs rejects '$bad'", null, WeatherTimeCodec.parseCityEpochMs(bad, ZoneOffset.UTC, null))
        }
        for (good in listOf(
            "2026-12-26T12:34Z",
            "2026-12-26T12:34+18:00",
            "2026-12-26T12:34-18:00",
            "2026-12-26T12:34+05:30"
        )) {
            checkEq("[PROTO-009] extractIsoTime accepts '$good'", "12:34", WeatherTimeCodec.extractIsoTime(good))
            checkEq("[PROTO-009] extractIsoDate accepts '$good'", "2026-12-26", WeatherTimeCodec.extractIsoDate(good))
            check("[PROTO-009] parseCityEpochMs accepts '$good'", WeatherTimeCodec.parseCityEpochMs(good, ZoneOffset.UTC, null) != null)
        }
    }

    private fun testCc7P42Concurrency005HttpPumpPermitLifetimeAndJdkAbort() {
        val hdsCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport")
        val semField = hdsCls.getDeclaredField("ACTIVE_PUMPS").apply { isAccessible = true }
        val sem = semField.get(null) as java.util.concurrent.Semaphore
        val guardCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport\$HttpDeadlineGuardCore")
        val guardCtor = guardCls.getDeclaredConstructor(HttpURLConnection::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val wrapM = guardCls.getDeclaredMethod("wrapStream", InputStream::class.java).apply { isAccessible = true }
        val closeM = guardCls.getDeclaredMethod("close").apply { isAccessible = true }

        // 1. Closing a stream whose non-interruptible raw.read() is still blocked MUST NOT release ACTIVE_PUMPS permit
        // until the pump worker actually exits raw.read()!
        val inRead = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val pumpFinished = CountDownLatch(1)
        val permitsBefore = sem.availablePermits()
        val guard = guardCtor.newInstance(makeStubHttpConn(), 5_000L)
        val raw = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                inRead.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (unblockRead.count > 0 && System.nanoTime() < deadline) {
                    try { unblockRead.await(50, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { /* ignore like blocking socket */ }
                }
                return -1
            }
            override fun close() {
                // Only count down once raw.close() finishes on pump exit
            }
        }
        try {
            val wrapped = wrapM.invoke(guard, raw) as InputStream
            check("[CONCURRENCY-005] pump entered non-interruptible read", inRead.await(2, TimeUnit.SECONDS))
            wrapped.close()
            closeM.invoke(guard)
            Thread.sleep(40L)
            val permitsWhileBlocked = sem.availablePermits()
            checkEq("[CONCURRENCY-005] ACTIVE_PUMPS permit stays held while pump thread is still inside raw.read()",
                permitsBefore - 1, permitsWhileBlocked)
        } finally {
            unblockRead.countDown()
            pumpFinished.countDown()
        }
        val deadlineRestore = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sem.availablePermits() < permitsBefore && System.nanoTime() < deadlineRestore) Thread.sleep(15L)
        checkEq("[CONCURRENCY-005] ACTIVE_PUMPS permit released cleanly once pump worker exits", permitsBefore, sem.availablePermits())

        // 2. 24 sequential timeouts where conn.disconnect() unblocks non-interruptible raw.read() MUST NOT saturate PUMP_EXEC(18)!
        var completedCycles = 0
        for (cycle in 0 until 24) {
            val disconnectSignal = CountDownLatch(1)
            val conn = makeStubHttpConn(onDisconnect = { disconnectSignal.countDown() })
            val g = guardCtor.newInstance(conn, 40L)
            val s = object : InputStream() {
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (disconnectSignal.count > 0 && System.nanoTime() < end) {
                        try { disconnectSignal.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                    }
                    return -1
                }
            }
            try {
                val w = wrapM.invoke(g, s) as InputStream
                try { w.read() } catch (_: IOException) { completedCycles++ }
            } finally {
                closeM.invoke(g)
            }
        }
        checkEq("[CONCURRENCY-005] 24 sequential timeout+disconnect cycles complete without PUMP_EXEC saturation", 24, completedCycles)
    }

    private fun testCc7P42Concurrency031DeadlineQueueCurBufAndImmediateAbort() {
        val dqCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport\$DeadlineQueueInputStream")
        val dqCtor = dqCls.declaredConstructors.first { it.parameterCount == 5 }.apply { isAccessible = true }
        val abortM = dqCls.declaredMethods.first { it.name.startsWith("abortForTimeoutOrCancel") }.apply { isAccessible = true }
        val stubConn = makeStubHttpConn()

        // (a) Read 1 byte from an 8 KiB chunk, sleep past deadlineNs -> next read() MUST throw IOException instead of draining curBuf!
        val eightKb = ByteArray(8192) { 0x41 }
        val deadline80Ms = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80L)
        val dq1 = dqCtor.newInstance(ByteArrayInputStream(eightKb), stubConn, deadline80Ms, { }, { }) as InputStream
        try {
            checkEq("[CONCURRENCY-031] (a) initial byte read before deadline succeeds", 0x41, dq1.read())
            Thread.sleep(120L) // cross deadlineNs while 8191 bytes remain in curBuf!
            var threwPastDeadline = false
            try { dq1.read() } catch (_: IOException) { threwPastDeadline = true }
            checkEq("[CONCURRENCY-031] (a) read() after deadlineNs throws IOException instead of serving buffered curBuf", true, threwPastDeadline)
        } finally {
            try { dq1.close() } catch (_: Throwable) {}
        }

        // (b) abortForTimeoutOrCancel() on a 5000ms-deadline stream whose raw stream returns -1 on disconnect:
        // BOTH first and second read() calls MUST throw IOException in <150ms (never returning -1 and never blocking 5000ms)!
        val abortedGate = CountDownLatch(1)
        val rawEofOnAbort = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                try { abortedGate.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                return -1
            }
        }
        val dq2 = dqCtor.newInstance(rawEofOnAbort, stubConn, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000L), { abortedGate.countDown() }, { }) as InputStream
        try {
            abortM.invoke(dq2)
            Thread.sleep(25L) // allow pump to observe -1 and call deliverTerminal(EOF_MARKER)
            val t0 = System.nanoTime()
            var firstThrew = false
            var secondThrew = false
            try { dq2.read() } catch (_: IOException) { firstThrew = true }
            try { dq2.read() } catch (_: IOException) { secondThrew = true }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            check("[CONCURRENCY-031] (b) both 1st ($firstThrew) and 2nd ($secondThrew) read() after abort throw IOException in <150ms (${elapsedMs}ms)",
                firstThrew && secondThrew && elapsedMs < 150L)
        } finally {
            abortedGate.countDown()
            try { dq2.close() } catch (_: Throwable) {}
        }
    }

    private fun testCc7P42Concurrency032AsyncDisconnectWatchdogIsolation() {
        val guardCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport\$HttpDeadlineGuardCore")
        val guardCtor = guardCls.getDeclaredConstructor(HttpURLConnection::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val closeM = guardCls.getDeclaredMethod("close").apply { isAccessible = true }
        val isTimedOutM = guardCls.getDeclaredMethod("isTimedOut").apply { isAccessible = true }

        // Guard A is pre-connect / header-wait (NO wrapStream pump yet!) and its conn.disconnect() stalls 1500ms on timeout (40ms).
        // Guard B is also pre-connect with a 120ms deadline: WATCHDOG_EXEC MUST mark Guard B timedOut & invoke connB.disconnect()
        // within <700ms (never blocked behind Guard A's 1500ms stalled disconnect)!
        val enteredSlowDisconnect = CountDownLatch(1)
        val releaseSlowDisconnect = CountDownLatch(1)
        val connBDisconnected = CountDownLatch(1)
        val connA = makeStubHttpConn(onDisconnect = {
            enteredSlowDisconnect.countDown()
            try { if (!releaseSlowDisconnect.await(1500, TimeUnit.MILLISECONDS)) Unit } catch (_: InterruptedException) {}
        })
        val connB = makeStubHttpConn(onDisconnect = { connBDisconnected.countDown() })
        val gA = guardCtor.newInstance(connA, 40L)
        var gB: Any? = null
        try {
            check("[CONCURRENCY-032] Guard A entered slow disconnect on 40ms watchdog timeout",
                enteredSlowDisconnect.await(1, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            gB = guardCtor.newInstance(connB, 120L)
            val bDisconnectedFast = connBDisconnected.await(700, TimeUnit.MILLISECONDS)
            val bMs = (System.nanoTime() - t0) / 1_000_000L
            val bTimedOut = isTimedOutM.invoke(gB) as Boolean
            check("[CONCURRENCY-032] Guard B timedOut=$bTimedOut & disconnected in ${bMs}ms (<700ms) while Guard A disconnect was stalled 1500ms",
                bDisconnectedFast && bTimedOut && bMs < 700L)
        } finally {
            releaseSlowDisconnect.countDown()
            if (gB != null) try { closeM.invoke(gB) } catch (_: Throwable) {}
            try { closeM.invoke(gA) } catch (_: Throwable) {}
        }
    }

    private fun testCc7P42Bug053ClosedTrackedSslSocketUsesDeadlinePump() {
        val guardCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport\$HttpDeadlineGuardCore")
        val guardCtor = guardCls.getDeclaredConstructor(HttpURLConnection::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val wrapM = guardCls.getDeclaredMethod("wrapStream", InputStream::class.java).apply { isAccessible = true }
        val closeM = guardCls.getDeclaredMethod("close").apply { isAccessible = true }

        val fakeFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(): java.net.Socket = java.net.Socket()
            override fun createSocket(s: java.net.Socket, h: String, p: Int, a: Boolean): java.net.Socket = java.net.Socket()
            override fun createSocket(h: String, p: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(h: String, p: Int, lh: InetAddress, lp: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(h: InetAddress, p: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): java.net.Socket = java.net.Socket()
        }
        fun newFakeHttps() = object : javax.net.ssl.HttpsURLConnection(URL("https://127.0.0.1:443/tls")) {
            override fun getCipherSuite(): String = ""
            override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
            override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }
        val https = newFakeHttps().apply { sslSocketFactory = fakeFactory }
        val guard = guardCtor.newInstance(https, 120L)
        val unblock = CountDownLatch(1)
        try {
            // Create a socket through the wrapped TrackingSslSocketFactory and CLOSE it before wrapStream()!
            val closedSock = https.sslSocketFactory.createSocket()
            closedSock.close()
            val stalling = object : InputStream() {
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    try { unblock.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                    return -1
                }
            }
            val wrapped = wrapM.invoke(guard, stalling) as InputStream
            check("[BUG-053] closed tracked SSL socket does NOT bypass DeadlineQueueInputStream", wrapped !== stalling)
            val t0 = System.nanoTime()
            var timedOut = false
            try { wrapped.read() } catch (_: IOException) { timedOut = true }
            val ms = (System.nanoTime() - t0) / 1_000_000L
            check("[BUG-053] stalling stream enforced 120ms deadline (${ms}ms)", timedOut && ms < 600L)
        } finally {
            unblock.countDown()
            closeM.invoke(guard)
        }
    }

    private fun testCc7P42Bug061TrackedSslSoTimeoutCappedByReadTimeout() {
        val guardCls = Class.forName("com.will.ambienthome.model.HttpDeadlineSupport\$HttpDeadlineGuardCore")
        val guardCtor = guardCls.getDeclaredConstructor(HttpURLConnection::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val wrapM = guardCls.getDeclaredMethod("wrapStream", InputStream::class.java).apply { isAccessible = true }
        val closeM = guardCls.getDeclaredMethod("close").apply { isAccessible = true }

        class LiveFakeSocket : java.net.Socket() {
            var lastTimeout = 0
            override fun isConnected(): Boolean = true
            override fun isClosed(): Boolean = false
            override fun setSoTimeout(timeout: Int) { lastTimeout = timeout }
            override fun getSoTimeout(): Int = lastTimeout
        }
        val liveSockets = ArrayList<LiveFakeSocket>()
        val fakeFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(): java.net.Socket = LiveFakeSocket().also { liveSockets.add(it) }
            override fun createSocket(s: java.net.Socket, h: String, p: Int, a: Boolean): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int): java.net.Socket = createSocket()
            override fun createSocket(h: String, p: Int, lh: InetAddress, lp: Int): java.net.Socket = createSocket()
            override fun createSocket(h: InetAddress, p: Int): java.net.Socket = createSocket()
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): java.net.Socket = createSocket()
        }

        fun newFakeHttps() = object : javax.net.ssl.HttpsURLConnection(URL("https://127.0.0.1:443/tls")) {
            override fun getCipherSuite(): String = ""
            override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
            override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun connect() {}
        }
        // Case 1: conn.readTimeout = 2000, totalTimeoutMs = 25000 -> socket.soTimeout MUST be <= 2000 (NOT raised to 25000!)
        val https1 = newFakeHttps().apply { sslSocketFactory = fakeFactory; readTimeout = 2_000 }
        val g1 = guardCtor.newInstance(https1, 25_000L)
        try {
            https1.sslSocketFactory.createSocket()
            wrapM.invoke(g1, ByteArrayInputStream(byteArrayOf(1)))
            check("[BUG-061] conn.readTimeout=2000 caps tracked SSL socket soTimeout <= 2000 (got ${liveSockets[0].lastTimeout})",
                liveSockets[0].lastTimeout in 1..2_000)
        } finally {
            closeM.invoke(g1)
        }

        // Case 2: conn.readTimeout = 6000, totalTimeoutMs = 450 -> socket.soTimeout MUST be <= 450!
        val https2 = newFakeHttps().apply { sslSocketFactory = fakeFactory; readTimeout = 6_000 }
        val g2 = guardCtor.newInstance(https2, 450L)
        try {
            https2.sslSocketFactory.createSocket()
            wrapM.invoke(g2, ByteArrayInputStream(byteArrayOf(1)))
            check("[BUG-061] remainingMs=450 caps tracked SSL socket soTimeout <= 450 (got ${liveSockets[1].lastTimeout})",
                liveSockets[1].lastTimeout in 1..450)
        } finally {
            closeM.invoke(g2)
        }
    }

    private fun testCc7P42Sec030PostDnsSsrfGuardOnOutboundHttps() {
        val checkIpM = WallpaperWeatherHelpers::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("isForbiddenSsrfAddress") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        val dnsField = WallpaperWeatherHelpers::class.java.declaredFields.firstOrNull {
            it.name == "dnsResolver"
        }?.apply { isAccessible = true }
        check("[SEC-030] WallpaperWeatherHelpers exposes isForbiddenSsrfAddress & dnsResolver",
            checkIpM != null && dnsField != null)
        if (checkIpM == null || dnsField == null) return

        // 1. Direct IP classification across IPv4, IPv6, CGNAT, link-local, ULA, multicast, and IPv4-mapped IPv6
        val forbiddenLiterals = listOf(
            byteArrayOf(127, 0, 0, 1),
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(10, 0, 0, 1),
            byteArrayOf(172.toByte(), 16, 0, 1),
            byteArrayOf(192.toByte(), 168.toByte(), 50, 1),
            byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
            byteArrayOf(100, 64, 0, 1),
            byteArrayOf(224.toByte(), 0, 0, 1),
            byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()),
            ByteArray(16).apply { this[15] = 1 }, // ::1
            ByteArray(16), // ::
            ByteArray(16).apply { this[0] = 0xFE.toByte(); this[1] = 0x80.toByte(); this[15] = 1 }, // fe80::1
            ByteArray(16).apply { this[0] = 0xFD.toByte(); this[15] = 1 }, // fd00::1 ULA
            ByteArray(16).apply { this[0] = 0xFF.toByte(); this[15] = 1 }, // ff00::1 multicast
            ByteArray(16).apply { this[10] = 0xFF.toByte(); this[11] = 0xFF.toByte(); this[12] = 127; this[15] = 1 } // ::ffff:127.0.0.1
        )
        for (raw in forbiddenLiterals) {
            val addr = InetAddress.getByAddress("rebind.test", raw)
            checkEq("[SEC-030] rejects SSRF address ${addr.hostAddress}", true, checkIpM.invoke(WallpaperWeatherHelpers, addr))
        }
        for (pub in listOf(byteArrayOf(93, 184.toByte(), 216.toByte(), 34), byteArrayOf(198.toByte(), 35, 26, 96))) {
            val addr = InetAddress.getByAddress("public.test", pub)
            checkEq("[SEC-030] allows public address ${addr.hostAddress}", false, checkIpM.invoke(WallpaperWeatherHelpers, addr))
        }

        // 2. End-to-end DNS-rebinding interception in WeatherClient, OnlineWallpaperProvider & prepareOutboundConnection (TTL=0 TOCTOU + 4-arg createSocket)!
        val origDns = dnsField.get(WallpaperWeatherHelpers)
        val trapAccepts = AtomicInteger(0)
        val tlsBytesReceived = AtomicInteger(0)
        val trapSrv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val trapThread = Thread {
            while (!trapSrv.isClosed) {
                try {
                    trapSrv.accept().use { s ->
                        val c = trapAccepts.incrementAndGet()
                        s.soTimeout = 200
                        if (c >= 2) {
                            val b = try { s.getInputStream().read() } catch (_: Throwable) { -1 }
                            if (b >= 0) tlsBytesReceived.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) { break }
            }
        }.apply { isDaemon = true; start() }
        try {
            dnsField.set(WallpaperWeatherHelpers, { host: String ->
                arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
            })
            val wRes = WeatherClient.httpGetFrom("https://api.open-meteo.com/v1/forecast", setOf("api.open-meteo.com"), requireHttps = true, connectTimeoutMs = 200, readTimeoutMs = 200, totalTimeoutMs = 500L)
            val oRes = OnlineWallpaperProvider.httpGetStringFrom("https://commons.wikimedia.org/w/api.php", setOf("commons.wikimedia.org"), requireHttps = true, totalTimeoutMs = 500L)
            checkEq("[SEC-030] WeatherClient port-443 blocks DNS-rebound 127.0.0.1 in prepareOutboundConnection", null, wRes)
            checkEq("[SEC-030] OnlineWallpaperProvider port-443 blocks DNS-rebound 127.0.0.1 in prepareOutboundConnection", null, oRes)

            // TTL=0 DNS rebinding TOCTOU: dnsResolver pins public 93.184.216.34 during prepareOutboundConnection, while OS DNS resolves 'localhost' -> 127.0.0.1!
            val port = trapSrv.localPort
            dnsField.set(WallpaperWeatherHelpers, { host: String ->
                arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            })
            val rebindUrl = "https://localhost:$port/rebind"
            val conn = (java.net.URL(rebindUrl).openConnection(java.net.Proxy.NO_PROXY) as javax.net.ssl.HttpsURLConnection).apply {
                connectTimeout = 150
                readTimeout = 150
            }
            val prepM = WallpaperWeatherHelpers::class.java.declaredMethods.first { it.name.startsWith("prepareOutboundConnection") }.apply { isAccessible = true }
            checkEq("[SEC-030] prepareOutboundConnection succeeds when dnsResolver pins public IP", true, prepM.invoke(WallpaperWeatherHelpers, conn, rebindUrl, true))
            try { conn.responseCode } catch (_: Throwable) {}
            conn.disconnect()
            checkEq("[SEC-030] zero TCP connections reached loopback 127.0.0.1 on TTL=0 OS DNS rebinding", 0, trapAccepts.get())

            // Direct 4-arg SSLSocketFactory.createSocket(Socket, host, port, autoClose) MUST reject unpinned/loopback pre-connected Socket before TLS ClientHello!
            val preConn = java.net.Socket("127.0.0.1", port)
            var wrapBlocked = false
            try {
                conn.sslSocketFactory.createSocket(preConn, "localhost", port, true)
            } catch (_: java.io.IOException) {
                wrapBlocked = true
            } finally {
                try { preConn.close() } catch (_: Throwable) {}
            }
            checkEq("[SEC-030] 4-arg createSocket rejects unpinned/loopback pre-connected Socket with IOException", true, wrapBlocked)
            checkEq("[SEC-030] 4-arg createSocket transmits 0 TLS ClientHello bytes to unpinned peer", 0, tlsBytesReceived.get())
        } finally {
            dnsField.set(WallpaperWeatherHelpers, origDns)
            try { trapSrv.close() } catch (_: Throwable) {}
            trapThread.join(1_000L)
        }
    }

    private fun testCc7P42Concurrency034WeatherConcurrentMultiCityIsolation() {
        val origClock = WeatherClient.elapsedClockMs
        var nowMs = 50_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()
            val cityA = WeatherConfig("CityAlpha", 55.75, 37.61)
            val cityB = WeatherConfig("CityBeta", 59.93, 30.33)
            val jsonA = """{"current":{"temperature_2m":11.0,"apparent_temperature":9.0,"weather_code":0,"wind_speed_10m":5.0}}"""
            val jsonB = """{"current":{"temperature_2m":-6.0,"apparent_temperature":-9.0,"weather_code":3,"wind_speed_10m":12.0}}"""

            // Scenario 1: Slow fetch for City A starts first, City B succeeds, then City A finishes -> City B cache MUST remain intact!
            val aStarted = CountDownLatch(1)
            val allowAFinish = CountDownLatch(1)
            val tA = Thread {
                WeatherClient.fetchForecastWith(cityA, force = true) {
                    aStarted.countDown()
                    check("[CONCURRENCY-034] allowAFinish released", allowAFinish.await(3, TimeUnit.SECONDS))
                    jsonA
                }
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-034] slow City A fetch started", aStarted.await(2, TimeUnit.SECONDS))
            val snapB = WeatherClient.fetchForecastWith(cityB, force = true) { jsonB }
            checkEq("[CONCURRENCY-034] City B fetch succeeded (-6C)", -6, snapB?.tempC)
            allowAFinish.countDown()
            tA.join(3_000L)
            checkEq("[CONCURRENCY-034] older City A completion NEVER overwrites City B cachedEntry", -6, WeatherClient.getCached(cityB)?.tempC)

            // Scenario 2: City B enters 15m failure backoff while slow City A finishes -> City B failure backoff MUST NOT be cleared!
            WeatherClient.clearCacheForTest()
            val a2Started = CountDownLatch(1)
            val allowA2Finish = CountDownLatch(1)
            val tA2 = Thread {
                WeatherClient.fetchForecastWith(cityA, force = true) {
                    a2Started.countDown()
                    check("[CONCURRENCY-034] allowA2Finish released", allowA2Finish.await(3, TimeUnit.SECONDS))
                    jsonA
                }
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-034] slow City A #2 started", a2Started.await(2, TimeUnit.SECONDS))
            checkEq("[CONCURRENCY-034] City B fails and enters backoff", null, WeatherClient.fetchForecastWith(cityB, force = false) { null })
            checkEq("[CONCURRENCY-034] City B is in failure backoff", true, WeatherClient.isInFailureBackoff(cityB, nowMs + 1_000L))
            allowA2Finish.countDown()
            tA2.join(3_000L)
            checkEq("[CONCURRENCY-034] City A success NEVER clears City B failure backoff", true, WeatherClient.isInFailureBackoff(cityB, nowMs + 1_000L))
        } finally {
            WeatherClient.elapsedClockMs = origClock
            WeatherClient.clearCacheForTest()
        }
    }

    private fun testCc7P42Legal003WeatherClientOpenMeteoAttributionConstants() {
        val licField = WeatherClient::class.java.declaredFields.firstOrNull { it.name == "OPEN_METEO_LICENSE_URI" }?.apply { isAccessible = true }
        val attrField = WeatherClient::class.java.declaredFields.firstOrNull { it.name == "OPEN_METEO_ATTRIBUTION_TEXT" }?.apply { isAccessible = true }
        check("[LEGAL-003] WeatherClient exposes OPEN_METEO_LICENSE_URI & OPEN_METEO_ATTRIBUTION_TEXT",
            licField != null && attrField != null)
        if (licField != null && attrField != null) {
            val lic = licField.get(WeatherClient) as String
            val attr = attrField.get(WeatherClient) as String
            checkEq("[LEGAL-003] OPEN_METEO_LICENSE_URI exact CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/", lic)
            check("[LEGAL-003] OPEN_METEO_ATTRIBUTION_TEXT includes Open-Meteo, CC BY 4.0 URI, and non-commercial Free API notice",
                attr.contains("Open-Meteo") && attr.contains("https://creativecommons.org/licenses/by/4.0/") &&
                    attr.lowercase(Locale.ROOT).contains("non-commercial"))
        }
    }

    private fun testCc7P42Concurrency035AudioDeviceObserverLifecycleLockAndRollback() {
        // (a) startWithGuards rollback when initialRefresh invokes notifyBtState(true) and then throws:
        // notifyBtState(false) MUST still invoke onBtAudioChanged(false)!
        val events = CopyOnWriteArrayList<Boolean>()
        val obs = AudioDeviceObserver(
            dshUnsafeAlloc(DshFakeCtx::class.java),
            dshUnsafeAlloc(android.os.Handler::class.java)
        ) { connected ->
            events.add(connected)
            if (connected) throw RuntimeException("listener threw after mutating external state")
        }
        val ok = AudioDeviceObserver.startWithGuards(
            register = { },
            unregister = { },
            initialRefresh = { obs.notifyBtState(true) },
            notifyDisconnected = { v -> obs.notifyBtState(v) }
        )
        checkEq("[CONCURRENCY-035] (a) startWithGuards returns false on initialRefresh exception", false, ok)
        checkEq("[CONCURRENCY-035] (a) rollback emits onBtAudioChanged(false) after throwing onBtAudioChanged(true)",
            listOf(true, false), events.toList())

        // (b) 12-thread concurrent start()/stop() stress with re-entrant stop() inside listener:
        // 0 leaked AudioDeviceCallbacks, maxActive <= 1, and 0 deadlock!
        val regField = AudioDeviceObserver::class.java.declaredFields.firstOrNull { it.name == "registerHookForTest" }?.apply { isAccessible = true }
        val unregField = AudioDeviceObserver::class.java.declaredFields.firstOrNull { it.name == "unregisterHookForTest" }?.apply { isAccessible = true }
        check("[CONCURRENCY-035] (b) AudioDeviceObserver exposes register/unregister hooks for lifecycle race verification",
            regField != null && unregField != null)
        if (regField == null || unregField == null) return

        val activeCallbacks = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap<android.media.AudioDeviceCallback, Boolean>())
        )
        val maxConcurrent = AtomicInteger(0)
        val dummyAm = dshUnsafeAlloc(android.media.AudioManager::class.java)
        class AmCtx : android.content.ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = if (name == android.content.Context.AUDIO_SERVICE) dummyAm else null
        }
        lateinit var stressObs: AudioDeviceObserver
        stressObs = AudioDeviceObserver(
            dshUnsafeAlloc(AmCtx::class.java),
            dshUnsafeAlloc(android.os.Handler::class.java)
        ) {
            // Re-entrant stop() inside callback must never deadlock!
            stressObs.stop()
        }
        regField.set(stressObs, { cb: android.media.AudioDeviceCallback ->
            activeCallbacks.add(cb)
            val cur = activeCallbacks.size
            maxConcurrent.updateAndGet { maxOf(it, cur) }
            Unit
        })
        unregField.set(stressObs, { cb: android.media.AudioDeviceCallback ->
            activeCallbacks.remove(cb)
            Unit
        })
        val barrier = java.util.concurrent.CyclicBarrier(12)
        val workers = (0 until 12).map { idx ->
            Thread {
                check("[CONCURRENCY-035] barrier synced", barrier.await(3, TimeUnit.SECONDS) >= 0)
                repeat(40) { step ->
                    if ((idx + step) % 2 == 0) stressObs.start() else stressObs.stop()
                }
            }.apply { isDaemon = true; start() }
        }
        for (w in workers) w.join(4_000L)
        stressObs.stop()
        checkEq("[CONCURRENCY-035] (b) 0 leaked AudioDeviceCallbacks after 12-thread start/stop race", 0, activeCallbacks.size)
        check("[CONCURRENCY-035] (b) at most 1 active AudioDeviceCallback registered concurrently (max=${maxConcurrent.get()})",
            maxConcurrent.get() <= 1)
    }

    private fun testCc7P42Sec028SleepTimerDispatchFifoExceptionShield() {
        val tmp = Files.createTempDirectory("cc7_sec028_l1_").toFile()
        try {
            // 1. SecurityException inside precheckFifo MUST NOT escape dispatchHdmiSleepToDir!
            var secThrew = false
            val secRes = try {
                SleepTimerController.dispatchHdmiSleepToDir(
                    filesDir = tmp,
                    precheckFifo = { throw SecurityException("SELinux denial on fifo stat") },
                    writeFifo = { _, _ -> true to "" }
                )
            } catch (_: Throwable) {
                secThrew = true
                true to "escaped"
            }
            check("[SEC-028] SecurityException in precheckFifo caught cleanly -> bridge_permission_denied (got $secRes)",
                !secThrew && !secRes.first && secRes.second == "bridge_permission_denied")

            // 2. InvalidPathException / IOException inside precheckFifo or writeFifo MUST NOT escape!
            var ioThrew = false
            val ioRes = try {
                SleepTimerController.dispatchHdmiSleepToDir(
                    filesDir = tmp,
                    precheckFifo = { throw java.nio.file.InvalidPathException("evil\u0000.fifo", "nul byte") },
                    writeFifo = { _, _ -> true to "" }
                )
            } catch (_: Throwable) {
                ioThrew = true
                true to "escaped"
            }
            check("[SEC-028] InvalidPathException in precheckFifo caught cleanly -> bridge_io_error (got $ioRes)",
                !ioThrew && !ioRes.first && ioRes.second.isNotEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug017MediaSessionCandidateValidatedBeforeDetachingCurrent() {
        // MediaController.Callback is abstract (and <init> is Stub! on android.jar), so allocate a concrete subclass via Unsafe!
        class ConcreteTestControllerCallback : android.media.session.MediaController.Callback()
        val ctx = dshUnsafeAlloc(DshFakeCtx::class.java)
        val bridge = dshAllocMediaBridge(ctx) { }
        val startedF = MediaSessionBridge::class.java.getDeclaredField("started").apply { isAccessible = true }
        val activeCtrlF = MediaSessionBridge::class.java.getDeclaredField("activeController").apply { isAccessible = true }
        val activeCbF = MediaSessionBridge::class.java.getDeclaredField("controllerCallback").apply { isAccessible = true }
        val bindBestM = MediaSessionBridge::class.java.getDeclaredMethod(
            "bindBestController", List::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        startedF.setBoolean(bridge, true)

        val ctrlA = dshUnsafeAlloc(android.media.session.MediaController::class.java)
        val cbA = dshUnsafeAlloc(ConcreteTestControllerCallback::class.java)
        activeCtrlF.set(bridge, ctrlA)
        activeCbF.set(bridge, cbA)

        // 1. Direct attachCandidateController(ctrlB) where ctrlB.registerCallback throws (Stub! on JVM):
        // previous healthy activeController ctrlA + cbA MUST remain attached (not prematurely detached)!
        val ctrlB = dshUnsafeAlloc(android.media.session.MediaController::class.java)
        val attachM = MediaSessionBridge::class.java.getDeclaredMethod(
            "attachCandidateController", android.media.session.MediaController::class.java
        ).apply { isAccessible = true }
        try { attachM.invoke(bridge, ctrlB) } catch (_: Throwable) {}
        check("[BUG-017] failed candidate registerCallback preserves previous activeController ctrlA & callback cbA",
            activeCtrlF.get(bridge) === ctrlA && activeCbF.get(bridge) === cbA)

        // 2. Also verify companion failover helper switchToFirstHealthyCandidate preserves current on all-fail & detaches previous once on success!
        val switchM = dshFindMethod(MediaSessionBridge.Companion::class.java, "switchToFirstHealthyCandidate", 5)
        check("[BUG-017] MediaSessionBridge exposes switchToFirstHealthyCandidate(5) rollback-safe switcher", switchM != null)
        if (switchM != null) {
            val events = ArrayList<String>()
            // (a) Candidate B throws on register, Candidate C fails refresh (DETACH_AND_FAILOVER) -> A stays untouched (0 detach on A)!
            val resFail = switchM.invoke(
                MediaSessionBridge.Companion,
                "ctrlA",
                listOf("ctrlB", "ctrlC"),
                { c: String -> events.add("reg:$c"); if (c == "ctrlB") throw RuntimeException("binder dead"); true },
                { c: String -> events.add("unreg:$c"); Unit },
                { c: String -> events.add("ref:$c"); MediaSessionBridge.RefreshAction.DETACH_AND_FAILOVER }
            )
            checkEq("[BUG-017] (a) all candidates failing returns null", null, resFail)
            checkEq("[BUG-017] (a) dead candidate C unregistered & ctrlA NEVER detached",
                listOf("reg:ctrlB", "reg:ctrlC", "ref:ctrlC", "unreg:ctrlC"), events)

            // (b) Candidate D succeeds -> D registered & refreshed FIRST, then previous ctrlA unregistered exactly once (0 duplicate active callbacks)!
            events.clear()
            val resOk = switchM.invoke(
                MediaSessionBridge.Companion,
                "ctrlA",
                listOf("ctrlD"),
                { c: String -> events.add("reg:$c"); true },
                { c: String -> events.add("unreg:$c"); Unit },
                { c: String -> events.add("ref:$c"); MediaSessionBridge.RefreshAction.EMIT_STATE }
            )
            checkEq("[BUG-017] (b) healthy candidate D wins", "ctrlD", resOk)
            checkEq("[BUG-017] (b) candidate D validated before ctrlA unregistered",
                listOf("reg:ctrlD", "ref:ctrlD", "unreg:ctrlA"), events)
        }

        bindBestM.invoke(bridge, emptyList<android.media.session.MediaController>(), false, false)
        check("[BUG-017] bindBestController(detachWhenEmpty=false) preserves ctrlA", activeCtrlF.get(bridge) === ctrlA)
    }

    private fun testCc7P42Bug020MediaSessionLongAndroidPackageNamesPreserved() {
        val longPkg = "com.organization.enterprise.division.androidtv.streaming.player.clientapp" // 73 chars (> 64, <= 256!)
        checkEq("[BUG-020] fixture package length == 73", 73, longPkg.length)
        val snap = MediaSessionBridge.SessionSnapshot(longPkg, PlaybackState.STATE_PLAYING, "Live Concert", "Symphony Orchestra", null)
        val resolvedArg = ArrayList<String>()
        val res = MediaSessionBridge.selectNowPlayingFromSnapshots(listOf(snap)) { p ->
            resolvedArg.add(p)
            if (p == longPkg) "Enterprise TV Streamer" else "TRUNCATED"
        }
        check("[BUG-020] selectNowPlayingFromSnapshots returned NowPlayingState for 73-char package", res != null)
        checkEq("[BUG-020] NowPlayingState.packageName preserves full 73-char package name", longPkg, res?.packageName)
        checkEq("[BUG-020] resolveLabel received untruncated 73-char package name", listOf(longPkg), resolvedArg)
        checkEq("[BUG-020] NowPlayingState.appLabel resolved to 'Enterprise TV Streamer'", "Enterprise TV Streamer", res?.appLabel)
    }
}
