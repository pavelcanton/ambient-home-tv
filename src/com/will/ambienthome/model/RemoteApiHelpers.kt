package com.will.ambienthome.model

import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/** Чистые Kotlin-утилиты LAN Web Remote (0 android.* зависимостей, 100% JVM-тестируемость). */
internal object RemoteApiHelpers {

    private const val MAX_BRIDGE_META_BYTES = 4096L
    private const val AFR_SNAP_TOLERANCE_HZ = 0.15
    private const val AFR_EXACT_TOLERANCE_HZ = 0.005
    private val BRIDGE_CODE_REGEX = Regex("^bridge_[a-z0-9_]{1,40}$")
    private val DECIMAL_RATE_REGEX = Regex("^[0-9]{1,3}(\\.[0-9]{1,6})?$")
    private val STANDARD_TV_RATES = doubleArrayOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0)
    private val THERMAL_PREFER_KEYWORDS = arrayOf("soc", "cpu", "tsens", "aml_thermal", "mtktscpu", "rockchip", "gpu")
    private val THERMAL_SKIP_KEYWORDS = arrayOf("battery", "charger", "pmic", "usb", "wifi", "skin")
    private val HTML_RAWTEXT_TAGS = setOf("style", "textarea", "title", "xmp", "iframe", "noembed", "noframes", "noscript")
    private val NONCE_RNG = SecureRandom()

    class LiteProcMetrics(val socTempC: Float?, val memAvailMb: Long, val memTotalMb: Long, val uptimeSec: Long)
    class PasteAck(val ok: Boolean, val rc: Int, val seq: Long, val ack: String)
    enum class PasteAckOutcome { ACK_OK, ACK_FAILED, TIMEOUT, SHUTDOWN }
    class PasteAckPrep(val file: File, val prevSeq: Long, val deletedOld: Boolean, val prevMtime: Long, val prevFileKey: Any? = null, val trustedRoot: Path? = null)
    class ScreenshotPrep(val dir: File, val shotFile: File, val errFile: File, val delShot: Boolean, val prevShotMtime: Long, val delErr: Boolean, val prevErrMtime: Long, val trustedRoot: Path? = null)
    data class AfrTarget(val width: Int, val height: Int, val refreshRate: Float, val refreshRateStr: String)

    /** WHATWG HTML5 §13.2.3.5 + §13.2.5 + W3C CSP3: комментарии, кавычки атрибутов, rawtext, `</script[\s/>]`. */
    fun computeHtmlCsp(htmlBytes: ByteArray): String {
        val html = normalizeHtmlLineEndings(htmlBytes.toString(Charsets.UTF_8))
        val lower = buildString(html.length) { for (ch in html) append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch) }
        val hashes = ArrayList<String>(2)
        val md = MessageDigest.getInstance("SHA-256")
        val n = lower.length; var pos = 0
        while (pos < n) {
            val lt = lower.indexOf('<', pos); if (lt < 0) break
            if (lower.startsWith("<!--", lt)) {
                pos = skipHtmlComment(lower, lt); if (pos < 0) break; continue
            }
            if (lt + 1 >= n) break
            val c1 = lower[lt + 1]
            if (c1 == '!' || c1 == '?') {
                val gt = lower.indexOf('>', lt + 2); if (gt < 0) break; pos = gt + 1; continue
            }
            if (c1 == '/') {
                val gt = if (lt + 2 < n && lower[lt + 2] in 'a'..'z') scanHtmlTagEnd(lower, lt + 2) else lower.indexOf('>', lt + 2)
                if (gt < 0) break; pos = gt + 1; continue
            }
            if (c1 !in 'a'..'z') { pos = lt + 1; continue }
            var j = lt + 1; while (j < n && !isScriptOpenBoundary(lower[j])) j++
            val tag = lower.substring(lt + 1, j)
            val gt = scanHtmlTagEnd(lower, j); if (gt < 0) break
            if (tag == "script") {
                val (cStart, cEnd) = findHtmlRawEndTag(lower, gt + 1, "script")
                if (cStart < 0) break
                hashes.add("'sha256-${Base64.getEncoder().encodeToString(md.digest(html.substring(gt + 1, cStart).toByteArray(Charsets.UTF_8)))}'")
                pos = cEnd
            } else if (tag in HTML_RAWTEXT_TAGS) {
                val (_, cEnd) = findHtmlRawEndTag(lower, gt + 1, tag)
                if (cEnd < 0) break; pos = cEnd
            } else pos = gt + 1
        }
        val scriptSrc = if (hashes.isEmpty()) "'none'" else hashes.joinToString(" ")
        return "default-src 'none'; script-src $scriptSrc; style-src 'unsafe-inline'; " +
            "img-src 'self' blob:; manifest-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
    }

    private fun skipHtmlComment(s: String, lt: Int): Int {
        val n = s.length
        if (lt + 4 < n && s[lt + 4] == '>') return lt + 5
        if (s.startsWith("--->", lt + 2)) return lt + 6
        var i = lt + 4
        while (i + 2 < n) {
            if (s[i] == '-' && s[i + 1] == '-') {
                if (s[i + 2] == '>') return i + 3
                if (s[i + 2] == '!' && i + 3 < n && s[i + 3] == '>') return i + 4
            }
            i++
        }
        return -1
    }
    private fun scanHtmlTagEnd(s: String, from: Int): Int {
        val n = s.length; var i = from
        while (i < n) {
            while (i < n && (isHtmlAsciiWhitespace(s[i]) || s[i] == '/')) i++
            if (i >= n) return -1; if (s[i] == '>') return i
            while (i < n && !isHtmlAsciiWhitespace(s[i]) && s[i] != '/' && s[i] != '=' && s[i] != '>') i++
            while (i < n && isHtmlAsciiWhitespace(s[i])) i++
            if (i < n && s[i] == '=') {
                i++; while (i < n && isHtmlAsciiWhitespace(s[i])) i++
                if (i >= n) return -1
                val ch = s[i]
                if (ch == '"' || ch == '\'') { i++; val qEnd = s.indexOf(ch, i); if (qEnd < 0) return -1; i = qEnd + 1 }
                else while (i < n && !isHtmlAsciiWhitespace(s[i]) && s[i] != '>') i++
            }
        }
        return -1
    }
    private fun findHtmlRawEndTag(lower: String, from: Int, tag: String): Pair<Int, Int> {
        val needle = "</$tag"; var scan = from
        while (scan < lower.length) {
            val cand = lower.indexOf(needle, scan); if (cand < 0) return -1 to -1
            val after = cand + needle.length
            if (after < lower.length && isScriptOpenBoundary(lower[after])) {
                val endGt = if (lower[after] == '>') after else scanHtmlTagEnd(lower, after)
                return if (endGt < 0) (-1 to -1) else (cand to (endGt + 1))
            }
            scan = after
        }
        return -1 to -1
    }

    private fun normalizeHtmlLineEndings(raw: String): String {
        if (raw.indexOf('\r') < 0) return raw
        val sb = StringBuilder(raw.length)
        var i = 0; val len = raw.length
        while (i < len) {
            val ch = raw[i++]
            if (ch == '\r') { if (i < len && raw[i] == '\n') i++; sb.append('\n') } else sb.append(ch)
        }
        return sb.toString()
    }

    private fun isHtmlAsciiWhitespace(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\n' || ch == '\u000C' || ch == '\r'
    private fun isScriptOpenBoundary(ch: Char): Boolean = ch == '>' || ch == '/' || isHtmlAsciiWhitespace(ch)

    fun parseHttpRequestTarget(raw: String): Triple<String, Map<String, String>, String?>? {
        if (raw.isEmpty()) return null
        if (raw[0] == '/') return WebRemoteProtocol.splitAndDecodeTarget(raw)?.let { Triple(it.first, it.second, null) }
        if (raw.any { it.code !in 0x21..0x7E || it == '#' || it == '\\' }) return null
        val sep = raw.indexOf("://")
        if (sep <= 0 || !raw.substring(0, sep).equals("http", ignoreCase = true)) return null
        val rest = raw.substring(sep + 3)
        val end = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val auth = rest.substring(0, end)
        if (auth.isEmpty() || auth.indexOf('@') >= 0 || !WebRemoteProtocol.isValidHttpHostSyntax(auth)) return null
        val tail = rest.substring(end)
        val origin = when { tail.isEmpty() -> "/"; tail[0] == '?' -> "/$tail"; else -> tail }
        return WebRemoteProtocol.splitAndDecodeTarget(origin)?.let { Triple(it.first, it.second, auth) }
    }

    fun classifyTransferEncoding(values: List<String>, hasContentLength: Boolean, isHttp10: Boolean): Int {
        if (values.isEmpty()) return 0
        if (hasContentLength || isHttp10) return 400
        val tokens = ArrayList<String>(2)
        for (hdr in values) {
            for (part in hdr.split(',')) {
                val tok = part.trim { it == ' ' || it == '\t' }.lowercase(Locale.ROOT)
                if (!WebRemoteProtocol.isHttpToken(tok)) return 400
                tokens.add(tok)
            }
        }
        if (tokens.isEmpty() || tokens.last() != "chunked" || tokens.count { it == "chunked" } != 1) return 400
        return if (tokens.size == 1) 1 else 501
    }

    fun applyRemoteConfigPatchDetailed(
        current: LauncherState, params: Map<String, Any?>, searchCity: (String) -> Pair<WeatherConfig?, String>
    ): Pair<LauncherState?, String> {
        var nextF = current.features; var nextA = current.appearance
        val hasCity = params.containsKey("weatherCity")
        val hasCoords = params.containsKey("weatherLat") || params.containsKey("weatherLon")
        if (!hasCity && hasCoords) return null to "invalid_coordinates"
        var pendingGeocodeCity: String? = null
        if (hasCity) {
            val rawCity = params["weatherCity"] as? String ?: return null to "invalid_city"
            if (WebRemoteProtocol.hasForbiddenTextChar(rawCity)) return null to "invalid_city"
            if (rawCity.isEmpty()) {
                if (hasCoords) return null to "invalid_coordinates"
                nextF = nextF.copy(weather = WeatherConfig())
            } else {
                val city = sanitizeAndTruncateText(rawCity, 64)
                if (city.isEmpty()) return null to "invalid_city"
                if (hasCoords) {
                    val lat = MiniJson.asDouble(params["weatherLat"]); val lon = MiniJson.asDouble(params["weatherLon"])
                    if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null to "invalid_coordinates"
                    nextF = nextF.copy(weather = WeatherConfig(city, lat, lon))
                } else pendingGeocodeCity = city
            }
        }
        if (params.containsKey("wolMac")) {
            val rawMac = params["wolMac"] as? String ?: return null to "invalid_mac"
            if (WebRemoteProtocol.hasControlChar(rawMac)) return null to "invalid_mac"
            val trimmed = rawMac.trim { it == ' ' }
            val norm = if (trimmed.isEmpty()) "" else CustomShortcuts.normalizeMac(trimmed) ?: return null to "invalid_mac"
            nextF = nextF.copy(wol = nextF.wol.copy(mac = norm))
        }
        if (params.containsKey("wolBroadcastIp")) {
            val rawBcast = params["wolBroadcastIp"] as? String ?: return null to "invalid_broadcast_ip"
            if (WebRemoteProtocol.hasControlChar(rawBcast)) return null to "invalid_broadcast_ip"
            val norm = CustomShortcuts.normalizeLanBroadcastIpOrNull(rawBcast.trim { it == ' ' }) ?: return null to "invalid_broadcast_ip"
            nextF = nextF.copy(wol = nextF.wol.copy(broadcastIp = norm))
        }
        if (params.containsKey("wolName")) {
            val rawName = params["wolName"] as? String ?: return null to "invalid_wol_name"
            if (WebRemoteProtocol.hasForbiddenTextChar(rawName)) return null to "invalid_wol_name"
            val clean = sanitizeAndTruncateText(rawName, 32)
            if (clean.isEmpty()) return null to "invalid_wol_name"
            nextF = nextF.copy(wol = nextF.wol.copy(name = clean))
        }
        val ns = parseNightHourPair(params, "nightStart", "nightStartHour")
        if (ns < -1) return null to "invalid_night_hours"
        if (ns >= 0) nextF = nextF.copy(night = nextF.night.copy(startHour = ns))
        val ne = parseNightHourPair(params, "nightEnd", "nightEndHour")
        if (ne < -1) return null to "invalid_night_hours"
        if (ne >= 0) nextF = nextF.copy(night = nextF.night.copy(endHour = ne))
        if ((ns >= 0 || ne >= 0) && nextF.night.startHour == nextF.night.endHour) return null to "invalid_night_hours"
        if (params.containsKey("nightDimPercent")) {
            val nd = MiniJson.asInt(params["nightDimPercent"])?.takeIf { it in 30..82 } ?: return null to "invalid_night_dim"
            nextF = nextF.copy(night = nextF.night.copy(nightDimPercent = nd))
        }
        val sunKey = when { params.containsKey("useSunSchedule") -> "useSunSchedule"; params.containsKey("nightUseSunSchedule") -> "nightUseSunSchedule"; else -> null }
        if (sunKey != null) nextF = nextF.copy(night = nextF.night.copy(useSunSchedule = params[sunKey] as? Boolean ?: return null to "invalid_action"))
        if (params.containsKey("sleepHdmiOff")) nextF = nextF.copy(sleepHdmiOff = params["sleepHdmiOff"] as? Boolean ?: return null to "invalid_action")
        if (params.containsKey("wallpaperLocked")) nextA = nextA.copy(wallpaperLocked = params["wallpaperLocked"] as? Boolean ?: return null to "invalid_action")
        if (params.containsKey("dockPinnedOnly")) nextA = nextA.copy(dockPinnedOnly = params["dockPinnedOnly"] as? Boolean ?: return null to "invalid_action")
        if (params.containsKey("showClock")) nextA = nextA.copy(showClock = params["showClock"] as? Boolean ?: return null to "invalid_action")
        if (params.containsKey("wallpaperIntervalMin")) {
            val wpMin = MiniJson.asInt(params["wallpaperIntervalMin"])?.takeIf { it in 0..AppearanceState.MAX_WP_INTERVAL_MIN } ?: return null to "invalid_wallpaper_interval"
            nextA = nextA.copy(wallpaperIntervalMin = wpMin)
        }
        if (params.containsKey("dimPercent")) {
            val dp = MiniJson.asInt(params["dimPercent"])?.takeIf { it in 0..70 } ?: return null to "invalid_dim_percent"
            nextA = nextA.copy(dimPercent = dp)
        }
        if (params.containsKey("ambientTimeoutMin")) {
            val amb = MiniJson.asInt(params["ambientTimeoutMin"])?.takeIf { it in 0..AppearanceState.MAX_AMBIENT_MIN } ?: return null to "invalid_ambient_timeout"
            nextA = nextA.copy(ambientTimeoutMin = amb)
        }
        if (params.containsKey("wallpaperSource")) nextA = nextA.copy(wallpaperSource = parseConfigEnum(params["wallpaperSource"], WallpaperSource.entries) ?: return null to "invalid_wallpaper_source")
        if (params.containsKey("homeMode")) nextA = nextA.copy(homeMode = parseConfigEnum(params["homeMode"], HomeMode.entries) ?: return null to "invalid_home_mode")
        if (params.containsKey("clockStyle")) nextA = nextA.copy(clockStyle = parseConfigEnum(params["clockStyle"], AmbientClockStyle.entries) ?: return null to "invalid_clock_style")
        if (pendingGeocodeCity != null) {
            val (found, searchErr) = searchCity(pendingGeocodeCity)
            val cleanFound = found?.let { sanitizeAndTruncateText(it.cityName, 64) }.orEmpty()
            if (found == null || !found.isConfigured || cleanFound.isEmpty()) return null to searchErr.ifEmpty { "city_not_found" }
            nextF = nextF.copy(weather = found.copy(cityName = cleanFound))
        }
        if (!nextF.weather.isConfigured || nextF.weather != current.features.weather) {
            nextF = nextF.copy(night = nextF.night.copy(sunriseMin = NightConfig.UNSET_SOLAR_MIN, sunsetMin = NightConfig.UNSET_SOLAR_MIN))
        }
        return current.copy(appearance = nextA, features = nextF) to "config_saved"
    }

    private fun <T : Enum<T>> parseConfigEnum(raw: Any?, entries: List<T>): T? {
        val s = raw as? String ?: return null
        if (WebRemoteProtocol.hasControlChar(s)) return null
        val key = s.trim { it == ' ' }.uppercase(Locale.ROOT)
        return entries.firstOrNull { it.name == key }
    }

    private fun parseNightHourPair(params: Map<String, Any?>, keyA: String, keyB: String): Int {
        val hasA = params.containsKey(keyA); val hasB = params.containsKey(keyB)
        if (!hasA && !hasB) return -1
        val a = if (hasA) MiniJson.asInt(params[keyA])?.takeIf { it in 0..23 } ?: return -2 else -1
        val b = if (hasB) MiniJson.asInt(params[keyB])?.takeIf { it in 0..23 } ?: return -2 else -1
        return if (hasA && hasB && a != b) -2 else if (hasA) a else b
    }

    private fun isValidAfrRate(d: Double): Boolean = d == 0.0 || d in 23.0..120.0
    private fun ratesConflict(a: Double, b: Double, tol: Double): Boolean = (a == 0.0) != (b == 0.0) || abs(a - b) > tol

    fun parseAfrRate(params: Map<String, Any?>): Double? {
        val rr = params["refreshRate"]?.let { MiniJson.asDouble(it)?.takeIf(::isValidAfrRate) ?: return null }
        val rrStr = params["refreshRateStr"]?.let { raw ->
            val s = (raw as? String)?.trim { it == ' ' } ?: return null
            if (!DECIMAL_RATE_REGEX.matches(s)) return null
            s.toDoubleOrNull()?.takeIf(::isValidAfrRate) ?: return null
        }
        val fps = params["fps"]?.let { MiniJson.asDouble(it)?.takeIf(::isValidAfrRate) ?: return null }
        val mode = params["mode"]?.let { MiniJson.asDouble(it)?.takeIf(::isValidAfrRate) ?: return null }
        if (rr != null && rrStr != null && ratesConflict(rr, rrStr, AFR_EXACT_TOLERANCE_HZ)) return null
        if (fps != null && mode != null && ratesConflict(fps, mode, AFR_SNAP_TOLERANCE_HZ)) return null
        val exact = rr ?: rrStr
        if (exact != null) {
            if ((fps != null && ratesConflict(exact, fps, AFR_SNAP_TOLERANCE_HZ)) ||
                (mode != null && ratesConflict(exact, mode, AFR_SNAP_TOLERANCE_HZ))
            ) return null
            return exact
        }
        return fps ?: mode
    }

    fun formatRefreshRate(rate: Float): String = if (!rate.isFinite() || rate <= 0f) "" else formatPositiveRate(BigDecimal(rate.toString()))
    fun formatRefreshRateDouble(rate: Double): String = if (!rate.isFinite() || rate <= 0.0) "" else formatPositiveRate(BigDecimal(rate.toString()))

    private fun formatPositiveRate(raw: BigDecimal): String {
        val rounded = raw.setScale(6, RoundingMode.HALF_UP)
        return if (rounded.signum() <= 0) "" else rounded.stripTrailingZeros().toPlainString()
    }

    private fun matchStandardTvRate(rate: Double): Double? =
        STANDARD_TV_RATES.filter { abs(it - rate) <= 0.03 }.minByOrNull { abs(it - rate) }

    fun resolveAfrTarget(
        params: Map<String, Any?>, rate: Double, supportedModes: List<Triple<Int, Int, Float>>, curW: Int, curH: Int
    ): AfrTarget? {
        val valid = supportedModes.filter { it.first in 640..4096 && it.second in 480..2160 && it.third.isFinite() && it.third in 23.0f..120.0f }
        if (params.containsKey("w") || params.containsKey("h")) {
            val w = MiniJson.asInt(params["w"]) ?: return null; val h = MiniJson.asInt(params["h"]) ?: return null
            if (w !in 640..4096 || h !in 480..2160) return null
            val best = valid.filter { it.first == w && it.second == h }.minByOrNull { abs(it.third.toDouble() - rate) }
            if (best != null && abs(best.third.toDouble() - rate) <= AFR_SNAP_TOLERANCE_HZ) return AfrTarget(w, h, best.third, formatRefreshRate(best.third))
            val snapped = matchStandardTvRate(rate) ?: return null
            return AfrTarget(w, h, snapped.toFloat(), formatRefreshRateDouble(snapped))
        }
        val close = valid.filter { abs(it.third.toDouble() - rate) <= AFR_SNAP_TOLERANCE_HZ }
        if (close.isNotEmpty()) {
            val exact = close.filter { abs(it.third.toDouble() - rate) <= AFR_EXACT_TOLERANCE_HZ }
            val pool = if (exact.isNotEmpty()) exact else close
            val minDiff = pool.minOf { abs(it.third.toDouble() - rate) }
            val tier = pool.filter { abs(it.third.toDouble() - rate) <= minDiff + 0.002 }
            val chosen = if (curW in 640..4096 && curH in 480..2160) {
                tier.firstOrNull { it.first == curW && it.second == curH } ?: tier.maxByOrNull { it.first.toLong() * it.second.toLong() }!!
            } else tier.maxByOrNull { it.first.toLong() * it.second.toLong() }!!
            return AfrTarget(chosen.first, chosen.second, chosen.third, formatRefreshRate(chosen.third))
        }
        val snapped = matchStandardTvRate(rate) ?: return null
        val dims = if (curW in 640..4096 && curH in 480..2160) (curW to curH) else (1920 to 1080)
        return AfrTarget(dims.first, dims.second, snapped.toFloat(), formatRefreshRateDouble(snapped))
    }

    fun selectBestAfrDimensionsInt(modes: List<Triple<Int, Int, Int>>, curW: Int, curH: Int, fps: Int): Pair<Int, Int> {
        val valid = modes.filter { it.first in 640..4096 && it.second in 480..2160 && it.third == fps }
        if (curW in 640..4096 && curH in 480..2160) valid.firstOrNull { it.first == curW && it.second == curH }?.let { return it.first to it.second }
        valid.maxByOrNull { it.first.toLong() * it.second.toLong() }?.let { return it.first to it.second }
        return if (curW in 640..4096 && curH in 480..2160) (curW to curH) else (1920 to 1080)
    }

    fun formatDisplayModes(modes: List<Triple<Int, Int, Float>>): List<Map<String, Any?>> = modes.mapNotNull { (w, h, rate) ->
        if (!rate.isFinite() || rate <= 0f) null
        else linkedMapOf<String, Any?>("w" to w, "h" to h, "fps" to rate.roundToInt(), "refreshRate" to rate, "refreshRateStr" to formatRefreshRate(rate))
    }

    fun nextPasteAckNonce(): String = String.format(Locale.US, "%08x", NONCE_RNG.nextInt())

    private fun parseExactNonNegLong(raw: Any?): Long? = when (raw) {
        is Long -> raw.takeIf { it >= 0L }; is Int -> raw.toLong().takeIf { it >= 0L }
        is Short -> raw.toLong().takeIf { it >= 0L }; is Byte -> raw.toLong().takeIf { it >= 0L }
        else -> null
    }

    fun readPasteAck(file: File, trustedRoot: Path? = null): PasteAck? {
        val obj = readSmallRegularUtf8(file, trustedRoot)?.let(MiniJson::parseObject) ?: return null
        val ok = obj["ok"] as? Boolean ?: return null
        val rc = MiniJson.asInt(obj["rc"]) ?: if (ok) 0 else 1
        val seq = if (obj["seq"] == null) -1L else (parseExactNonNegLong(obj["seq"]) ?: return null)
        return PasteAck(ok = ok, rc = rc, seq = seq, ack = (obj["ack"] as? String).orEmpty().trim())
    }

    fun isMatchingPasteAck(
        ack: PasteAck, expectedNonce: String?, prevSeq: Long, fileRecreated: Boolean,
        fileMtime: Long, prevMtime: Long, fileKey: Any? = null, prevFileKey: Any? = null
    ): Boolean {
        if (expectedNonce != null) return ack.ack.isNotEmpty() && ack.ack.equals(expectedNonce, ignoreCase = true)
        if (ack.seq > prevSeq && ack.seq >= 0L) return true
        if (fileRecreated) return true
        val idChanged = fileKey != null && prevFileKey != null && fileKey != prevFileKey
        return idChanged || ((fileMtime != prevMtime) && (prevSeq < 0L || (ack.seq >= 0L && ack.seq != prevSeq)))
    }

    fun hasUnsafeBridgeAncestor(path: Path, trustedRoot: Path? = null): Boolean =
        WallpaperWeatherHelpers.hasUnsafeAncestor(path, trustedRoot)

    private fun resolveSafeBridgeChild(dir: File?, fileName: String, trustedRoot: Path? = null): Path? {
        if (dir == null || fileName.isEmpty() || fileName == "." || fileName == ".." ||
            fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0 || fileName.indexOf(':') >= 0 ||
            fileName.indexOf('\u0000') >= 0 || WebRemoteProtocol.hasForbiddenTextChar(fileName)
        ) return null
        return try {
            val dirPath = dir.toPath()
            if (hasUnsafeBridgeAncestor(dirPath, trustedRoot)) return null
            val dirAttrs = Files.readAttributes(dirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!dirAttrs.isDirectory || dirAttrs.isSymbolicLink || dirAttrs.isOther) return null
            val target = dirPath.resolve(fileName)
            val parent = target.toAbsolutePath().parent ?: return null
            if (target.fileName?.toString() != fileName || hasUnsafeBridgeAncestor(parent, trustedRoot) ||
                WallpaperWeatherHelpers.isSymlinkOrJunction(target) || parent.toRealPath() != dirPath.toRealPath()
            ) return null
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && readRegularAttrsNoFollow(target) == null) return null
            target
        } catch (_: Throwable) { null }
    }

    private fun readRegularAttrsNoFollow(path: Path): BasicFileAttributes? = try {
        val a = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (a.isRegularFile && !a.isSymbolicLink && !a.isOther) a else null
    } catch (_: Throwable) { null }

    fun preparePasteAck(dir: File?, fileName: String, trustedRoot: Path? = null): PasteAckPrep? {
        val ackPath = resolveSafeBridgeChild(dir, fileName, trustedRoot) ?: return null
        val ackFile = ackPath.toFile()
        val prevSeq = readPasteAck(ackFile, trustedRoot)?.seq ?: -1L
        val deletedOld = try { Files.deleteIfExists(ackPath) } catch (_: Throwable) { false }
        val remAttrs = if (!deletedOld) readRegularAttrsNoFollow(ackPath) else null
        return PasteAckPrep(ackFile, prevSeq, deletedOld, remAttrs?.lastModifiedTime()?.toMillis() ?: -1L, remAttrs?.fileKey(), trustedRoot)
    }

    fun awaitPasteAck(
        prep: PasteAckPrep, expectedNonce: String?, timeoutMs: Long, pollMs: Long,
        isShutDown: AtomicBoolean, clockMs: () -> Long, sleepFn: (Long) -> Boolean
    ): PasteAckOutcome {
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return PasteAckOutcome.SHUTDOWN
        val ackPath = try { prep.file.toPath() } catch (_: InvalidPathException) { return PasteAckOutcome.ACK_FAILED }
        val safeTimeout = timeoutMs.coerceAtLeast(0L); val safePoll = pollMs.coerceIn(1L, 1000L); val start = clockMs()
        while (!isShutDown.get() && !Thread.currentThread().isInterrupted) {
            val parent = try { ackPath.toAbsolutePath().parent } catch (_: Throwable) { null }
            if (parent == null || WallpaperWeatherHelpers.isSymlinkOrJunction(parent) || hasUnsafeBridgeAncestor(ackPath, prep.trustedRoot)) return PasteAckOutcome.ACK_FAILED
            val attrs = readRegularAttrsNoFollow(ackPath)
            if (attrs != null) {
                val parsed = readPasteAck(prep.file, prep.trustedRoot)
                if (parsed != null && isMatchingPasteAck(
                        parsed, expectedNonce, prep.prevSeq, prep.deletedOld,
                        attrs.lastModifiedTime().toMillis(), prep.prevMtime, attrs.fileKey(), prep.prevFileKey
                    )
                ) return if (parsed.ok) PasteAckOutcome.ACK_OK else PasteAckOutcome.ACK_FAILED
            }
            val elapsed = clockMs() - start
            if (elapsed < 0L || elapsed >= safeTimeout) return PasteAckOutcome.TIMEOUT
            if (!sleepFn(minOf(safePoll, safeTimeout - elapsed).coerceAtLeast(1L))) {
                return if (isShutDown.get() || Thread.currentThread().isInterrupted) PasteAckOutcome.SHUTDOWN else PasteAckOutcome.TIMEOUT
            }
        }
        return PasteAckOutcome.SHUTDOWN
    }

    fun runClipboardSync(
        text: String, timeoutMs: Long, isShutDown: AtomicBoolean, isMainThread: () -> Boolean,
        writer: (String) -> Boolean, postOnMain: (Runnable) -> Boolean, removeCallbacks: (Runnable) -> Unit
    ): Boolean {
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return false
        if (isMainThread()) return writer(text)
        val latch = CountDownLatch(1); val ok = AtomicBoolean(false); val settled = AtomicBoolean(false)
        val task = Runnable { try { if (settled.compareAndSet(false, true) && !isShutDown.get()) ok.set(writer(text)) } finally { latch.countDown() } }
        if (!postOnMain(task)) return false
        val done = try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!done) {
            val wonCancel = settled.compareAndSet(false, true); removeCallbacks(task)
            if (!wonCancel) try { latch.await(100L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            return false
        }
        return ok.get()
    }

    fun prepareScreenshotFiles(dir: File?, shotName: String, errName: String, trustedRoot: Path? = null): ScreenshotPrep? {
        val shotPath = resolveSafeBridgeChild(dir, shotName, trustedRoot) ?: return null
        val errPath = resolveSafeBridgeChild(dir, errName, trustedRoot) ?: return null
        val delShot = try { Files.deleteIfExists(shotPath) } catch (_: Throwable) { false }
        val prevShotMtime = if (!delShot) readRegularAttrsNoFollow(shotPath)?.lastModifiedTime()?.toMillis() ?: -1L else -1L
        val delErr = try { Files.deleteIfExists(errPath) } catch (_: Throwable) { false }
        val prevErrMtime = if (!delErr) readRegularAttrsNoFollow(errPath)?.lastModifiedTime()?.toMillis() ?: -1L else -1L
        return ScreenshotPrep(dir!!, shotPath.toFile(), errPath.toFile(), delShot, prevShotMtime, delErr, prevErrMtime, trustedRoot)
    }

    fun readScreenshotError(file: File, trustedRoot: Path? = null): String? {
        val text = readSmallRegularUtf8(file, trustedRoot) ?: return null
        val obj = MiniJson.parseObject(text) ?: return "screenshot_failed"
        if (obj["ok"] == true) return null
        val rawErr = (obj["error"] as? String)?.trim().orEmpty()
        return when {
            rawErr == "screenshot_timeout" || rawErr == "screencap_timeout" -> "screenshot_timeout"
            rawErr == "debounced" || rawErr == "screenshot_rate_limited" -> "screenshot_rate_limited"
            BRIDGE_CODE_REGEX.matches(rawErr) -> rawErr
            else -> "screenshot_failed"
        }
    }

    private fun readSmallRegularUtf8(file: File, trustedRoot: Path? = null): String? = try {
        val p = file.toPath(); val parent = p.toAbsolutePath().parent
        val unsafe = parent == null || hasUnsafeBridgeAncestor(p, trustedRoot)
        val attrs = if (unsafe) null else readRegularAttrsNoFollow(p)
        if (attrs == null || attrs.size() !in 1L..MAX_BRIDGE_META_BYTES) null else {
            val limit = MAX_BRIDGE_META_BYTES.toInt(); val buf = ByteArray(limit + 1); var total = 0
            Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS).use { inp ->
                while (total <= limit) { val n = inp.read(buf, total, buf.size - total); if (n < 0) break; if (n > 0) total += n }
            }
            if (total !in 1..limit) null else WebRemoteProtocol.decodeUtf8Strict(buf.copyOf(total))
        }
    } catch (_: Throwable) { null }

    fun readLiteProcMetrics(procDir: File, thermalDir: File): LiteProcMetrics {
        val uptimeSec = parseUptimeSec(readFirstLineQuiet(File(procDir, "uptime")))
        val (memTotalKb, memAvailKb) = readMemInfoKb(File(procDir, "meminfo"))
        return LiteProcMetrics(readSocTempC(thermalDir), memAvailKb / 1024L, memTotalKb / 1024L, uptimeSec)
    }

    private fun parseUptimeSec(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val token = raw.trim().takeWhile { it != ' ' && it != '\t' && it != '\r' && it != '\n' }
        if (token.isEmpty() || token.startsWith('-')) return 0L
        val whole = token.substringBefore('.')
        return if (whole.isNotEmpty() && whole.all { it in '0'..'9' }) whole.toLongOrNull()?.coerceAtLeast(0L) ?: 0L else 0L
    }

    private fun readMemInfoKb(file: File): Pair<Long, Long> {
        var total = 0L; var avail = 0L
        try {
            if (file.isFile && file.canRead()) file.bufferedReader().use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (total == 0L && line.startsWith("MemTotal:")) total = parseFirstUnsignedLong(line)
                    else if (avail == 0L && line.startsWith("MemAvailable:")) avail = parseFirstUnsignedLong(line)
                    if (total > 0L && avail > 0L) break
                }
            }
        } catch (_: Throwable) {}
        return if (total <= 0L) 0L to 0L else total to avail.coerceIn(0L, total)
    }

    private fun parseFirstUnsignedLong(line: String): Long {
        val sb = StringBuilder(); var started = false
        for (i in line.indices) {
            val ch = line[i]
            if (!started && ch == '-' && i + 1 < line.length && line[i + 1] in '0'..'9') return 0L
            if (ch in '0'..'9') { sb.append(ch); started = true } else if (started) break
        }
        return sb.toString().toLongOrNull() ?: 0L
    }

    private fun readSocTempC(thermalDir: File): Float? {
        val zones = try {
            thermalDir.listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") }
                ?.sortedBy { it.name.removePrefix("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE }
        } catch (_: Throwable) { null }.orEmpty()
        if (zones.isEmpty()) {
            val t = readFirstLineQuiet(File(thermalDir, "thermal_zone0/type"))?.lowercase(Locale.ROOT).orEmpty()
            return if (t.isNotEmpty() && THERMAL_SKIP_KEYWORDS.any { t.contains(it) }) null else parseThermalTempC(readFirstLineQuiet(File(thermalDir, "thermal_zone0/temp")))
        }
        var firstValid: Float? = null
        for (zone in zones) {
            val type = readFirstLineQuiet(File(zone, "type"))?.lowercase(Locale.ROOT).orEmpty()
            if (type.isNotEmpty() && THERMAL_SKIP_KEYWORDS.any { type.contains(it) }) continue
            val temp = parseThermalTempC(readFirstLineQuiet(File(zone, "temp"))) ?: continue
            if (type.isNotEmpty() && THERMAL_PREFER_KEYWORDS.any { type.contains(it) }) return temp
            if (firstValid == null) firstValid = temp
        }
        return firstValid
    }

    private fun parseThermalTempC(raw: String?): Float? {
        val v = raw?.trim()?.toFloatOrNull() ?: return null
        val c = if (v > 1000f) v / 1000f else v
        return if (c in 1.0f..125.0f) c else null
    }
    private fun readFirstLineQuiet(file: File): String? = try { if (!file.isFile || !file.canRead()) null else file.bufferedReader().use { it.readLine()?.trim() } } catch (_: Throwable) { null }

    fun buildTelemetryMap(d: DiagnosticsSnapshot): Map<String, Any?> = linkedMapOf(
        "socTempC" to d.socTempC, "cpuGov" to d.cpuGov, "cpuFreqMhz" to d.cpuFreqMhz, "gpuFreqMhz" to d.gpuFreqMhz,
        "memAvailMb" to d.memAvailMb, "memTotalMb" to d.memTotalMb, "storageAvailMb" to d.storageAvailMb, "storageTotalMb" to d.storageTotalMb,
        "torrServeUp" to d.torrServeUp, "torrServeInstalled" to d.torrServeInstalled, "uptimeSec" to d.uptimeSec,
        "ssid" to d.status.ssid, "ip" to d.status.ip, "rssi" to d.status.rssi, "linkSpeedMbps" to d.status.linkSpeedMbps
    )
    fun formatNowPlayingMap(np: NowPlayingState): Map<String, Any?> = linkedMapOf(
        "active" to true, "playing" to np.isPlaying, "title" to np.displayTitle, "artist" to np.artist, "appLabel" to np.appLabel, "packageName" to np.packageName
    )
    fun buildStatusAppLists(
        visibleApps: List<AppEntry>, rawApps: List<AppEntry>, pinnedSet: Set<String>, hiddenSet: Set<String>, canForceStopFn: (String) -> Boolean
    ): Pair<List<Map<String, Any?>>, List<Map<String, Any?>>> {
        val apps = ArrayList<Map<String, Any?>>(visibleApps.size)
        for (a in visibleApps) apps.add(linkedMapOf("package" to a.packageName, "label" to a.label, "virtual" to a.isVirtual, "pinned" to (a.packageName in pinnedSet), "canForceStop" to (!a.isVirtual && canForceStopFn(a.packageName)), "hidden" to false))
        val hiddenApps = rawApps.filter { it.packageName in hiddenSet }.distinctBy { it.packageName }.sortedBy { it.label.lowercase(Locale.ROOT) }
        if (hiddenApps.isEmpty()) return apps to apps
        val allApps = ArrayList<Map<String, Any?>>(apps.size + hiddenApps.size).apply { addAll(apps) }
        for (a in hiddenApps) allApps.add(linkedMapOf("package" to a.packageName, "label" to a.label, "virtual" to a.isVirtual, "pinned" to (a.packageName in pinnedSet), "canForceStop" to (!a.isVirtual && canForceStopFn(a.packageName)), "hidden" to true))
        return apps to allApps
    }

    fun decideMediaTransportOp(action: String, isPlaying: Boolean?): String = when (action) {
        "media_pause" -> if (isPlaying == true) "pause" else "noop"
        "media_play" -> if (isPlaying == true) "noop" else "play"
        "media_play_pause" -> if (isPlaying == true) "pause" else "play"
        "media_next" -> "next"; "media_prev" -> "prev"; "media_rewind" -> "rewind"; "media_ff" -> "ff"; "media_stop" -> "stop"
        else -> ""
    }
}
