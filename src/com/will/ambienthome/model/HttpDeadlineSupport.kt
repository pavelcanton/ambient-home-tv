package com.will.ambienthome.model

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Надёжные примитивы настенного HTTP-дедлайна (0 Android-зависимостей):
 * - насыщающий перевод ms->ns без Long-переполнения;
 * - отслеживание всех TLS-сокетов с немедленным отклонением/закрытием после таймаута или прерывания;
 * - DeadlineQueueInputStream с гарантированной доставкой EOF/Throwable и немедленным снятием pump-потока при close();
 * - строгое ограниченное UTF-8 чтение с Long-счётчиком и MAX_ZERO_READS.
 */
internal object HttpDeadlineSupport {

    const val MAX_ZERO_READS = 16
    private const val MAX_TIMEOUT_MS: Long = Long.MAX_VALUE / 2_000_000L
    private val EMPTY_BYTES = ByteArray(0)

    internal class SegmentedByteAccum(maxBytes: Int, initialHint: Int = 4096) {
        private val cap = maxBytes.coerceAtLeast(0)
        private val chunks = ArrayList<ByteArray>(8)
        private var cur: ByteArray = ByteArray(minOf(cap, initialHint.coerceIn(256, 8192)))
        private var curPos = 0
        var total: Int = 0; private set

        fun write(src: ByteArray, off: Int, len: Int) {
            var o = off; var rem = len
            while (rem > 0) {
                if (curPos == cur.size) {
                    chunks.add(cur)
                    val nextSize = minOf(65_536, maxOf(cur.size * 2, 8192), (cap - total).coerceAtLeast(1))
                    cur = ByteArray(nextSize)
                    curPos = 0
                }
                val take = minOf(rem, cur.size - curPos)
                System.arraycopy(src, o, cur, curPos, take)
                o += take; curPos += take; total += take; rem -= take
            }
        }

        fun copyPrefix(maxLen: Int): ByteArray {
            val want = minOf(maxLen, total)
            val out = ByteArray(want); var pos = 0
            for (i in 0 until chunks.size) {
                if (pos >= want) break
                val c = chunks[i]; val take = minOf(c.size, want - pos)
                System.arraycopy(c, 0, out, pos, take); pos += take
            }
            if (pos < want && curPos > 0) System.arraycopy(cur, 0, out, pos, minOf(curPos, want - pos))
            return out
        }

        fun toByteArray(): ByteArray {
            if (total == 0) return EMPTY_BYTES
            if (chunks.isEmpty() && curPos == cur.size) return cur
            val out = ByteArray(total); var pos = 0
            for (i in 0 until chunks.size) {
                val c = chunks[i]; System.arraycopy(c, 0, out, pos, c.size); pos += c.size
                chunks[i] = EMPTY_BYTES
            }
            if (curPos > 0) System.arraycopy(cur, 0, out, pos, curPos)
            chunks.clear(); cur = EMPTY_BYTES; curPos = 0
            return out
        }
    }

