package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.provider.OpenableColumns
import android.util.Log
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.SettingsBackupCodec
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.WeatherClient
import com.will.ambienthome.model.BackupSchemaCodec
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.ui.FeatureDialogs
import java.io.InputStream
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val REQ_NOTIF_PERM: Int = 3088

private const val ACTION_TIME_SET = "android.intent.action.TIME_SET"
private const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"
private const val ACTION_DATE_CHANGED = "android.intent.action.DATE_CHANGED"
private val TIME_BROADCAST_ACTIONS: List<String> = listOf(ACTION_TIME_SET, ACTION_TIMEZONE_CHANGED, ACTION_DATE_CHANGED)

internal fun shouldConsumeTimeBroadcast(action: String?): Boolean =
    action == ACTION_TIME_SET || action == ACTION_TIMEZONE_CHANGED || action == ACTION_DATE_CHANGED

internal fun evaluateValidatedInternet(hasInternet: Boolean, isValidated: Boolean): Boolean = hasInternet && isValidated

@Suppress("DEPRECATION")
internal fun hasValidatedInternet(ctx: Context): Boolean = try {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    if (cm == null) false else {
        fun capsValidated(c: NetworkCapabilities?): Boolean = c != null && evaluateValidatedInternet(
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        )
        if (capsValidated(cm.activeNetwork?.let { cm.getNetworkCapabilities(it) })) true
        else (try { cm.allNetworks } catch (_: Throwable) { null }).orEmpty().any { net ->
            val c = try { cm.getNetworkCapabilities(net) } catch (_: Throwable) { null }
            c != null && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) && capsValidated(c)
        }
    }
} catch (_: Throwable) { false }

internal class NewIntentStateResult(
    val nextActivityState: LauncherState, val homeModeForPress: HomeMode, val needsReconcile: Boolean = false
)

internal fun resolveNewIntentState(currentState: LauncherState, freshStoreState: LauncherState, resumed: Boolean): NewIntentStateResult =
    NewIntentStateResult(if (resumed) freshStoreState else currentState, freshStoreState.appearance.homeMode, resumed && currentState != freshStoreState)

internal object WebRemoteStatusSlot {
    private val lock = Any()
    private var activeOwner: ((LanWebRemoteService.ServerStatus) -> Unit)? = null
    fun attach(listener: (LanWebRemoteService.ServerStatus) -> Unit) = synchronized(lock) {
        activeOwner = listener; LanWebRemoteService.setStatusListener(listener)
    }
    fun detach(listener: ((LanWebRemoteService.ServerStatus) -> Unit)?) = synchronized(lock) {
        if (listener != null && activeOwner === listener) { activeOwner = null; LanWebRemoteService.setStatusListener(null) }
    }
}

internal fun shouldRequestNotifPermissionForWebRemote(
    sdkInt: Int, webRemoteEnabled: Boolean, hasPermission: Boolean,
    alreadyPromptedThisSession: Boolean, blackoutActive: Boolean, explicitUserToggle: Boolean
): Boolean {
    if (sdkInt < 33 || !webRemoteEnabled || hasPermission) return false
    return explicitUserToggle || (!alreadyPromptedThisSession && !blackoutActive)
}

internal fun isTransientStoppedWebRemoteStatus(enabledInState: Boolean, st: LanWebRemoteService.ServerStatus): Boolean =
    enabledInState && !st.running && st.error.isBlank()

