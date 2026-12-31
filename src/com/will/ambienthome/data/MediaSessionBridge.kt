package com.will.ambienthome.data

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import com.will.ambienthome.model.MediaRoutingPolicy
import com.will.ambienthome.model.NowPlayingState

/**
 * Тонкая заглушка NotificationListenerService для нативного доступа к
 * MediaSessionManager.getActiveSessions() («Сейчас играет»).
 * Ноль обработки уведомлений, ноль фоновой нагрузки, ноль Accessibility.
 */
class AmbientNotificationListener : NotificationListenerService()

/**
 * Нативный мост «Сейчас играет» через MediaSessionManager.getActiveSessions().
 * Подписка на активные медиасессии подключается СТРОГО пока HOME на экране (onResume -> onPause).
 * Если грант NotificationListener ещё не выдан, тихо скрывается без ошибок и спама в логи.
 */
class MediaSessionBridge(
    private val appContext: Context,
    private val mainHandler: Handler,
    private val onStateChanged: (NowPlayingState?) -> Unit
) {

    internal class SessionSnapshot(
        val packageName: String,
        val state: Int?,
        val title: String?,
        val artist: String?,
        val albumArtist: String?
    )

    internal enum class RefreshAction {
        EMIT_STATE,
        FAILOVER_OR_HIDE_KEEP_ATTACHED,
        DETACH_AND_FAILOVER
    }

    private val listenerComponent = ComponentName(appContext, AmbientNotificationListener::class.java)
    @Volatile private var sessionListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    @Volatile private var activeController: MediaController? = null
    @Volatile private var controllerCallback: MediaController.Callback? = null
    @Volatile private var lastEmitted: NowPlayingState? = null
    private var cachedLabelPkg: String = ""
    private var cachedLabelValue: String = ""
    @Volatile private var started: Boolean = false

    fun start() {
        if (started) return
        if (!isListenerGranted(appContext)) { safeEmitRollback { emit(null) }; return }
        val msm = safeMediaSessionManager(appContext)
        if (msm == null) { safeEmitRollback { emit(null) }; return }
        lateinit var listener: MediaSessionManager.OnActiveSessionsChangedListener
        listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            if (!isListenerEventCurrent(started, sessionListener, listener)) return@OnActiveSessionsChangedListener
            bindBestController(controllers.orEmpty())
        }
        var registered = false
        try {
            sessionListener = listener
            started = true
            msm.addOnActiveSessionsChangedListener(listener, listenerComponent, mainHandler)
            registered = true
            bindBestController(msm.getActiveSessions(listenerComponent).orEmpty())
        } catch (_: SecurityException) {
            rollbackStart(msm, listener, registered); safeEmitRollback { emit(null) }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "MediaSessionBridge.start failed", t)
            rollbackStart(msm, listener, registered); safeEmitRollback { emit(null) }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        detachController()
        val l = sessionListener
        sessionListener = null
        if (l != null) {
            try { safeMediaSessionManager(appContext)?.removeOnActiveSessionsChangedListener(l) }
            catch (t: Throwable) { safeLogWarn(TAG, "MediaSessionBridge.stop failed", t) }
        }
    }

    fun play(): Boolean = dispatchInstanceAction("media_play")
    fun pause(): Boolean = dispatchInstanceAction("media_pause")
    fun togglePlayPause(): Boolean = dispatchInstanceAction("media_play_pause")
    fun skipNext(): Boolean = dispatchInstanceAction("media_next")
    fun skipPrevious(): Boolean = dispatchInstanceAction("media_prev")

    private fun dispatchInstanceAction(action: String): Boolean {
        val ctrl = activeController
        val state = if (ctrl != null) safePlaybackState(ctrl) else null
        val deadSession = ctrl != null && (state == null || state == PlaybackState.STATE_ERROR)
        if (deadSession) { detachController(); safeEmitRollback { emit(null) } }
        val effectiveState = when {
            deadSession -> null
            action == "media_pause" && lastEmitted == null && state == PlaybackState.STATE_PAUSED -> PlaybackState.STATE_NONE
            else -> state
        }
        return routeMediaAction(
            action = action, sessionState = effectiveState, hasSession = ctrl != null && !deadSession,
            invokeTransport = { op ->
                try { invokeControllerOp(ctrl!!, op) } catch (t: Throwable) {
                    safeLogWarn(TAG, "$action failed", t); detachController(); safeEmitRollback { emit(null) }; false
                }
            },
            invokeFallbackKey = { keyCode -> dispatchFallbackMediaKey(appContext, keyCode) }
        )
    }

    private fun rollbackStart(msm: MediaSessionManager, listener: MediaSessionManager.OnActiveSessionsChangedListener, registered: Boolean) {
        started = false; detachController(); sessionListener = null
        if (registered) try { msm.removeOnActiveSessionsChangedListener(listener) } catch (_: Throwable) {}
    }

    private fun attachCandidateController(chosen: MediaController): Boolean {
        val prevCtrl = activeController; val prevCb = controllerCallback
        val currentToken = safeSessionToken(prevCtrl)
        val chosenToken = safeSessionToken(chosen)
        if (!shouldRebindSession(prevCtrl != null, prevCtrl === chosen, currentToken, chosenToken)) return true
        val cb = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) refreshFromController(chosen)
            }
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) refreshFromController(chosen)
            }
            override fun onSessionDestroyed() {
                if (!isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) return
                detachController()
                if (!failoverFrom(chosen, keepCurrentOnEmpty = false)) emit(null)
            }
        }
        activeController = chosen
        controllerCallback = cb
        try {
            chosen.registerCallback(cb, mainHandler)
        } catch (t: Throwable) {
            if (activeController === chosen && controllerCallback === cb) {
                activeController = prevCtrl; controllerCallback = prevCb
            }
            throw t
        }
        if (prevCtrl != null && prevCb != null && (prevCtrl !== chosen || prevCb !== cb)) {
            try { prevCtrl.unregisterCallback(prevCb) } catch (_: Throwable) {}
        }
        return true
    }

    private fun bindBestController(controllers: List<MediaController>, allowFailover: Boolean = true, detachWhenEmpty: Boolean = true): Boolean {
        if (!started) return false
        val ranked = rankControllers(controllers)
        if (ranked.isEmpty()) {
            val cur = activeController
            val curPresent = cur != null && controllers.any { c -> isSameSession(c === cur, safeSessionToken(c), safeSessionToken(cur)) }
            val keepAttached = cur != null && shouldKeepAttachedWhenUnranked(
                true, curPresent, safePlaybackState(cur), safePackageName(cur),
                sanitizeMediaField(safeMetaString(safeMetadata(cur), MediaMetadata.METADATA_KEY_TITLE), MAX_TITLE_LEN)
            )
            if (detachWhenEmpty && !keepAttached) detachController()
            if (detachWhenEmpty || keepAttached) emit(null)
            return false
        }
        val prevCtrl = activeController; val prevCb = controllerCallback
        val prevToken = safeSessionToken(prevCtrl)
        for (chosen in ranked) {
            if (!shouldRebindSession(prevCtrl != null, prevCtrl === chosen, prevToken, safeSessionToken(chosen))) {
                if (refreshFromController(chosen, allowFailover = allowFailover, emitOnDetach = false) != RefreshAction.DETACH_AND_FAILOVER) return true
                continue
            }
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) refreshFromController(chosen)
                }
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) refreshFromController(chosen)
                }
                override fun onSessionDestroyed() {
                    if (!isCallbackEventCurrent(started, activeController, chosen, controllerCallback, this)) return
                    detachController()
                    if (!failoverFrom(chosen, keepCurrentOnEmpty = false)) emit(null)
                }
            }
            activeController = chosen; controllerCallback = cb
            val regOk = try { chosen.registerCallback(cb, mainHandler); true } catch (t: Throwable) {
                safeLogWarn(TAG, "registerCallback failed", t)
                activeController = prevCtrl; controllerCallback = prevCb; false
            }
            if (!regOk) continue
            if (refreshFromController(chosen, allowFailover = allowFailover, emitOnDetach = false) == RefreshAction.DETACH_AND_FAILOVER) {
                try { chosen.unregisterCallback(cb) } catch (_: Throwable) {}
                activeController = prevCtrl; controllerCallback = prevCb
                continue
            }
            if (prevCtrl != null && prevCb != null && prevCtrl !== chosen) {
                try { prevCtrl.unregisterCallback(prevCb) } catch (_: Throwable) {}
            }
            return true
        }
        if (detachWhenEmpty) { detachController(); emit(null) }
        return false
    }

    private fun failoverFrom(excluded: MediaController, keepCurrentOnEmpty: Boolean = false): Boolean {
        if (!started) return false
        val excludedToken = safeSessionToken(excluded)
        val msm = safeMediaSessionManager(appContext)
        val remaining = try {
            msm?.getActiveSessions(listenerComponent).orEmpty().filterNot { cand ->
                isSameSession(cand === excluded, safeSessionToken(cand), excludedToken)
            }
        } catch (_: Throwable) { emptyList() }
        return bindBestController(remaining, allowFailover = false, detachWhenEmpty = !keepCurrentOnEmpty)
    }

    private fun rankControllers(controllers: List<MediaController>): List<MediaController> {
        if (controllers.isEmpty()) return emptyList()
        val states = ArrayList<Int?>(controllers.size)
        val titles = ArrayList<String?>(controllers.size)
        val pkgs = ArrayList<String>(controllers.size)
        for (c in controllers) {
            states.add(safePlaybackState(c))
            titles.add(safeMetaString(safeMetadata(c), MediaMetadata.METADATA_KEY_TITLE))
            pkgs.add(safePackageName(c))
        }
        return rankCandidateIndices(states, titles, pkgs, -1).map { controllers[it] }
    }

    private fun refreshFromController(ctrl: MediaController, allowFailover: Boolean = true, emitOnDetach: Boolean = true): RefreshAction {
        if (!started) return RefreshAction.DETACH_AND_FAILOVER
        val st = safePlaybackState(ctrl)
        val meta = safeMetadata(ctrl)
        val title = sanitizeMediaField(safeMetaString(meta, MediaMetadata.METADATA_KEY_TITLE), MAX_TITLE_LEN)
        val artist = resolveArtist(safeMetaString(meta, MediaMetadata.METADATA_KEY_ARTIST), safeMetaString(meta, MediaMetadata.METADATA_KEY_ALBUM_ARTIST))
        val pkg = safePackageName(ctrl)
        val action = classifyRefreshState(st, pkg, title)
        when (action) {
            RefreshAction.DETACH_AND_FAILOVER -> {
                detachController()
                if (emitOnDetach && (!allowFailover || !failoverFrom(ctrl, keepCurrentOnEmpty = false))) emit(null)
            }
            RefreshAction.FAILOVER_OR_HIDE_KEEP_ATTACHED -> {
                if (!allowFailover || !failoverFrom(ctrl, keepCurrentOnEmpty = true)) emit(null)
            }
            RefreshAction.EMIT_STATE -> emit(NowPlayingState(pkg, resolveAppLabel(pkg), title, artist, isPlayingState(st)))
        }
        return action
    }

    private fun detachController() {
        val ctrl = activeController; val cb = controllerCallback
        activeController = null; controllerCallback = null
        if (ctrl != null && cb != null) try { ctrl.unregisterCallback(cb) } catch (_: Throwable) {}
    }

    private fun emit(next: NowPlayingState?) {
        if (next == lastEmitted) return
        onStateChanged(next)
        lastEmitted = next
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg == cachedLabelPkg && cachedLabelValue.isNotEmpty()) return cachedLabelValue
        val label = resolvePackageLabel(appContext, pkg)
        cachedLabelPkg = pkg
        cachedLabelValue = label
        return label
    }

    companion object {
        private const val TAG = "AmbientHome"
        private const val MAX_TITLE_LEN = 96
        private const val MAX_ARTIST_LEN = 96
        private const val MAX_APP_LABEL_LEN = 64
        private const val MAX_PKG_NAME_LEN = 256

        internal fun isPlayingState(state: Int?): Boolean = MediaRoutingPolicy.isPlayingState(state)
        internal fun isResumableState(state: Int?): Boolean = MediaRoutingPolicy.isResumableState(state)
        internal fun shouldPauseOnToggle(playbackState: Int?): Boolean = isPlayingState(playbackState)

        internal fun sanitizeMediaField(raw: String?, maxLen: Int): String =
            if (raw == null) "" else LauncherStore.sanitizeTextField(raw, maxLen)

        internal fun resolveArtist(artist: String?, albumArtist: String?): String =
            sanitizeMediaField(artist, MAX_ARTIST_LEN).ifEmpty { sanitizeMediaField(albumArtist, MAX_ARTIST_LEN) }

        internal fun resolveFallbackAppLabel(pkg: String, rawLabel: String?): String =
            sanitizeMediaField(rawLabel, MAX_APP_LABEL_LEN).ifEmpty { sanitizeMediaField(pkg, MAX_APP_LABEL_LEN) }

        internal fun safeMediaSessionManager(ctx: Context): MediaSessionManager? = try {
            ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        } catch (t: Throwable) { safeLogWarn(TAG, "getSystemService(MEDIA_SESSION_SERVICE) failed", t); null }

        internal fun isSameSession(sameRef: Boolean, tokenA: Any?, tokenB: Any?): Boolean =
            if (tokenA != null && tokenB != null) tokenA == tokenB else sameRef

        internal fun shouldRebindSession(hasActive: Boolean, activeSameRef: Boolean, currentToken: Any?, chosenToken: Any?): Boolean = when {
            !hasActive -> true
            currentToken == null || chosenToken == null -> !activeSameRef
            else -> currentToken != chosenToken
        }

        internal fun isListenerEventCurrent(started: Boolean, activeListener: Any?, callbackListener: Any?): Boolean =
            started && activeListener != null && activeListener === callbackListener

        internal fun isCallbackEventCurrent(started: Boolean, activeCtrl: Any?, eventCtrl: Any?, activeCb: Any?, eventCb: Any?): Boolean =
            started && activeCtrl === eventCtrl && activeCb === eventCb

        internal fun safeEmitRollback(emitFn: () -> Unit): Boolean = try {
            emitFn(); true
        } catch (t: Throwable) { safeLogWarn(TAG, "rollback emit(null) failed", t); false }

        internal fun classifyRefreshState(state: Int?, pkg: String, title: String): RefreshAction = when {
            pkg.isEmpty() || state == null || state == PlaybackState.STATE_ERROR -> RefreshAction.DETACH_AND_FAILOVER
            isPlayingState(state) -> RefreshAction.EMIT_STATE
            isResumableState(state) -> if (title.isNotEmpty()) RefreshAction.EMIT_STATE else RefreshAction.FAILOVER_OR_HIDE_KEEP_ATTACHED
            else -> RefreshAction.FAILOVER_OR_HIDE_KEEP_ATTACHED
        }

        internal fun shouldKeepAttachedWhenUnranked(hasActive: Boolean, stillPresentInControllers: Boolean, state: Int?, pkg: String, title: String): Boolean =
            hasActive && stillPresentInControllers &&
                classifyRefreshState(state, sanitizeMediaField(pkg, MAX_PKG_NAME_LEN), sanitizeMediaField(title, MAX_TITLE_LEN)) == RefreshAction.FAILOVER_OR_HIDE_KEEP_ATTACHED

        internal fun rankCandidateIndices(states: List<Int?>, titles: List<String?>, packages: List<String?>, excludeIdx: Int = -1): List<Int> =
            MediaRoutingPolicy.rankCandidateIndices(
                states, titles, packages, excludeIdx,
                sanitizePkg = { sanitizeMediaField(it, MAX_PKG_NAME_LEN) },
                sanitizeTitle = { sanitizeMediaField(it, MAX_TITLE_LEN) }
            )

        internal fun selectFailoverSessionIndex(excludeIdx: Int, states: List<Int?>, titles: List<String?>, packages: List<String?>): Int =
            rankCandidateIndices(states, titles, packages, excludeIdx).firstOrNull() ?: -1

        internal fun <T> bindFirstHealthyCandidate(candidates: List<T>, tryBind: (T) -> Boolean): T? {
            for (cand in candidates) {
                val ok = try { tryBind(cand) } catch (t: Throwable) { safeLogWarn(TAG, "registerCallback failed", t); false }
                if (ok) return cand
            }
            return null
        }

        internal fun <T> bindFirstActiveCandidate(candidates: List<T>, tryBind: (T) -> Boolean, refreshAfterBind: (T) -> RefreshAction): T? {
            for (cand in candidates) {
                val bound = try { tryBind(cand) } catch (t: Throwable) { safeLogWarn(TAG, "registerCallback failed", t); false }
                if (!bound) continue
                if (refreshAfterBind(cand) != RefreshAction.DETACH_AND_FAILOVER) return cand
            }
            return null
        }

        internal fun <T> switchToFirstHealthyCandidate(
            current: T?,
            candidates: List<T>,
            register: (T) -> Boolean,
            unregister: (T) -> Unit,
            refresh: (T) -> RefreshAction
        ): T? {
            for (cand in candidates) {
                if (current != null && cand === current) return cand
                val regOk = try { register(cand) } catch (t: Throwable) { safeLogWarn(TAG, "registerCallback failed", t); false }
                if (!regOk) continue
                val act = try { refresh(cand) } catch (_: Throwable) { RefreshAction.DETACH_AND_FAILOVER }
                if (act == RefreshAction.DETACH_AND_FAILOVER) {
                    try { unregister(cand) } catch (_: Throwable) {}
                    continue
                }
                if (current != null) try { unregister(current) } catch (_: Throwable) {}
                return cand
            }
            return null
        }

        internal fun selectNowPlayingFromSnapshots(snapshots: List<SessionSnapshot>, resolveLabel: (String) -> String): NowPlayingState? {
            if (snapshots.isEmpty()) return null
            val idx = selectFailoverSessionIndex(-1, snapshots.map { it.state }, snapshots.map { it.title }, snapshots.map { it.packageName })
            if (idx !in snapshots.indices) return null
            val snap = snapshots[idx]
            val pkg = sanitizeMediaField(snap.packageName, MAX_PKG_NAME_LEN)
            val playing = isPlayingState(snap.state)
            if (pkg.isEmpty() || (!playing && !isResumableState(snap.state))) return null
            val title = sanitizeMediaField(snap.title, MAX_TITLE_LEN)
            if (title.isEmpty() && !playing) return null
            val artist = resolveArtist(snap.artist, snap.albumArtist)
            val appLabel = resolveFallbackAppLabel(pkg, resolveLabel(pkg))
            return NowPlayingState(pkg, appLabel, title, artist, playing)
        }

        internal fun decideTransportOp(action: String, playbackState: Int?): String = MediaRoutingPolicy.decideTransportOp(action, playbackState)

        internal fun fallbackMediaKeyCode(action: String): Int? = MediaRoutingPolicy.fallbackMediaKeyCode(action)

        internal fun routeMediaAction(action: String, sessionState: Int?, hasSession: Boolean, invokeTransport: (String) -> Boolean, invokeFallbackKey: (Int) -> Boolean): Boolean {
            val fallbackCode = fallbackMediaKeyCode(action) ?: return false
            if (hasSession) {
                val op = decideTransportOp(action, sessionState)
                if (op == "noop") return true
                if (op.isNotEmpty() && try { invokeTransport(op) } catch (_: Throwable) { false }) return true
            }
            return try { invokeFallbackKey(fallbackCode) } catch (_: Throwable) { false }
        }

        internal fun <T> dispatchRankedMediaAction(
            action: String,
            controllers: List<T>,
            snapshots: List<SessionSnapshot>,
            invokeTransport: (T, String) -> Boolean,
            invokeFallbackKey: (Int) -> Boolean
        ): Boolean {
            val fallbackCode = fallbackMediaKeyCode(action) ?: return false
            val n = minOf(controllers.size, snapshots.size)
            val ranked = rankCandidateIndices(List(n) { snapshots[it].state }, List(n) { snapshots[it].title }, List(n) { snapshots[it].packageName }, -1)
            var hadTransportFailure = false
            for (idx in ranked) {
                val op = decideTransportOp(action, snapshots[idx].state)
                if (op == "noop") { if (!hadTransportFailure) return true; continue }
                if (op.isNotEmpty()) {
                    if (try { invokeTransport(controllers[idx], op) } catch (_: Throwable) { false }) return true
                    hadTransportFailure = true
                }
            }
            return try { invokeFallbackKey(fallbackCode) } catch (_: Throwable) { false }
        }

        @JvmOverloads
        fun dispatchMediaAction(ctx: Context, action: String, allowFallbackKey: Boolean = true): Boolean {
            val controllers = if (isListenerGranted(ctx)) {
                val msm = safeMediaSessionManager(ctx)
                val cn = ComponentName(ctx, AmbientNotificationListener::class.java)
                try { msm?.getActiveSessions(cn).orEmpty() } catch (_: Throwable) { emptyList() }
            } else emptyList()
            val snapshots = snapshotControllers(controllers)
            return dispatchRankedMediaAction(
                action = action, controllers = controllers, snapshots = snapshots,
                invokeTransport = { chosen, op ->
                    try { invokeControllerOp(chosen, op) }
                    catch (t: Throwable) { safeLogWarn(TAG, "dispatchMediaAction($action) failed", t); false }
                },
                invokeFallbackKey = { keyCode -> if (allowFallbackKey) dispatchFallbackMediaKey(ctx, keyCode) else false }
            )
        }

        internal fun isListenerGrantedInFlat(flat: String?, fullName: String, shortName: String): Boolean {
            if (flat.isNullOrEmpty()) return false
            for (token in flat.split(':')) {
                if (token.isEmpty()) continue
                if (token.any { it.code <= 0x20 || it.code == 0x7F }) continue
                if (token == fullName || token == shortName) return true
            }
            return false
        }

        fun isListenerGranted(ctx: Context): Boolean {
            return try {
                val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
                val cn = ComponentName(ctx, AmbientNotificationListener::class.java)
                isListenerGrantedInFlat(flat, cn.flattenToString(), cn.flattenToShortString())
            } catch (_: Throwable) {
                false
            }
        }

        /** On-demand снимок «Сейчас играет» (0% фоновой нагрузки, для LAN Web Remote /api/status). */
        fun readNowPlaying(ctx: Context): NowPlayingState? {
            if (!isListenerGranted(ctx)) return null
            val msm = safeMediaSessionManager(ctx) ?: return null
            val cn = ComponentName(ctx, AmbientNotificationListener::class.java)
            val controllers = try { msm.getActiveSessions(cn).orEmpty() } catch (_: Throwable) { return null }
            return selectNowPlayingFromSnapshots(snapshotControllers(controllers)) { pkg -> resolvePackageLabel(ctx, pkg) }
        }

        private fun snapshotControllers(controllers: List<MediaController>): List<SessionSnapshot> {
            val out = ArrayList<SessionSnapshot>(controllers.size)
            for (c in controllers) {
                val meta = safeMetadata(c)
                out.add(
                    SessionSnapshot(
                        packageName = safePackageName(c),
                        state = safePlaybackState(c),
                        title = safeMetaString(meta, MediaMetadata.METADATA_KEY_TITLE),
                        artist = safeMetaString(meta, MediaMetadata.METADATA_KEY_ARTIST),
                        albumArtist = safeMetaString(meta, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    )
                )
            }
            return out
        }

        private fun invokeControllerOp(ctrl: MediaController, op: String): Boolean {
            val tc = ctrl.transportControls
            when (op) {
                "pause" -> tc.pause()
                "play" -> tc.play()
                "next" -> tc.skipToNext()
                "prev" -> tc.skipToPrevious()
                "rewind" -> tc.rewind()
                "ff" -> tc.fastForward()
                "stop" -> tc.stop()
                "noop" -> return true
                else -> return false
            }
            return true
        }

        internal fun dispatchFallbackMediaKey(ctx: Context, keyCode: Int): Boolean {
            return try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val now = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                true
            } catch (t: Throwable) {
                safeLogWarn(TAG, "dispatchFallbackMediaKey($keyCode) failed", t)
                false
            }
        }

        private fun resolvePackageLabel(ctx: Context, pkg: String): String {
            val raw = try {
                val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
                ctx.packageManager.getApplicationLabel(ai).toString()
            } catch (_: Throwable) {
                null
            }
            return resolveFallbackAppLabel(pkg, raw)
        }

        private fun safePlaybackState(ctrl: MediaController): Int? = try { ctrl.playbackState?.state } catch (_: Throwable) { null }
        private fun safeMetadata(ctrl: MediaController): MediaMetadata? = try { ctrl.metadata } catch (_: Throwable) { null }
        private fun safeMetaString(meta: MediaMetadata?, key: String): String? = try { meta?.getString(key) } catch (_: Throwable) { null }
        private fun safePackageName(ctrl: MediaController): String =
            sanitizeMediaField(try { ctrl.packageName } catch (_: Throwable) { null }, MAX_PKG_NAME_LEN)
        private fun safeSessionToken(ctrl: MediaController?): Any? =
            if (ctrl == null) null else try { ctrl.sessionToken } catch (_: Throwable) { null }
    }
}
