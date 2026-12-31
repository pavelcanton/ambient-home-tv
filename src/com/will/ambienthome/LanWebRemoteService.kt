package com.will.ambienthome

import android.app.*
import android.content.*
import android.os.*
import android.util.Log
import com.will.ambienthome.data.*
import com.will.ambienthome.model.RemoteEvent
import java.net.BindException
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/**
 * Лёгкий локальный foreground-сервис LAN Web-пульта (:8765) Ambient Home 3.2.2, работающий даже
 * поверх плееров с 0.0% CPU в простое (блокирующий ServerSocket.accept()).
 */
class LanWebRemoteService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioStateLock: Any? = Any()
    private lateinit var store: LauncherStore
    private lateinit var backend: LanWebRemoteBackend
    @Volatile private var server: LanWebRemoteServer? = null
    @Volatile private var ioActiveServer: LanWebRemoteServer? = null
    @Volatile private var latestStartId: Int = -1
    @Volatile private var opGen: Long = 0L
    @Volatile private var destroyed: Boolean = false
    @Volatile private var createAborted: Boolean = false
    @Volatile private var superseded: Boolean = false
    @Volatile private var serverIo: ExecutorService? = null

    @Volatile internal var serverIoRunner: ((() -> Unit) -> Unit)? = null
    @Volatile internal var mainPoster: ((Runnable) -> Boolean)? = null
    @Volatile internal var mainCallbacksCleaner: (() -> Unit)? = null
    @Volatile internal var serverFactory: ((Int, LanWebRemoteRouter, (String) -> Unit) -> LanWebRemoteServer)? = null
    @Volatile internal var foregroundStarter: ((Int, Int) -> Boolean)? = null
    @Volatile internal var selfStopper: ((Int) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(stateLock()) { destroyed = false; createAborted = false }
        val appCtx = applicationContext
        store = LauncherStore(appCtx)
        ensurePinGenerated(store)
        SleepTimerController.restoreIfNeeded(appCtx)
        backend = createBackend(appCtx, store, mainHandler)
        runCreateForegroundInit(store.readState().features.webRemote.port)
    }

    internal fun runCreateForegroundInit(port: Int): Boolean {
        val ok = invokeStartForeground(port, -1)
        if (!ok) synchronized(stateLock()) { createAborted = true; opGen++; detachActiveServerLocked() }
        return ok
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val earlyStop = synchronized(stateLock()) { if (destroyed) 1 else if (createAborted) 2 else 0 }
        if (earlyStop != 0) {
            if (earlyStop == 2) stopSelfWithForeground(startId)
            return START_NOT_STICKY
        }
        val cfg = store.readState().features.webRemote
        if (!cfg.enabled) {
            val old = synchronized(stateLock()) { opGen++; detachActiveServerLocked() }
            if (old != null) stopDetachedServer(old)
            releaseAndReportStopped(0, "")
            stopSelfWithForeground(startId)
            return START_NOT_STICKY
        }
        var reusePort = -1; var gen = 0L; var prev: LanWebRemoteServer? = null; var stopMode = 0
        synchronized(stateLock()) {
            if (destroyed) stopMode = 1
            else if (createAborted) stopMode = 2
            else {
                val current = ioActiveServer ?: server
                if (current != null && current.isRunning() && current.boundPort() == cfg.port) {
                    ioActiveServer = current; server = current; opGen++; reusePort = current.boundPort()
                } else { gen = ++opGen; prev = detachActiveServerLocked() }
            }
        }
        if (stopMode != 0) {
            if (stopMode == 2) stopSelfWithForeground(startId)
            return START_NOT_STICKY
        }
        if (reusePort >= 0) {
            claimActiveInstance()
            if (!invokeStartForeground(reusePort, startId)) return START_NOT_STICKY
            reportOwnedStatus(true, reusePort, "")
            return START_STICKY
        }
        synchronized(companionLock) { claimActiveLocked(); isServerRunning = false }
        val bk = backend; val port = cfg.port; val syncFailed = AtomicBoolean(false)
        val submitted = dispatchServerIo {
            var createdSrv: LanWebRemoteServer? = null
            try {
                prev?.let { safeStopServer(it) }
                if (synchronized(stateLock()) { destroyed || createAborted || opGen != gen }) return@dispatchServerIo
                awaitPendingTeardowns(this)
                var reuseSrv: LanWebRemoteServer? = null; var leftover: LanWebRemoteServer? = null
                val stale = synchronized(stateLock()) {
                    if (destroyed || createAborted || opGen != gen) true
                    else {
                        val cur = ioActiveServer ?: server
                        if (cur != null && cur.isRunning() && port > 0 && cur.boundPort() == port) {
                            ioActiveServer = cur; server = cur; reuseSrv = cur
                        } else if (cur != null) leftover = detachActiveServerLocked()
                        false
                    }
                }
                if (stale) return@dispatchServerIo
                val reused = reuseSrv
                if (reused != null) {
                    postToMain {
                        val ok = synchronized(stateLock()) { !destroyed && !createAborted && opGen == gen && ioActiveServer === reused }
                        if (!ok || !invokeStartForeground(reused.boundPort(), currentStartId(startId))) return@postToMain
                        reportOwnedStatus(true, reused.boundPort(), "")
                    }
                    return@dispatchServerIo
                }
                leftover?.let { safeStopServer(it) }
                val router = LanWebRemoteRouter(bk)
                val prePublishFatal = AtomicReference<String?>(null)
                val srvRef = AtomicReference<LanWebRemoteServer?>(null)
                val onFatal: (String) -> Unit = { err ->
                    val fatalText = err.ifBlank { "Web-пульт остановлен из-за ошибки сокета" }
                    prePublishFatal.compareAndSet(null, fatalText)
                    srvRef.get()?.let { target -> postToMain { handleFatalServerStop(target, fatalText) } }
                }
                val srv = serverFactory?.invoke(port, router, onFatal) ?: LanWebRemoteServer(port, router, onFatalStop = onFatal)
                srvRef.set(srv); createdSrv = srv
                val started = srv.start()
                var fatalBeforePublish: String? = null
                if (started) {
                    val published = synchronized(stateLock()) {
                        val earlyFatal = prePublishFatal.get()
                        if (destroyed || createAborted || opGen != gen) false
                        else if (earlyFatal != null || !srv.isRunning()) {
                            fatalBeforePublish = earlyFatal ?: srv.lastStartError.ifBlank { "Web-пульт остановлен из-за ошибки сокета" }
                            false
                        } else { ioActiveServer = srv; server = srv; true }
                    }
                    if (!published) {
                        safeStopServer(srv)
                        val fatalErr = fatalBeforePublish
                        if (fatalErr != null) {
                            syncFailed.set(true)
                            postToMain {
                                if (!synchronized(stateLock()) { !destroyed && opGen == gen }) return@postToMain
                                reportOwnedStatus(false, srv.boundPort().takeIf { it > 0 } ?: port, fatalErr)
                                stopSelfWithForeground(currentStartId(startId))
                            }
                        }
                        return@dispatchServerIo
                    }
                } else syncFailed.set(true)
                postToMain {
                    val stillCurrent = synchronized(stateLock()) { !destroyed && !createAborted && opGen == gen && (!started || ioActiveServer === srv) }
                    if (!stillCurrent) return@postToMain
                    val sid = currentStartId(startId)
                    if (started) {
                        val lateFatal = prePublishFatal.get()
                        if (lateFatal != null || !srv.isRunning()) {
                            handleFatalServerStop(srv, lateFatal ?: "Web-пульт остановлен из-за ошибки сокета")
                            return@postToMain
                        }
                        if (!invokeStartForeground(srv.boundPort(), sid)) return@postToMain
                        reportOwnedStatus(true, srv.boundPort(), "")
                    } else {
                        reportOwnedStatus(false, port, srv.lastStartError.ifBlank { "Не удалось открыть порт :$port" })
                        stopSelfWithForeground(sid)
                    }
                }
            } catch (t: Throwable) {
                safeLogWarn("LanWebRemoteService startup failed on :$port", t)
                createdSrv?.let { safeStopServer(it) }
                syncFailed.set(true)
                val errMsg = formatServiceError("Ошибка запуска", t, port)
                postToMain {
                    if (!synchronized(stateLock()) { !destroyed && opGen == gen }) return@postToMain
                    reportOwnedStatus(false, port, errMsg)
                    stopSelfWithForeground(currentStartId(startId))
                }
            }
        }
        if (!submitted) {
            prev?.let { stopDetachedServer(it) }
            if (!synchronized(stateLock()) { destroyed || createAborted }) {
                reportOwnedStatus(false, port, "Не удалось запустить поток Web-пульта")
                stopSelfWithForeground(startId)
            }
            return START_NOT_STICKY
        }
        return if (syncFailed.get()) START_NOT_STICKY else START_STICKY
    }

    private fun handleFatalServerStop(failed: LanWebRemoteServer, err: String) {
        val matched = synchronized(stateLock()) {
            if (destroyed || (ioActiveServer !== failed && server !== failed)) false
            else {
                if (ioActiveServer === failed) ioActiveServer = null
                if (server === failed) server = null
                true
            }
        }
        if (!matched) return
        reportOwnedStatus(false, failed.boundPort(), err.ifBlank { "Web-пульт остановлен из-за ошибки сокета" })
        val sid = latestStartId
        if (sid >= 0) stopSelfWithForeground(sid) else { safeStopForeground(); try { stopSelf() } catch (_: Throwable) {} }
    }

    override fun onDestroy() {
        var toStop: LanWebRemoteServer? = null; var exec: ExecutorService? = null
        synchronized(stateLock()) {
            destroyed = true; opGen++; toStop = detachActiveServerLocked(); exec = serverIo; serverIo = null
        }
        clearMainHandlerCallbacks()
        val customRunner = serverIoRunner; val cleaner = mainCallbacksCleaner
        val handlerRef = try { mainHandler } catch (_: Throwable) { null }
        val clearAfter: () -> Unit = {
            if (cleaner != null) try { cleaner() } catch (_: Throwable) {}
            else try { handlerRef?.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
        }
        if (toStop == null && exec == null && customRunner == null) {
            if (::backend.isInitialized) backend.shutdown()
            clearAfter()
        } else {
            val bk = if (::backend.isInitialized) backend else null
            val srv = toStop; val barrier = registerPendingTeardown(this, fromDestroy = true)
            dispatchTeardown(customRunner, exec) {
                try {
                    if (srv != null) safeStopServer(srv)
                    try { bk?.shutdown() } catch (t: Throwable) { safeLogWarn("backend.shutdown failed", t) }
                    clearAfter()
                } finally { completePendingTeardown(barrier) }
            }
        }
        val dispatch = synchronized(companionLock) {
            val owns = when {
                activeInstance === this -> { activeInstance = null; true }
                !superseded && activeInstance == null -> true
                else -> false
            }
            if (!owns) null
            else if (isServerRunning) updateCompanionStatusLocked(false, 0, lastStartError)
            else { isServerRunning = false; null }
        }
        deliverStatus(dispatch)
        safeStopForeground()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    private fun stateLock(): Any = ioStateLock ?: this
    private fun detachActiveServerLocked(): LanWebRemoteServer? = (ioActiveServer ?: server).also { ioActiveServer = null; server = null }
    private fun ensureServerIoLocked(): ExecutorService = serverIo?.takeUnless { it.isShutdown } ?: newDaemonSingleExecutor("ambient-web-io").also { serverIo = it }
    private fun currentStartId(fallback: Int): Int = latestStartId.let { if (it >= 0) it else fallback }
    private fun invokeStartForeground(port: Int, startId: Int): Boolean = foregroundStarter?.invoke(port, startId) ?: startSilentForeground(port, startId)
    private fun claimActiveLocked() {
        val prev = activeInstance; if (prev != null && prev !== this) prev.superseded = true
        superseded = false; activeInstance = this
    }
    private fun claimActiveInstance() { synchronized(companionLock) { claimActiveLocked() } }
    private fun reportOwnedStatus(running: Boolean, port: Int, error: String) {
        val dispatch = synchronized(companionLock) {
            if (!superseded && (activeInstance == null || activeInstance === this)) {
                if (running) activeInstance = this
                updateCompanionStatusLocked(running, port, error)
            } else null
        }
        deliverStatus(dispatch)
    }
    private fun releaseAndReportStopped(port: Int, error: String) {
        val dispatch = synchronized(companionLock) {
            if (activeInstance === this || (!superseded && activeInstance == null)) {
                activeInstance = null; updateCompanionStatusLocked(false, port, error)
            } else null
        }
        deliverStatus(dispatch)
    }
    private fun dispatchServerIo(task: () -> Unit): Boolean {
        val custom = serverIoRunner
        if (custom != null) {
            if (synchronized(stateLock()) { destroyed }) return false
            return try { custom(task); true } catch (t: Throwable) { safeLogWarn("LanWebRemoteService custom IO rejected", t); false }
        }
        return synchronized(stateLock()) {
            if (destroyed) false
            else try { submitGuarded(ensureServerIoLocked(), true, { safeLogWarn("LanWebRemoteService IO failed", it) }, task) }
            catch (t: Throwable) { safeLogWarn("LanWebRemoteService IO executor failed", t); false }
        }
    }
    private fun stopDetachedServer(srv: LanWebRemoteServer) {
        val barrier = registerPendingTeardown(this, fromDestroy = false)
        val stopTask: () -> Unit = { try { safeStopServer(srv) } finally { completePendingTeardown(barrier) } }
        if (!dispatchServerIo(stopTask)) runOnStopDaemonThread(stopTask)
    }
    private fun dispatchTeardown(customRunner: ((() -> Unit) -> Unit)?, exec: ExecutorService?, teardown: () -> Unit) {
        if (customRunner != null) {
            exec?.shutdown()
            try { customRunner(teardown); return } catch (t: Throwable) { safeLogWarn("custom teardown rejected", t) }
        }
        if (exec != null && !exec.isShutdown) {
            try { exec.execute { try { teardown() } catch (t: Throwable) { safeLogWarn("teardown failed", t) } }; exec.shutdown(); return }
            catch (_: Throwable) { exec.shutdown() }
        }
        runOnStopDaemonThread(teardown)
    }
    private fun runOnStopDaemonThread(task: () -> Unit) {
        try { Thread({ try { task() } catch (t: Throwable) { safeLogWarn("teardown failed", t) } }, "ambient-web-stop").apply { isDaemon = true }.start() }
        catch (_: Throwable) { try { task() } catch (t: Throwable) { safeLogWarn("teardown failed", t) } }
    }
    private fun safeStopServer(srv: LanWebRemoteServer) { try { srv.stop() } catch (t: Throwable) { safeLogWarn("server.stop failed", t) } }
    private fun postToMain(block: () -> Unit) {
        val r = Runnable { block() }; mainPoster?.let { it(r); return }
        try { mainHandler.post(r) } catch (_: Throwable) {}
    }
    private fun clearMainHandlerCallbacks() {
        mainCallbacksCleaner?.let { try { it() } catch (_: Throwable) {}; return }
        try { mainHandler.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
    }
    private fun stopSelfWithForeground(startId: Int) {
        selfStopper?.let { it(startId); return }
        if (stopSelfResult(startId)) safeStopForeground()
    }

    internal fun ensureForegroundChannel(
        nm: NotificationManager?, deleteOld: (NotificationManager, String) -> Unit,
        registerNew: (NotificationManager, String, String, Int) -> Unit
    ): Int {
        if (nm != null) {
            try { deleteOld(nm, LEGACY_CHANNEL_ID) } catch (_: Throwable) {}
            registerNew(nm, CHANNEL_ID, "LAN Web-пульт", NotificationManager.IMPORTANCE_LOW)
        }
        return NotificationManager.IMPORTANCE_LOW
    }

    private fun startSilentForeground(port: Int, startId: Int = -1): Boolean = try {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        ensureForegroundChannel(nm, { m, oldId -> m.deleteNotificationChannel(oldId) }) { m, id, title, imp ->
            m.createNotificationChannel(NotificationChannel(id, title, imp).apply { setShowBadge(false); setSound(null, null) })
        }
        val note = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Ambient Home Web-пульт")
            .setContentText("Активен в локальной сети (:$port)")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, note)
        true
    } catch (t: Throwable) {
        safeLogWarn("startForeground failed", t)
        val old = synchronized(stateLock()) { opGen++; detachActiveServerLocked() }
        if (old != null) stopDetachedServer(old)
        val errMsg = formatServiceError("Ошибка foreground-сервиса", t, port)
        val dispatch = synchronized(companionLock) {
            if (!superseded && (activeInstance == null || activeInstance === this)) {
                isServerRunning = false; updateCompanionStatusLocked(false, port, errMsg)
            } else null
        }
        deliverStatus(dispatch)
        try {
            val custom = selfStopper
            if (custom != null) custom(startId) else if (startId >= 0) stopSelfResult(startId) else stopSelf()
        } catch (_: Throwable) {}
        false
    }

    private fun safeStopForeground() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (t: Throwable) { safeLogWarn("stopForeground failed", t) }
    }

    class ServerStatus(val running: Boolean, val port: Int, val error: String = "")

    companion object {
        private const val TAG = "AmbientHome"
        private const val LEGACY_CHANNEL_ID = "ambient_web_remote"
        private const val CHANNEL_ID = "ambient_web_remote_v2"
        private const val NOTIFICATION_ID = 3087
        private const val TEARDOWN_BARRIER_TIMEOUT_MS = 5_000L
        private val companionLock = Any()
        private val teardownBarrierLock = Any()
        private class PendingTeardown(val owner: LanWebRemoteService, val fromDestroy: Boolean, val latch: CountDownLatch)
        private val pendingTeardowns = ArrayList<PendingTeardown>()

        @Volatile private var activeInstance: LanWebRemoteService? = null
        @Volatile private var uiEventListener: ((RemoteEvent) -> Unit)? = null
        @Volatile private var statusListener: ((ServerStatus) -> Unit)? = null
        @Volatile internal var serviceControlOps: Pair<(Context) -> Unit, (Context) -> Unit>? = null
        @Volatile var isServerRunning: Boolean = false
            private set
        @Volatile var lastStartError: String = ""
            private set

        private fun registerPendingTeardown(owner: LanWebRemoteService, fromDestroy: Boolean): PendingTeardown =
            PendingTeardown(owner, fromDestroy, CountDownLatch(1)).also { td -> synchronized(teardownBarrierLock) { pendingTeardowns.add(td) } }
        private fun completePendingTeardown(td: PendingTeardown) {
            td.latch.countDown(); synchronized(teardownBarrierLock) { pendingTeardowns.remove(td) }
        }
        private fun awaitPendingTeardowns(self: LanWebRemoteService, timeoutMs: Long = TEARDOWN_BARRIER_TIMEOUT_MS) {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                val snapshot = synchronized(teardownBarrierLock) { if (pendingTeardowns.isEmpty()) return else ArrayList(pendingTeardowns) }
                if (snapshot.any { it.owner === self && it.fromDestroy }) return
                var waited = false
                for (td in snapshot) {
                    if (td.owner === self && td.fromDestroy) return
                    val remNs = deadlineNs - System.nanoTime(); if (remNs <= 0L) return
                    waited = true
                    try { td.latch.await(remNs, TimeUnit.NANOSECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
                }
                if (!waited) return
            }
        }

        fun setUiEventListener(listener: ((RemoteEvent) -> Unit)?) { uiEventListener = listener }
        fun setStatusListener(listener: ((ServerStatus) -> Unit)?) { synchronized(companionLock) { statusListener = listener } }
        internal fun hasUiEventListener(): Boolean = uiEventListener != null

        internal fun createBackend(applicationContext: Context, store: LauncherStore, mainHandler: Handler): LanWebRemoteBackend = LanWebRemoteBackend(
            applicationContext, store, mainHandler, ::notifyUiEvent,
            onWebRemoteConfigChanged = { enabled -> syncRunning(applicationContext, enabled) },
            balEligibleCheck = { LanWebRemoteBackend.checkBalEligible(applicationContext, ::hasUiEventListener) }
        )

        private fun updateCompanionStatusLocked(running: Boolean, port: Int, error: String): Pair<((ServerStatus) -> Unit)?, ServerStatus> {
            isServerRunning = running; lastStartError = error
            return statusListener to ServerStatus(running, port, error)
        }
        private fun deliverStatus(dispatch: Pair<((ServerStatus) -> Unit)?, ServerStatus>?) {
            val listener = dispatch?.first ?: return
            try { listener.invoke(dispatch.second) } catch (t: Throwable) { safeLogWarn("statusListener failed", t) }
        }
        internal fun reportServerStatus(running: Boolean, port: Int, error: String) {
            deliverStatus(synchronized(companionLock) { updateCompanionStatusLocked(running, port, error) })
        }

        internal fun formatServiceError(prefix: String, t: Throwable, port: Int): String {
            val chain = generateSequence(t) { it.cause }.take(4).toList()
            return when {
                chain.any { it is BindException } ->
                    if (port > 0) "Порт :$port уже занят другим приложением — выберите свободный порт"
                    else "Сетевой порт Web-пульта уже занят другим приложением"
                chain.any { it.javaClass.simpleName == "ForegroundServiceStartNotAllowedException" } ->
                    "Фоновый запуск ограничен Android — откройте Ambient Home на экране ТВ"
                chain.any { it is SecurityException } ->
                    "Недостаточно системных разрешений для запуска Web-пульта — проверьте настройки уведомлений"
                else -> {
                    val msg = t.message?.trim()?.takeUnless { it.isEmpty() || it == "Stub!" }?.take(80)
                    val detail = if (msg != null) "${t.javaClass.simpleName}: $msg" else t.javaClass.simpleName
                    if (port > 0 && !prefix.contains(":$port")) "$prefix на :$port ($detail)" else "$prefix ($detail)"
                }
            }
        }

        private fun isValidSixDigitPin(pin: String): Boolean = pin.length == 6 && pin.all { it in '0'..'9' }
        fun ensurePinGenerated(store: LauncherStore): String {
            val existing = store.readState().features.webRemote.pin
            if (isValidSixDigitPin(existing)) return existing
            return store.updateFeatures { f ->
                if (isValidSixDigitPin(f.webRemote.pin)) f else f.copy(webRemote = f.webRemote.copy(pin = LauncherStore.generatePin()))
            }.features.webRemote.pin
        }

        fun syncRunning(ctx: Context, enabled: Boolean) {
            var pendingStatus: Pair<((ServerStatus) -> Unit)?, ServerStatus>? = null
            try {
                val ops = serviceControlOps
                if (enabled) {
                    if (ops != null) ops.first(ctx) else ctx.startForegroundService(Intent(ctx, LanWebRemoteService::class.java))
                    synchronized(companionLock) { lastStartError = "" }
                } else {
                    if (ops != null) ops.second(ctx) else ctx.stopService(Intent(ctx, LanWebRemoteService::class.java))
                    pendingStatus = synchronized(companionLock) {
                        activeInstance?.superseded = true; activeInstance = null
                        updateCompanionStatusLocked(false, 0, "")
                    }
                }
            } catch (t: Throwable) {
                if (enabled) {
                    val errMsg = formatServiceError("Ошибка запуска сервиса", t, 0)
                    pendingStatus = synchronized(companionLock) {
                        if (activeInstance != null && isServerRunning) null else updateCompanionStatusLocked(false, 0, errMsg)
                    }
                }
                safeLogWarn("LanWebRemoteService syncRunning($enabled) failed", t)
            }
            deliverStatus(pendingStatus)
        }

        internal fun notifyUiEvent(event: RemoteEvent): Boolean {
            val listener = uiEventListener ?: return false
            return try { listener.invoke(event); true } catch (t: Throwable) { safeLogWarn("uiEventListener($event) failed", t); false }
        }
        internal fun safeLogWarn(msg: String, t: Throwable) { try { Log.w(TAG, msg, t) } catch (_: Throwable) {} }
    }
}