internal fun resolveWeatherRefreshDelayMs(
    cfg: WeatherConfig, nowElapsedMs: Long, localFailureElapsedMs: Long, localFailureCfg: WeatherConfig?,
    fallbackDelayMs: Long, slackMs: Long = 1_500L
): Long {
    val safeSlack = slackMs.coerceIn(0L, 60_000L)
    if (WeatherClient.isInFailureBackoff(cfg, nowElapsedMs)) {
        return probeRemainingWindowMs(WeatherClient.FAILURE_BACKOFF_MS, nowElapsedMs) { t -> WeatherClient.isInFailureBackoff(cfg, t) } + safeSlack
    }
    if (!WeatherClient.isStale(cfg, nowElapsedMs)) {
        return probeRemainingWindowMs(WeatherClient.REFRESH_TTL_MS, nowElapsedMs) { t -> !WeatherClient.isStale(cfg, t) } + safeSlack
    }
    if (localFailureCfg == cfg && localFailureElapsedMs > 0L) {
        val elapsed = nowElapsedMs - localFailureElapsedMs
        if (nowElapsedMs >= localFailureElapsedMs && elapsed in 0L until WeatherClient.FAILURE_BACKOFF_MS) {
            return (WeatherClient.FAILURE_BACKOFF_MS - elapsed) + safeSlack
        }
    }
    return fallbackDelayMs
}

private inline fun probeRemainingWindowMs(maxWindowMs: Long, nowElapsedMs: Long, stillActive: (Long) -> Boolean): Long {
    var lo = 0L; var hi = maxWindowMs.coerceAtLeast(1_000L)
    while (lo < hi) {
        val mid = lo + ((hi - lo) ushr 1)
        val probe = if (nowElapsedMs > Long.MAX_VALUE - mid) Long.MAX_VALUE else nowElapsedMs + mid
        if (stillActive(probe)) lo = mid + 1L else hi = mid
    }
    return lo.coerceAtLeast(1_000L)
}

internal class CoalescedActionGate(private val cooldownMs: Long = 0L) {
    private val gate = GenerationGate()
    @Volatile private var inFlightGen: Long = 0L
    @Volatile private var lastCompletedMs: Long = Long.MIN_VALUE

    @Synchronized fun tryBegin(nowElapsedMs: Long): Long {
        if (inFlightGen != 0L && gate.isCurrent(inFlightGen)) return 0L
        if (cooldownMs > 0L && lastCompletedMs != Long.MIN_VALUE) {
            val elapsed = nowElapsedMs - lastCompletedMs
            if (nowElapsedMs >= lastCompletedMs && elapsed in 0L until cooldownMs) return 0L
        }
        return gate.next().also { inFlightGen = it }
    }

    @Synchronized fun finish(token: Long, nowElapsedMs: Long): Boolean {
        val live = token > 0L && inFlightGen == token && gate.isCurrent(token)
        if (inFlightGen == token) inFlightGen = 0L
        if (live && cooldownMs > 0L) lastCompletedMs = nowElapsedMs
        return live
    }

    @Synchronized fun abort(token: Long) { if (inFlightGen == token) inFlightGen = 0L; gate.invalidateIfCurrent(token) }
    @Synchronized fun invalidate() { inFlightGen = 0L; gate.invalidate() }
}

internal inline fun <T> safeDiagProbe(fallback: T, block: () -> T): T = try { block() } catch (_: Throwable) { fallback }
internal fun defaultDiagnosticsSnapshot(): DiagnosticsSnapshot = DiagnosticsSnapshot(null, 0L, 0L, 0L, "—", 0, 0, SystemStatus())

internal class SettingsDiagBatch(
    val snap: DiagnosticsSnapshot, val perm: Boolean, val customCount: Int, val uploadedCount: Int,
    val undoAvail: Boolean, val bridgeOk: Boolean, val notifOk: Boolean, val ensuredPin: String, val resolvedBoot: String
)

internal inline fun collectSettingsDiagnosticsBatch(
    readDiagnostics: () -> DiagnosticsSnapshot, readMediaPerm: () -> Boolean, readCustomCount: () -> Int,
    readUploadedCount: () -> Int, readUndoAvail: () -> Boolean, readBridgeOk: () -> Boolean,
    readNotifOk: () -> Boolean, readEnsuredPin: () -> String, readResolvedBoot: () -> String
): SettingsDiagBatch = SettingsDiagBatch(
    snap = safeDiagProbe(defaultDiagnosticsSnapshot(), readDiagnostics), perm = safeDiagProbe(false, readMediaPerm),
    customCount = safeDiagProbe(0, readCustomCount), uploadedCount = safeDiagProbe(0, readUploadedCount),
    undoAvail = safeDiagProbe(false, readUndoAvail), bridgeOk = safeDiagProbe(false, readBridgeOk),
    notifOk = safeDiagProbe(false, readNotifOk), ensuredPin = safeDiagProbe("", readEnsuredPin),
    resolvedBoot = safeDiagProbe("", readResolvedBoot)
)

