package com.will.ambienthome.data

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.WebRemoteProtocol
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/**
 * Безопасный неблокирующий клиент опционального root-моста `files/remote.fifo`.
 * Открывает FIFO строго с флагом O_WRONLY | O_NONBLOCK: при отсутствии активного читателя
 * мгновенно возвращает ENXIO (0 зависших потоков, 0 утечек).
 */
object RootBridgeClient {

    private const val TAG = "AmbientHome"
    private const val FIFO_NAME = "remote.fifo"
    private const val MAX_LINE_BYTES = 129
    private const val MAX_FORCESTOP_PKG_LEN = 118
    private const val MAX_EINTR_ATTEMPTS = 3
    private const val FIRST_APPLICATION_UID = 10_000
    private const val PER_USER_UID_RANGE = 100_000
    private val ALLOWED_AFR_FPS = intArrayOf(0, 24, 25, 30, 50, 60)
    private val AFR_RATE_STR_REGEX = Regex("^([1-9][0-9]{1,2})(?:\\.([0-9]{1,6}))?$")
    private val STRICT_PUBLIC_VOL_REGEX = Regex("^public:[0-9]{1,10}[,_][0-9]{1,10}$")
    private val SAFE_VOL_UUID_SUFFIX_REGEX = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,54}[a-zA-Z0-9])?$")
    private val RESERVED_VOL_PREFIXES = arrayOf("null", "emulated", "private", "stub", "disk", "asec", "obb")
    private val BARE_UUID_VOL_REGEX = Regex(
        "^([0-9a-fA-F]{4}-[0-9a-fA-F]{4}|[0-9a-fA-F]{16}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$"
    )
    private val ALLOWED_SIMPLE_VERBS = setOf(
        "PASTE",
        "SLEEP",
        "WAKE",
        "SCREENSHOT",
        "REBOOT",
        "HEALTH",
        "TRIM_CACHES"
    )
    internal val PROTECTED_PACKAGES = setOf(
        "android",
        "system",
        "com.android.systemui",
        "com.will.ambienthome",
        "com.android.bluetooth",
        "com.android.shell",
        "com.android.networkstack",
        "com.android.networkstack.tethering",
        "com.google.android.networkstack",
        "com.google.android.networkstack.tethering",
        "com.android.providers.settings",
        "com.android.wifi.resources",
        "com.android.keychain",
        "com.android.bootfix",
        "com.android.changeled",
        "com.example.changeled",
        "com.android.inputmethod.latin",
        "com.android.tv.settings",
        "com.android.settings",
        "com.rockchip.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.phone",
        "com.android.providers.telephony",
        "com.android.providers.media.module"
    )

    class BridgeResult(
        val ok: Boolean,
        val error: String = ""
    )

    class BridgeAvailability(
        val available: Boolean,
        val errorCode: String?,
        val message: String = describeAvailabilityError(errorCode)
    )

    internal enum class FifoError {
        ENXIO,
        EPIPE,
        EAGAIN,
        EACCES,
        ELOOP,
        ENOENT,
        EINTR,
        OTHER
    }

    internal class FifoErrnoException(
        val kind: FifoError,
        val rawErrno: Int = -1
    ) : Exception("errno=$kind($rawErrno)")

    internal interface FifoOps {
        fun precheck(fifo: File): String? = null
        fun lstatIsFifo(path: String): Boolean
        fun openWriteNonBlockNoFollow(path: String): Any
        fun fstatIsFifo(handle: Any): Boolean
        fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int
        fun close(handle: Any)
        fun probeWriteNonBlockNoFollow(path: String): Boolean = lstatIsFifo(path)
    }

    private val androidFifoOps: FifoOps = object : FifoOps {
        override fun precheck(fifo: File): String? {
            val path = fifo.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return "bridge_fifo_missing"
            if (isNonFifoPath(path)) return "bridge_not_fifo"
            return null
        }

        override fun lstatIsFifo(path: String): Boolean = wrapErrno {
            OsConstants.S_ISFIFO(Os.lstat(path).st_mode)
        }

        override fun openWriteNonBlockNoFollow(path: String): Any = wrapErrno {
            val flags = OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW
            Os.open(path, flags, 0)
        }

        override fun fstatIsFifo(handle: Any): Boolean = wrapErrno {
            OsConstants.S_ISFIFO(Os.fstat(handle as FileDescriptor).st_mode)
        }

        override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = wrapErrno {
            Os.write(handle as FileDescriptor, bytes, offset, length)
        }

        override fun close(handle: Any) {
            Os.close(handle as FileDescriptor)
        }

        override fun probeWriteNonBlockNoFollow(path: String): Boolean = probeFifoLive(this, path)

        private inline fun <T> wrapErrno(block: () -> T): T = try {
            block()
        } catch (e: ErrnoException) {
            val kind = when (e.errno) {
                OsConstants.ENXIO -> FifoError.ENXIO
                OsConstants.EPIPE -> FifoError.EPIPE
                OsConstants.EAGAIN -> FifoError.EAGAIN
                OsConstants.EACCES -> FifoError.EACCES
                OsConstants.ELOOP -> FifoError.ELOOP
                OsConstants.ENOENT -> FifoError.ENOENT
                OsConstants.EINTR -> FifoError.EINTR
                else -> FifoError.OTHER
            }
            throw FifoErrnoException(kind, e.errno)
        }
    }

    @Volatile
    private var fifoOps: FifoOps = androidFifoOps

    internal fun <T> withFifoOpsForTest(ops: FifoOps, block: () -> T): T {
        val prev = fifoOps
        fifoOps = ops
        return try {
            block()
        } finally {
            fifoOps = prev
        }
    }

    fun isAvailable(ctx: Context): Boolean = isAvailableInDir(safeFilesDir(ctx))

    fun probeAvailabilityError(ctx: Context): String? = probeAvailabilityErrorInDir(safeFilesDir(ctx))

    fun probeAvailability(ctx: Context): BridgeAvailability = probeAvailabilityInDir(safeFilesDir(ctx))

    fun describeAvailabilityError(errorCode: String?): String = when {
        errorCode == null -> "Root-мост активен"
        errorCode == "bridge_fifo_missing" -> "Канал root-моста (remote.fifo) не найден"
        errorCode == "bridge_not_fifo" -> "Некорректный тип канала root-моста"
        errorCode == "bridge_not_running" -> "Служба root-моста не запущена"
        errorCode == "bridge_busy" -> "Канал root-моста временно занят"
        errorCode == "bridge_permission_denied" -> "Нет прав доступа к каналу root-моста"
        errorCode == "bridge_short_write" -> "Неполная запись команды в root-мост"
        errorCode.startsWith("bridge_errno_") -> "Ошибка ОС при обращении к root-мосту (${errorCode.removePrefix("bridge_errno_")})"
        else -> "Ошибка ввода-вывода root-моста"
    }

    internal fun isAvailableInDir(filesDir: File?): Boolean {
        val fifo = resolveSafeFifoInDir(filesDir) ?: return false
        val ops = fifoOps
        return try {
            if (ops.precheck(fifo) != null) false
            else ops.probeWriteNonBlockNoFollow(fifo.absolutePath)
        } catch (_: Throwable) {
            false
        }
    }

    internal fun probeAvailabilityInDir(filesDir: File?): BridgeAvailability =
        probeAvailabilityErrorInDir(filesDir).let { BridgeAvailability(it == null, it) }

    internal fun probeAvailabilityErrorInDir(filesDir: File?): String? {
        val fifo = resolveSafeFifoInDir(filesDir) ?: return "bridge_fifo_missing"
        val ops = fifoOps
        return try {
            ops.precheck(fifo)?.let { return it }
            if (probeFifoLive(ops, fifo.absolutePath)) null else "bridge_not_fifo"
        } catch (e: FifoErrnoException) {
            mapFifoError(e)
        } catch (_: Throwable) {
            "bridge_io_error"
        }
    }

    internal fun probeFifoLive(ops: FifoOps, path: String): Boolean {
        if (!ops.lstatIsFifo(path)) return false
        val fd = retryEintr { ops.openWriteNonBlockNoFollow(path) }
        return try {
            ops.fstatIsFifo(fd)
        } finally {
            try { ops.close(fd) } catch (_: Throwable) {}
        }
    }

    fun sendKey(ctx: Context, keyCode: Int): BridgeResult =
        sendKeyToDir(safeFilesDir(ctx), keyCode)

    internal fun sendKeyToDir(filesDir: File?, keyCode: Int): BridgeResult {
        if (keyCode !in 1..300) return BridgeResult(false, "invalid_keycode")
        return writeLineToDir(filesDir, "KEY $keyCode")
    }

    fun sendSimple(ctx: Context, verb: String): BridgeResult =
        sendSimpleToDir(safeFilesDir(ctx), verb)

    internal fun sendSimpleToDir(filesDir: File?, verb: String): BridgeResult {
        if (verb !in ALLOWED_SIMPLE_VERBS) {
            return BridgeResult(false, "invalid_verb")
        }
        return writeLineToDir(filesDir, verb)
    }

    fun sendPaste(ctx: Context, ackNonce: String? = null): BridgeResult =
        sendPasteToDir(safeFilesDir(ctx), ackNonce)

    internal fun sendPasteToDir(filesDir: File?, ackNonce: String? = null): BridgeResult {
        if (ackNonce == null) return writeLineToDir(filesDir, "PASTE")
        if (ackNonce.length !in 8..32 || !ackNonce.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return BridgeResult(false, "invalid_ack_nonce")
        }
        return writeLineToDir(filesDir, "PASTE ack=$ackNonce")
    }

    fun sendForceStop(ctx: Context, packageName: String): BridgeResult =
        sendForceStopToDir(safeFilesDir(ctx), packageName, resolveInstalledAppUid(ctx, packageName))

    internal fun sendForceStopToDir(filesDir: File?, packageName: String, appUid: Int? = null): BridgeResult {
        if (hasControlChar(packageName) || packageName.length !in 3..MAX_FORCESTOP_PKG_LEN) {
            return BridgeResult(false, "invalid_package")
        }
        val lower = packageName.lowercase(Locale.ROOT)
        if (lower in PROTECTED_PACKAGES) {
            return BridgeResult(false, "forbidden_package")
        }
        if (!WebRemoteProtocol.isValidPackageName(packageName)) {
            return BridgeResult(false, "invalid_package")
        }
        if (appUid != null && isPrivilegedAppUid(appUid)) {
            return BridgeResult(false, "forbidden_package")
        }
        return writeLineToDir(filesDir, "FORCESTOP $packageName")
    }

    /** Соответствует контракту #36: `AFR 0` (сброс) или `AFR <24|25|30|50|60>`. */
    fun sendAfr(ctx: Context, refreshRate: Int): BridgeResult =
        sendAfrToDir(safeFilesDir(ctx), refreshRate)

    internal fun sendAfrToDir(filesDir: File?, refreshRate: Int): BridgeResult {
        if (refreshRate !in ALLOWED_AFR_FPS) return BridgeResult(false, "invalid_afr_mode")
        return writeLineToDir(filesDir, "AFR $refreshRate")
    }

    /** V-27: `AFR 0` или `AFR <w> <h> <fps>` с реальным разрешением дисплея (без даунгрейда 4K -> 1080p). */
    fun sendAfr(ctx: Context, width: Int, height: Int, refreshRate: Int): BridgeResult =
        sendAfrToDir(safeFilesDir(ctx), width, height, refreshRate)

    internal fun sendAfrToDir(filesDir: File?, width: Int, height: Int, refreshRate: Int): BridgeResult {
        if (refreshRate == 0) return writeLineToDir(filesDir, "AFR 0")
        if (refreshRate !in ALLOWED_AFR_FPS) return BridgeResult(false, "invalid_afr_mode")
        if (width !in 640..4096 || height !in 480..2160) return BridgeResult(false, "invalid_afr_mode")
        return writeLineToDir(filesDir, "AFR $width $height $refreshRate")
    }

    /** PROTO-018: `AFR 0` или `AFR <w> <h> <exactFloatHz>` для дробных HDMI-режимов (23.976 / 29.97 / 59.94). */
    fun sendAfr(ctx: Context, width: Int, height: Int, refreshRate: Float): BridgeResult =
        sendAfrToDir(safeFilesDir(ctx), width, height, refreshRate)

    internal fun sendAfrToDir(filesDir: File?, width: Int, height: Int, refreshRate: Float): BridgeResult {
        if (!refreshRate.isFinite()) return BridgeResult(false, "invalid_afr_mode")
        if (refreshRate == 0f) return writeLineToDir(filesDir, "AFR 0")
        if (refreshRate < 23.0f || refreshRate > 120.0f) return BridgeResult(false, "invalid_afr_mode")
        val rateStr = RemoteApiHelpers.formatRefreshRate(refreshRate)
        return sendAfrToDir(filesDir, width, height, rateStr)
    }

    fun sendAfr(ctx: Context, width: Int, height: Int, refreshRateStr: String): BridgeResult =
        sendAfrToDir(safeFilesDir(ctx), width, height, refreshRateStr)

    internal fun sendAfrToDir(filesDir: File?, width: Int, height: Int, refreshRateStr: String): BridgeResult {
        if (refreshRateStr == "0") return writeLineToDir(filesDir, "AFR 0")
        if (width !in 640..4096 || height !in 480..2160) return BridgeResult(false, "invalid_afr_mode")
        if (!isValidAfrRateStr(refreshRateStr)) return BridgeResult(false, "invalid_afr_mode")
        return writeLineToDir(filesDir, "AFR $width $height $refreshRateStr")
    }

    internal fun isValidAfrRateStr(raw: String): Boolean {
        val m = AFR_RATE_STR_REGEX.matchEntire(raw) ?: return false
        val intPart = m.groupValues[1].toIntOrNull() ?: return false
        if (intPart !in 23..120) return false
        val fracPart = m.groupValues[2]
        return !(intPart == 120 && fracPart.any { it in '1'..'9' })
    }

    /** Соответствует контракту #36: `EJECT <vol>` (например `public:8,1`). */
    fun sendEject(ctx: Context, volumeId: String): BridgeResult =
        sendEjectToDir(safeFilesDir(ctx), volumeId)

    internal fun sendEjectToDir(filesDir: File?, volumeId: String): BridgeResult {
        if (hasControlChar(volumeId) || !isValidVolumeId(volumeId)) {
            return BridgeResult(false, "invalid_volume")
        }
        return writeLineToDir(filesDir, "EJECT $volumeId")
    }

    internal fun isValidExternalVolumeId(vol: String): Boolean {
        if (hasControlChar(vol) || vol.isEmpty() || vol.length > 64 || vol.any { it <= ' ' } || vol.contains("..")) return false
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

    internal fun isValidVolumeId(vol: String): Boolean =
        AudioDeviceObserver.isValidExternalVolumeId(vol) && isValidExternalVolumeId(vol)

    fun isPrivilegedAppUid(uid: Int): Boolean =
        uid < 0 || (uid % PER_USER_UID_RANGE) < FIRST_APPLICATION_UID

    private fun resolveInstalledAppUid(ctx: Context?, pkg: String): Int? = try {
        val ai = ctx?.packageManager?.getApplicationInfo(pkg, 0)
        if (ai == null || (ai.uid == 0 && ai.packageName == null && ai.sourceDir == null && ai.flags == 0)) null else ai.uid
    } catch (_: Throwable) {
        null
    }

    fun canForceStop(pkg: String): Boolean = isAllowedForceStopPackage(pkg)

    fun canForceStop(ctx: Context?, pkg: String): Boolean =
        isAllowedForceStopPackage(pkg, resolveInstalledAppUid(ctx, pkg))

    fun canForceStop(pkg: String, appUid: Int?): Boolean = isAllowedForceStopPackage(pkg, appUid)

    fun isAllowedForceStopPackage(pkg: String): Boolean = isAllowedForceStopPackage(pkg, null)

    fun isAllowedForceStopPackage(pkg: String, appUid: Int?): Boolean {
        if (hasControlChar(pkg)) return false
        if (pkg.length !in 3..MAX_FORCESTOP_PKG_LEN) return false
        if (!WebRemoteProtocol.isValidPackageName(pkg)) return false
        if (pkg.lowercase(Locale.ROOT) in PROTECTED_PACKAGES) return false
        return appUid == null || !isPrivilegedAppUid(appUid)
    }

    private fun writeLineToDir(filesDir: File?, line: String): BridgeResult {
        if (line.isEmpty() || hasControlChar(line)) {
            return BridgeResult(false, "invalid_line")
        }
        val bytes = "$line\n".toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_LINE_BYTES) {
            return BridgeResult(false, "invalid_line")
        }
        val fifo = resolveSafeFifoInDir(filesDir) ?: return BridgeResult(false, "bridge_fifo_missing")
        val ops = fifoOps
        return try {
            ops.precheck(fifo)?.let { return BridgeResult(false, it) }
            if (!ops.lstatIsFifo(fifo.absolutePath)) return BridgeResult(false, "bridge_not_fifo")
            val fd = retryEintr { ops.openWriteNonBlockNoFollow(fifo.absolutePath) }
            try {
                if (!ops.fstatIsFifo(fd)) return BridgeResult(false, "bridge_not_fifo")
                val written = retryEintr { ops.write(fd, bytes, 0, bytes.size) }
                if (written == bytes.size) BridgeResult(true) else BridgeResult(false, "bridge_short_write")
            } finally {
                try {
                    ops.close(fd)
                } catch (_: Throwable) {
                }
            }
        } catch (e: FifoErrnoException) {
            BridgeResult(false, mapFifoError(e))
        } catch (t: Throwable) {
            safeLogWarn("RootBridgeClient write failed", t)
            BridgeResult(false, "bridge_io_error")
        }
    }

    private fun mapFifoError(e: FifoErrnoException): String = when (e.kind) {
        FifoError.ENXIO, FifoError.EPIPE -> "bridge_not_running"
        FifoError.EAGAIN -> "bridge_busy"
        FifoError.EACCES -> "bridge_permission_denied"
        FifoError.ELOOP -> "bridge_not_fifo"
        FifoError.ENOENT -> "bridge_fifo_missing"
        FifoError.EINTR, FifoError.OTHER -> if (e.rawErrno >= 0) "bridge_errno_${e.rawErrno}" else "bridge_io_error"
    }

    private inline fun <T> retryEintr(block: () -> T): T {
        var last: FifoErrnoException? = null
        repeat(MAX_EINTR_ATTEMPTS) {
            try {
                return block()
            } catch (e: FifoErrnoException) {
                if (e.kind != FifoError.EINTR) throw e
                last = e
            }
        }
        throw last!!
    }

    private fun isNonFifoPath(path: java.nio.file.Path): Boolean =
        WebRemoteProtocol.isSymlinkPath(path) ||
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    private fun hasControlChar(s: String): Boolean =
        s.any { it.code < 0x20 || it.code == 0x7F }

    private fun safeLogWarn(msg: String, t: Throwable) {
        try {
            Log.w(TAG, msg, t)
        } catch (_: Throwable) {
        }
    }

    private fun safeFilesDir(ctx: Context): File? = try {
        ctx.filesDir
    } catch (_: Throwable) {
        null
    }

    private fun resolveSafeFifoInDir(dir: File?): File? {
        return try {
            if (dir == null) return null
            val dirPath = dir.toPath()
            if (WebRemoteProtocol.isSymlinkPath(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }
            val fifo = File(dir, FIFO_NAME)
            val parentCanon = dir.canonicalPath
            val fifoParentCanon = fifo.parentFile?.canonicalPath ?: return null
            if (fifoParentCanon != parentCanon) null else fifo
        } catch (_: Throwable) {
            null
        }
    }
}
