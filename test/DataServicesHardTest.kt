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
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileFilter
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @JvmStatic
    fun main(args: Array<String>) {
        testSleepTimerStaleAlarmOverflowNegativeClockTickAndRaceFuzz()
        testWeatherRedirectHardeningExtremeDoublesAndConcurrency()
        testOnlineWallpaperTurkishLocaleCtlUrlsFdCloseGhostFileAndThrottle()
        testSystemStatusTurkishLocaleSysfsBoundsAndWifiFormat()
        testMediaSessionGrantParsingBufferingToggleAndSanitization()
        testAudioUsbVolumeSanitizationAndAppRepositoryInvariants()
        testStorageTorrServeProbeBackupPinAndDockOps()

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
                        start.await()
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
                }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(5_000L) }
            if (roundFires.get() > 1 || roundRestores.get() > 1) {
                allSingleFire = false
            }
        }
        checkEq("8-thread 500-round sleep fuzz threw 0 errors", 0, fuzzErrors.size)
        check("8-thread 500-round sleep fuzz: <=1 fire & <=1 restore per arm", allSingleFire)
        check("8-thread 500-round restores <= recorded", totalRestores.get() <= totalRecorded.get())

        // consumePendingBlackout single-use token
        SleepTimerController.consumePendingBlackout() // normalize
        checkEq("consumePendingBlackout initially false", false, SleepTimerController.consumePendingBlackout())
        SleepTimerController.armPendingBlackoutForTest()
        checkEq("consumePendingBlackout returns true once", true, SleepTimerController.consumePendingBlackout())
        checkEq("consumePendingBlackout second call returns false", false, SleepTimerController.consumePendingBlackout())
    }

    // -------------------------------------------------------------------------
    // 2. WeatherClient: Real Localhost 302 Redirect, Extreme Doubles & Concurrency
    // -------------------------------------------------------------------------

    private fun testWeatherRedirectHardeningExtremeDoublesAndConcurrency() {
        // Real localhost ServerSocket 302 -> trap server MUST get 0 hits, 500/EOF -> 0 Stub! crashes
        val trapHits = AtomicInteger(0)
        val trapServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val redirectServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        trapServer.soTimeout = 3000
        redirectServer.soTimeout = 3000
        val trapPort = trapServer.localPort
        val redirPort = redirectServer.localPort

        val trapThread = Thread {
            try {
                val s = trapServer.accept()
                trapHits.incrementAndGet()
                s.close()
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        val redirThread = Thread {
            for (step in 0 until 3) {
                try {
                    val s = redirectServer.accept()
                    s.soTimeout = 1000
                    val buf = ByteArray(1024)
                    try { s.getInputStream().read(buf) } catch (_: Throwable) {}
                    when (step) {
                        0 -> {
                            val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$trapPort/pwn\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                        }
                        1 -> {
                            val resp = "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                            s.getOutputStream().flush()
                        }
                        else -> {
                            // Abrupt EOF triggers IOException -> safeLogWarn (must NOT throw Stub!)
                        }
                    }
                    s.close()
                } catch (_: Throwable) {
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val r302 = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/v1", setOf("127.0.0.1"), requireHttps = false)
            val r500 = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/v1", setOf("127.0.0.1"), requireHttps = false)
            val reof = WeatherClient.httpGetFrom("http://127.0.0.1:$redirPort/v1", setOf("127.0.0.1"), requireHttps = false)
            checkEq("WeatherClient 302 redirect rejected", null, r302)
            checkEq("WeatherClient 500 rejected without Stub!", null, r500)
            checkEq("WeatherClient abrupt EOF rejected without Stub!", null, reof)
            Thread.sleep(60L)
            checkEq("WeatherClient 302 trap server received 0 hits", 0, trapHits.get())
        } finally {
            try { redirectServer.close() } catch (_: Throwable) {}
            try { trapServer.close() } catch (_: Throwable) {}
            redirThread.join(1000L)
            trapThread.join(1000L)
        }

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
                        start.await()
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
                }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(10_000L) }
            checkEq("8-thread weather churn threw 0 errors", 0, errors.size)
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
            checkEq("tr_TR accepts WWW.BING.COM.", true, OnlineWallpaperProvider.isAllowedImageHost("https://WWW.BING.COM./th?id=a.jpg"))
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
            val validJpg8001 = ByteArray(8001) { 0x42 }.apply {
                this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte()
            }
            val shortJpg8000 = validJpg8001.copyOf(8000)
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
                        start.await()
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
                }
            }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join(10_000L) }
            checkEq("4-thread captions.json race threw 0 errors", 0, capErrors.size)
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

        try {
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
        val unhidden = AppOrdering.applyDockOp(hidden!!, "unhide", "org.b.two", "", vis)
        checkEq("dock op unhide removes pkg", emptySet<String>(), unhidden?.hiddenPackages)
        checkEq("dock op reset clears layout", AppsLayoutState(), AppOrdering.applyDockOp(initLayout, "reset", "", "", vis))
    }
}