internal fun showTrackedDialog(
    getActive: () -> Dialog?, setActive: (Dialog?) -> Unit,
    show: ((() -> Unit) -> Dialog) -> Dialog?, build: (() -> Unit) -> Dialog
): Dialog? {
    var created: Dialog? = null; var entered = false; var dismissed = false
    val shown = show { onDismiss ->
        entered = true
        build {
            val target = created
            if (target == null) dismissed = true else if (getActive() === target) setActive(null)
            onDismiss()
        }
    }
    return if (shown != null && !dismissed) { created = shown; setActive(shown); shown }
    else { if (entered) setActive(null); null }
}

/** Edge-triggered, backoff-respecting gate over ConnectivityRecoveryTracker. */
internal class OnlineRecoveryGate(private val backoffMs: Long = 15L * 60L * 1000L) {
    private var observed: Boolean = false
    private var lastValidatedOnline: Boolean = false
    private var pendingRetry: Boolean = false
    private var hasFailureTimestamp: Boolean = false
    private var lastFailureElapsedMs: Long = 0L

    fun markFetchFailed(nowElapsedMs: Long, tracker: ConnectivityRecoveryTracker) {
        pendingRetry = true; hasFailureTimestamp = true; lastFailureElapsedMs = nowElapsedMs; tracker.markOnlineDataNeeded()
    }

    fun markDataMissingIfOffline(dataMissing: Boolean, tracker: ConnectivityRecoveryTracker) {
        if (dataMissing && observed && !lastValidatedOnline) { pendingRetry = true; tracker.markOnlineDataNeeded() }
    }

    fun onStatusRead(
        lanOnline: Boolean, internetValidated: Boolean, dataMissing: Boolean,
        nowElapsedMs: Long, tracker: ConnectivityRecoveryTracker
    ): Boolean {
        val effectiveOnline = lanOnline && internetValidated
        tracker.onStatusRead(effectiveOnline)
        if (!effectiveOnline) {
            observed = true; lastValidatedOnline = false
            if (dataMissing) { pendingRetry = true; tracker.markOnlineDataNeeded() }
            return false
        }
        if (!observed) {
            observed = true; lastValidatedOnline = true
            if (!pendingRetry) return false
            pendingRetry = false; hasFailureTimestamp = false; lastFailureElapsedMs = 0L
            return dataMissing
        }
        if (!lastValidatedOnline) {
            lastValidatedOnline = true
            val recover = pendingRetry || dataMissing
            pendingRetry = false; hasFailureTimestamp = false; lastFailureElapsedMs = 0L
            return recover
        }
        if (!pendingRetry) return false
        val safeBackoff = backoffMs.coerceAtLeast(1_000L)
        if (hasFailureTimestamp) {
            if (nowElapsedMs < lastFailureElapsedMs) return false
            val elapsed = nowElapsedMs - lastFailureElapsedMs
            if (elapsed < 0L || elapsed < safeBackoff) return false
        }
        pendingRetry = false; hasFailureTimestamp = false; lastFailureElapsedMs = 0L
        return dataMissing
    }
}

