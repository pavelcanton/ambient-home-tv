package com.will.ambienthome.model

/**
 * Чистая конечная машина Wi-Fi-aware холодного автозапуска приложения (Ambient Home 3.2.1).
 * Опирается на /proc/sys/kernel/random/boot_id вместо фонового BOOT_COMPLETED-демона.
 */
object BootAutoLaunch {

    const val SELF_PACKAGE = "com.will.ambienthome"
    const val COUNTDOWN_SECONDS = 3
    const val WIFI_WAIT_TIMEOUT_MS = 25_000L
    private const val MAX_LABEL_LEN = 64
    private val BOOT_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")

    fun isSelfPackage(packageName: String): Boolean =
        packageName.trim().equals(SELF_PACKAGE, ignoreCase = true)

    fun shouldTrigger(currentBootId: String, config: BootAutoLaunchConfig): Boolean {
        if (!config.enabled) return false
        val cleanPkg = BackupSchemaCodec.sanitizePackageName(config.packageName) ?: return false
        if (isSelfPackage(cleanPkg)) return false
        val cleanBootId = currentBootId.trim { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
        if (!BOOT_ID_REGEX.matches(cleanBootId)) return false
        val lastHandled = config.lastHandledBootId.trim { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
        return cleanBootId != lastHandled
    }

    fun countdownRemainingSec(elapsedMs: Long, totalSec: Int = COUNTDOWN_SECONDS): Int {
        if (totalSec <= 0) return 0
        val spentSec = elapsedMs.coerceAtLeast(0L) / 1000L
        return (totalSec.toLong() - spentSec).coerceAtLeast(0L).toInt()
    }

    fun isWifiWaitTimedOut(waitElapsedMs: Long, timeoutMs: Long = WIFI_WAIT_TIMEOUT_MS): Boolean =
        waitElapsedMs >= timeoutMs.coerceAtLeast(1000L)

    fun bannerText(appLabel: String, remainingSec: Int, waitingWifi: Boolean): String {
        val name = sanitizeAndTruncateText(appLabel, MAX_LABEL_LEN).ifEmpty { "приложение" }
        return if (waitingWifi) {
            "Автозапуск $name: ожидание сети…  ·  Нажмите кнопку для отмены"
        } else {
            "Автозапуск $name через ${remainingSec.coerceAtLeast(1)} с  ·  Нажмите кнопку для отмены"
        }
    }
}
