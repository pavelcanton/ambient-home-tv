package com.will.ambienthome.data

import android.os.SystemClock
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.WeatherConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Чистый маршрутизатор и шлюз безопасности LAN Web-пульта Ambient Home 3.0.2.
 * 100% JVM-тестируемый (монотонный clock с JVM-фолбэком):
 * - Constant-time проверка 6-значного PIN в заголовке X-Auth-Token для всех /api/ маршрутов (кроме /api/ping);
 * - Жёсткие лимиты размера (64 КБ JSON, 10 МБ обои), валидация имени файла и magic bytes JPEG/PNG.
 */
class LanWebRemoteRouter(
    private val backend: Backend,
    private val clockMs: () -> Long = { monotonicClockMs() }
) {

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String> = emptyMap(),
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0)
    )

    data class HttpResponse(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val extraHeaders: Map<String, String> = emptyMap()
    )

    interface Backend {
        fun currentPin(): String
        fun htmlShell(): ByteArray
        fun statusJson(): Map<String, Any?>
        fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String>
        fun dispatchApp(action: String, pkg: String): Pair<Boolean, String>
        fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String>
        fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String>
    }

    private var consecutiveAuthFailures: Int = 0
    private var authLocked: Boolean = false
    private var authLockoutStartMs: Long = 0L

    @Synchronized
    fun checkAuthForPath(path: String, headers: Map<String, String>): Int {
        if (!path.startsWith("/api/") || path == "/api/ping") return 0
        val now = clockMs()
        if (authLocked) {
            if ((now - authLockoutStartMs) in 0L until AUTH_LOCKOUT_MS) return 429
            authLocked = false
            consecutiveAuthFailures = 0
        }
        if (isAuthorizedHeaders(headers)) {
            consecutiveAuthFailures = 0
            return 0
        }
        if (++consecutiveAuthFailures >= MAX_AUTH_FAILURES) {
            authLocked = true
            authLockoutStartMs = now
        }
        return 401
    }

    fun route(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = true)

    internal fun routePreAuthenticated(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = false)

    private fun routeCore(req: HttpRequest, checkAuth: Boolean): HttpResponse {
        val method = req.method.uppercase(Locale.ROOT)
        val path = req.path
        if (method != "GET" && method != "POST") {
            return errResponse(405, "method_not_allowed", ALLOW_GET_POST)
        }
        if (path == "/" || path == "/index.html" || path == "/api/ping") {
            if (method != "GET") return errResponse(405, "method_not_allowed", ALLOW_GET)
            return if (path == "/api/ping") {
                jsonResponse(200, mapOf("ok" to true, "app" to "AmbientHome", "version" to "3.1.0"))
            } else {
                HttpResponse(200, CT_HTML, backend.htmlShell())
            }
        }
        if (!path.startsWith("/api/")) return errResponse(404, "not_found")
        if (checkAuth) {
            when (checkAuthForPath(path, req.headers)) {
                429 -> return errResponse(429, "rate_limited", RETRY_AFTER_15)
                401 -> return errResponse(401, "unauthorized")
            }
        }
        return routeAuthorizedApi(method, path, req)
    }

    private fun routeAuthorizedApi(method: String, path: String, req: HttpRequest): HttpResponse = when {
        method == "GET" && path == "/api/status" -> jsonResponse(200, backend.statusJson())
        method == "POST" && path == "/api/key" -> handleKey(req)
        method == "POST" && path == "/api/text" -> handleText(req)
        method == "POST" && path == "/api/launch" -> handleApp(req, "launch")
        method == "POST" && path == "/api/forcestop" -> handleApp(req, "forcestop")
        method == "POST" && path == "/api/action" -> handleAction(req)
        method == "POST" && path == "/api/config" -> handleConfig(req)
        method == "POST" && path == "/api/wallpaper" -> handleWallpaper(req)
        else -> errResponse(404, "not_found")
    }

    private fun handleKey(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        val code = MiniJson.asInt(obj["code"])
        if (code == null || code !in 1..300) return errResponse(400, "invalid_keycode")
        return resultResponse(backend.dispatchKeyOrText(keyCode = code, text = null))
    }

    private fun handleText(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        val text = obj["text"] as? String
        if (text.isNullOrEmpty() || text.length > MAX_TEXT_CHARS) return errResponse(400, "invalid_text")
        return resultResponse(backend.dispatchKeyOrText(keyCode = null, text = text))
    }

    private fun handleApp(req: HttpRequest, mode: String): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        val rawPkg = obj["package"] as? String
        if (rawPkg == null || hasControlChar(rawPkg)) return errResponse(400, "invalid_package")
        val pkg = rawPkg.trim { it == ' ' }
        if (!isValidPackageName(pkg)) return errResponse(400, "invalid_package")
        return resultResponse(backend.dispatchApp(mode, pkg))
    }

    private fun handleAction(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        val rawAction = obj["action"] as? String
        if (rawAction == null || hasControlChar(rawAction)) return errResponse(400, "invalid_action")
        val action = rawAction.trim { it == ' ' }.lowercase(Locale.ROOT)
        if (action.isEmpty() || action.length > 48) return errResponse(400, "invalid_action")
        return resultResponse(backend.dispatchAction(action, obj))
    }

    private fun handleConfig(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        return resultResponse(backend.dispatchAction("config", obj))
    }

    private fun handleWallpaper(req: HttpRequest): HttpResponse {
        if (req.body.isEmpty()) return errResponse(400, "empty_upload")
        if (req.body.size > MAX_UPLOAD_BYTES) return errResponse(413, "payload_too_large")
        val safeName = extractWallpaperFilename(req.headers, req.query)
            ?: return errResponse(400, "invalid_filename")
        if (!hasValidImageMagic(req.body, safeName)) return errResponse(400, "invalid_image_magic")
        return resultResponse(backend.saveWallpaper(safeName, req.body))
    }

    private fun isAuthorizedHeaders(headers: Map<String, String>): Boolean {
        val expected = backend.currentPin().trim { it == ' ' || it == '\t' }
        if (expected.length != 6 || expected.any { it !in '0'..'9' }) return false
        var providedRaw: String? = null
        var seen = 0
        for ((k, v) in headers) {
            if (k.equals("X-Auth-Token", ignoreCase = true)) {
                seen++
                providedRaw = v
            }
        }
        if (seen != 1 || providedRaw == null) return false
        if (providedRaw.any { (it.code < 0x20 && it != '\t') || it.code == 0x7F }) return false
        return constantTimeEquals(expected, providedRaw.trim { it == ' ' || it == '\t' })
    }

    private fun parseJsonBody(req: HttpRequest): Map<String, Any?>? {
        if (req.body.size > MAX_JSON_BYTES) return null
        val text = decodeUtf8Strict(req.body) ?: return null
        return MiniJson.parseObject(text)
    }

    private fun resultResponse(res: Pair<Boolean, String>): HttpResponse = if (res.first) {
        jsonResponse(200, mapOf("ok" to true, "message" to res.second))
    } else {
        jsonResponse(400, mapOf("ok" to false, "error" to res.second, "message" to res.second))
    }

    private fun errResponse(
        status: Int,
        code: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpResponse = jsonResponse(status, mapOf("ok" to false, "error" to code), extraHeaders)

    private fun jsonResponse(
        status: Int,
        payload: Map<String, Any?>,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpResponse =
        HttpResponse(status, CT_JSON, MiniJson.stringify(payload).toByteArray(Charsets.UTF_8), extraHeaders)

    companion object {
        const val MAX_JSON_BYTES = 64 * 1024
        const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024
        const val MAX_AUTH_FAILURES = 5
        const val AUTH_LOCKOUT_MS = 15_000L
        private const val MAX_TEXT_CHARS = 2000
        private const val MAX_QUERY_PARAMS = 64
        private const val CT_JSON = "application/json; charset=utf-8"
        private const val CT_HTML = "text/html; charset=utf-8"
        private val ALLOW_GET = mapOf("Allow" to "GET")
        private val ALLOW_GET_POST = mapOf("Allow" to "GET, POST")
        private val RETRY_AFTER_15 = mapOf("Retry-After" to "15")
        private val ALLOWED_AFR_FPS = intArrayOf(0, 24, 25, 30, 50, 60)
        private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]{3,128}$")
        private val SAFE_FILENAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}\\.(jpg|jpeg|png)$")
        private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        internal fun monotonicClockMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        internal fun hasControlChar(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }

        internal fun decodeUtf8Strict(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

        internal fun isValidPackageName(pkg: String): Boolean =
            SAFE_PKG_REGEX.matches(pkg) &&
                pkg.contains('.') &&
                !pkg.startsWith('.') &&
                !pkg.endsWith('.') &&
                !pkg.contains("..")

        internal fun extractWallpaperFilename(headers: Map<String, String>, query: Map<String, String>): String? {
            var headerVal: String? = null
            var seen = 0
            for ((k, v) in headers) {
                if (k.equals("X-Filename", ignoreCase = true)) {
                    seen++
                    headerVal = v
                }
            }
            if (seen > 1) return null
            return sanitizeWallpaperFilename(headerVal ?: query["name"].orEmpty())
        }

        /** RFC 3986 / RFC 9110 Host header validator: hostname / IPv4 / [IPv6] with optional :port (1..65535). */
        internal fun isValidHttpHost(raw: String): Boolean {
            if (raw.isEmpty() || raw.length > 255) return false
            if (raw.any { it.code !in 0x21..0x7E || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
                return false
            }
            if (raw[0] == '[') {
                val close = raw.indexOf(']')
                if (close <= 1 || !isValidIpv6Literal(raw.substring(1, close))) return false
                return close == raw.length - 1 || (raw[close + 1] == ':' && isValidPort(raw.substring(close + 2)))
            }
            if (raw.indexOf('[') >= 0 || raw.indexOf(']') >= 0) return false
            val colon = raw.indexOf(':')
            val hostPart = if (colon >= 0) {
                if (raw.indexOf(':', colon + 1) >= 0 || !isValidPort(raw.substring(colon + 1))) return false
                raw.substring(0, colon)
            } else raw
            if (hostPart.isEmpty() || hostPart.startsWith('.') || hostPart.contains("..")) return false
            val clean = if (hostPart.endsWith('.')) hostPart.dropLast(1) else hostPart
            if (clean.isEmpty()) return false
            val labels = clean.split('.')
            if (labels.all { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }) return isCanonicalIpv4(clean)
            return labels.all { lbl ->
                lbl.length in 1..63 && !lbl.startsWith('-') && !lbl.endsWith('-') &&
                    lbl.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' }
            }
        }

        private fun isValidPort(s: String): Boolean =
            s.length in 1..5 && s[0] != '0' && s.all { it in '0'..'9' } && (s.toIntOrNull() ?: 0) in 1..65535

        private fun isCanonicalIpv4(s: String): Boolean {
            val parts = s.split('.')
            if (parts.size != 4) return false
            return parts.all { p ->
                p.length in 1..3 && (p.length == 1 || p[0] != '0') &&
                    p.all { it in '0'..'9' } && (p.toIntOrNull() ?: -1) in 0..255
            }
        }

        private fun isValidIpv6Literal(s: String): Boolean {
            if (s.length < 2 || !s.contains(':') || s.contains(":::")) return false
            val dbl = s.indexOf("::")
            if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return false
            val halves = if (dbl >= 0) listOf(s.substring(0, dbl), s.substring(dbl + 2)) else listOf(s)
            var groups = 0
            for (hIdx in halves.indices) {
                val part = halves[hIdx]
                if (part.isEmpty()) continue
                if (part.startsWith(':') || part.endsWith(':')) return false
                val segs = part.split(':')
                for (i in segs.indices) {
                    val seg = segs[i]
                    if (seg.contains('.')) {
                        if (hIdx != halves.lastIndex || i != segs.lastIndex || !isCanonicalIpv4(seg)) return false
                        groups += 2
                    } else {
                        if (seg.length !in 1..4 || seg.any { hexVal(it) < 0 }) return false
                        groups++
                    }
                }
            }
            return if (dbl >= 0) groups < 8 else groups == 8
        }

        /** Strict RFC 9112 origin-form target + fail-closed UTF-8 query decoder (no #, no %00, no HPP dup keys). */
        internal fun splitAndDecodeTarget(raw: String): Pair<String, Map<String, String>>? {
            if (raw.isEmpty() || !raw.startsWith("/")) return null
            if (raw.any { it.code !in 0x21..0x7E || it == '#' } || raw.contains("%00", ignoreCase = true)) return null
            val qIdx = raw.indexOf('?')
            val path = if (qIdx < 0) raw else raw.substring(0, qIdx)
            val decodedPath = decodePercentUtf8(path, plusAsSpace = false) ?: return null
            if (decodedPath.indexOf('\u0000') >= 0) return null
            if (qIdx < 0) return path to emptyMap()
            val qs = raw.substring(qIdx + 1)
            if (qs.isEmpty()) return path to emptyMap()
            val pairs = qs.split('&')
            if (pairs.size > MAX_QUERY_PARAMS) return null
            val params = LinkedHashMap<String, String>()
            for (pair in pairs) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = decodePercentUtf8(if (eq >= 0) pair.substring(0, eq) else pair, plusAsSpace = true)
                    ?: return null
                val v = decodePercentUtf8(if (eq >= 0) pair.substring(eq + 1) else "", plusAsSpace = true)
                    ?: return null
                if (k.isEmpty() || k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) return null
                if (params.containsKey(k)) return null
                params[k] = v
            }
            return path to params
        }

        private fun decodePercentUtf8(s: String, plusAsSpace: Boolean): String? {
            val out = ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '+' && plusAsSpace) {
                    out.write(' '.code); i++
                } else if (ch == '%') {
                    if (i + 2 >= s.length) return null
                    val hi = hexVal(s[i + 1]); val lo = hexVal(s[i + 2])
                    if (hi < 0 || lo < 0) return null
                    out.write((hi shl 4) or lo); i += 3
                } else {
                    out.write(ch.code); i++
                }
            }
            return decodeUtf8Strict(out.toByteArray())
        }

        private fun hexVal(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        internal fun parseSleepTimerMinutes(params: Map<String, Any?>): Int? =
            MiniJson.asInt(params["minutes"])?.takeIf { it in 0..240 }

        internal fun parseAfrFps(params: Map<String, Any?>): Int? {
            val raw = when {
                params.containsKey("fps") -> params["fps"]
                params.containsKey("mode") -> params["mode"]
                else -> return null
            }
            return MiniJson.asInt(raw)?.takeIf { it in ALLOWED_AFR_FPS }
        }

        internal fun applyRemoteConfigPatch(
            current: LauncherState,
            params: Map<String, Any?>,
            searchCity: (String) -> WeatherConfig?
        ): Pair<LauncherState?, String> {
            var nextF = current.features
            var nextA = current.appearance
            val hasCity = params.containsKey("weatherCity")
            val hasCoords = params.containsKey("weatherLat") || params.containsKey("weatherLon")
            if (!hasCity && hasCoords) return null to "invalid_coordinates"
            if (hasCity) {
                val rawCity = params["weatherCity"] as? String ?: return null to "invalid_city"
                if (hasControlChar(rawCity)) return null to "invalid_city"
                val city = rawCity.trim { it == ' ' }
                nextF = when {
                    city.isEmpty() -> {
                        if (hasCoords) return null to "invalid_coordinates"
                        nextF.copy(weather = WeatherConfig())
                    }
                    hasCoords -> {
                        val lat = MiniJson.asDouble(params["weatherLat"])
                        val lon = MiniJson.asDouble(params["weatherLon"])
                        if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                            return null to "invalid_coordinates"
                        }
                        nextF.copy(weather = WeatherConfig(city.take(64), lat, lon))
                    }
                    else -> {
                        val found = searchCity(city) ?: return null to "city_not_found"
                        if (!found.isConfigured) return null to "city_not_found"
                        nextF.copy(weather = found)
                    }
                }
            }
            if (params.containsKey("wolMac")) {
                val rawMac = params["wolMac"] as? String ?: return null to "invalid_mac"
                if (hasControlChar(rawMac)) return null to "invalid_mac"
                val trimmed = rawMac.trim { it == ' ' }
                val norm = if (trimmed.isEmpty()) "" else CustomShortcuts.normalizeMac(trimmed)
                    ?: return null to "invalid_mac"
                nextF = nextF.copy(wol = nextF.wol.copy(mac = norm))
            }
            if (params.containsKey("wolName")) {
                val rawName = params["wolName"] as? String ?: return null to "invalid_wol_name"
                if (hasControlChar(rawName)) return null to "invalid_wol_name"
                val clean = rawName.trim { it == ' ' }.take(32).ifEmpty { nextF.wol.name }
                nextF = nextF.copy(wol = nextF.wol.copy(name = clean))
            }
            if (params.containsKey("nightStart")) {
                val s = MiniJson.asInt(params["nightStart"]) ?: return null to "invalid_night_hours"
                if (s !in 0..23) return null to "invalid_night_hours"
                nextF = nextF.copy(night = nextF.night.copy(startHour = s))
            }
            if (params.containsKey("nightEnd")) {
                val e = MiniJson.asInt(params["nightEnd"]) ?: return null to "invalid_night_hours"
                if (e !in 0..23) return null to "invalid_night_hours"
                nextF = nextF.copy(night = nextF.night.copy(endHour = e))
            }
            if (params.containsKey("clockStyle")) {
                val rawStyle = params["clockStyle"] as? String ?: return null to "invalid_clock_style"
                if (hasControlChar(rawStyle)) return null to "invalid_clock_style"
                val key = rawStyle.trim { it == ' ' }.uppercase(Locale.ROOT)
                val style = AmbientClockStyle.entries.firstOrNull { it.name == key }
                    ?: return null to "invalid_clock_style"
                nextA = nextA.copy(clockStyle = style)
            }
            return current.copy(appearance = nextA, features = nextF) to "config_saved"
        }

        /** Сравнение строк за постоянное время (защита от timing-атак на PIN). */
        fun constantTimeEquals(expected: String, actual: String): Boolean {
            val a = expected.toByteArray(Charsets.UTF_8)
            val b = actual.toByteArray(Charsets.UTF_8)
            var diff = a.size xor b.size
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = if (i < a.size) a[i].toInt() else 0
                val y = if (i < b.size) b[i].toInt() else 0
                diff = diff or (x xor y)
            }
            return diff == 0 && a.isNotEmpty()
        }

        /** Строгая санитизация имени файла обоев: запрещает .., /, \, пробелы, управляющие символы и лишние расширения. */
        fun sanitizeWallpaperFilename(raw: String): String? {
            if (hasControlChar(raw)) return null
            val trimmed = raw.trim { it == ' ' }
            if (trimmed.isEmpty() || trimmed.length > 70) return null
            if (trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) return null
            if (!SAFE_FILENAME_REGEX.matches(trimmed.lowercase(Locale.ROOT))) return null
            val dot = trimmed.lastIndexOf('.')
            return "${trimmed.substring(0, dot)}.${trimmed.substring(dot + 1).lowercase(Locale.ROOT)}"
        }

        /** Проверка сигнатурных байтов JPEG (FF D8 FF) или PNG (89 50 4E 47 0D 0A 1A 0A). */
        fun hasValidImageMagic(bytes: ByteArray, safeFileName: String): Boolean {
            val ext = safeFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when (ext) {
                "jpg", "jpeg" -> bytes.size >= 3 &&
                    bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
                "png" -> bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }
                "webp" -> bytes.size >= 12 &&
                    bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
                    bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
                    bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
                    bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
                else -> false
            }
        }

        internal fun hasValidImageFileHeader(
            file: File,
            minBytes: Long = 64L,
            maxBytes: Long = 35_000_000L
        ): Boolean {
            if (!file.isFile || !file.canRead() || file.length() !in minBytes..maxBytes) return false
            val head = ByteArray(12)
            val read = try {
                FileInputStream(file).use { s ->
                    var off = 0
                    while (off < head.size) {
                        val n = s.read(head, off, head.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    off
                }
            } catch (_: Throwable) {
                return false
            }
            return hasValidImageMagic(head.copyOf(read), file.name)
        }
    }
}