/** Наблюдатели системных событий (пакеты, сеть, смена времени/часового пояса/даты) для MainActivity. */
internal class MainSystemObservers(
    context: Context,
    private val mainHandler: Handler,
    private val onPackagesChanged: () -> Unit,
    private val onNetworkChanged: () -> Unit,
    private val onTimeChanged: () -> Unit = {}
) {
    private companion object { const val TAG = "AmbientHome" }

    private val appCtx: Context = context.applicationContext
    private var packageReceiver: BroadcastReceiver? = null
    private var timeReceiver: BroadcastReceiver? = null
    private var customTimeUnregister: (() -> Unit)? = null
    private var timeToken: Any? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile internal var timeReceiverRegistrar: ((List<String>, (String?) -> Unit) -> () -> Unit)? = null
    @Volatile private var active: Boolean = false

    fun start() { active = true; registerPackageReceiver(); registerTimeReceiver(); registerNetworkObserver() }
    fun stop() { active = false; unregisterPackageReceiver(); unregisterTimeReceiver(); unregisterNetworkObserver() }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (!active || packageReceiver !== this) return
                    val action = intent?.action ?: return
                    val replacing = try { intent.getBooleanExtra(Intent.EXTRA_REPLACING, false) } catch (_: Throwable) { false }
                    if (shouldConsumePackageBroadcast(action, replacing)) onPackagesChanged()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else appCtx.registerReceiver(receiver, filter)
            packageReceiver = receiver
        } catch (t: Throwable) { try { Log.w(TAG, "registerReceiver(package) failed", t) } catch (_: Throwable) {} }
    }

    private fun unregisterPackageReceiver() {
        val r = packageReceiver ?: return; packageReceiver = null
        try { appCtx.unregisterReceiver(r) } catch (_: Throwable) {}
    }

    private fun registerTimeReceiver() {
        if (timeReceiver != null || customTimeUnregister != null) return
        val tok = Any()
        val custom = timeReceiverRegistrar
        if (custom != null) {
            timeToken = tok
            customTimeUnregister = custom(TIME_BROADCAST_ACTIONS) { action ->
                if (active && timeToken === tok && shouldConsumeTimeBroadcast(action)) onTimeChanged()
            }
            return
        }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_DATE_CHANGED)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (active && timeReceiver === this && shouldConsumeTimeBroadcast(intent?.action)) onTimeChanged()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else appCtx.registerReceiver(receiver, filter)
            timeToken = tok; timeReceiver = receiver
        } catch (t: Throwable) { try { Log.w(TAG, "registerReceiver(time) failed", t) } catch (_: Throwable) {} }
    }

    private fun unregisterTimeReceiver() {
        timeToken = null
        val unreg = customTimeUnregister; customTimeUnregister = null
        if (unreg != null) { try { unreg() } catch (_: Throwable) {}; return }
        val r = timeReceiver ?: return; timeReceiver = null
        try { appCtx.unregisterReceiver(r) } catch (_: Throwable) {}
    }

    private fun registerNetworkObserver() {
        if (netCallback != null) return
        val cm = try { appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager } catch (_: Throwable) { null } ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = dispatchNetwork(this)
            override fun onLost(network: Network) = dispatchNetwork(this)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = dispatchNetwork(this)
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = dispatchNetwork(this)
        }
        try { cm.registerDefaultNetworkCallback(cb, mainHandler); netCallback = cb }
        catch (t: Throwable) { try { Log.w(TAG, "registerDefaultNetworkCallback failed", t) } catch (_: Throwable) {} }
    }

    private fun dispatchNetwork(sender: ConnectivityManager.NetworkCallback) { if (active && netCallback === sender) onNetworkChanged() }

    private fun unregisterNetworkObserver() {
        val cb = netCallback ?: return; netCallback = null
        try { (appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
    }
}

internal const val SAF_BACKUP_READ_TIMEOUT_MS: Long = 8_000L

@Volatile internal var safQueryDisplayNameHook: ((Context, Uri, CancellationSignal?, AtomicBoolean) -> String?)? = null
@Volatile internal var safOpenStreamHook: ((Context, Uri, CancellationSignal?, AtomicBoolean) -> InputStream?)? = null
@Volatile internal var safSignalCancelHook: ((CancellationSignal?) -> Unit)? = null

internal fun logAppWarn(msg: String, t: Throwable?) {
    try { if (t != null) Log.w("AmbientHome", msg, t) else Log.w("AmbientHome", msg) } catch (_: Throwable) {}
}

internal object ExactAlarmPermSlot {
    private val lock = Any()
    private var owner: ((Boolean) -> Unit)? = null
    fun attach(listener: (Boolean) -> Unit) = synchronized(lock) { owner = listener; SleepTimerController.setExactAlarmPermissionListener(listener) }
    fun detach(listener: (Boolean) -> Unit) = synchronized(lock) {
        if (owner === listener) { owner = null; SleepTimerController.setExactAlarmPermissionListener(null) }
    }
}

internal fun resolveBackupConfirmFileLabel(sourceFileName: String?, explicitLabel: String?, allowDefaultFilename: Boolean): String {
    val cleanExplicit = explicitLabel?.trim().orEmpty()
    if (cleanExplicit.isNotEmpty()) return cleanExplicit
    val cleanSource = sourceFileName?.trim().orEmpty()
    if (cleanSource.isNotEmpty()) return cleanSource
    return if (allowDefaultFilename) SettingsBackupCodec.BACKUP_FILENAME else "выбранного файла"
}

internal fun newSafCancellationSignal(): CancellationSignal? = try {
    CancellationSignal()
} catch (e: RuntimeException) {
    if (e.message != "Stub!") throw e
    try {
        val u = Class.forName("sun.misc.Unsafe")
        val inst = u.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        u.getMethod("allocateInstance", Class::class.java).invoke(inst, CancellationSignal::class.java) as? CancellationSignal
    } catch (_: Throwable) { null }
}

private fun cancelSafSignal(signal: CancellationSignal?, canceledFlag: AtomicBoolean) {
    canceledFlag.set(true)
    try { safSignalCancelHook?.invoke(signal) } catch (_: Throwable) {}
    try { signal?.cancel() } catch (_: Throwable) {}
}

@JvmOverloads
internal fun querySafDisplayName(ctx: Context, uri: Uri, signal: CancellationSignal? = null): String? = try {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use { c ->
        if (c.moveToFirst()) LauncherStore.sanitizeTextField(c.getString(0).orEmpty(), 96).ifEmpty { null } else null
    }
} catch (t: Throwable) {
    logAppWarn("querySafDisplayName failed", t); null
}

internal fun openSafInputStream(ctx: Context, uri: Uri, signal: CancellationSignal?, canceledFlag: AtomicBoolean): InputStream? {
    if (canceledFlag.get() || Thread.currentThread().isInterrupted) return null
    val afd = try { ctx.contentResolver.openAssetFileDescriptor(uri, "r", signal) } catch (t: Throwable) {
        if (canceledFlag.get() || Thread.currentThread().isInterrupted) return null
        logAppWarn("openAssetFileDescriptor(SAF) failed, trying openInputStream", t)
        return if (!canceledFlag.get()) ctx.contentResolver.openInputStream(uri) else null
    }
    if (afd == null) return if (!canceledFlag.get()) ctx.contentResolver.openInputStream(uri) else null
    return try {
        if (canceledFlag.get()) { try { afd.close() } catch (_: Throwable) {}; null }
        else afd.createInputStream()
    } catch (t: Throwable) {
        try { afd.close() } catch (_: Throwable) {}
        throw t
    }
}

internal fun newSafBackupExecutor(): ExecutorService =
    ThreadPoolExecutor(0, 6, 15L, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "ambient-saf-io").apply { isDaemon = true }
    }

