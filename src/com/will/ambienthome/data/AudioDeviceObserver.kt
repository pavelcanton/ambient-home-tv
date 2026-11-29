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

    private var callback: AudioDeviceCallback? = null

    @Volatile
    private var lastConnected: Boolean = false

    fun start() {
        if (callback != null) return
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (callback === this) refresh(am)
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (callback === this) refresh(am)
            }
        }
        try {
            am.registerAudioDeviceCallback(cb, mainHandler)
            callback = cb
            refresh(am)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "registerAudioDeviceCallback failed", t)
            if (lastConnected) {
                lastConnected = false
                onBtAudioChanged(false)
            }
        }
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.unregisterAudioDeviceCallback(cb)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "unregisterAudioDeviceCallback failed", t)
        }
    }

    fun isBtAudioConnected(): Boolean = lastConnected

    private fun refresh(am: AudioManager) {
        val connected = try {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { isBluetoothAudioType(it.type) }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "getDevices(OUTPUTS) failed", t)
            false
        }
        if (connected != lastConnected) {
            lastConnected = connected
            onBtAudioChanged(connected)
        }
    }

    companion object {
        private const val TAG = "AmbientHome"
        private const val TYPE_BLE_HEADSET_COMPAT = 26
        private const val TYPE_BLE_SPEAKER_COMPAT = 27
        private const val MAX_USB_LABEL_LEN = 48

        internal fun isBluetoothAudioType(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == TYPE_BLE_HEADSET_COMPAT ||
                type == TYPE_BLE_SPEAKER_COMPAT

        internal fun sanitizeUsbVolume(voldId: String?, uuid: String?, description: String?): UsbVolumeInfo? {
            val cleanVoldId = sanitizeRawVolumeToken(voldId)?.takeIf { RootBridgeClient.isValidVolumeId(it) }
            val cleanUuid = sanitizeRawVolumeToken(uuid).orEmpty()
            val uuidVolId = if (cleanUuid.isNotEmpty()) {
                "public:$cleanUuid".takeIf { RootBridgeClient.isValidVolumeId(it) }
            } else {
                null
            }
            val resolvedId = cleanVoldId ?: uuidVolId ?: return null
            val cleanDesc = description?.let { LauncherStore.sanitizeTextField(it, MAX_USB_LABEL_LEN) }.orEmpty()
            val label = when {
                cleanDesc.isNotEmpty() -> cleanDesc
                cleanUuid.isNotEmpty() && uuidVolId != null -> "USB ($cleanUuid)"
                else -> "USB"
            }
            return UsbVolumeInfo(id = resolvedId, label = label)
        }

        private fun sanitizeRawVolumeToken(raw: String?): String? {
            if (raw == null || raw.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }) return null
            return raw.trim { it == ' ' }.takeIf { it.isNotEmpty() }
        }

        fun openBluetoothSettings(ctx: Context) {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            try {
                ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(flags))
                return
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
                return
            } catch (_: Throwable) {
            }
            AppRepository.openAndroidSettings(ctx)
        }

        fun listExternalUsbVolumes(ctx: Context): List<UsbVolumeInfo> {
            return try {
                val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return emptyList()
                val out = ArrayList<UsbVolumeInfo>()
                for (vol in sm.storageVolumes) {
                    if (!vol.isRemovable || vol.isPrimary) continue
                    if (vol.state != android.os.Environment.MEDIA_MOUNTED) continue
                    val rawUuid = vol.uuid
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
                    sanitizeUsbVolume(rawVoldId, rawUuid, rawDesc)?.let { out.add(it) }
                }
                out
            } catch (t: Throwable) {
                safeLogWarn(TAG, "listExternalUsbVolumes failed", t)
                emptyList()
            }
        }

        fun openStorageSettings(ctx: Context) {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            try {
                ctx.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(flags))
            } catch (_: Throwable) {
                AppRepository.openAndroidSettings(ctx)
            }
        }
    }
}
