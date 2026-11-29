package com.will.ambienthome.data

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.provider.Settings
import android.service.notification.NotificationListenerService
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

    private val listenerComponent = ComponentName(appContext, AmbientNotificationListener::class.java)
    private var sessionListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var activeController: MediaController? = null
    private var controllerCallback: MediaController.Callback? = null
    private var lastEmitted: NowPlayingState? = null
    private var cachedLabelPkg: String = ""
    private var cachedLabelValue: String = ""
    private var started: Boolean = false

    fun start() {
        if (started) return
        if (!isListenerGranted(appContext)) {
            emit(null)
            return
        }
        val msm = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        if (msm == null) {
            emit(null)
            return
        }
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            if (!started) return@OnActiveSessionsChangedListener
            bindBestController(controllers.orEmpty())
        }
        var registered = false
        try {
            msm.addOnActiveSessionsChangedListener(listener, listenerComponent, mainHandler)
            registered = true
            sessionListener = listener
            started = true
            bindBestController(msm.getActiveSessions(listenerComponent).orEmpty())
        } catch (_: SecurityException) {
            rollbackStart(msm, listener, registered)
            emit(null)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "MediaSessionBridge.start failed", t)
            rollbackStart(msm, listener, registered)
            emit(null)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        detachController()
        val l = sessionListener
        sessionListener = null
        if (l != null) {
            try {
                val msm = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                msm?.removeOnActiveSessionsChangedListener(l)
            } catch (t: Throwable) {
                safeLogWarn(TAG, "MediaSessionBridge.stop failed", t)
            }
        }
    }

    fun currentState(): NowPlayingState? = lastEmitted

    fun togglePlayPause(): Boolean {
        val ctrl = activeController ?: return false
        return try {
            if (shouldPauseOnToggle(ctrl.playbackState?.state)) {
                ctrl.transportControls.pause()
            } else {
                ctrl.transportControls.play()
            }
            true
        } catch (t: Throwable) {
            safeLogWarn(TAG, "togglePlayPause failed", t)
            detachController()
            emit(null)
            false
        }
    }

    fun skipNext(): Boolean {
        val ctrl = activeController ?: return false
        return try {
            ctrl.transportControls.skipToNext()
            true
        } catch (t: Throwable) {
            safeLogWarn(TAG, "skipNext failed", t)
            detachController()
            emit(null)
            false
        }
    }

    private fun rollbackStart(
        msm: MediaSessionManager,
        listener: MediaSessionManager.OnActiveSessionsChangedListener,
        registered: Boolean
    ) {
        started = false
        detachController()
        sessionListener = null
        if (registered) {
            try {
                msm.removeOnActiveSessionsChangedListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private fun bindBestController(controllers: List<MediaController>) {
        if (!started) return
        val chosen = pickBestController(controllers)
        if (chosen == null) {
            detachController()
            emit(null)
            return
        }
        val currentToken = safeSessionToken(activeController)
        val chosenToken = safeSessionToken(chosen)
        if (activeController == null || currentToken != chosenToken) {
            detachController()
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (started && activeController === chosen) refreshFromController(chosen)
                }
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (started && activeController === chosen) refreshFromController(chosen)
                }
                override fun onSessionDestroyed() {
                    if (!started || activeController !== chosen) return
                    detachController()
                    emit(null)
                }
            }
            try {
                chosen.registerCallback(cb, mainHandler)
                activeController = chosen
                controllerCallback = cb
            } catch (t: Throwable) {
                safeLogWarn(TAG, "registerCallback failed", t)
                emit(null)
                return
            }
        }
        refreshFromController(chosen)
    }

    private fun pickBestController(controllers: List<MediaController>): MediaController? {
        val playing = controllers.firstOrNull { isPlayingState(safePlaybackState(it)) }
        if (playing != null) return playing
        return controllers.firstOrNull { isResumableState(safePlaybackState(it)) && hasTitle(it) }
    }

    private fun refreshFromController(ctrl: MediaController) {
        if (!started) return
        val st = safePlaybackState(ctrl)
        if (!isPlayingState(st) && !isResumableState(st)) {
            emit(null)
            return
        }
        val meta = safeMetadata(ctrl)
        val title = sanitizeMediaField(safeMetaString(meta, MediaMetadata.METADATA_KEY_TITLE), MAX_TITLE_LEN)
        val artist = sanitizeMediaField(
            safeMetaString(meta, MediaMetadata.METADATA_KEY_ARTIST)
                ?: safeMetaString(meta, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            MAX_ARTIST_LEN
        )
        val pkg = safePackageName(ctrl)
        if (pkg.isEmpty() || (title.isEmpty() && !isPlayingState(st))) {
            emit(null)
            return
        }
        val appLabel = resolveAppLabel(pkg)
        emit(NowPlayingState(pkg, appLabel, title, artist, isPlayingState(st)))
    }

    private fun detachController() {
        val ctrl = activeController
        val cb = controllerCallback
        activeController = null
        controllerCallback = null
        if (ctrl != null && cb != null) {
            try {
                ctrl.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
        }
    }

    private fun emit(next: NowPlayingState?) {
        if (next == lastEmitted) return
        lastEmitted = next
        onStateChanged(next)
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg == cachedLabelPkg && cachedLabelValue.isNotEmpty()) return cachedLabelValue
        val raw = try {
            val ai = appContext.packageManager.getApplicationInfo(pkg, 0)
            appContext.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            pkg
        }
        val label = sanitizeMediaField(raw, MAX_APP_LABEL_LEN).ifEmpty {
            sanitizeMediaField(pkg, MAX_APP_LABEL_LEN)
        }
        cachedLabelPkg = pkg
        cachedLabelValue = label
        return label
    }

    private fun safePlaybackState(ctrl: MediaController): Int? = try {
        ctrl.playbackState?.state
    } catch (_: Throwable) {
        null
    }

    private fun safeMetadata(ctrl: MediaController): MediaMetadata? = try {
        ctrl.metadata
    } catch (_: Throwable) {
        null
    }

    private fun safeMetaString(meta: MediaMetadata?, key: String): String? = try {
        meta?.getString(key)
    } catch (_: Throwable) {
        null
    }

    private fun safePackageName(ctrl: MediaController): String = try {
        ctrl.packageName.orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun safeSessionToken(ctrl: MediaController?): Any? = if (ctrl == null) {
        null
    } else {
        try {
            ctrl.sessionToken
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasTitle(ctrl: MediaController): Boolean =
        sanitizeMediaField(safeMetaString(safeMetadata(ctrl), MediaMetadata.METADATA_KEY_TITLE), MAX_TITLE_LEN).isNotEmpty()

    private fun isResumableState(state: Int?): Boolean =
        state == PlaybackState.STATE_PAUSED

    companion object {
        private const val TAG = "AmbientHome"
        private const val MAX_TITLE_LEN = 96
        private const val MAX_ARTIST_LEN = 96
        private const val MAX_APP_LABEL_LEN = 64

        internal fun isPlayingState(state: Int?): Boolean =
            state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

        internal fun shouldPauseOnToggle(playbackState: Int?): Boolean = isPlayingState(playbackState)

        internal fun sanitizeMediaField(raw: String?, maxLen: Int): String =
            if (raw == null) "" else LauncherStore.sanitizeTextField(raw, maxLen)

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
    }
}