private fun submitSafCallableResilient(safExecutor: ExecutorService, task: Callable<SettingsBackupCodec.BackupResult>): Future<SettingsBackupCodec.BackupResult>? {
    if (safExecutor.isShutdown) return null
    return try {
        safExecutor.submit(task)
    } catch (rej: RejectedExecutionException) {
        if (safExecutor.isShutdown) { logAppWarn("SAF backup executor shut down", rej); null }
        else try {
            FutureTask(task).also { ft -> Thread(ft, "ambient-saf-io-overflow").apply { isDaemon = true; start() } }
        } catch (t: Throwable) { logAppWarn("SAF overflow thread start failed", t); null }
    } catch (t: Throwable) {
        logAppWarn("SAF backup submit failed", t); null
    }
}

internal fun readSafBackupWithTimeout(
    appCtx: Context, uri: Uri, timeoutMs: Long, safExecutor: ExecutorService,
    streamOpener: ((Context, Uri) -> Pair<String?, InputStream?>)?,
    decodeStream: (InputStream, String) -> SettingsBackupCodec.BackupResult
): Pair<SettingsBackupCodec.BackupResult, String?> {
    val streamRef = AtomicReference<InputStream?>(null); val nameRef = AtomicReference<String?>(null)
    val aborted = AtomicBoolean(false); val signalCanceled = AtomicBoolean(false)
    val signal = newSafCancellationSignal()
    val future = submitSafCallableResilient(safExecutor, Callable {
        if (aborted.get() || signalCanceled.get() || Thread.currentThread().isInterrupted) {
            return@Callable SettingsBackupCodec.BackupResult(false, "Таймаут чтения файла бэкапа")
        }
        val rawName: String?
        val stream: InputStream?
        if (streamOpener != null) {
            val pair = streamOpener.invoke(appCtx, uri)
            rawName = pair.first; stream = pair.second
        } else {
            rawName = safQueryDisplayNameHook?.invoke(appCtx, uri, signal, signalCanceled) ?: querySafDisplayName(appCtx, uri, signal)
            val earlySafe = rawName?.let { LauncherStore.sanitizeTextField(it, 96).ifEmpty { null } }
            nameRef.set(earlySafe)
            if (aborted.get() || signalCanceled.get() || Thread.currentThread().isInterrupted) {
                return@Callable SettingsBackupCodec.BackupResult(false, "Таймаут чтения файла бэкапа")
            }
            stream = safOpenStreamHook?.invoke(appCtx, uri, signal, signalCanceled) ?: openSafInputStream(appCtx, uri, signal, signalCanceled)
        }
        val safeName = rawName?.let { LauncherStore.sanitizeTextField(it, 96).ifEmpty { null } }
        nameRef.set(safeName)
        if (stream == null) {
            return@Callable if (aborted.get() || signalCanceled.get()) SettingsBackupCodec.BackupResult(false, "Таймаут чтения файла бэкапа")
            else SettingsBackupCodec.BackupResult(false, "Не удалось открыть файл бэкапа")
        }
        streamRef.set(stream)
        if (aborted.get() || signalCanceled.get()) {
            try { streamRef.getAndSet(null)?.close() } catch (_: Throwable) {}
            return@Callable SettingsBackupCodec.BackupResult(false, "Таймаут чтения файла бэкапа")
        }
        try { stream.use { decodeStream(it, safeName ?: "выбранного файла") } } finally { streamRef.compareAndSet(stream, null) }
    }) ?: return SettingsBackupCodec.BackupResult(false, "Ошибка чтения бэкапа") to null

    return try {
        future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) to nameRef.get()
    } catch (t: TimeoutException) {
        aborted.set(true); cancelSafSignal(signal, signalCanceled); future.cancel(true)
        try { streamRef.getAndSet(null)?.close() } catch (_: Throwable) {}
        logAppWarn("SAF backup read timed out (${timeoutMs}ms)", t)
        SettingsBackupCodec.BackupResult(false, "Таймаут чтения файла бэкапа") to nameRef.get()
    } catch (t: Throwable) {
        if (t is InterruptedException) Thread.currentThread().interrupt()
        aborted.set(true); cancelSafSignal(signal, signalCanceled); future.cancel(true)
        try { streamRef.getAndSet(null)?.close() } catch (_: Throwable) {}
        logAppWarn("SAF backup read failed", t)
        SettingsBackupCodec.BackupResult(false, "Ошибка чтения бэкапа") to nameRef.get()
    }
}