    private val WATCHDOG_EXEC: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "ambient-http-deadline").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(10L, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    private val ACTIVE_PUMPS = Semaphore(6)

    private val PUMP_EXEC: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(0, 18, 5L, TimeUnit.SECONDS, SynchronousQueue()) { r ->
            Thread(r, "ambient-http-pump").apply { isDaemon = true }
        }
    }

    private val ABORT_EXEC: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            0, 12, 5L, TimeUnit.SECONDS, SynchronousQueue(),
            { r -> Thread(r, "ambient-http-abort").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy()
        )
    }

    private fun isJdkSunHttpConn(conn: HttpURLConnection): Boolean = conn.javaClass.name.startsWith("sun.net.www.protocol.")

    private fun runAsyncAbort(action: () -> Unit) {
        try { ABORT_EXEC.execute { try { action() } catch (_: Throwable) {} } } catch (_: Throwable) {}
    }

    fun clampTimeoutMs(totalTimeoutMs: Long): Long = totalTimeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)

    fun computeDeadlineNs(totalTimeoutMs: Long): Long =
        System.nanoTime() + clampTimeoutMs(totalTimeoutMs) * 1_000_000L

    private class TrackingSslSocketFactory(
        private val delegate: SSLSocketFactory,
        private val sockets: MutableSet<Socket>,
        private val isAborted: () -> Boolean
    ) : SSLSocketFactory() {
        private fun track(creator: () -> Socket): Socket {
            if (isAborted()) throw IOException("HTTP deadline guard aborted")
            val s = creator()
            sockets.add(s)
            if (isAborted()) {
                sockets.remove(s)
                try { s.close() } catch (_: Throwable) {}
                throw IOException("HTTP deadline guard aborted")
            }
            return s
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = track { delegate.createSocket() }
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            if (isAborted()) {
                if (autoClose) try { s.close() } catch (_: Throwable) {}
                throw IOException("HTTP deadline guard aborted")
            }
            return track { delegate.createSocket(s, host, port, autoClose) }
        }
        override fun createSocket(host: String, port: Int): Socket = track { delegate.createSocket(host, port) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            track { delegate.createSocket(host, port, localHost, localPort) }
        override fun createSocket(host: InetAddress, port: Int): Socket = track { delegate.createSocket(host, port) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            track { delegate.createSocket(address, port, localAddress, localPort) }
    }

    /** Неблокирующий дедлайн-поток с гарантированной доставкой EOF/Throwable и освобождением pump-потока при close(). */
    internal class DeadlineQueueInputStream(
        private val raw: InputStream,
        private val conn: HttpURLConnection,
        private val deadlineNs: Long,
        private val onAbortConn: () -> Unit,
        private val onPumpDone: () -> Unit
    ) : InputStream() {
        private val eofMarker = Any()
        private val closedMarker = Any()
        private val timeoutMarker = Any()
        private val queue = ArrayBlockingQueue<Any>(4)
        private val closed = AtomicBoolean(false)
        private val timedOutAbort = AtomicBoolean(false)
        private val pumpStopped = AtomicBoolean(false)
        private val permitReleased = AtomicBoolean(false)
        private val terminalState = AtomicReference<Any?>(null)
        private val pumpFuture: Future<*>
        private var curBuf: ByteArray? = null
        private var curOff = 0
        private var reachedEof = false

        private fun releasePermitOnce() {
            if (permitReleased.compareAndSet(false, true)) ACTIVE_PUMPS.release()
        }

        init {
            if (!ACTIVE_PUMPS.tryAcquire()) {
                throw RejectedExecutionException("HTTP pump pool saturated (6 active streams)")
            }
            pumpFuture = try {
                PUMP_EXEC.submit {
                    val tmp = ByteArray(8192)
                    var zeros = 0
                    try {
                        while (!closed.get() && !timedOutAbort.get()) {
                            val n = raw.read(tmp)
                            if (n < 0) {
                                deliverTerminal(eofMarker)
                                break
                            }
                            if (n == 0) {
                                if (++zeros > MAX_ZERO_READS) {
                                    deliverTerminal(IOException("HTTP stream zero-read stall"))
                                    break
                                }
                                continue
                            }
                            zeros = 0
                            val copy = tmp.copyOf(n)
                            if (!offerUntilDeadline(copy)) break
                        }
                    } catch (t: Throwable) {
                        if (t is InterruptedException) Thread.currentThread().interrupt()
                        if (!closed.get() && !timedOutAbort.get()) deliverTerminal(t)
                    } finally {
                        pumpStopped.set(true)
                        releasePermitOnce()
                        try { raw.close() } catch (_: Throwable) {}
                        try { conn.disconnect() } catch (_: Throwable) {}
                        onPumpDone()
                    }
                }
            } catch (t: Throwable) {
                releasePermitOnce()
                throw t
            }
        }

        private fun offerUntilDeadline(item: Any): Boolean {
            while (!closed.get() && !timedOutAbort.get()) {
                val rem = deadlineNs - System.nanoTime()
                if (rem <= 0L) return false
                try {
                    if (queue.offer(item, minOf(rem, 50_000_000L), TimeUnit.NANOSECONDS)) return true
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return false
        }

        private fun deliverTerminal(marker: Any) {
            if (closed.get() || timedOutAbort.get()) return
            terminalState.compareAndSet(null, marker)
            offerUntilDeadline(marker)
        }

        internal fun abortForTimeoutOrCancel() {
            if (!timedOutAbort.compareAndSet(false, true)) return
            terminalState.set(timeoutMarker)
            queue.clear()
            queue.offer(timeoutMarker)
            pumpFuture.cancel(true)
            runAsyncAbort(onAbortConn)
        }

        private fun nextChunk(): ByteArray? {
            if (closed.get()) throw IOException("Stream closed")
            if (Thread.currentThread().isInterrupted) throw IOException("HTTP read interrupted")
            if (timedOutAbort.get()) throw IOException("HTTP total timeout exceeded")
            if (deadlineNs - System.nanoTime() <= 0L) throw IOException("HTTP total timeout exceeded")
            if (reachedEof) return null
            if (curBuf != null && curOff < curBuf!!.size) return curBuf
            curBuf = null; curOff = 0
            while (true) {
                if (closed.get()) throw IOException("Stream closed")
                if (Thread.currentThread().isInterrupted) throw IOException("HTTP read interrupted")
                if (timedOutAbort.get()) throw IOException("HTTP total timeout exceeded")
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) throw IOException("HTTP total timeout exceeded")
                val item = try {
                    queue.poll(minOf(remNs, 50_000_000L), TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("HTTP read interrupted")
                }
                if (item == null) {
                    if (closed.get()) throw IOException("Stream closed")
                    if (timedOutAbort.get() || deadlineNs - System.nanoTime() <= 0L) throw IOException("HTTP total timeout exceeded")
                    val term = terminalState.get()
                    if (term != null && queue.isEmpty()) return handleTerminal(term)
                    continue
                }
                return when (item) {
                    closedMarker -> throw IOException("Stream closed")
                    timeoutMarker -> throw IOException(if (Thread.currentThread().isInterrupted) "HTTP read interrupted" else "HTTP total timeout exceeded")
                    eofMarker -> { reachedEof = true; null }
                    is Throwable -> throw IOException("HTTP stream error", item)
                    is ByteArray -> { curBuf = item; curOff = 0; item }
                    else -> null
                }
            }
        }

        private fun handleTerminal(term: Any): ByteArray? = when (term) {
            closedMarker -> throw IOException("Stream closed")
            timeoutMarker -> throw IOException(if (Thread.currentThread().isInterrupted) "HTTP read interrupted" else "HTTP total timeout exceeded")
            eofMarker -> { reachedEof = true; null }
            is Throwable -> throw IOException("HTTP stream error", term)
            else -> null
        }

        override fun read(): Int {
            if (closed.get()) throw IOException("Stream closed")
            return nextChunk()?.let { it[curOff++].toInt() and 0xFF } ?: -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed.get()) throw IOException("Stream closed")
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            val c = nextChunk() ?: return -1
            val take = minOf(len, c.size - curOff)
            System.arraycopy(c, curOff, b, off, take)
            curOff += take
            return take
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            terminalState.set(closedMarker)
            queue.clear()
            queue.offer(closedMarker)
            pumpFuture.cancel(true)
            runAsyncAbort(onAbortConn)
        }
    }

    /** Базовая реализация настенного дедлайна HttpURLConnection с отслеживанием всех сокетов и отменой по interrupt. */
    open class HttpDeadlineGuardCore(
        private val conn: HttpURLConnection,
        totalTimeoutMs: Long
    ) : AutoCloseable {
        private val safeTimeoutMs: Long = clampTimeoutMs(totalTimeoutMs)
        private val deadlineNs: Long = System.nanoTime() + safeTimeoutMs * 1_000_000L
        private val ownerThread: Thread = Thread.currentThread()
        private val pumpLock = Any()
        private val finished = AtomicBoolean(false)
        private val timedOut = AtomicBoolean(false)
        private val aborted = AtomicBoolean(false)
        private val usedPump = AtomicBoolean(false)
        private val pumpDone = AtomicBoolean(false)
        private val sockets = ConcurrentHashMap.newKeySet<Socket>()
        private val activePump = AtomicReference<DeadlineQueueInputStream?>(null)
        private val pulseRef = AtomicReference<ScheduledFuture<*>?>(null)
        private val interruptWatchRef = AtomicReference<ScheduledFuture<*>?>(null)
        private val primaryFuture: ScheduledFuture<*>

        init {
            if (conn is HttpsURLConnection) {
                try {
                    conn.sslSocketFactory = TrackingSslSocketFactory(conn.sslSocketFactory, sockets) {
                        aborted.get() || finished.get() || timedOut.get()
                    }
                } catch (_: Throwable) {}
            }
            primaryFuture = WATCHDOG_EXEC.schedule({ onTimeout() }, safeTimeoutMs, TimeUnit.MILLISECONDS)
            val watchF = WATCHDOG_EXEC.scheduleAtFixedRate({
                if (finished.get() || timedOut.get()) {
                    interruptWatchRef.getAndSet(null)?.cancel(false)
                    return@scheduleAtFixedRate
                }
                if (ownerThread.isInterrupted) {
                    aborted.set(true)
                    abortActiveResources(disconnectConn = true)
                    interruptWatchRef.getAndSet(null)?.cancel(false)
                }
            }, 25L, 25L, TimeUnit.MILLISECONDS)
            interruptWatchRef.set(watchF)
            if (ownerThread.isInterrupted) {
                aborted.set(true)
                abortActiveResources(disconnectConn = true)
            }
        }

        private fun onTimeout() {
            if (finished.get()) return
            timedOut.set(true)
            aborted.set(true)
            abortActiveResources(disconnectConn = true)
            if (!finished.get() && !usedPump.get()) {
                var pulses = 0
                val f = WATCHDOG_EXEC.scheduleAtFixedRate({
                    if (finished.get() || usedPump.get() || ++pulses > 6) {
                        pulseRef.getAndSet(null)?.cancel(false)
                        return@scheduleAtFixedRate
                    }
                    abortActiveResources(disconnectConn = !usedPump.get())
                }, 20L, 20L, TimeUnit.MILLISECONDS)
                pulseRef.set(f)
                if (finished.get()) f.cancel(false)
            }
        }

        private fun closeTrackedSocketsQuietly(): Boolean {
            var closedAny = false
            val it = sockets.iterator()
            while (it.hasNext()) {
                val s = it.next()
                it.remove()
                closedAny = true
                try { s.close() } catch (_: Throwable) {}
            }
            return closedAny
        }

        private fun abortActiveResources(disconnectConn: Boolean) {
            closeTrackedSocketsQuietly()
            val pump = synchronized(pumpLock) { activePump.get() }
            if (pump != null) {
                pump.abortForTimeoutOrCancel()
            } else if (disconnectConn) {
                runAsyncAbort { conn.disconnect() }
            }
        }

        open fun wrapStream(stream: InputStream): InputStream {
            if (finished.get() || timedOut.get() || aborted.get() || Thread.currentThread().isInterrupted || remainingMs() <= 0L) {
                try { stream.close() } catch (_: Throwable) {}
                throw IOException(
                    when {
                        timedOut.get() || remainingMs() <= 0L -> "HTTP total timeout exceeded"
                        finished.get() -> "HTTP guard closed"
                        else -> "HTTP read interrupted"
                    }
                )
            }
            val rem = remainingMs().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val connReadCap = try { conn.readTimeout } catch (_: Throwable) { 0 }
            val effSoTimeout = if (connReadCap > 0) minOf(connReadCap, rem) else rem
            var hasLiveTrackedSsl = false
            val it = sockets.iterator()
            while (it.hasNext()) {
                val s = it.next()
                if (s.isClosed) { it.remove(); continue }
                if (!s.isConnected) continue
                try { s.soTimeout = effSoTimeout; hasLiveTrackedSsl = true } catch (_: Throwable) {}
            }
            if (hasLiveTrackedSsl) return stream

            usedPump.set(true)
            val wrapped = try {
                DeadlineQueueInputStream(
                    raw = stream,
                    conn = conn,
                    deadlineNs = deadlineNs,
                    onAbortConn = {
                        closeTrackedSocketsQuietly()
                        conn.disconnect()
                    },
                    onPumpDone = { pumpDone.set(true) }
                )
            } catch (t: Throwable) {
                usedPump.set(false)
                try { stream.close() } catch (_: Throwable) {}
                throw t
            }
            val errMsg = synchronized(pumpLock) {
                when {
                    !activePump.compareAndSet(null, wrapped) -> "HTTP stream already wrapped"
                    finished.get() || timedOut.get() || aborted.get() ->
                        if (timedOut.get()) "HTTP total timeout exceeded" else "HTTP guard closed"
                    else -> null
                }
            }
            if (errMsg != null) {
                if (errMsg != "HTTP stream already wrapped") synchronized(pumpLock) { activePump.compareAndSet(wrapped, null) }
                wrapped.close()
                throw IOException(errMsg)
            }
            return wrapped
        }

        open fun remainingMs(): Long = (deadlineNs - System.nanoTime()) / 1_000_000L
        open fun isTimedOut(): Boolean = timedOut.get()

        override fun close() {
            finished.set(true)
            aborted.set(true)
            primaryFuture.cancel(false)
            pulseRef.getAndSet(null)?.cancel(false)
            interruptWatchRef.getAndSet(null)?.cancel(false)
            closeTrackedSocketsQuietly()
            val pump = synchronized(pumpLock) { activePump.getAndSet(null) }
            if (pump != null) {
                try { pump.close() } catch (_: Throwable) {}
            } else if (!usedPump.get() || pumpDone.get()) {
                if (isJdkSunHttpConn(conn)) runAsyncAbort { conn.disconnect() }
                else try { conn.disconnect() } catch (_: Throwable) {}
            }
        }
    }

    fun readBoundedUtf8(input: InputStream, maxBytes: Int, totalTimeoutMs: Long): String? {
        if (maxBytes <= 0 || totalTimeoutMs <= 0L) {
            try { input.close() } catch (_: Throwable) {}
            return null
        }
        val deadlineNs = computeDeadlineNs(totalTimeoutMs)
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        val maxL = maxBytes.toLong()
        var total = 0L
        var zeros = 0
        input.use { stream ->
            while (true) {
                if (Thread.currentThread().isInterrupted || (deadlineNs - System.nanoTime()) <= 0L) return null
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) {
                    if (++zeros > MAX_ZERO_READS) return null
                    continue
                }
                zeros = 0
                total += n.toLong()
                if (total > maxL) return null
                out.write(buf, 0, n)
            }
        }
        return WebRemoteProtocol.decodeUtf8Strict(out.toByteArray())
    }

    fun readBoundedStrictUtf8Stream(stream: InputStream, minBytes: Int, maxBytes: Int): String? {
        if (minBytes < 0 || maxBytes < minBytes) return null
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        val maxL = maxBytes.toLong()
        var total = 0L
        var zeros = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("Stream read interrupted")
            val n = stream.read(buf)
            if (n < 0) break
            if (n == 0) {
                if (++zeros >= MAX_ZERO_READS) throw IOException("Stream zero-read stall")
                continue
            }
            zeros = 0
            total += n.toLong()
            if (total > maxL) return null
            out.write(buf, 0, n)
        }
        if (total < minBytes.toLong()) return null
        val decoded = WebRemoteProtocol.decodeUtf8Strict(out.toByteArray()) ?: return null
        return if (decoded.startsWith('\uFEFF')) decoded.substring(1) else decoded
    }
}
