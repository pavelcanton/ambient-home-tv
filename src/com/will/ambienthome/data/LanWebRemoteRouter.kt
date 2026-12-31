package com.will.ambienthome.data

import android.os.SystemClock
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.BackupSchemaCodec
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteIcons
import com.will.ambienthome.model.WebRemoteProtocol
import java.util.Locale

/**
 * Чистый маршрутизатор и шлюз безопасности LAN Web-пульта Ambient Home 3.2.2.
 * 100% JVM-тестируемый: делегирует протокол и per-IP rate limiting в WebRemoteProtocol.
 */
class LanWebRemoteRouter(
    private val backend: Backend,
    private val clockMs: () -> Long = { monotonicClockMs() }
) {

    class HttpRequest(val method: String, val path: String, val query: Map<String, String> = emptyMap(), val headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0), val remoteIp: String = "")
    data class HttpResponse(val status: Int, val contentType: String, val body: ByteArray, val extraHeaders: Map<String, String> = emptyMap(), val declaredContentLength: Int = body.size)

    interface Backend {
        fun currentPin(): String
        fun htmlShell(): ByteArray
        fun statusJson(): Map<String, Any?>
        fun statusLiteJson(): Map<String, Any?> = statusJson()
        fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String>
        fun dispatchApp(action: String, pkg: String): Pair<Boolean, String>
        fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String>
        fun actionStateSlice(action: String, params: Map<String, Any?>): Map<String, Any?>? = null
        fun openUrl(url: String, pkg: String?): Pair<Boolean, String> = false to "open_url_failed"
        fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String>
        fun exportBackupJson(): String = "{}"
        fun importBackupJson(rawJson: String): Pair<Boolean, String> = false to "invalid_backup"
        fun importBackupJsonDetailed(rawJson: String): Triple<Boolean, String, List<String>> {
            val root = MiniJson.parseObject(rawJson)
            if (root != null && BackupSchemaCodec.isUnsupportedFutureSchemaRoot(root)) {
                return Triple(false, "unsupported_schema_version", emptyList())
            }
            val res = importBackupJson(rawJson)
            val warnings = if (res.first && root != null) BackupSchemaCodec.collectImportWarningsParsed(root) else emptyList()
            return Triple(res.first, res.second, warnings)
        }
        fun dispatchDock(op: String, pkg: String, direction: String, includeHidden: Boolean = false): Pair<Boolean, String> =
            false to "invalid_dock_op"
        fun captureScreenshotPng(): Pair<ByteArray?, String> = null to "screenshot_failed"
        fun rollbackBackup(): Pair<Boolean, String> = false to "undo_unavailable"
        fun listWallpapers(): List<Map<String, Any?>> = emptyList()
        fun selectWallpaper(safeFileName: String): Pair<Boolean, String> = false to "wallpaper_not_found"
        fun deleteWallpaper(safeFileName: String): Pair<Boolean, String> = false to "wallpaper_not_found"
    }

    private val rateLimiter = WebRemoteProtocol.IpRateLimiter(
        maxFailures = MAX_AUTH_FAILURES,
        lockoutMs = AUTH_LOCKOUT_MS,
        maxEntries = WebRemoteProtocol.MAX_RATE_LIMIT_IPS,
        clockMs = clockMs
    )

    private class CachedHtmlMeta(val raw: ByteArray, val rawEtag: String, val gzip: ByteArray?, val gzipEtag: String?, val csp: String)
    @Volatile private var cachedHtml: CachedHtmlMeta? = null

    fun checkAuthForPath(path: String, headers: Map<String, String>, remoteIp: String = ""): Int {
        if (!path.startsWith("/api/") || path == "/api/ping") return 0
        if (rateLimiter.isLocked(remoteIp)) return 429
        if (!hasAuthTokenHeader(headers)) return 401
        return rateLimiter.evaluate(remoteIp) { isAuthorizedHeaders(headers) }
    }

    internal fun retryAfterHeadersFor(remoteIp: String): Map<String, String> =
        mapOf("Retry-After" to rateLimiter.retryAfterSec(remoteIp).coerceAtLeast(1).toString())

    fun route(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = true)

    internal fun routePreAuthenticated(req: HttpRequest): HttpResponse = routeCore(req, checkAuth = false)

    private fun routeCore(req: HttpRequest, checkAuth: Boolean): HttpResponse {
        val method = req.method
        val path = req.path
        if (method == "OPTIONS" && path == "*") {
            return errResponse(405, "method_not_allowed", mapOf("Allow" to ALLOW_GET_HEAD_POST))
        }
        val allowed = allowedMethodsForPath(path)
        val resp = when {
            allowed == null -> errResponse(404, "not_found")
            !isMethodAllowed(method, allowed) -> errResponse(405, "method_not_allowed", mapOf("Allow" to allowed))
            isPublicPath(path) -> routePublic(path, req.headers)
            else -> {
                val authStatus = if (checkAuth) checkAuthForPath(path, req.headers, req.remoteIp) else 0
                when (authStatus) {
                    429 -> errResponse(429, "rate_limited", retryAfterHeadersFor(req.remoteIp))
                    401 -> errResponse(401, "unauthorized", UNAUTHORIZED_HEADERS)
                    else -> routeAuthorizedApi(if (method == "HEAD") "GET" else method, path, req)
                }
            }
        }
        return if (method == "HEAD") resp.copy(body = ByteArray(0), declaredContentLength = resp.body.size) else resp
    }

    private fun routePublic(path: String, headers: Map<String, String>): HttpResponse = when (path) {
        "/api/ping" -> jsonResponse(200, mapOf("ok" to true, "app" to "AmbientHome", "version" to APP_VERSION))
        "/manifest.json" -> serveStaticAsset(CT_MANIFEST, WebRemoteIcons.manifestBytes, headers, mapOf("Content-Security-Policy" to "default-src 'none'; img-src 'self' blob:; manifest-src 'self'; frame-ancestors 'none'"))
        "/icon.svg" -> serveStaticAsset(CT_SVG, WebRemoteIcons.svgBytes, headers)
        "/icon-192.png" -> serveStaticAsset(CT_PNG, WebRemoteIcons.png192Bytes, headers)
        "/icon-512.png" -> serveStaticAsset(CT_PNG, WebRemoteIcons.png512Bytes, headers)
        "/apple-touch-icon.png" -> serveStaticAsset(CT_PNG, WebRemoteIcons.appleTouchPngBytes, headers)
        "/favicon.ico" -> serveStaticAsset(CT_ICO, WebRemoteIcons.faviconIcoBytes, headers)
        else -> {
            val raw = backend.htmlShell()
            val wantGzip = WebRemoteProtocol.acceptsGzip(headers)
            val meta = htmlMetaCached(raw, needGzip = wantGzip)
            if (wantGzip && meta.gzip != null && meta.gzipEtag != null) {
                val hdrs = mapOf("Content-Encoding" to "gzip", "Vary" to "Accept-Encoding", "Content-Security-Policy" to meta.csp, "ETag" to meta.gzipEtag, "Cache-Control" to STATIC_CACHE_CONTROL)
                if (matchesIfNoneMatch(headers, meta.gzipEtag)) HttpResponse(304, CT_HTML, ByteArray(0), hdrs, 0)
                else HttpResponse(200, CT_HTML, meta.gzip, hdrs)
            } else {
                val hdrs = mapOf("Vary" to "Accept-Encoding", "Content-Security-Policy" to meta.csp, "ETag" to meta.rawEtag, "Cache-Control" to STATIC_CACHE_CONTROL)
                if (matchesIfNoneMatch(headers, meta.rawEtag)) HttpResponse(304, CT_HTML, ByteArray(0), hdrs, 0)
                else HttpResponse(200, CT_HTML, raw, hdrs)
            }
        }
    }

    private fun serveStaticAsset(ct: String, bytes: ByteArray, reqHeaders: Map<String, String>, baseExtra: Map<String, String> = emptyMap()): HttpResponse {
        val etag = computeStrongEtag(bytes)
        val hdrs = LinkedHashMap<String, String>(baseExtra.size + 2).apply {
            putAll(baseExtra); put("ETag", etag); put("Cache-Control", STATIC_CACHE_CONTROL)
        }
        return if (matchesIfNoneMatch(reqHeaders, etag)) HttpResponse(304, ct, ByteArray(0), hdrs, 0)
        else HttpResponse(200, ct, bytes, hdrs)
    }

    private fun htmlMetaCached(raw: ByteArray, needGzip: Boolean): CachedHtmlMeta {
        val cur = cachedHtml
        if (cur != null && cur.raw === raw && (!needGzip || cur.gzip != null)) return cur
        val csp = if (cur != null && cur.raw === raw) cur.csp else computeHtmlCsp(raw)
        val rawTag = if (cur != null && cur.raw === raw) cur.rawEtag else computeStrongEtag(raw)
        val gz = if (needGzip) cur?.takeIf { it.raw === raw }?.gzip ?: WebRemoteProtocol.gzipCompress(raw) else cur?.takeIf { it.raw === raw }?.gzip
        val gzTag = if (gz != null) (cur?.takeIf { it.raw === raw && it.gzip === gz }?.gzipEtag ?: computeStrongEtag(gz)) else null
        return CachedHtmlMeta(raw, rawTag, gz, gzTag, csp).also { cachedHtml = it }
    }

    private fun routeAuthorizedApi(method: String, path: String, req: HttpRequest): HttpResponse = when {
        method == "GET" && path == "/api/status" ->
            jsonResponse(200, if (req.query["scope"] == "lite") backend.statusLiteJson() else backend.statusJson())
        method == "GET" && path == "/api/backup" -> handleExportBackup()
        method == "POST" && path == "/api/backup" -> handleImportBackup(req)
        method == "POST" && path == "/api/backup/rollback" -> resultResponse(backend.rollbackBackup())
        method == "GET" && path == "/api/wallpapers" -> jsonResponse(200, mapOf("ok" to true, "wallpapers" to backend.listWallpapers()))
        method == "POST" && path == "/api/wallpaper/select" -> handleWallpaperManage(req, select = true)
        method == "POST" && path == "/api/wallpaper/delete" -> handleWallpaperManage(req, select = false)
        method == "POST" && path == "/api/dock" -> handleDock(req)
        method == "GET" && path == "/api/screenshot" -> handleScreenshot()
        method == "POST" && path == "/api/key" -> handleKey(req)
        method == "POST" && path == "/api/text" -> handleText(req)
        method == "POST" && path == "/api/open_url" -> handleOpenUrl(req)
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
        if (req.body.isEmpty()) return errResponse(400, "invalid_backup")
        if (req.body.size > WebRemoteProtocol.MAX_BACKUP_BYTES) return errResponse(413, "payload_too_large")
        val raw = WebRemoteProtocol.decodeUtf8Strict(req.body) ?: return errResponse(400, "invalid_backup")
        val dryVal = req.query["dryRun"]?.trim()
        if (dryVal == "1" || dryVal.equals("true", ignoreCase = true)) {
            val root = MiniJson.parseObject(raw) ?: return errResponse(400, "invalid_backup")
            if (BackupSchemaCodec.isUnsupportedFutureSchemaRoot(root)) return errResponse(400, "unsupported_schema_version")
            val cur = try { SettingsBackupCodec.decode(backend.exportBackupJson(), LauncherState()) } catch (_: Throwable) { null } ?: LauncherState()
            val cand = BackupSchemaCodec.decodeParsed(root, cur) ?: return errResponse(400, "invalid_backup")
            val skipped = BackupSchemaCodec.collectImportWarningsParsed(root)
            val rep = BackupSchemaCodec.diffStates(cur, cand, skipped)
            val changesList = rep.changes.map { linkedMapOf("key" to it.key, "label" to it.label, "before" to it.before, "after" to it.after) }
            return jsonResponse(200, linkedMapOf(
                "ok" to true, "dryRun" to true, "hasChanges" to rep.hasChanges,
                "disablesWebRemote" to rep.disablesWebRemote, "webRemotePortChanged" to rep.webRemotePortChanged,
                "changes" to changesList, "warnings" to rep.warnings, "skippedFields" to skipped
            ))
        }
        val (ok, msg, warnings) = backend.importBackupJsonDetailed(raw)
        if (!ok) return resultResponse(false to msg)
        val body = linkedMapOf<String, Any?>("ok" to true, "result" to msg, "message" to msg, "changed" to (msg != "backup_unchanged"))
        if (warnings.isNotEmpty()) body["warnings"] = warnings
        return jsonResponse(200, body)
    }

    private fun handleDock(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val rawOp = obj["op"] as? String
        if (rawOp == null || WebRemoteProtocol.hasControlChar(rawOp)) return errResponse(400, "invalid_dock_op")
        val op = rawOp.trim { it == ' ' }.lowercase(Locale.ROOT)
        if (op == "reset") {
            val inc = obj["includeHidden"]
            if (inc != null && inc !is Boolean) return errResponse(400, "invalid_dock_op")
            return dockResultResponse(backend.dispatchDock("reset", "", "", (inc as? Boolean) ?: false))
        }
        if (op !in ALLOWED_DOCK_OPS) return errResponse(400, "invalid_dock_op")
        val rawPkg = obj["package"] as? String
        if (rawPkg == null || WebRemoteProtocol.hasControlChar(rawPkg)) return errResponse(400, "invalid_package")
        val pkg = rawPkg.trim { it == ' ' }
        if (!WebRemoteProtocol.isValidPackageName(pkg)) return errResponse(400, "invalid_package")
        if (op == "hide" && pkg.equals("com.will.ambienthome", ignoreCase = true)) return errResponse(400, "invalid_dock_op")
        var dir = ""
        if (op == "move") {
            val rawDir = obj["direction"] as? String
            if (rawDir == null || WebRemoteProtocol.hasControlChar(rawDir)) return errResponse(400, "invalid_dock_op")
            dir = rawDir.trim { it == ' ' }.lowercase(Locale.ROOT)
            if (dir != "up" && dir != "down") return errResponse(400, "invalid_dock_op")
        }
        return dockResultResponse(backend.dispatchDock(op, pkg, dir, false))
    }

    private fun dockResultResponse(res: Pair<Boolean, String>): HttpResponse = if (!res.first) resultResponse(res)
        else jsonResponse(200, linkedMapOf("ok" to true, "changed" to (res.second != "dock_unchanged"), "result" to res.second, "message" to res.second))

    private fun handleScreenshot(): HttpResponse {
        val (png, err) = backend.captureScreenshotPng()
        if (png != null && png.size in 8..WebRemoteProtocol.MAX_SCREENSHOT_BYTES && WebRemoteProtocol.isPngMagic(png)) {
            return HttpResponse(200, CT_PNG, png, NO_STORE_HEADER)
        }
        val code = err.ifEmpty { "screenshot_failed" }
        return when {
            code == "screenshot_rate_limited" || code == "rate_limited" -> errResponse(429, "screenshot_rate_limited", RETRY_AFTER_2)
            code == "screenshot_timeout" -> errResponse(504, code)
            code == "screenshot_failed" || code.startsWith("bridge_") -> errResponse(503, code)
            else -> errResponse(400, code)
        }
    }

    private fun handleKey(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val code = MiniJson.asInt(obj["code"])
        if (code == null || code !in 1..300) return errResponse(400, "invalid_keycode")
        return resultResponse(backend.dispatchKeyOrText(keyCode = code, text = null))
    }

    private fun handleText(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val text = obj["text"] as? String
        if (text.isNullOrEmpty() || text.length > WebRemoteProtocol.MAX_TEXT_CHARS ||
            text.any { (it.code < 0x20 && it != '\t' && it != '\n' && it != '\r') || it.code == 0x7F }
        ) {
            return errResponse(400, "invalid_text")
        }
        return resultResponse(backend.dispatchKeyOrText(keyCode = null, text = text))
    }

    private fun handleOpenUrl(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val rawUrl = obj["url"] as? String ?: return errResponse(400, "invalid_url")
        val (validUrl, urlErr) = WebRemoteProtocol.validateOpenUrl(rawUrl)
        if (validUrl == null) return errResponse(400, urlErr)
        var targetPkg: String? = null
        if (obj.containsKey("package") && obj["package"] != null) {
            val rawPkg = obj["package"] as? String ?: return errResponse(400, "invalid_package")
            if (WebRemoteProtocol.hasControlChar(rawPkg)) return errResponse(400, "invalid_package")
            val trimmed = rawPkg.trim { it == ' ' }
            if (trimmed.isNotEmpty()) {
                if (!WebRemoteProtocol.isValidPackageName(trimmed)) return errResponse(400, "invalid_package")
                targetPkg = trimmed
            }
        }
        return resultResponse(backend.openUrl(validUrl, targetPkg))
    }

    private fun handleApp(req: HttpRequest, mode: String): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val rawPkg = obj["package"] as? String
        if (rawPkg == null || WebRemoteProtocol.hasControlChar(rawPkg)) return errResponse(400, "invalid_package")
        val pkg = rawPkg.trim { it == ' ' }
        if (!WebRemoteProtocol.isValidPackageName(pkg)) return errResponse(400, "invalid_package")
        return resultResponse(backend.dispatchApp(mode, pkg))
    }

    private fun handleAction(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val rawAction = obj["action"] as? String
        if (rawAction == null || WebRemoteProtocol.hasControlChar(rawAction)) return errResponse(400, "invalid_action")
        val action = rawAction.trim { it == ' ' }.lowercase(Locale.ROOT)
        if (action.isEmpty() || action.length > 48) return errResponse(400, "invalid_action")
        when (action) {
            "reboot" -> if (obj["confirm"] != "REBOOT") return errResponse(400, "confirm_required")
            "volume_set" -> {
                val hasPct = obj.containsKey("percent") && obj["percent"] != null
                val hasLvl = obj.containsKey("level") && obj["level"] != null
                if ((!hasPct && !hasLvl) ||
                    (hasPct && MiniJson.asInt(obj["percent"])?.let { it in 0..100 } != true) ||
                    (hasLvl && MiniJson.asInt(obj["level"])?.let { it in 0..100 } != true) ||
                    resolveVolumeSetLevel(obj, 100) == null
                ) return errResponse(400, "invalid_level")
            }
            "volume_step" -> if (MiniJson.asInt(obj["delta"])?.let { it in -5..5 && it != 0 } != true) return errResponse(400, "invalid_action")
            "volume_mute" -> if (obj["muted"] != null && obj["muted"] !is Boolean) return errResponse(400, "invalid_action")
            "app_info" -> {
                val p = obj["package"] as? String
                if (p == null || WebRemoteProtocol.hasControlChar(p) || !WebRemoteProtocol.isValidPackageName(p.trim { it == ' ' })) {
                    return errResponse(400, "invalid_package")
                }
            }
        }
        val res = backend.dispatchAction(action, obj)
        return resultResponse(res, if (res.first) backend.actionStateSlice(action, obj) else null)
    }

    private fun handleConfig(req: HttpRequest): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        return resultResponse(backend.dispatchAction("config", obj))
    }

    private fun handleWallpaper(req: HttpRequest): HttpResponse {
        if (req.body.isEmpty()) return errResponse(400, "empty_upload")
        if (req.body.size > MAX_UPLOAD_BYTES) return errResponse(413, "payload_too_large")
        val safeName = WebRemoteProtocol.extractWallpaperFilename(req.headers, req.query)
            ?: return errResponse(400, "invalid_filename")
        if (!WebRemoteProtocol.hasValidImageUpload(req.body, safeName)) return errResponse(400, "invalid_image_magic")
        return resultResponse(backend.saveWallpaper(safeName, req.body))
    }

    private fun handleWallpaperManage(req: HttpRequest, select: Boolean): HttpResponse {
        val obj = parseJsonBody(req) ?: return jsonBodyErr(req)
        val rawName = (obj["name"] ?: obj["filename"]) as? String ?: return errResponse(400, "invalid_filename")
        val safeName = WebRemoteProtocol.sanitizeWallpaperFilename(rawName) ?: return errResponse(400, "invalid_filename")
        return resultResponse(if (select) backend.selectWallpaper(safeName) else backend.deleteWallpaper(safeName))
    }

    private fun hasAuthTokenHeader(headers: Map<String, String>): Boolean =
        headers.keys.any { it.equals("X-Auth-Token", ignoreCase = true) }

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
        return WebRemoteProtocol.constantTimeEquals(expected, providedRaw.trim { it == ' ' || it == '\t' })
    }

    private fun parseJsonBody(req: HttpRequest): Map<String, Any?>? {
        if (req.body.size > MAX_JSON_BYTES) return null
        val text = WebRemoteProtocol.decodeUtf8Strict(req.body) ?: return null
        return MiniJson.parseObject(text)
    }

    private fun jsonBodyErr(req: HttpRequest): HttpResponse =
        if (req.body.size > MAX_JSON_BYTES) errResponse(413, "payload_too_large") else errResponse(400, "invalid_json")

    private fun resultResponse(res: Pair<Boolean, String>, state: Map<String, Any?>? = null): HttpResponse {
        if (res.first) {
            val body = linkedMapOf<String, Any?>("ok" to true, "result" to res.second, "message" to res.second)
            if (state != null) body["state"] = state
            return jsonResponse(200, body)
        }
        val err = res.second
        val (status, extra) = when {
            err == "screenshot_timeout" || err == "paste_timeout" -> 504 to emptyMap<String, String>()
            err == "service_unavailable" -> 503 to RETRY_AFTER_1
            err == "screenshot_rate_limited" -> 429 to RETRY_AFTER_2
            err.startsWith("bridge_") || err == "weather_network_error" || err == "screenshot_failed" ||
                err == "storage_write_failed" || err == "clipboard_failed" || err == "paste_failed" -> 503 to emptyMap()
            else -> 400 to emptyMap()
        }
        return jsonResponse(status, mapOf("ok" to false, "error" to err, "message" to err), extra)
    }

    private fun errResponse(status: Int, code: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
        jsonResponse(status, mapOf("ok" to false, "error" to code), extraHeaders)
    private fun jsonResponse(status: Int, payload: Map<String, Any?>, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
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
        private const val CT_SVG = "image/svg+xml; charset=utf-8"
        private const val CT_ICO = "image/x-icon"
        private const val ALLOW_GET = "GET"
        private const val ALLOW_GET_HEAD = "GET, HEAD"
        private const val ALLOW_GET_HEAD_POST = "GET, HEAD, POST"
        private const val ALLOW_POST = "POST"
        private const val STATIC_CACHE_CONTROL = "private, no-cache"
        internal val UNAUTHORIZED_HEADERS = mapOf("WWW-Authenticate" to "Pin realm=\"AmbientHome\"")
        private val RETRY_AFTER_1 = mapOf("Retry-After" to "1")
        private val RETRY_AFTER_2 = mapOf("Retry-After" to "2")
        private val NO_STORE_HEADER = mapOf("Cache-Control" to "no-store")
        internal val RECOGNIZED_HTTP_METHODS = setOf("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS")
        private val BACKUP_DISPOSITION =
            mapOf("Content-Disposition" to "attachment; filename=\"ambient_home_backup.json\"")
        private val ALLOWED_AFR_FPS = intArrayOf(0, 24, 25, 30, 50, 60)
        private val ALLOWED_DOCK_OPS = setOf("pin", "unpin", "hide", "unhide", "move")
        private val PUBLIC_PATHS = setOf(
            "/", "/index.html", "/manifest.json", "/api/ping",
            "/icon.svg", "/icon-192.png", "/icon-512.png", "/apple-touch-icon.png", "/favicon.ico"
        )
        private val POST_ONLY_API_PATHS = setOf(
            "/api/dock", "/api/key", "/api/text", "/api/launch", "/api/forcestop",
            "/api/action", "/api/config", "/api/wallpaper", "/api/open_url",
            "/api/backup/rollback", "/api/wallpaper/select", "/api/wallpaper/delete"
        )

        internal fun computeHtmlCsp(htmlBytes: ByteArray): String =
            RemoteApiHelpers.computeHtmlCsp(htmlBytes)

        /** RFC 9112 §3.2 origin-form & http:// absolute-form request-target parser -> (path, query, authorityOverride). */
        internal fun parseHttpRequestTarget(raw: String): Triple<String, Map<String, String>, String?>? =
            RemoteApiHelpers.parseHttpRequestTarget(raw)

        /** RFC 9112 §6.1 & §6.3 Transfer-Encoding classifier: 0=none, 1=chunked, 400=bad/smuggling, 501=unsupported+chunked. */
        internal fun classifyTransferEncoding(values: List<String>, hasContentLength: Boolean, isHttp10: Boolean): Int =
            RemoteApiHelpers.classifyTransferEncoding(values, hasContentLength, isHttp10)

        internal fun isPublicPath(path: String): Boolean = path in PUBLIC_PATHS

        internal fun allowedMethodsForPath(path: String): String? = when {
            path == "/api/screenshot" -> ALLOW_GET
            path in PUBLIC_PATHS || path == "/api/status" || path == "/api/wallpapers" -> ALLOW_GET_HEAD
            path == "/api/backup" -> ALLOW_GET_HEAD_POST
            path in POST_ONLY_API_PATHS -> ALLOW_POST
            else -> null
        }

        internal fun isMethodAllowed(method: String, allowedHeader: String): Boolean = when (allowedHeader) {
            ALLOW_GET -> method == "GET"
            ALLOW_GET_HEAD -> method == "GET" || method == "HEAD"
            ALLOW_GET_HEAD_POST -> method == "GET" || method == "HEAD" || method == "POST"
            ALLOW_POST -> method == "POST"
            else -> false
        }

        internal fun monotonicClockMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        private fun computeStrongEtag(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(26).append('"')
            for (i in 0 until 12) {
                val v = digest[i].toInt() and 0xFF
                sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
            }
            return sb.append('"').toString()
        }

        private fun matchesIfNoneMatch(headers: Map<String, String>, etag: String): Boolean {
            val raw = headers.entries.firstOrNull { it.key.equals("If-None-Match", ignoreCase = true) }?.value ?: return false
            val trimmed = raw.trim { it == ' ' || it == '\t' }
            if (trimmed == "*") return true
            for (part in trimmed.split(',')) {
                val candidate = part.trim { it == ' ' || it == '\t' }.removePrefix("W/")
                if (candidate == etag) return true
            }
            return false
        }

        @JvmStatic
        fun resolveVolumeSetLevel(params: Map<String, Any?>, maxVolume: Int): Int? {
            val safeMax = maxVolume.coerceAtLeast(0)
            if (params.containsKey("percent") && params["percent"] != null) {
                val pct = MiniJson.asInt(params["percent"])?.takeIf { it in 0..100 } ?: return null
                return kotlin.math.round(pct / 100.0 * safeMax).toInt().coerceIn(0, safeMax)
            }
            val lvl = MiniJson.asInt(params["level"])?.takeIf { it in 0..100 } ?: return null
            return lvl.coerceIn(0, safeMax)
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

        internal fun parseAfrRate(params: Map<String, Any?>): Double? =
            RemoteApiHelpers.parseAfrRate(params)

        internal fun applyRemoteConfigPatch(
            current: LauncherState,
            params: Map<String, Any?>,
            searchCity: (String) -> WeatherConfig?
        ): Pair<LauncherState?, String> = applyRemoteConfigPatchDetailed(current, params) { q ->
            searchCity(q) to ""
        }

        internal fun applyRemoteConfigPatchDetailed(
            current: LauncherState,
            params: Map<String, Any?>,
            searchCity: (String) -> Pair<WeatherConfig?, String>
        ): Pair<LauncherState?, String> = RemoteApiHelpers.applyRemoteConfigPatchDetailed(current, params, searchCity)
    }
}