internal fun formatBackupImportConfirmMessage(
    fileLabel: String, current: LauncherState, restored: LauncherState, rawJson: String? = null
): String {
    val skipped = rawJson?.let { SettingsBackupCodec.collectImportWarnings(it) }.orEmpty()
    val diff = BackupSchemaCodec.diffStates(current, restored, skipped)
    val sb = StringBuilder(256)
    sb.append("Файл: ").append(fileLabel).append('\n')
    sb.append(SettingsBackupCodec.formatBackupSummary(restored)).append("\n\n")
    if (!diff.hasChanges) {
        sb.append("Изменений нет (настройки уже совпадают).")
    } else {
        sb.append("Было → Станет (изменений: ").append(diff.changes.size).append("):\n")
        for (c in diff.changes.take(8)) sb.append("• ").append(c.formatLine()).append('\n')
        if (diff.changes.size > 8) sb.append("… и ещё ").append(diff.changes.size - 8).append('\n')
    }
    if (diff.warnings.isNotEmpty()) {
        if (!sb.endsWith("\n")) sb.append('\n')
        sb.append('\n').append(diff.warnings.joinToString("\n"))
    }
    if (!sb.endsWith("\n")) sb.append('\n')
    sb.append("\nТекущие настройки будут сохранены в резервный откат.")
    return sb.toString()
}

