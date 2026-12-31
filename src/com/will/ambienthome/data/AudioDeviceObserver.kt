package com.will.ambienthome.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.storage.StorageManager
import android.provider.Settings
import com.will.ambienthome.model.UsbVolumeInfo
import java.util.Locale

/**
 * H1-безопасный наблюдатель Bluetooth-аудио (0 BT-сканирований, 0% CPU).
 * Использует AudioManager.registerAudioDeviceCallback() строго пока HOME активен.
 * Также предоставляет чтение подключённых USB-накопителей через StorageManager.
 */
class AudioDeviceObserver(
    private val appContext: Context,
    private val mainHandler: Handler,
    private val onBtAudioChanged: (Boolean) -> Unit
) {

    private val lifecycleLock = Any()

    @Volatile
    private var callback: AudioDeviceCallback? = null

    @Volatile
    private var lastConnected: Boolean = false

    @Volatile
    private var dirtyRollbackNeeded: Boolean = false

    @Volatile
    internal var registerHookForTest: ((AudioDeviceCallback) -> Unit)? = null

    @Volatile
    internal var unregisterHookForTest: ((AudioDeviceCallback) -> Unit)? = null

    private fun safeAudioManager(): AudioManager? = try {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    } catch (t: Throwable) {
        safeLogWarn(TAG, "getSystemService(AUDIO_SERVICE) failed", t)
        null
    }

    internal fun notifyBtState(connected: Boolean) {
        if (connected == lastConnected && !(dirtyRollbackNeeded && !connected)) return
        dirtyRollbackNeeded = connected
        onBtAudioChanged(connected)
        lastConnected = connected
        dirtyRollbackNeeded = false
    }

    fun start() {
        if (synchronized(lifecycleLock) { callback != null }) return
        val am = safeAudioManager()
        if (am == null) {
            try { notifyBtState(false) } catch (t: Throwable) { safeLogWarn(TAG, "onBtAudioChanged(false) failed", t) }
            return
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (callback === this) refresh(am)
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (callback === this) refresh(am)
            }
        }
        var registeredThisCall = false
        startWithGuards(
            register = {
                synchronized(lifecycleLock) {
                    if (callback != null) return@synchronized
                    callback = cb
                    try {
                        registerHookForTest?.invoke(cb) ?: am.registerAudioDeviceCallback(cb, mainHandler)
                        registeredThisCall = true
                    } catch (t: Throwable) {
                        if (callback === cb) callback = null
                        throw t
                    }
                }
            },
            unregister = {
                synchronized(lifecycleLock) {
                    if (callback === cb) {
                        callback = null
                        unregisterHookForTest?.invoke(cb) ?: am.unregisterAudioDeviceCallback(cb)
                    }
                }
            },
            initialRefresh = { if (registeredThisCall) refresh(am) },
            notifyDisconnected = { v -> if (registeredThisCall) notifyBtState(v) }
        )
    }

    fun stop() {
        synchronized(lifecycleLock) {
            val cb = callback ?: return
            callback = null
            try {
                unregisterHookForTest?.invoke(cb) ?: safeAudioManager()?.unregisterAudioDeviceCallback(cb)
            } catch (t: Throwable) {
                safeLogWarn(TAG, "unregisterAudioDeviceCallback failed", t)
            }
        }
    }

    private fun refresh(am: AudioManager) {
        val connected = try {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { isBluetoothAudioType(it.type) }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "getDevices(OUTPUTS) failed", t)
            false
        }
        notifyBtState(connected)
    }

    companion object {
        private const val TAG = "AmbientHome"
        private const val TYPE_BLE_HEADSET_COMPAT = 26
        private const val TYPE_BLE_SPEAKER_COMPAT = 27
        private const val MAX_USB_LABEL_LEN = 48
        private val SAFE_VOL_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9:._,-]{0,63}$")
        private val STRICT_PUBLIC_VOL_REGEX = Regex("^public:[0-9]{1,10}[,_][0-9]{1,10}$")
        private val SAFE_VOL_UUID_SUFFIX_REGEX = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,54}[a-zA-Z0-9])?$")
        private val RESERVED_VOL_PREFIXES = arrayOf("null", "emulated", "private", "stub", "disk", "asec", "obb")
        private val BARE_UUID_VOL_REGEX = Regex(
            "^([0-9a-fA-F]{4}-[0-9a-fA-F]{4}|[0-9a-fA-F]{16}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$"
        )

        internal fun startWithGuards(
            register: () -> Unit,
            unregister: () -> Unit,
            initialRefresh: () -> Unit,
            notifyDisconnected: (Boolean) -> Unit
        ): Boolean {
            var registered = false
            return try {
                register()
                registered = true
                initialRefresh()
                true
            } catch (t: Throwable) {
                safeLogWarn(TAG, "AudioDeviceObserver.start failed", t)
                if (registered) {
                    try { unregister() } catch (u: Throwable) { safeLogWarn(TAG, "unregister rollback failed", u) }
                }
                try { notifyDisconnected(false) } catch (n: Throwable) { safeLogWarn(TAG, "onBtAudioChanged(false) failed", n) }
                false
            }
        }

        internal fun isValidExternalVolumeId(vol: String): Boolean {
            if (vol.isEmpty() || vol.length > 64 || vol.any { it <= ' ' || it.code == 0x7F || it.code in 0x80..0x9F } || !SAFE_VOL_REGEX.matches(vol) || vol.contains("..")) {
                return false
            }
            val lower = vol.lowercase(Locale.ROOT)
            if (lower == "null") return false
            return when {
                lower.startsWith("public:") -> {
                    val rest = lower.substring(7)
                    STRICT_PUBLIC_VOL_REGEX.matches(lower) ||
                        (SAFE_VOL_UUID_SUFFIX_REGEX.matches(rest) && !isReservedVolSuffix(rest))
                }
                lower.startsWith("uuid:") -> {
                    val rest = lower.substring(5)
                    SAFE_VOL_UUID_SUFFIX_REGEX.matches(rest) && !isReservedVolSuffix(rest)
                }
                else -> BARE_UUID_VOL_REGEX.matches(vol)
            }
        }

        private fun isReservedVolSuffix(lowerRest: String): Boolean {
            for (p in RESERVED_VOL_PREFIXES) {
                if (lowerRest == p || (lowerRest.startsWith(p) && lowerRest.length > p.length && !lowerRest[p.length].isLetter())) return true
            }
            return false
        }

        internal fun isMountedExternalVolumeState(state: String?): Boolean =
            state == android.os.Environment.MEDIA_MOUNTED || state == android.os.Environment.MEDIA_MOUNTED_READ_ONLY

        internal fun formatFallbackUuidVolumeId(cleanUuid: String): String {
            val candidate = "public:$cleanUuid"
            return if (STRICT_PUBLIC_VOL_REGEX.matches(candidate.lowercase(Locale.ROOT))) "uuid:$cleanUuid" else candidate
        }

        internal fun isBluetoothAudioType(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == TYPE_BLE_HEADSET_COMPAT ||
                type == TYPE_BLE_SPEAKER_COMPAT

        internal fun sanitizeUsbVolume(voldId: String?, uuid: String?, description: String?): UsbVolumeInfo? {
            val cleanVoldId = sanitizeRawVolumeToken(voldId)?.takeIf { isValidExternalVolumeId(it) }
            val cleanUuid = sanitizeRawVolumeToken(uuid).orEmpty()
            val uuidVolId = if (cleanUuid.isNotEmpty()) {
                formatFallbackUuidVolumeId(cleanUuid).takeIf { isValidExternalVolumeId(it) }
            } else {
                null
            }
            val resolvedId = cleanVoldId ?: uuidVolId ?: return null
            val cleanDesc = description?.let { LauncherStore.sanitizeTextField(it, MAX_USB_LABEL_LEN) }.orEmpty()
            val label = when {
                cleanDesc.isNotEmpty() -> cleanDesc
                cleanUuid.isNotEmpty() && uuidVolId != null -> {
                    val cappedUuid = LauncherStore.sanitizeTextField(cleanUuid, MAX_USB_LABEL_LEN - 6)
                    if (cappedUuid.isNotEmpty()) "USB ($cappedUuid)" else "USB"
                }
                else -> "USB"
            }
            return UsbVolumeInfo(id = resolvedId, label = label)
        }

        private fun sanitizeRawVolumeToken(raw: String?): String? {
            if (raw == null || raw.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }) return null
            return raw.trim { it == ' ' }.takeIf { it.isNotEmpty() }
        }

        fun openBluetoothSettings(ctx: Context): Boolean {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            try {
                ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(flags))
                return true
            } catch (_: Throwable) {
            }
            try {
                val tvBt = Intent().apply {
                    component = ComponentName(
                        "com.android.tv.settings",
                        "com.android.tv.settings.accessories.AddAccessoryActivity"
                    )
                    addFlags(flags)
                }
                ctx.startActivity(tvBt)
                return true
            } catch (_: Throwable) {
            }
            return AppRepository.openAndroidSettings(ctx)
        }

        internal fun <T> collectExternalUsbVolumes(
            volumes: List<T>,
            extract: (T) -> UsbVolumeInfo?
        ): List<UsbVolumeInfo> {
            val out = ArrayList<UsbVolumeInfo>(volumes.size)
            val seen = HashSet<String>(volumes.size * 2)
            for (vol in volumes) {
                val info = try {
                    extract(vol)
                } catch (t: Throwable) {
                    safeLogWarn(TAG, "USB volume inspect failed", t)
                    null
                } ?: continue
                if (seen.add(info.id.lowercase(Locale.ROOT))) out.add(info)
            }
            return out
        }

        fun listExternalUsbVolumes(ctx: Context): List<UsbVolumeInfo> {
            return try {
                val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return emptyList()
                collectExternalUsbVolumes(sm.storageVolumes) { vol ->
                    if (!vol.isRemovable || vol.isPrimary) return@collectExternalUsbVolumes null
                    if (!isMountedExternalVolumeState(vol.state)) return@collectExternalUsbVolumes null
                    val rawUuid = try { vol.uuid } catch (_: Throwable) { null }
                    val rawVoldId = try {
                        vol.javaClass.getMethod("getId").invoke(vol) as? String
                    } catch (_: Throwable) {
                        null
                    }
                    val rawDesc = try {
                        vol.getDescription(ctx)
                    } catch (_: Throwable) {
                        null
                    }
                    sanitizeUsbVolume(rawVoldId, rawUuid, rawDesc)
                }
            } catch (t: Throwable) {
                safeLogWarn(TAG, "listExternalUsbVolumes failed", t)
                emptyList()
            }
        }

        fun openStorageSettings(ctx: Context): Boolean {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            return try {
                ctx.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(flags))
                true
            } catch (_: Throwable) {
                AppRepository.openAndroidSettings(ctx)
            }
        }
    }
}
