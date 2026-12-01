package com.will.ambienthome.data

import android.os.SystemClock
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteProtocol
import java.io.File
import java.util.Locale

/**
 * Чистый маршрутизатор и шлюз безопасности LAN Web-пульта Ambient Home 3.2.0.
 * 100% JVM-тестируемый: делегирует протокол и per-IP rate limiting в WebRemoteProtocol.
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
        val body: ByteArray = ByteArray(0),
        val remoteIp: String = ""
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
        fun exportBackupJson(): String = "{}"
        fun importBackupJson(rawJson: String): Pair<Boolean, String> = false to "invalid_backup"
        fun dispatchDock(op: String, pkg: String, direction: String): Pair<Boolean, String> = false to "invalid_dock_op"
        fun captureScreenshotPng(): Pair<ByteArray?, String> = null to "screenshot_failed"
    }

    private val rateLimiter = WebRemoteProtocol.IpRateLimiter(
        maxFailures = MAX_AUTH_FAILURES,
        lockoutMs = AUTH_LOCKOUT_MS,
        maxEntries = WebRemoteProtocol.MAX_RATE_LIMIT_IPS,
        clockMs = clockMs
    )

    fun checkAuthForPath(path: String, headers: Map<String, String>, remoteIp: String = ""): Int {
        if (!path.startsWith("/api/") || path == "/api/ping") return 0
        return rateLimiter.evaluate(remoteIp) { isAuthorizedHeaders(headers) }
    }

    fun route(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = true)

    internal fun routePreAuthenticated(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = false)

    private fun routeCore(req: HttpRequest, checkAuth: Boolean): HttpResponse {
        val method = req.method.uppercase(Locale.ROOT)
        val path = req.path
        if (method != "GET" && method != "POST") {
            return errResponse(405, "method_not_allowed", ALLOW_GET_POST)
        }
        if (path == "/" || path == "/index.html" || path == "/manifest.json" || path == "/api/ping") {
            if (method != "GET") return errResponse(405, "method_not_allowed", ALLOW_GET)
            return when (path) {
                "/api/ping" -> jsonResponse(200, mapOf("ok" to true, "app" to "AmbientHome", "version" to APP_VERSION))
                "/manifest.json" -> HttpResponse(200, CT_MANIFEST, MANIFEST_BYTES)
                else -> HttpResponse(200, CT_HTML, backend.htmlShell())
            }
        }
        if (!path.startsWith("/api/")) return errResponse(404, "not_found")
        if (checkAuth) {
            when (checkAuthForPath(path, req.headers, req.remoteIp)) {
                429 -> return errResponse(429, "rate_limited", RETRY_AFTER_15)
                401 -> return errResponse(401, "unauthorized")
            }
        }
        return routeAuthorizedApi(method, path, req)
    }

    private fun routeAuthorizedApi(method: String, path: String, req: HttpRequest): HttpResponse = when {
        method == "GET" && path == "/api/status" -> jsonResponse(200, backend.statusJson())
        method == "GET" && path == "/api/backup" -> handleExportBackup()
        method == "POST" && path == "/api/backup" -> handleImportBackup(req)
        method == "POST" && path == "/api/dock" -> handleDock(req)
        method == "GET" && path == "/api/screenshot" -> handleScreenshot()
        method == "POST" && path == "/api/key" -> handleKey(req)
        method == "POST" && path == "/api/text" -> handleText(req)
        method == "POST" && path == "/api/launch" -> handleApp(req, "launch")
        method == "POST" && path == "/api/forcestop" -> handleApp(req, "forcestop")
        method == "POST" && path == "/api/action" -> handleAction(req)
        method == "POST" && path == "/api/config" -> handleConfig(req)
        method == "POST" && path == "/api/wallpaper" -> handleWallpaper(req)
        else -> errResponse(404, "not_found")
    }

    private fun handleExportBackup(): HttpResponse =
        HttpResponse(200, CT_JSON, backend.exportBackupJson().toByteArray(Charsets.UTF_8), BACKUP_DISPOSITION)

    private fun handleImportBackup(req: HttpRequest): HttpResponse {
        if (req.body.isEmpty() || req.body.size > MAX_JSON_BYTES) return errResponse(400, "invalid_backup")
        val raw = decodeUtf8Strict(req.body) ?: return errResponse(400, "invalid_backup")
        return resultResponse(backend.importBackupJson(raw))
    }

    private fun handleDock(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return errResponse(400, "invalid_json")
        val rawOp = obj["op"] as? String
        if (rawOp == null || hasControlChar(rawOp)) return errResponse(400, "invalid_dock_op")
        val op = rawOp.trim { it == ' ' }.lowercase(Locale.ROOT)
        if (op == "reset") return resultResponse(backend.dispatchDock("reset", "", ""))
        if (op !in ALLOWED_DOCK_OPS) return errResponse(400, "invalid_dock_op")
        val rawPkg = obj["package"] as? String
        if (rawPkg == null || hasControlChar(rawPkg)) return errResponse(400, "invalid_package")
        val pkg = rawPkg.trim { it == ' ' }
        if (!isValidPackageName(pkg)) return errResponse(400, "invalid_package")
        if (op == "hide" && pkg.equals("com.will.ambienthome", ignoreCase = true)) {
            return errResponse(400, "invalid_dock_op")
        }
        var dir = ""
        if (op == "move") {
            val rawDir = obj["direction"] as? String
            if (rawDir == null || hasControlChar(rawDir)) return errResponse(400, "invalid_dock_op")
            dir = rawDir.trim { it == ' ' }.lowercase(Locale.ROOT)
            if (dir != "up" && dir != "down") return errResponse(400, "invalid_dock_op")
        }
        return resultResponse(backend.dispatchDock(op, pkg, dir))
    }

    private fun handleScreenshot(): HttpResponse {
        val (png, err) = backend.captureScreenshotPng()
        if (png != null && png.size in 8..WebRemoteProtocol.MAX_SCREENSHOT_BYTES && WebRemoteProtocol.isPngMagic(png)) {
            return HttpResponse(200, CT_PNG, png, NO_STORE_HEADER)
        }
        if (err == "rate_limited") return errResponse(429, "rate_limited", RETRY_AFTER_2)
        return errResponse(400, err.ifEmpty { "screenshot_failed" })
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
        if (text.isNullOrEmpty() || text.length > WebRemoteProtocol.MAX_TEXT_CHARS) {
            return errResponse(400, "invalid_text")
        }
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
        when (action) {
            "reboot" -> if (obj["confirm"] != "REBOOT") return errResponse(400, "confirm_required")
            "volume_set" -> {
                val lvl = MiniJson.asInt(obj["level"])
                if (lvl == null || lvl !in 0..100) return errResponse(400, "invalid_action")
            }
            "volume_mute" -> {
                val mutedVal = obj["muted"]
                if (mutedVal != null && mutedVal !is Boolean) return errResponse(400, "invalid_action")
            }
        }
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
        const val MAX_JSON_BYTES = WebRemoteProtocol.MAX_JSON_BYTES
        const val MAX_UPLOAD_BYTES = WebRemoteProtocol.MAX_UPLOAD_BYTES
        const val MAX_AUTH_FAILURES = WebRemoteProtocol.MAX_AUTH_FAILURES
        const val AUTH_LOCKOUT_MS = WebRemoteProtocol.AUTH_LOCKOUT_MS
        private const val CT_JSON = "application/json; charset=utf-8"
        private const val CT_HTML = "text/html; charset=utf-8"
        private const val CT_MANIFEST = "application/manifest+json; charset=utf-8"
        private const val CT_PNG = "image/png"
        private val ALLOW_GET = mapOf("Allow" to "GET")
        private val ALLOW_GET_POST = mapOf("Allow" to "GET, POST")
        private val RETRY_AFTER_15 = mapOf("Retry-After" to "15")
        private val RETRY_AFTER_2 = mapOf("Retry-After" to "2")
        private val NO_STORE_HEADER = mapOf("Cache-Control" to "no-store")
        private val BACKUP_DISPOSITION =
            mapOf("Content-Disposition" to "attachment; filename=\"ambient_home_backup.json\"")
        private val ALLOWED_AFR_FPS = intArrayOf(0, 24, 25, 30, 50, 60)
        private val ALLOWED_DOCK_OPS = setOf("pin", "unpin", "hide", "unhide", "move")
        private val MANIFEST_BYTES = MiniJson.stringify(
            linkedMapOf(
                "name" to "Ambient Home Remote",
                "short_name" to "Ambient TV",
                "start_url" to "/",
                "scope" to "/",
                "display" to "standalone",
                "background_color" to "#090d14",
                "theme_color" to "#090d14",
                "lang" to "ru"
            )
        ).toByteArray(Charsets.UTF_8)

        internal fun monotonicClockMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        internal fun hasControlChar(s: String): Boolean = WebRemoteProtocol.hasControlChar(s)
        internal fun decodeUtf8Strict(bytes: ByteArray): String? = WebRemoteProtocol.decodeUtf8Strict(bytes)
        internal fun isValidPackageName(pkg: String): Boolean = WebRemoteProtocol.isValidPackageName(pkg)
        internal fun extractWallpaperFilename(headers: Map<String, String>, query: Map<String, String>): String? =
            WebRemoteProtocol.extractWallpaperFilename(headers, query)
        internal fun isValidHttpHost(raw: String): Boolean = WebRemoteProtocol.isValidHttpHost(raw)
        internal fun splitAndDecodeTarget(raw: String): Pair<String, Map<String, String>>? =
            WebRemoteProtocol.splitAndDecodeTarget(raw)
        fun constantTimeEquals(expected: String, actual: String): Boolean =
            WebRemoteProtocol.constantTimeEquals(expected, actual)
        fun sanitizeWallpaperFilename(raw: String): String? = WebRemoteProtocol.sanitizeWallpaperFilename(raw)
        fun hasValidImageMagic(bytes: ByteArray, safeFileName: String): Boolean =
            WebRemoteProtocol.hasValidImageMagic(bytes, safeFileName)
        internal fun hasValidImageFileHeader(
            file: File,
            minBytes: Long = 64L,
            maxBytes: Long = 35_000_000L
        ): Boolean = WebRemoteProtocol.hasValidImageFileHeader(file, minBytes, maxBytes)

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
    }
}