internal fun formatBackupRollbackConfirmMessage(current: LauncherState, info: SettingsBackupCodec.PreImportUndoInfo): String {
    val sb = StringBuilder(220)
    sb.append("Настройки вернутся к состоянию, сохранённому перед последним импортом JSON.")
    if (info.savedAtMs > 0L) {
        val cal = Calendar.getInstance().apply { timeInMillis = info.savedAtMs }
        sb.append('\n').append(String.format(
            LOCALE_RU, "Сохранено: %02d.%02d.%04d %02d:%02d",
            cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.YEAR),
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)
        ))
    }
    if (info.summary.isNotBlank()) sb.append('\n').append(info.summary)
    if (info.changeCount > 0) sb.append("\nИзменится параметров (Было → Станет): ").append(info.changeCount)
    val wr = info.webRemote
    if (wr != null) {
        if (current.features.webRemote.enabled && !wr.enabled) sb.append("\nВнимание: откат отключит LAN Web-пульт")
        if (current.features.webRemote.port != wr.port) sb.append("\nВнимание: порт LAN Web-пульта изменится (${current.features.webRemote.port} → ${wr.port})")
    }
    return sb.toString()
}

internal fun showSharedSleepPickerDialog(
    activity: Activity, appCtx: Context, store: LauncherStore, hdmiOffEnabled: Boolean,
    bridgeOk: Boolean, exactOk: Boolean, notice: String, onDismiss: () -> Unit,
    onMutated: (LauncherState) -> Unit, onReopen: () -> Unit,
    onOpenExactSettings: () -> Boolean, onToast: (String) -> Unit, onAfterTimer: (() -> Unit)?
): Dialog = FeatureDialogs.showSleepTimerPicker(
    ctx = activity, current = SleepTimerController.currentState(), hdmiOffEnabled = hdmiOffEnabled, bridgeAvailable = bridgeOk,
    onPickMinutes = { m -> SleepTimerController.startTimer(appCtx, m); onToast(if (m > 0) "Таймер сна: $m мин" else "Таймер сна выключен"); onAfterTimer?.invoke() },
    onSnooze15 = { SleepTimerController.snooze(appCtx, 15); onToast("Таймер сна продлён на 15 мин"); onAfterTimer?.invoke() },
    onToggleHdmiOff = { onMutated(store.updateFeatures { it.copy(sleepHdmiOff = !it.sleepHdmiOff) }); onReopen() },
    onDismiss = onDismiss, exactAlarmNotice = notice,
    onOpenExactAlarmSettings = if (!exactOk) onOpenExactSettings else null
)

internal fun applyCitySearchResult(
    query: String, res: WeatherClient.CitySearchResult, store: LauncherStore,
    onMutated: (LauncherState) -> Unit, onToast: (String) -> Unit, onAfterFound: (() -> Unit)?
) {
    val found = res.results.firstOrNull()
    when {
        found != null -> { onMutated(store.updateFeatures { it.copy(weather = WeatherConfig(found.name, found.lat, found.lon)) }); onAfterFound?.invoke(); onToast("Выбран город: ${found.name}") }
        res.networkError -> onToast("Нет ответа от сервера погоды — проверьте сеть")
        else -> onToast("Город «$query» не найден")
    }
}
