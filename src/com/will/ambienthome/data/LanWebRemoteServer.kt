package com.will.ambienthome.data

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Лёгкий HTTP/1.1 сервер на чистом Kotlin (ServerSocket) для LAN Web-пульта Ambient Home 3.0.2.
 * 0.0% CPU в простое (блокирующий accept()), ограниченный пул daemon-потоков (4 + очередь 32 -> 503),
 * общие дедлайны заголовков/тела (защита от Slowloris), Expect: 100-continue и строгие заголовки безопасности.
 */
class LanWebRemoteServer(
    private val port: Int,
    private val router: LanWebRemoteRouter,
    private val socketTimeoutMs: Int = SOCKET_TIMEOUT_MS,
    private val headerDeadlineMs: Long = HEADER_DEADLINE_MS,
    private val bodyDeadlineMs: Long = BODY_DEADLINE_MS,
    private val maxWorkers: Int = DEFAULT_MAX_WORKERS,
    private val maxQueue: Int = DEFAULT_MAX_QUEUE
) {

    companion object {
        private const val TAG = "AmbientHome"
        private const val SOCKET_TIMEOUT_MS = 6000
        private const val HEADER_DEADLINE_MS = 10_000L
        private const val BODY_DEADLINE_MS = 30_000L
        private const val DEFAULT_MAX_WORKERS = 4
        private const val DEFAULT_MAX_QUEUE = 32
        private const val REJECT_QUEUE_CAP = 8
        private const val MAX_ACCEPT_ERRORS = 5
        private const val ACCEPT_RETRY_SLEEP_MS = 50L
        private const val WORKER_IDLE_TIMEOUT_SEC = 30L
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_HEADER_LINES = 64
        private const val LINGER_READ_TIMEOUT_MS = 40
        private const val LINGER_MAX_MS = 120L
        private const val LINGER_MAX_BYTES = 64 * 1024
        private const val CT_JSON = "application/json; charset=utf-8"
        private val ALLOW_GET = mapOf("Allow" to "GET")
        private val ALLOW_GET_POST = mapOf("Allow" to "GET, POST")
        private val RETRY_AFTER_1 = mapOf("Retry-After" to "1")
        private val RETRY_AFTER_15 = mapOf("Retry-After" to "15")
        private const val CSP_HEADER =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
                "img-src 'self' blob:; manifest-src 'self'; " +
                "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

        fun isAllowedLanAddress(addr: InetAddress?): Boolean =
            addr != null && isAllowedLanBytes(addr.address)

        internal fun isAllowedLanBytes(bytes: ByteArray): Boolean = when (bytes.size) {
            4 -> isAllowedIpv4Bytes(bytes, 0)
            16 -> isAllowedIpv6Bytes(bytes)
            else -> false
        }

        private fun isAllowedIpv4Bytes(b: ByteArray, off: Int): Boolean {
            val a = b[off].toInt() and 0xFF
            val c = b[off + 1].toInt() and 0xFF
            return a == 127 || a == 10 || (a == 172 && c in 16..31) ||
                (a == 192 && c == 168) || (a == 169 && c == 254)
        }

        private fun isAllowedIpv6Bytes(b: ByteArray): Boolean {
            val zeros10 = (0 until 10).all { b[it].toInt() == 0 }
            if (zeros10 && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF) {
                return isAllowedIpv4Bytes(b, 12)
            }
            if (zeros10 && (10 until 15).all { b[it].toInt() == 0 } && b[15].toInt() == 1) return true
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)
        }

        internal fun sanitizeHeaderValue(v: String): String =
            v.filter { (it.code >= 0x20 && it.code != 0x7F) || it == '\t' }
    }

    @Volatile private var running: Boolean = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var workerPool: ThreadPoolExecutor = newExecutor(maxWorkers, maxQueue, "ambient-web-worker")
    @Volatile private var rejectPool: ThreadPoolExecutor = newExecutor(1, REJECT_QUEUE_CAP, "ambient-web-reject")

    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val uploadGate = Semaphore(1)

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
            if (workerPool.isShutdown) workerPool = newExecutor(maxWorkers, maxQueue, "ambient-web-worker")
            if (rejectPool.isShutdown) rejectPool = newExecutor(1, REJECT_QUEUE_CAP, "ambient-web-reject")
            val pool = workerPool
            val rejPool = rejectPool
            serverSocket = ss
            running = true
            acceptThread = Thread({ acceptLoop(ss, pool, rejPool) }, "ambient-web-accept").apply {
                isDaemon = true
                start()
            }
            safeLogInfo("LanWebRemoteServer started on :${ss.localPort}")
            true
        } catch (t: Throwable) {
            safeLogWarn("LanWebRemoteServer start failed on :$port", t)
            stop()
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        closeQuietly(serverSocket)
        serverSocket = null
        acceptThread = null
        val snapshot = activeSockets.toList()
        activeSockets.clear()
        for (sock in snapshot) closeQuietly(sock)
        workerPool.shutdownNow()
        rejectPool.shutdownNow()
    }

    fun isRunning(): Boolean = running

    internal fun boundPort(): Int = serverSocket?.localPort ?: port

    private fun acceptLoop(ss: ServerSocket, pool: ThreadPoolExecutor, rejPool: ThreadPoolExecutor) {
        var consecutiveErrors = 0
        try {
            while (running && !ss.isClosed) {
                val client = try {
                    ss.accept().also { consecutiveErrors = 0 }
                } catch (_: SocketException) {
                    if (!running || ss.isClosed || ++consecutiveErrors >= MAX_ACCEPT_ERRORS) break
                    sleepQuietly(ACCEPT_RETRY_SLEEP_MS)
                    continue
                } catch (e: IOException) {
                    if (!running || ss.isClosed) break
                    safeLogWarn("ServerSocket transient accept IO error", e)
                    if (++consecutiveErrors >= MAX_ACCEPT_ERRORS) break
                    sleepQuietly(ACCEPT_RETRY_SLEEP_MS)
                    continue
                } catch (t: Throwable) {
                    if (running) safeLogWarn("ServerSocket accept error", t)
                    break
                }
                activeSockets.add(client)
                try {
                    pool.execute { handleClient(client) }
                } catch (_: Throwable) {
                    try {
                        rejPool.execute { rejectBusyClient(client) }
                    } catch (_: Throwable) {
                        activeSockets.remove(client)
                        closeQuietly(client)
                    }
                }
            }
        } finally {
            if (serverSocket === ss) running = false
            closeQuietly(ss)
        }
    }

    private fun rejectBusyClient(client: Socket) {
        try {
            if (running) {
                client.soTimeout = 1000
                writeHttpResponse(client.getOutputStream(), jsonError(503, "service_unavailable", RETRY_AFTER_1))
                shutdownAndLinger(client, drain = true)
            }
        } catch (_: Throwable) {
        } finally {
            activeSockets.remove(client)
            closeQuietly(client)
        }
    }

    private fun handleClient(socket: Socket) {
        activeSockets.add(socket)
        var holdsUploadPermit = false
        try {
            socket.soTimeout = socketTimeoutMs
            val output = socket.getOutputStream()
            if (!isAllowedLanAddress(socket.inetAddress)) {
                writeHttpResponse(output, jsonError(403, "forbidden"))
                shutdownAndLinger(socket, drain = true)
                return
            }
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val parsed = readHttpRequest(socket, input, output) {
                if (uploadGate.tryAcquire()) { holdsUploadPermit = true; true } else false
            }
            val (response, earlyError) = when (parsed) {
                ParseOutcome.Eof -> return
                is ParseOutcome.Ok -> routeSafely(parsed.request) to false
                is ParseOutcome.Error ->
                    jsonError(parsed.status, parsed.code, parsed.extraHeaders) to isEarlyErrorStatus(parsed.status)
            }
            writeHttpResponse(output, response)
            shutdownAndLinger(socket, drain = earlyError)
        } catch (_: Throwable) {
        } finally {
            if (holdsUploadPermit) uploadGate.release()
            activeSockets.remove(socket)
            closeQuietly(socket)
        }
    }

    private fun routeSafely(request: LanWebRemoteRouter.HttpRequest): LanWebRemoteRouter.HttpResponse = try {
        router.routePreAuthenticated(request)
    } catch (t: Throwable) {
        safeLogWarn("Router exception on ${request.method} ${request.path}", t)
        jsonError(500, "internal_error")
    }

    private sealed class ParseOutcome {
        data object Eof : ParseOutcome()
        data class Ok(val request: LanWebRemoteRouter.HttpRequest) : ParseOutcome()
        data class Error(
            val status: Int,
            val code: String,
            val extraHeaders: Map<String, String> = emptyMap()
        ) : ParseOutcome()
    }

    private sealed class HeaderBlock {
        data object Eof : HeaderBlock()
        data object TooLarge : HeaderBlock()
        data object Timeout : HeaderBlock()
        data object Incomplete : HeaderBlock()
        data object Malformed : HeaderBlock()
        data class Text(val value: String) : HeaderBlock()
    }

    private sealed class BodyRead {
        data object Incomplete : BodyRead()
        data object Timeout : BodyRead()
        data class Bytes(val value: ByteArray) : BodyRead()
    }

    private sealed class HeaderParse {
        data class Ok(val headers: LinkedHashMap<String, String>, val expectValue: String?) : HeaderParse()
        data class Bad(val status: Int, val code: String) : HeaderParse()
    }

    private fun readHttpRequest(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        acquireUploadPermit: () -> Boolean
    ): ParseOutcome {
        val headerText = when (val hb = readHeaderBlock(socket, input)) {
            HeaderBlock.Eof -> return ParseOutcome.Eof
            HeaderBlock.TooLarge -> return ParseOutcome.Error(431, "header_too_large")
            HeaderBlock.Timeout -> return ParseOutcome.Error(408, "request_timeout")
            HeaderBlock.Incomplete -> return ParseOutcome.Error(400, "incomplete_headers")
            HeaderBlock.Malformed -> return ParseOutcome.Error(400, "invalid_headers")
            is HeaderBlock.Text -> hb.value
        }
        val lines = headerText.removeSuffix("\r\n\r\n").split("\r\n")
        if (lines.isEmpty() || lines[0].isEmpty()) return ParseOutcome.Error(400, "empty_request")
        if (lines.size > MAX_HEADER_LINES) return ParseOutcome.Error(431, "too_many_headers")
        if (lines.any { it.indexOf('\r') >= 0 || it.indexOf('\n') >= 0 }) {
            return ParseOutcome.Error(400, "invalid_headers")
        }
        val reqLine = lines[0]
        if (LanWebRemoteRouter.hasControlChar(reqLine)) return ParseOutcome.Error(400, "bad_request_line")
        val reqParts = reqLine.split(' ')
        if (reqParts.size != 3) return ParseOutcome.Error(400, "bad_request_line")
        val methodRaw = reqParts[0]
        val target = reqParts[1]
        val version = reqParts[2]
        if (!isHttpToken(methodRaw) || (version != "HTTP/1.1" && version != "HTTP/1.0")) {
            return ParseOutcome.Error(400, "bad_request_line")
        }
        val (path, query) = LanWebRemoteRouter.splitAndDecodeTarget(target)
            ?: return ParseOutcome.Error(400, "bad_request_line")
        val hp = parseHeaders(lines, version)
        if (hp is HeaderParse.Bad) return ParseOutcome.Error(hp.status, hp.code)
        val okHdrs = hp as HeaderParse.Ok
        val headers = okHdrs.headers
        if (okHdrs.expectValue != null && !okHdrs.expectValue.equals("100-continue", ignoreCase = true)) {
            return ParseOutcome.Error(417, "expectation_failed")
        }
        if (methodRaw != "GET" && methodRaw != "POST") {
            return ParseOutcome.Error(405, "method_not_allowed", ALLOW_GET_POST)
        }
        if (path == "/" || path == "/index.html" || path == "/manifest.json" || path == "/api/ping") {
            if (methodRaw != "GET") return ParseOutcome.Error(405, "method_not_allowed", ALLOW_GET)
        } else if (!path.startsWith("/api/")) {
            return ParseOutcome.Error(404, "not_found")
        }
        val contentLengthLong = readContentLengthLong(headers)
            ?: return ParseOutcome.Error(400, "bad_content_length")
        if (methodRaw == "GET" && contentLengthLong > 0L) {
            return ParseOutcome.Error(400, "bad_content_length")
        }
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        when (router.checkAuthForPath(path, headers, remoteIp)) {
            429 -> return ParseOutcome.Error(429, "rate_limited", RETRY_AFTER_15)
            401 -> return ParseOutcome.Error(401, "unauthorized")
        }
        return readBodyAndBuild(
            socket, input, output, version, methodRaw, path, query, headers, contentLengthLong, remoteIp, acquireUploadPermit
        )
    }

    private fun parseHeaders(lines: List<String>, version: String): HeaderParse {
        val headers = LinkedHashMap<String, String>()
        var clCount = 0; var authCount = 0; var hostCount = 0; var expectCount = 0; var fnCount = 0
        var expectValue: String? = null
        for (i in 1 until lines.size) {
            val ln = lines[i]
            val idx = ln.indexOf(':')
            if (idx <= 0) return HeaderParse.Bad(400, "invalid_headers")
            val k = ln.substring(0, idx)
            if (!isHttpToken(k)) return HeaderParse.Bad(400, "invalid_headers")
            val rawVal = ln.substring(idx + 1)
            if (rawVal.any { (it.code < 0x20 && it != '\t') || it.code == 0x7F }) {
                return HeaderParse.Bad(400, "invalid_headers")
            }
            val v = trimOws(rawVal)
            if (k.equals("Transfer-Encoding", ignoreCase = true)) return HeaderParse.Bad(400, "invalid_headers")
            when {
                k.equals("Content-Length", ignoreCase = true) -> clCount++
                k.equals("X-Auth-Token", ignoreCase = true) -> authCount++
                k.equals("Host", ignoreCase = true) -> {
                    hostCount++
                    if (!LanWebRemoteRouter.isValidHttpHost(v)) return HeaderParse.Bad(400, "invalid_headers")
                }
                k.equals("Expect", ignoreCase = true) -> { expectCount++; expectValue = v }
                k.equals("X-Filename", ignoreCase = true) -> fnCount++
            }
            headers[k] = v
        }
        if (clCount > 1 || authCount > 1 || hostCount > 1 || expectCount > 1 || fnCount > 1) {
            return HeaderParse.Bad(400, "invalid_headers")
        }
        if (version == "HTTP/1.1" && hostCount != 1) return HeaderParse.Bad(400, "missing_host")
        return HeaderParse.Ok(headers, expectValue)
    }

    private fun readBodyAndBuild(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        version: String,
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        contentLengthLong: Long,
        remoteIp: String,
        acquireUploadPermit: () -> Boolean
    ): ParseOutcome {
        val isUpload = method == "POST" && path == "/api/wallpaper"
        val maxBody = if (isUpload) LanWebRemoteRouter.MAX_UPLOAD_BYTES.toLong()
            else LanWebRemoteRouter.MAX_JSON_BYTES.toLong()
        if (contentLengthLong > maxBody) return ParseOutcome.Error(413, "payload_too_large")
        if (isUpload) {
            if (LanWebRemoteRouter.extractWallpaperFilename(headers, query) == null) {
                return ParseOutcome.Error(400, "invalid_filename")
            }
            if (!acquireUploadPermit()) return ParseOutcome.Error(503, "service_unavailable", RETRY_AFTER_1)
        }
        val contentLength = contentLengthLong.toInt()
        if (version == "HTTP/1.1" && contentLength > 0 && expectsContinue(headers)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val body = if (contentLength > 0) {
            when (val res = readExactWithDeadline(socket, input, contentLength)) {
                BodyRead.Timeout -> return ParseOutcome.Error(408, "request_timeout")
                BodyRead.Incomplete -> return ParseOutcome.Error(400, "incomplete_body")
                is BodyRead.Bytes -> res.value
            }
        } else ByteArray(0)
        return ParseOutcome.Ok(LanWebRemoteRouter.HttpRequest(method, path, query, headers, body, remoteIp))
    }

    private fun readHeaderBlock(socket: Socket, input: InputStream): HeaderBlock {
        val out = ByteArrayOutputStream(1024)
        val deadlineNs = System.nanoTime() + headerDeadlineMs * 1_000_000L
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0L) return HeaderBlock.Timeout
            if (input.available() == 0) {
                socket.soTimeout = ((remNs + 999_999L) / 1_000_000L).coerceIn(1L, socketTimeoutMs.toLong()).toInt()
            }
            val b = try { input.read() } catch (_: SocketTimeoutException) { return HeaderBlock.Timeout }
            if (b < 0) return if (out.size() == 0) HeaderBlock.Eof else HeaderBlock.Incomplete
            if ((state == 1 || state == 3) && b != '\n'.code) return HeaderBlock.Malformed
            if (b == '\n'.code && state != 1 && state != 3) return HeaderBlock.Malformed
            out.write(b)
            state = nextCrlfState(state, b)
            if (state == 4) return HeaderBlock.Text(out.toByteArray().toString(Charsets.ISO_8859_1))
        }
        return HeaderBlock.TooLarge
    }

    private fun nextCrlfState(state: Int, b: Int): Int = when {
        state == 0 && b == '\r'.code -> 1
        state == 1 && b == '\n'.code -> 2
        state == 2 && b == '\r'.code -> 3
        state == 3 && b == '\n'.code -> 4
        else -> 0
    }

    private fun readExactWithDeadline(socket: Socket, input: InputStream, size: Int): BodyRead {
        val chunkSize = minOf(size, 8192)
        val out = ByteArrayOutputStream(chunkSize)
        val chunk = ByteArray(chunkSize)
        val deadlineNs = System.nanoTime() + bodyDeadlineMs * 1_000_000L
        var remaining = size
        while (remaining > 0) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0L) return BodyRead.Timeout
            if (input.available() == 0) {
                socket.soTimeout = ((remNs + 999_999L) / 1_000_000L).coerceIn(1L, socketTimeoutMs.toLong()).toInt()
            }
            val n = try {
                input.read(chunk, 0, minOf(remaining, chunk.size))
            } catch (_: SocketTimeoutException) {
                return BodyRead.Timeout
            }
            if (n <= 0) return BodyRead.Incomplete
            out.write(chunk, 0, n)
            remaining -= n
        }
        return BodyRead.Bytes(out.toByteArray())
    }

    private fun expectsContinue(headers: Map<String, String>): Boolean =
        headers.any { (k, v) -> k.equals("Expect", ignoreCase = true) && v.equals("100-continue", ignoreCase = true) }

    private fun readContentLengthLong(headers: Map<String, String>): Long? {
        for ((k, v) in headers) {
            if (k.equals("Content-Length", ignoreCase = true)) {
                if (v.isEmpty() || !v.all { it in '0'..'9' }) return null
                return v.toLongOrNull() ?: Long.MAX_VALUE
            }
        }
        return 0L
    }

    private fun trimOws(s: String): String = s.trim { it == ' ' || it == '\t' }

    private fun isHttpToken(s: String): Boolean = s.isNotEmpty() && s.all { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
            ch == '!' || ch == '#' || ch == '$' || ch == '%' || ch == '&' || ch == '\'' ||
            ch == '*' || ch == '+' || ch == '-' || ch == '.' || ch == '^' || ch == '_' ||
            ch == '`' || ch == '|' || ch == '~'
    }

    private fun isEarlyErrorStatus(status: Int): Boolean =
        status == 400 || status == 401 || status == 403 || status == 404 || status == 405 ||
            status == 413 || status == 417 || status == 429 || status == 431 || status == 503

    private fun jsonError(
        status: Int,
        code: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): LanWebRemoteRouter.HttpResponse = LanWebRemoteRouter.HttpResponse(
        status, CT_JSON, "{\"ok\":false,\"error\":\"$code\"}".toByteArray(Charsets.UTF_8), extraHeaders
    )

    private fun shutdownAndLinger(socket: Socket, drain: Boolean) {
        try { socket.shutdownOutput() } catch (_: Throwable) {}
        if (!drain) return
        try {
            socket.soTimeout = LINGER_READ_TIMEOUT_MS
            val inp = socket.getInputStream()
            val buf = ByteArray(4096)
            val deadlineNs = System.nanoTime() + LINGER_MAX_MS * 1_000_000L
            var drained = 0
            while (drained < LINGER_MAX_BYTES && (deadlineNs - System.nanoTime()) > 0L) {
                val n = inp.read(buf, 0, minOf(buf.size, LINGER_MAX_BYTES - drained))
                if (n <= 0) break
                drained += n
            }
        } catch (_: Throwable) {}
    }

    private fun writeHttpResponse(output: OutputStream, res: LanWebRemoteRouter.HttpResponse) {
        val reason = when (res.status) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 408 -> "Request Timeout"
            413 -> "Payload Too Large"; 417 -> "Expectation Failed"; 429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"; 500 -> "Internal Server Error"
            503 -> "Service Unavailable"; else -> "Error"
        }
        val head = StringBuilder(320)
        head.append("HTTP/1.1 ").append(res.status).append(' ').append(reason).append("\r\n")
            .append("Content-Type: ").append(sanitizeHeaderValue(res.contentType)).append("\r\n")
            .append("Content-Length: ").append(res.body.size).append("\r\n")
            .append("Connection: close\r\n")
            .append("X-Content-Type-Options: nosniff\r\n")
            .append("X-Frame-Options: DENY\r\n")
            .append("Referrer-Policy: no-referrer\r\n")
            .append("Content-Security-Policy: ").append(CSP_HEADER).append("\r\n")
            .append("Cache-Control: no-store\r\n")
        for ((k, v) in res.extraHeaders) {
            if (isHttpToken(k) && !k.equals("Cache-Control", ignoreCase = true)) {
                head.append(k).append(": ").append(sanitizeHeaderValue(v)).append("\r\n")
            }
        }
        head.append("\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(res.body)
        output.flush()
    }

    private fun closeQuietly(c: Closeable?) { try { c?.close() } catch (_: Throwable) {} }

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun safeLogInfo(msg: String) { try { Log.i(TAG, msg) } catch (_: Throwable) {} }

    private fun safeLogWarn(msg: String, t: Throwable) { try { Log.w(TAG, msg, t) } catch (_: Throwable) {} }

    private fun newExecutor(threads: Int, queueCap: Int, threadName: String): ThreadPoolExecutor = ThreadPoolExecutor(
        threads.coerceAtLeast(1),
        threads.coerceAtLeast(1),
        WORKER_IDLE_TIMEOUT_SEC,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCap.coerceAtLeast(1)),
        ThreadFactory { r -> Thread(r, threadName).apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
}
