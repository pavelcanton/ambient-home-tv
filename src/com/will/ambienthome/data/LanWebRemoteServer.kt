package com.will.ambienthome.data

import android.util.Log
import com.will.ambienthome.model.*
import java.io.*
import java.net.*
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Лёгкий HTTP/1.1 сервер (ServerSocket) для LAN Web-пульта Ambient Home 3.2.2 (0.0% CPU в простое, Slowloris cap -> 503, RFC 9112). */
class LanWebRemoteServer(
    private val port: Int, private val router: LanWebRemoteRouter, socketTimeoutMs: Int = SOCKET_TIMEOUT_MS,
    headerDeadlineMs: Long = HEADER_DEADLINE_MS, bodyDeadlineMs: Long = BODY_DEADLINE_MS,
    maxWorkers: Int = DEFAULT_MAX_WORKERS, maxQueue: Int = DEFAULT_MAX_QUEUE, private val onFatalStop: ((String) -> Unit)? = null
) {
    companion object {
        private const val TAG = "AmbientHome"
        private const val SOCKET_TIMEOUT_MS = 6000; private const val HEADER_DEADLINE_MS = 10_000L
        private const val BODY_DEADLINE_MS = 30_000L; private const val MAX_DEADLINE_MS = 86_400_000L
        private const val DEFAULT_MAX_WORKERS = 6; private const val DEFAULT_MAX_QUEUE = 32; private const val REJECT_QUEUE_CAP = 8
        private const val MAX_ACCEPT_ERRORS = 5; private const val ACCEPT_RETRY_SLEEP_MS = 50L; private const val WORKER_IDLE_TIMEOUT_SEC = 30L
        private const val MAX_HEADER_BYTES = 16 * 1024; private const val MAX_HEADER_LINES = 64; private const val MAX_LEADING_CRLFS = 2
        private const val MAX_CHUNK_LINE_BYTES = 1024; private const val MAX_CHUNKS = 4096; private const val MAX_CHUNK_FRAMING_BYTES = 64 * 1024
        private const val MAX_TRAILER_LINES = 32; private const val MAX_TRAILER_BYTES = 4096; private const val CT_JSON = "application/json; charset=utf-8"
        private const val LINGER_READ_TIMEOUT_MS = 40; private const val LINGER_MAX_MS = 120L; private const val LINGER_MAX_BYTES = 64 * 1024
        private const val STRICT_CSP_HEADER = "default-src 'none'; frame-ancestors 'none'"; private val RETRY_AFTER_1 = mapOf("Retry-After" to "1")
        @Volatile private var cachedDateSec: Long = Long.MIN_VALUE; @Volatile private var cachedDateStr: String = ""
        private val HTTP_VERSION_REGEX = Regex("^HTTP/[0-9]\\.[0-9]$")
        private val STANDARD_RESPONSE_HEADERS = setOf("date", "content-type", "content-length", "connection", "x-content-type-options", "x-frame-options", "referrer-policy", "cross-origin-resource-policy", "content-security-policy", "cache-control")
        private val WRITE_WATCHDOG: ScheduledThreadPoolExecutor by lazy {
            ScheduledThreadPoolExecutor(1) { r -> Thread(r, "ambient-web-write-guard").apply { isDaemon = true } }.apply {
                removeOnCancelPolicy = true; setKeepAliveTime(10L, TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
            }
        }
        fun isAllowedLanAddress(addr: InetAddress?): Boolean = addr != null && WebRemoteProtocol.isAllowedLanBytes(addr.address)
        internal fun sanitizeHeaderValue(v: String): String {
            for (i in 0 until v.length) { val c = v[i].code; if ((c < 0x20 && c != 0x09) || c == 0x7F) return v.filter { (it.code >= 0x20 && it.code != 0x7F) || it == '\t' } }
            return v
        }
        internal fun formatRfc1123Utc(epochSec: Long): String = WebRemoteProtocol.formatRfc1123Utc(epochSec)
        private fun cachedHttpDate(): String {
            val sec = Math.floorDiv(System.currentTimeMillis(), 1000L)
            if (sec == cachedDateSec) { val cur = cachedDateStr; if (cur.isNotEmpty()) return cur }
            return formatRfc1123Utc(sec).also { cachedDateStr = it; cachedDateSec = sec }
        }
    }

    private val effSocketTimeoutMs: Int = if (socketTimeoutMs <= 0) SOCKET_TIMEOUT_MS else socketTimeoutMs
    private val effHeaderDeadlineMs: Long = (if (headerDeadlineMs <= 0L) HEADER_DEADLINE_MS else headerDeadlineMs).coerceAtMost(MAX_DEADLINE_MS)
    private val effBodyDeadlineMs: Long = (if (bodyDeadlineMs <= 0L) BODY_DEADLINE_MS else bodyDeadlineMs).coerceAtMost(MAX_DEADLINE_MS)
    private val effMaxWorkers: Int = maxWorkers.coerceAtLeast(1); private val effMaxQueue: Int = maxQueue.coerceAtLeast(1)
    private val maxPerIp: Int = if (effMaxWorkers >= 2) minOf(4, maxOf(1, effMaxWorkers - 2)) else 1

    @Volatile private var running: Boolean = false
    @Volatile var lastStartError: String = ""; private set
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile internal var serverSocketFactory: () -> ServerSocket = { ServerSocket() }
    @Volatile private var workerPool: ThreadPoolExecutor = newExecutor(effMaxWorkers, effMaxQueue, "ambient-web-worker")
    @Volatile private var rejectPool: ThreadPoolExecutor = newExecutor(1, REJECT_QUEUE_CAP, "ambient-web-reject")

    private class BufIn : InputStream() {
        var raw: InputStream? = null; val b = ByteArray(1024); var p = 0; var n = 0
        fun reset(r: InputStream?): BufIn { raw = r; p = 0; n = 0; return this }
        override fun available(): Int = maxOf(0, n - p)
        override fun read(): Int {
            if (p < n) return b[p++].toInt() and 0xFF
            val r = raw!!.read(b, 0, b.size); p = 0; if (r <= 0) { n = 0; return -1 }; n = r; return b[p++].toInt() and 0xFF
        }
        override fun read(dst: ByteArray, off: Int, len: Int): Int =
            if (p < n) { val c = minOf(len, n - p); System.arraycopy(b, p, dst, off, c); p += c; c } else raw!!.read(dst, off, len)
    }
    private class WorkerBuf {
        val inBuf = BufIn(); val hdr = ByteArray(1024); val lines = ArrayList<String>(16)
        val headers = LinkedHashMap<String, String>(16); val outSb = StringBuilder(384); val outBytes = ByteArray(1024)
        var lastSoTimeoutMs = -1
        fun wipe() { inBuf.reset(null); inBuf.b.fill(0); hdr.fill(0); lines.clear(); headers.clear(); outSb.setLength(0); outBytes.fill(0); lastSoTimeoutMs = -1 }
    }
    private val workerBufs = ThreadLocal<WorkerBuf>()
    private fun workerBuf(): WorkerBuf = workerBufs.get() ?: WorkerBuf().also { workerBufs.set(it) }
    @Volatile private var lastValidHost: String? = null

    private val activeSockets = HashSet<Socket>()
    @Volatile private var activePerIp = ConcurrentHashMap<String, AtomicInteger>()
    private val uploadGate = Semaphore(1)

    internal fun trackSocket(socket: Socket): Boolean = synchronized(activeSockets) { if (!running) false else { activeSockets.add(socket); true } }
    private fun trackSocketFor(ss: ServerSocket, socket: Socket): Boolean = synchronized(activeSockets) { if (!running || serverSocket !== ss) false else { activeSockets.add(socket); true } }
    private fun untrackSocket(socket: Socket) { synchronized(activeSockets) { activeSockets.remove(socket) } }
    private fun tryIncSlot(ctr: AtomicInteger): Int {
        while (true) { val c = ctr.get(); if (c < 0) return -1; if (c >= maxPerIp) return 0; if (ctr.compareAndSet(c, c + 1)) return 1 }
    }
    private fun releaseIpSlot(perIp: ConcurrentHashMap<String, AtomicInteger>, ipKey: String) {
        perIp.computeIfPresent(ipKey) { _, ctr -> if (ctr.get() > 0 && ctr.decrementAndGet() > 0) ctr else if (perIp.size > 64 && ctr.compareAndSet(0, -1)) null else ctr }
    }
    private fun tryAcquireIpSlot(perIp: ConcurrentHashMap<String, AtomicInteger>, ipKey: String): Boolean {
        perIp[ipKey]?.let { val r = tryIncSlot(it); if (r >= 0) return r == 1 }
        var ok = false
        perIp.compute(ipKey) { _, cur -> val ctr = cur ?: AtomicInteger(0); if (tryIncSlot(ctr) == 1) ok = true; if (ctr.get() == 0) null else ctr }
        return ok
    }

    @Synchronized fun start(): Boolean {
        if (running) return true
        var ss: ServerSocket? = null; var pool: ThreadPoolExecutor? = null; var rejPool: ThreadPoolExecutor? = null
        return try {
            val created = serverSocketFactory(); ss = created; created.reuseAddress = true; created.bind(InetSocketAddress(port))
            pool = newExecutor(effMaxWorkers, effMaxQueue, "ambient-web-worker")
            rejPool = newExecutor(1, REJECT_QUEUE_CAP, "ambient-web-reject")
            val oldWp = workerPool; val oldRp = rejectPool; val perIp = ConcurrentHashMap<String, AtomicInteger>()
            workerPool = pool; rejectPool = rejPool; activePerIp = perIp; serverSocket = created
            synchronized(activeSockets) { running = true }
            if (oldWp !== pool && !oldWp.isShutdown) oldWp.shutdownNow()
            if (oldRp !== rejPool && !oldRp.isShutdown) oldRp.shutdownNow()
            lastStartError = ""; cachedHttpDate()
            Thread({ acceptLoop(created, pool, rejPool, perIp) }, "ambient-web-accept").apply { isDaemon = true; start() }
            safeLogInfo("LanWebRemoteServer started on :${created.localPort}"); true
        } catch (t: Throwable) {
            if (ss != null && serverSocket !== ss) closeQuietly(ss)
            if (pool != null && workerPool !== pool) pool.shutdownNow()
            if (rejPool != null && rejectPool !== rejPool) rejPool.shutdownNow()
            lastStartError = if (t is java.net.BindException) "Порт :$port занят другим приложением"
            else "Ошибка запуска на :$port (${t.message?.take(60)?.ifBlank { null } ?: t.javaClass.simpleName})"
            safeLogWarn("LanWebRemoteServer start failed on :$port", t); stop(); false
        }
    }

    @Synchronized fun stop() {
        val snapshot = synchronized(activeSockets) { running = false; ArrayList(activeSockets).also { activeSockets.clear() } }
        activePerIp = ConcurrentHashMap(); closeQuietly(serverSocket); serverSocket = null
        for (sock in snapshot) closeQuietly(sock)
        workerPool.shutdownNow(); rejectPool.shutdownNow()
    }

    fun isRunning(): Boolean = running
    internal fun boundPort(): Int = serverSocket?.localPort ?: port

    private fun acceptLoop(ss: ServerSocket, pool: ThreadPoolExecutor, rejPool: ThreadPoolExecutor, perIp: ConcurrentHashMap<String, AtomicInteger>) {
        var consecutiveErrors = 0; var fatalReason = ""
        try {
            while (running && !ss.isClosed) {
                val client = try { ss.accept().also { consecutiveErrors = 0 } } catch (e: IOException) {
                    val live = running && !ss.isClosed
                    if (live && e !is SocketException) safeLogWarn("ServerSocket transient accept IO error", e)
                    if (!live || ++consecutiveErrors >= MAX_ACCEPT_ERRORS) { if (running) fatalReason = e.message?.take(60).orEmpty(); break }
                    sleepQuietly(ACCEPT_RETRY_SLEEP_MS); continue
                } catch (t: Throwable) { if (running) { safeLogWarn("ServerSocket accept error", t); fatalReason = t.javaClass.simpleName }; break }
                if (!trackSocketFor(ss, client)) { closeQuietly(client); continue }
                if (!isAllowedLanAddress(client.inetAddress)) { dispatchReject(client, rejPool, 403, "forbidden", emptyMap()); continue }
                val ipKey = WebRemoteProtocol.canonicalizeRateLimitKey(client.inetAddress?.hostAddress.orEmpty())
                if (!tryAcquireIpSlot(perIp, ipKey)) { dispatchReject(client, rejPool, 503, "service_unavailable", RETRY_AFTER_1); continue }
                try { pool.execute { handleClient(client, ipKey, perIp) } }
                catch (_: Throwable) { releaseIpSlot(perIp, ipKey); dispatchReject(client, rejPool, 503, "service_unavailable", RETRY_AFTER_1) }
            }
        } finally {
            var unexpected = false; var toClose: List<Socket> = emptyList()
            synchronized(this) {
                if (serverSocket === ss) {
                    toClose = synchronized(activeSockets) { unexpected = running; running = false; serverSocket = null; ArrayList(activeSockets).also { activeSockets.clear() } }
                    if (unexpected) { activePerIp = ConcurrentHashMap(); pool.shutdownNow(); rejPool.shutdownNow() }
                }
            }
            closeQuietly(ss); for (sock in toClose) closeQuietly(sock)
            if (unexpected) try { onFatalStop?.invoke(fatalReason.ifBlank { "Сервер неожиданно остановлен" }) } catch (_: Throwable) {}
        }
    }

    private fun dispatchReject(client: Socket, rejPool: ThreadPoolExecutor, status: Int, code: String, extra: Map<String, String>) {
        try { rejPool.execute { rejectClient(client, status, code, extra) } } catch (_: Throwable) { untrackSocket(client); closeQuietly(client) }
    }

    private fun rejectClient(client: Socket, status: Int, code: String, extra: Map<String, String>) {
        try {
            if (running) {
                try { client.tcpNoDelay = true } catch (_: Throwable) {}; client.soTimeout = if (status == 403) 250 else 1000
                writeHttpResponse(client, client.getOutputStream(), jsonError(status, code, extra)); shutdownAndLinger(client, drain = status == 503)
            }
        } catch (_: Throwable) {} finally { workerBufs.get()?.wipe(); untrackSocket(client); closeQuietly(client) }
    }

    internal fun handleClient(socket: Socket, ipKey: String, perIp: ConcurrentHashMap<String, AtomicInteger>) {
        var holdsUploadPermit = false; val wb = workerBuf()
        try {
            if (!running) return
            try { socket.tcpNoDelay = true } catch (_: Throwable) {}
            socket.soTimeout = effSocketTimeoutMs; wb.lastSoTimeoutMs = effSocketTimeoutMs
            val output = socket.getOutputStream()
            if (!isAllowedLanAddress(socket.inetAddress)) { writeHttpResponse(socket, output, jsonError(403, "forbidden")); shutdownAndLinger(socket, drain = true); return }
            val input = wb.inBuf.reset(socket.getInputStream())
            val parsed = readHttpRequest(socket, input, output, wb) { if (uploadGate.tryAcquire()) { holdsUploadPermit = true; true } else false }
            val (response, earlyError) = when (parsed) {
                ParseOutcome.Eof -> return
                is ParseOutcome.Ok -> routeSafely(parsed.request) to false
                is ParseOutcome.Error -> {
                    val rawErr = jsonError(parsed.status, parsed.code, parsed.extraHeaders)
                    (if (parsed.isHead) rawErr.copy(body = ByteArray(0), declaredContentLength = rawErr.body.size) else rawErr) to isEarlyErrorStatus(parsed.status)
                }
            }
            writeHttpResponse(socket, output, response); shutdownAndLinger(socket, drain = earlyError)
        } catch (_: SocketException) {
        } catch (e: IOException) { if (running) safeLogWarn("handleClient IO error", e)
        } catch (t: Throwable) { if (running) safeLogWarn("handleClient unexpected error", t)
        } finally {
            wb.wipe(); if (holdsUploadPermit) uploadGate.release()
            untrackSocket(socket); closeQuietly(socket); releaseIpSlot(perIp, ipKey)
        }
    }

    private fun routeSafely(request: LanWebRemoteRouter.HttpRequest): LanWebRemoteRouter.HttpResponse = try {
        router.routePreAuthenticated(request)
    } catch (t: Throwable) {
        safeLogWarn("Router exception on ${request.method} ${request.path}", t)
        val err = jsonError(500, "internal_error")
        if (request.method == "HEAD") err.copy(body = ByteArray(0), declaredContentLength = err.body.size) else err
    }

    private sealed class ParseOutcome {
        object Eof : ParseOutcome(); class Ok(val request: LanWebRemoteRouter.HttpRequest) : ParseOutcome()
        class Error(val status: Int, val code: String, val extraHeaders: Map<String, String> = emptyMap(), val isHead: Boolean = false) : ParseOutcome()
    }
    private sealed class HeaderBlock { object Eof : HeaderBlock(); class Err(val status: Int, val code: String, val isHead: Boolean) : HeaderBlock(); class Text(val value: String) : HeaderBlock() }
    private sealed class BodyRead { class Err(val status: Int, val code: String) : BodyRead(); class Bytes(val value: ByteArray) : BodyRead() }
    private sealed class HeaderParse { class Ok(val headers: LinkedHashMap<String, String>, val expectValue: String?, val isChunked: Boolean) : HeaderParse(); class Bad(val status: Int, val code: String) : HeaderParse() }

    private fun readHttpRequest(socket: Socket, input: InputStream, output: OutputStream, wb: WorkerBuf, acquireUploadPermit: () -> Boolean): ParseOutcome {
        val headerText = when (val hb = readHeaderBlock(socket, input, wb.hdr)) {
            HeaderBlock.Eof -> return ParseOutcome.Eof
            is HeaderBlock.Err -> return ParseOutcome.Error(hb.status, hb.code, isHead = hb.isHead)
            is HeaderBlock.Text -> hb.value
        }
        val lines = wb.lines.apply { clear() }
        val end = if (headerText.endsWith("\r\n\r\n")) headerText.length - 4 else headerText.length
        var pos = 0
        while (true) {
            val nl = headerText.indexOf("\r\n", pos)
            lines.add(headerText.substring(pos, if (nl < 0 || nl > end) end else nl))
            if (nl < 0 || nl >= end) break; pos = nl + 2
        }
        if (lines.isEmpty() || lines[0].isEmpty()) return ParseOutcome.Error(400, "empty_request")
        val reqLine = lines[0]; val isHeadPrefix = reqLine.startsWith("HEAD ") || reqLine == "HEAD"
        if (lines.size > MAX_HEADER_LINES) return ParseOutcome.Error(431, "too_many_headers", isHead = isHeadPrefix)
        for (i in 0 until lines.size) { val s = lines[i]; if (s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) return ParseOutcome.Error(400, "invalid_headers", isHead = isHeadPrefix) }
        if (WebRemoteProtocol.hasControlChar(reqLine)) return ParseOutcome.Error(400, "bad_request_line", isHead = isHeadPrefix)
        val sp1 = reqLine.indexOf(' '); val sp2 = if (sp1 > 0) reqLine.indexOf(' ', sp1 + 1) else -1
        if (sp1 <= 0 || sp2 <= sp1 + 1 || sp2 >= reqLine.length - 1 || reqLine.indexOf(' ', sp2 + 1) >= 0) return ParseOutcome.Error(400, "bad_request_line", isHead = isHeadPrefix)
        val methodRaw = reqLine.substring(0, sp1); val isHead = methodRaw == "HEAD"; val target = reqLine.substring(sp1 + 1, sp2); val version = reqLine.substring(sp2 + 1)
        if (!isHttpToken(methodRaw)) return ParseOutcome.Error(400, "bad_request_line", isHead = isHead)
        if (target.length > WebRemoteProtocol.MAX_URI_BYTES) return ParseOutcome.Error(414, "uri_too_long", isHead = isHead)
        val isHttp11 = when {
            version == "HTTP/1.1" -> true; version == "HTTP/1.0" -> false
            !HTTP_VERSION_REGEX.matches(version) -> return ParseOutcome.Error(400, "bad_request_line", isHead = isHead)
            version[5] != '1' -> return ParseOutcome.Error(505, "http_version_not_supported", isHead = isHead)
            else -> version[7] >= '1'
        }
        if (methodRaw !in LanWebRemoteRouter.RECOGNIZED_HTTP_METHODS) return ParseOutcome.Error(501, "not_implemented", isHead = isHead)
        val isOptStar = methodRaw == "OPTIONS" && target == "*"
        val (path, query, authOverride) = (if (isOptStar) Triple("*", emptyMap(), null) else LanWebRemoteRouter.parseHttpRequestTarget(target))
            ?: return ParseOutcome.Error(400, "bad_request_line", isHead = isHead)
        val hp = parseHeaders(lines, wb.headers, isHttp11, authOverride)
        if (hp is HeaderParse.Bad) return ParseOutcome.Error(hp.status, hp.code, isHead = isHead)
        val okHdrs = hp as HeaderParse.Ok; val headers = okHdrs.headers
        if (okHdrs.expectValue != null && !okHdrs.expectValue.equals("100-continue", ignoreCase = true)) return ParseOutcome.Error(417, "expectation_failed", isHead = isHead)
        if (isOptStar) return ParseOutcome.Error(405, "method_not_allowed", mapOf("Allow" to "GET, HEAD, POST"))
        val contentLengthLong = readContentLengthLong(headers) ?: return ParseOutcome.Error(400, "bad_content_length", isHead = isHead)
        if ((methodRaw == "GET" || isHead) && (contentLengthLong > 0L || okHdrs.isChunked)) return ParseOutcome.Error(400, "bad_content_length", isHead = isHead)
        val allowed = LanWebRemoteRouter.allowedMethodsForPath(path) ?: return ParseOutcome.Error(404, "not_found", isHead = isHead)
        if (!LanWebRemoteRouter.isMethodAllowed(methodRaw, allowed)) return ParseOutcome.Error(405, "method_not_allowed", mapOf("Allow" to allowed), isHead = isHead)
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        try {
            when (router.checkAuthForPath(path, headers, remoteIp)) {
                429 -> return ParseOutcome.Error(429, "rate_limited", router.retryAfterHeadersFor(remoteIp), isHead = isHead)
                401 -> return ParseOutcome.Error(401, "unauthorized", LanWebRemoteRouter.UNAUTHORIZED_HEADERS, isHead = isHead)
            }
        } catch (t: Throwable) {
            safeLogWarn("Auth exception on $methodRaw $path", t)
            return ParseOutcome.Error(500, "internal_error", isHead = isHead)
        }
        return readBodyAndBuild(socket, input, output, isHttp11, methodRaw, path, query, headers, contentLengthLong, okHdrs.isChunked, remoteIp, acquireUploadPermit)
    }

    private fun parseHeaders(lines: List<String>, headers: LinkedHashMap<String, String>, isHttp11: Boolean, authorityOverride: String?): HeaderParse {
        headers.clear(); var teValues: ArrayList<String>? = null
        var clCount = 0; var authCount = 0; var hostCount = 0; var expectCount = 0; var fnCount = 0
        var hostForbidden = false; var expectValue: String? = null
        for (i in 1 until lines.size) {
            val ln = lines[i]; val idx = ln.indexOf(':')
            if (idx <= 0) return HeaderParse.Bad(400, "invalid_headers")
            val k = ln.substring(0, idx)
            if (!isHttpToken(k)) return HeaderParse.Bad(400, "invalid_headers")
            var vs = idx + 1; var ve = ln.length
            if (hasInvalidFieldValueChar(ln, vs)) return HeaderParse.Bad(400, "invalid_headers")
            while (vs < ve && (ln[vs] == ' ' || ln[vs] == '\t')) vs++
            while (ve > vs && (ln[ve - 1] == ' ' || ln[ve - 1] == '\t')) ve--
            val v = ln.substring(vs, ve)
            when {
                k.equals("Transfer-Encoding", true) -> (teValues ?: ArrayList<String>(1).also { teValues = it }).add(v)
                k.equals("Content-Length", true) -> clCount++
                k.equals("X-Auth-Token", true) -> authCount++
                k.equals("Host", true) -> {
                    hostCount++
                    if (authorityOverride != null || v != lastValidHost) {
                        if (!WebRemoteProtocol.isValidHttpHostSyntax(v)) return HeaderParse.Bad(400, "invalid_headers")
                        if (authorityOverride == null) { if (!WebRemoteProtocol.isValidHttpHost(v)) hostForbidden = true else lastValidHost = v }
                    }
                }
                k.equals("Expect", true) -> { expectCount++; expectValue = v }
                k.equals("X-Filename", true) -> fnCount++
            }
            if (k.equals("Accept-Encoding", true)) {
                val prevKey = headers.keys.firstOrNull { it.equals("Accept-Encoding", true) }
                if (prevKey != null) headers[prevKey] = "${headers[prevKey]}, $v" else headers[k] = v
            } else headers[k] = v
        }
        if (clCount > 1 || authCount > 1 || hostCount > 1 || expectCount > 1 || fnCount > 1) return HeaderParse.Bad(400, "invalid_headers")
        if (isHttp11 && hostCount != 1) return HeaderParse.Bad(400, "missing_host")
        if ((authorityOverride != null && !WebRemoteProtocol.isValidHttpHost(authorityOverride)) || hostForbidden) return HeaderParse.Bad(403, "forbidden")
        return when (LanWebRemoteRouter.classifyTransferEncoding(teValues ?: emptyList(), clCount > 0, !isHttp11)) {
            400 -> HeaderParse.Bad(400, "invalid_headers")
            501 -> HeaderParse.Bad(501, "not_implemented")
            1 -> HeaderParse.Ok(headers, expectValue, isChunked = true)
            else -> HeaderParse.Ok(headers, expectValue, isChunked = false)
        }
    }

    private fun readBodyAndBuild(
        socket: Socket, input: InputStream, output: OutputStream, isHttp11: Boolean,
        method: String, path: String, query: Map<String, String>, headers: Map<String, String>,
        contentLengthLong: Long, isChunked: Boolean, remoteIp: String, acquireUploadPermit: () -> Boolean
    ): ParseOutcome {
        val isUpload = method == "POST" && path == "/api/wallpaper"
        val maxBody = if (isUpload) WebRemoteProtocol.MAX_UPLOAD_BYTES.toLong()
            else if (method == "POST" && path == "/api/backup") WebRemoteProtocol.MAX_BACKUP_BYTES.toLong()
            else WebRemoteProtocol.MAX_JSON_BYTES.toLong()
        if (!isChunked && contentLengthLong > maxBody) return ParseOutcome.Error(413, "payload_too_large")
        val uploadFileName = if (isUpload) {
            val fn = WebRemoteProtocol.extractWallpaperFilename(headers, query) ?: return ParseOutcome.Error(400, "invalid_filename")
            if (!acquireUploadPermit()) return ParseOutcome.Error(503, "service_unavailable", RETRY_AFTER_1)
            fn
        } else null
        val contentLength = contentLengthLong.toInt()
        if (isHttp11 && (isChunked || contentLength > 0) && expectsContinue(headers)) { output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); output.flush() }
        val bodyRes = when {
            isChunked -> readChunkedWithDeadline(socket, input, maxBody.toInt(), uploadFileName)
            contentLength > 0 -> readExactWithDeadline(socket, input, contentLength, uploadFileName)
            else -> BodyRead.Bytes(ByteArray(0))
        }
        return if (bodyRes is BodyRead.Err) ParseOutcome.Error(bodyRes.status, bodyRes.code)
            else ParseOutcome.Ok(LanWebRemoteRouter.HttpRequest(method, path, query, Collections.unmodifiableMap(LinkedHashMap(headers)), (bodyRes as BodyRead.Bytes).value, remoteIp))
    }

    private fun headerErr(st: Int, code: String, buf: ByteArray, len: Int): HeaderBlock = HeaderBlock.Err(st, code, startsWithHead(buf, len))

    private fun readHeaderBlock(socket: Socket, input: InputStream, hdrInit: ByteArray): HeaderBlock {
        var buf = hdrInit; var len = 0; var sp1 = -1; var sp2 = -1
        val deadlineNs = System.nanoTime() + effHeaderDeadlineMs * 1_000_000L
        var state = 0; var seenFirstLine = false; var leadCr = false; var leadSkipped = 0
        try {
            while (len < MAX_HEADER_BYTES) {
                val b = readByteBefore(socket, input, deadlineNs)
                if (b == -2) return headerErr(408, "request_timeout", buf, len)
                if (b < 0) return if (len == 0 && !leadCr) HeaderBlock.Eof else headerErr(400, "incomplete_headers", buf, len)
                if (len == 0 && leadSkipped < MAX_LEADING_CRLFS && (leadCr || b == '\r'.code || b == '\n'.code)) {
                    if (leadCr) { if (b == '\n'.code) { leadCr = false; leadSkipped++; continue } else return HeaderBlock.Err(400, "invalid_headers", false) }
                    if (b == '\r'.code) { leadCr = true; continue }
                    return HeaderBlock.Err(400, "invalid_headers", false)
                }
                if (((state == 1 || state == 3) && b != '\n'.code) || (b == '\n'.code && state != 1 && state != 3)) return headerErr(400, "invalid_headers", buf, len)
                if (len == buf.size) {
                    val grown = buf.copyOf(minOf(buf.size * 2, MAX_HEADER_BYTES))
                    if (buf !== hdrInit) buf.fill(0)
                    buf = grown
                }
                if (!seenFirstLine && b == ' '.code) {
                    if (sp1 < 0) sp1 = len else if (sp2 < 0) sp2 = len else return headerErr(400, "bad_request_line", buf, len)
                }
                buf[len++] = b.toByte()
                state = when { state == 0 && b == '\r'.code -> 1; state == 1 && b == '\n'.code -> 2; state == 2 && b == '\r'.code -> 3; state == 3 && b == '\n'.code -> 4; else -> 0 }
                if (!seenFirstLine && state == 2) {
                    seenFirstLine = true
                    if (sp1 > 0 && sp2 > sp1 && (sp2 - sp1 - 1) > WebRemoteProtocol.MAX_URI_BYTES) return headerErr(414, "uri_too_long", buf, len)
                }
                if (state == 4) return HeaderBlock.Text(String(buf, 0, len, Charsets.ISO_8859_1))
            }
            if (seenFirstLine) return headerErr(431, "header_too_large", buf, len)
            val uriEnd = if (sp2 > sp1) sp2 else if (state == 1) len - 1 else len
            return if (sp1 > 0 && (uriEnd - sp1 - 1) > WebRemoteProtocol.MAX_URI_BYTES) headerErr(414, "uri_too_long", buf, len)
                else headerErr(400, "bad_request_line", buf, len)
        } finally {
            if (buf !== hdrInit) buf.fill(0)
        }
    }

    private fun applyRemainingTimeout(socket: Socket, input: InputStream, deadlineNs: Long): Boolean {
        val remNs = deadlineNs - System.nanoTime(); if (remNs <= 0L) return false
        if (input.available() == 0) {
            val want = ((remNs + 999_999L) / 1_000_000L).coerceIn(1L, effSocketTimeoutMs.toLong()).toInt(); val wb = workerBuf()
            if (wb.lastSoTimeoutMs != want && (wb.lastSoTimeoutMs < 0 || want <= 250 || kotlin.math.abs(want - wb.lastSoTimeoutMs) >= 250)) { socket.soTimeout = want; wb.lastSoTimeoutMs = want }
        }
        return true
    }

    private fun readByteBefore(socket: Socket, input: InputStream, deadlineNs: Long): Int =
        if (input.available() > 0) input.read() else if (!applyRemainingTimeout(socket, input, deadlineNs)) -2 else try { input.read() } catch (_: SocketTimeoutException) { -2 }

    private fun readCrlfLine(socket: Socket, input: InputStream, deadlineNs: Long, maxBytes: Int): Pair<Int, String?> {
        val line = ByteArrayOutputStream(64); var sawCr = false
        while (line.size() <= maxBytes) {
            val b = readByteBefore(socket, input, deadlineNs)
            if (b == -2) return 408 to null; if (b < 0) return -1 to null
            if (sawCr) return if (b == '\n'.code) 0 to line.toByteArray().toString(Charsets.ISO_8859_1) else 400 to null
            if (b == '\r'.code) { sawCr = true; continue }
            if (b == '\n'.code || line.size() >= maxBytes) return 400 to null
            line.write(b)
        }
        return 400 to null
    }

    private fun readChunkedWithDeadline(socket: Socket, input: InputStream, maxBody: Int, uploadFileName: String?): BodyRead {
        val acc = HttpDeadlineSupport.SegmentedByteAccum(maxBody, minOf(maxBody, 4096))
        val deadlineNs = System.nanoTime() + effBodyDeadlineMs * 1_000_000L
        val buf = ByteArray(8192); var chunkCount = 0; var framingBytes = 0
        val needMagic = WebRemoteProtocol.imageMagicMinBytes(uploadFileName); var magicOk = needMagic == 0
        while (true) {
            val (st, line) = readCrlfLine(socket, input, deadlineNs, MAX_CHUNK_LINE_BYTES)
            if (st == 408) return BodyRead.Err(408, "request_timeout"); if (st < 0) return BodyRead.Err(400, "incomplete_body")
            if (st != 0 || line == null) return BodyRead.Err(400, "invalid_chunk")
            framingBytes += line.length + 2; if (framingBytes > MAX_CHUNK_FRAMING_BYTES) return BodyRead.Err(400, "invalid_chunk")
            var hexEnd = 0
            while (hexEnd < line.length && (line[hexEnd] in '0'..'9' || line[hexEnd] in 'a'..'f' || line[hexEnd] in 'A'..'F')) hexEnd++
            if (hexEnd == 0 || !WebRemoteProtocol.isValidChunkExt(line, hexEnd)) return BodyRead.Err(400, "invalid_chunk")
            val trimmedHex = line.substring(0, hexEnd).trimStart('0').ifEmpty { "0" }
            if (trimmedHex.length > 15) return BodyRead.Err(413, "payload_too_large")
            val chunkSize = trimmedHex.toLongOrNull(16) ?: return BodyRead.Err(400, "invalid_chunk")
            if (chunkSize == 0L) {
                var tLines = 0; var tBytes = 0
                while (true) {
                    val (ts, tl) = readCrlfLine(socket, input, deadlineNs, MAX_CHUNK_LINE_BYTES)
                    if (ts == 408) return BodyRead.Err(408, "request_timeout"); if (ts < 0) return BodyRead.Err(400, "incomplete_body")
                    if (ts != 0 || tl == null) return BodyRead.Err(400, "invalid_chunk")
                    if (tl.isEmpty()) return BodyRead.Bytes(acc.toByteArray())
                    tLines++; tBytes += tl.length + 2; val colon = tl.indexOf(':')
                    if (tLines > MAX_TRAILER_LINES || tBytes > MAX_TRAILER_BYTES || colon <= 0 || !isHttpToken(tl.substring(0, colon)) || hasInvalidFieldValueChar(tl, colon + 1)) return BodyRead.Err(400, "invalid_chunk")
                }
            }
            chunkCount++; framingBytes += 2
            if (chunkCount > MAX_CHUNKS || framingBytes > MAX_CHUNK_FRAMING_BYTES) return BodyRead.Err(400, "invalid_chunk")
            if (chunkSize > (maxBody - acc.total).toLong()) return BodyRead.Err(413, "payload_too_large")
            var remaining = chunkSize.toInt()
            while (remaining > 0) {
                if (!applyRemainingTimeout(socket, input, deadlineNs)) return BodyRead.Err(408, "request_timeout")
                val n = try { input.read(buf, 0, minOf(remaining, buf.size)) } catch (_: SocketTimeoutException) { return BodyRead.Err(408, "request_timeout") }
                if (n <= 0) return BodyRead.Err(400, "incomplete_body")
                acc.write(buf, 0, n); remaining -= n
                if (!magicOk && acc.total >= needMagic) {
                    if (!WebRemoteProtocol.hasValidImageMagic(acc.copyPrefix(needMagic), uploadFileName!!)) return BodyRead.Err(400, "invalid_image_magic")
                    magicOk = true
                }
            }
            val cr = readByteBefore(socket, input, deadlineNs); if (cr == -2) return BodyRead.Err(408, "request_timeout"); if (cr < 0) return BodyRead.Err(400, "incomplete_body")
            val lf = readByteBefore(socket, input, deadlineNs); if (lf == -2) return BodyRead.Err(408, "request_timeout"); if (lf < 0) return BodyRead.Err(400, "incomplete_body")
            if (cr != '\r'.code || lf != '\n'.code) return BodyRead.Err(400, "invalid_chunk")
        }
    }

    private fun fillExactSlice(socket: Socket, input: InputStream, dst: ByteArray, startOff: Int, targetOff: Int, deadlineNs: Long, needMagic: Int, uploadFileName: String?, checkMagic: Boolean): Pair<BodyRead.Err?, Boolean> {
        var off = startOff; var magicOk = !checkMagic
        while (off < targetOff) {
            if (!applyRemainingTimeout(socket, input, deadlineNs)) return BodyRead.Err(408, "request_timeout") to magicOk
            val n = try { input.read(dst, off, minOf(65_536, targetOff - off)) } catch (_: SocketTimeoutException) { return BodyRead.Err(408, "request_timeout") to magicOk }
            if (n <= 0) return BodyRead.Err(400, "incomplete_body") to magicOk
            off += n
            if (!magicOk && off >= needMagic) {
                if (!WebRemoteProtocol.hasValidImageMagic(dst.copyOf(needMagic), uploadFileName!!)) return BodyRead.Err(400, "invalid_image_magic") to false
                magicOk = true
            }
        }
        return null to magicOk
    }

    private fun readExactWithDeadline(socket: Socket, input: InputStream, size: Int, uploadFileName: String?): BodyRead {
        val deadlineNs = System.nanoTime() + effBodyDeadlineMs * 1_000_000L
        val needMagic = WebRemoteProtocol.imageMagicMinBytes(uploadFileName)
        if (size <= 65_536) {
            val out = ByteArray(size)
            val (err, _) = fillExactSlice(socket, input, out, 0, size, deadlineNs, needMagic, uploadFileName, needMagic > 0)
            return err ?: BodyRead.Bytes(out)
        }
        val prefixLen = maxOf(needMagic, 8192); val prefix = ByteArray(prefixLen)
        val (pErr, _) = fillExactSlice(socket, input, prefix, 0, prefixLen, deadlineNs, needMagic, uploadFileName, needMagic > 0)
        if (pErr != null) return pErr
        val out = ByteArray(size); System.arraycopy(prefix, 0, out, 0, prefixLen)
        val (rErr, _) = fillExactSlice(socket, input, out, prefixLen, size, deadlineNs, 0, null, false)
        return rErr ?: BodyRead.Bytes(out)
    }

    private fun startsWithHead(raw: ByteArray, len: Int): Boolean = len >= 5 &&
        raw[0] == 'H'.code.toByte() && raw[1] == 'E'.code.toByte() && raw[2] == 'A'.code.toByte() && raw[3] == 'D'.code.toByte() && raw[4] == ' '.code.toByte()
    private fun expectsContinue(headers: Map<String, String>): Boolean = headers.any { (k, v) -> k.equals("Expect", true) && v.equals("100-continue", true) }
    private fun readContentLengthLong(headers: Map<String, String>): Long? {
        for ((k, v) in headers) if (k.equals("Content-Length", true)) return if (v.isEmpty() || !v.all { it in '0'..'9' }) null else v.toLongOrNull() ?: Long.MAX_VALUE
        return 0L
    }
    private fun hasInvalidFieldValueChar(s: String, from: Int): Boolean {
        for (j in from until s.length) { val c = s[j].code; if ((c < 0x20 && c != 0x09) || c == 0x7F) return true }; return false
    }
    private fun isHttpToken(s: String): Boolean = WebRemoteProtocol.isHttpToken(s)
    private fun isEarlyErrorStatus(status: Int): Boolean = when (status) { 400, 401, 403, 404, 405, 411, 413, 414, 417, 429, 431, 500, 501, 503, 505 -> true; else -> false }
    private fun jsonError(status: Int, code: String, extraHeaders: Map<String, String> = emptyMap()): LanWebRemoteRouter.HttpResponse =
        LanWebRemoteRouter.HttpResponse(status, CT_JSON, "{\"ok\":false,\"error\":\"$code\"}".toByteArray(Charsets.UTF_8), extraHeaders)

    private fun shutdownAndLinger(socket: Socket, drain: Boolean) {
        try { socket.shutdownOutput() } catch (_: Throwable) {}
        if (!drain) return
        try {
            val inp = socket.getInputStream(); val buf = ByteArray(4096)
            val deadlineNs = System.nanoTime() + LINGER_MAX_MS * 1_000_000L; var drained = 0
            while (drained < LINGER_MAX_BYTES) {
                val remMs = (deadlineNs - System.nanoTime()) / 1_000_000L; if (remMs <= 0L) break
                socket.soTimeout = minOf(LINGER_READ_TIMEOUT_MS.toLong(), remMs).toInt()
                val n = inp.read(buf, 0, minOf(buf.size, LINGER_MAX_BYTES - drained)); if (n < 0) break; if (n > 0) drained += n
            }
        } catch (_: Throwable) {}
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"; 304 -> "Not Modified"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
        405 -> "Method Not Allowed"; 408 -> "Request Timeout"; 411 -> "Length Required"; 413 -> "Payload Too Large"
        414 -> "URI Too Long"; 417 -> "Expectation Failed"; 429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"; 500 -> "Internal Server Error"; 501 -> "Not Implemented"
        503 -> "Service Unavailable"; 504 -> "Gateway Timeout"; 505 -> "HTTP Version Not Supported"; else -> "Error"
    }
    private fun appendExtraHeaders(head: StringBuilder, extra: Map<String, String>) {
        val emitted = HashSet<String>(STANDARD_RESPONSE_HEADERS.size + extra.size).apply { addAll(STANDARD_RESPONSE_HEADERS) }
        for ((k, v) in extra) if (isHttpToken(k) && emitted.add(k.lowercase(Locale.ROOT))) head.append(k).append(": ").append(sanitizeHeaderValue(v)).append("\r\n")
    }
    private fun writeHttpResponse(socket: Socket, output: OutputStream, res: LanWebRemoteRouter.HttpResponse) {
        val hasExtra = res.extraHeaders.isNotEmpty(); val wb = workerBuf()
        val csp = if (hasExtra) res.extraHeaders.entries.firstOrNull { it.key.equals("Content-Security-Policy", true) }?.value ?: STRICT_CSP_HEADER else STRICT_CSP_HEADER
        val cc = if (hasExtra) res.extraHeaders.entries.firstOrNull { it.key.equals("Cache-Control", true) }?.value?.let(::sanitizeHeaderValue) ?: "no-store" else "no-store"
        val ct = if (res.contentType === CT_JSON) CT_JSON else sanitizeHeaderValue(res.contentType)
        val cspSafe = if (csp === STRICT_CSP_HEADER) STRICT_CSP_HEADER else sanitizeHeaderValue(csp)
        val head = wb.outSb.apply { setLength(0) }
            .append("HTTP/1.1 ").append(res.status).append(' ').append(reasonPhrase(res.status)).append("\r\nDate: ").append(cachedHttpDate())
            .append("\r\nContent-Type: ").append(ct).append("\r\nContent-Length: ").append(res.declaredContentLength)
            .append("\r\nConnection: close\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\nCross-Origin-Resource-Policy: same-origin\r\n")
            .append("Content-Security-Policy: ").append(cspSafe).append("\r\nCache-Control: ").append(cc).append("\r\n")
        if (hasExtra) appendExtraHeaders(head, res.extraHeaders)
        head.append("\r\n")
        val hLen = head.length; val bLen = res.body.size
        val writeBudgetMs = maxOf(effBodyDeadlineMs, effSocketTimeoutMs.toLong()).coerceIn(200L, MAX_DEADLINE_MS)
        val guard = if (bLen > 16_384) try { WRITE_WATCHDOG.schedule({ closeQuietly(socket) }, writeBudgetMs, TimeUnit.MILLISECONDS) } catch (_: Throwable) { null } else null
        try {
            if (bLen <= 16_384) {
                val total = hLen + bLen; val dst = if (total <= wb.outBytes.size) wb.outBytes else ByteArray(total)
                for (i in 0 until hLen) { val c = head[i].code; dst[i] = if (c <= 0xFF) c.toByte() else '?'.code.toByte() }
                if (bLen > 0) System.arraycopy(res.body, 0, dst, hLen, bLen)
                output.write(dst, 0, total)
            } else {
                val dst = if (hLen <= wb.outBytes.size) wb.outBytes else ByteArray(hLen)
                for (i in 0 until hLen) { val c = head[i].code; dst[i] = if (c <= 0xFF) c.toByte() else '?'.code.toByte() }
                output.write(dst, 0, hLen); var off = 0
                while (off < bLen) { val chunk = minOf(32_768, bLen - off); output.write(res.body, off, chunk); off += chunk }
            }
            output.flush()
        } finally { guard?.cancel(false) }
    }

    private fun closeQuietly(c: Closeable?) { try { c?.close() } catch (_: Throwable) {} }
    private fun sleepQuietly(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } }
    private fun safeLogInfo(msg: String) { try { Log.i(TAG, msg) } catch (_: Throwable) {} }
    private fun safeLogWarn(msg: String, t: Throwable) { try { Log.w(TAG, msg, t) } catch (_: Throwable) {} }
    private fun newExecutor(threads: Int, queueCap: Int, threadName: String): ThreadPoolExecutor = ThreadPoolExecutor(
        threads.coerceAtLeast(1), threads.coerceAtLeast(1), WORKER_IDLE_TIMEOUT_SEC, TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCap.coerceAtLeast(1)), ThreadFactory { r -> Thread(r, threadName).apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
}
