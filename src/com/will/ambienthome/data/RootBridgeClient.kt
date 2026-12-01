package com.will.ambienthome.data

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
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
    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)+$")
    private val SAFE_VOL_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9:._,-]{0,63}$")
    private val ALLOWED_AFR_FPS = intArrayOf(0, 24, 25, 30, 50, 60)
    private val PROTECTED_PACKAGES = setOf(
        "android",
        "system",
        "com.android.systemui",
        "com.will.ambienthome",
        "com.android.bluetooth",
        "com.android.shell",
        "com.android.networkstack",
        "com.android.networkstack.tethering",
        "com.android.providers.settings",
        "com.android.wifi.resources",
        "com.android.keychain",
        "com.android.bootfix",
        "com.android.inputmethod.latin",
        "com.android.tv.settings",
        "com.android.permissioncontroller",
        "com.android.packageinstaller"
    )

    data class BridgeResult(
        val ok: Boolean,
        val error: String = ""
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
    }

    internal val androidFifoOps: FifoOps = object : FifoOps {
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
    internal var fifoOps: FifoOps = androidFifoOps

    fun isAvailable(ctx: Context): Boolean = isAvailableInDir(safeFilesDir(ctx))

    internal fun isAvailableInDir(filesDir: File?): Boolean {
        val fifo = resolveSafeFifoInDir(filesDir) ?: return false
        val ops = fifoOps
        if (ops.precheck(fifo) != null) return false
        return try {
            ops.lstatIsFifo(fifo.absolutePath)
        } catch (_: Throwable) {
            false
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
        if (verb != "PASTE" && verb != "SLEEP" && verb != "WAKE" && verb != "SCREENSHOT" && verb != "REBOOT") {
            return BridgeResult(false, "invalid_verb")
        }
        return writeLineToDir(filesDir, verb)
    }

    fun sendForceStop(ctx: Context, packageName: String): BridgeResult =
        sendForceStopToDir(safeFilesDir(ctx), packageName)

    internal fun sendForceStopToDir(filesDir: File?, packageName: String): BridgeResult {
        if (hasControlChar(packageName)) return BridgeResult(false, "forbidden_package")
        val pkg = packageName.trim { it == ' ' }
        if (!isAllowedForceStopPackage(pkg)) return BridgeResult(false, "forbidden_package")
        return writeLineToDir(filesDir, "FORCESTOP $pkg")
    }

    /** Соответствует контракту #36: `AFR 0` (сброс) или `AFR <24|25|30|50|60>`. */
    fun sendAfr(ctx: Context, refreshRate: Int): BridgeResult =
        sendAfrToDir(safeFilesDir(ctx), refreshRate)

    internal fun sendAfrToDir(filesDir: File?, refreshRate: Int): BridgeResult {
        if (refreshRate !in ALLOWED_AFR_FPS) return BridgeResult(false, "invalid_afr_mode")
        return writeLineToDir(filesDir, "AFR $refreshRate")
    }

    /** Соответствует контракту #36: `EJECT <vol>` (например `public:8,1`). */
    fun sendEject(ctx: Context, volumeId: String): BridgeResult =
        sendEjectToDir(safeFilesDir(ctx), volumeId)

    internal fun sendEjectToDir(filesDir: File?, volumeId: String): BridgeResult {
        if (hasControlChar(volumeId)) return BridgeResult(false, "invalid_volume")
        val vol = volumeId.trim { it == ' ' }
        if (!isValidVolumeId(vol)) {
            return BridgeResult(false, "invalid_volume")
        }
        return writeLineToDir(filesDir, "EJECT $vol")
    }

    internal fun isValidVolumeId(vol: String): Boolean {
        if (hasControlChar(vol) || !SAFE_VOL_REGEX.matches(vol) || vol.contains("..")) return false
        val lower = vol.lowercase(Locale.ROOT)
        return lower != "emulated" && !lower.startsWith("emulated:") &&
            lower != "private" && !lower.startsWith("private:") &&
            lower != "stub" && !lower.startsWith("stub:")
    }

    fun isAllowedForceStopPackage(pkg: String): Boolean {
        if (hasControlChar(pkg)) return false
        if (pkg.length !in 3..MAX_FORCESTOP_PKG_LEN) return false
        if (!SAFE_PKG_REGEX.matches(pkg)) return false
        return pkg.lowercase(Locale.ROOT) !in PROTECTED_PACKAGES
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
        ops.precheck(fifo)?.let { return BridgeResult(false, it) }
        return try {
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
            val err = when (e.kind) {
                FifoError.ENXIO, FifoError.EPIPE -> "bridge_not_running"
                FifoError.EAGAIN -> "bridge_busy"
                FifoError.EACCES -> "bridge_permission_denied"
                FifoError.ELOOP -> "bridge_not_fifo"
                FifoError.ENOENT -> "bridge_fifo_missing"
                FifoError.EINTR, FifoError.OTHER ->
                    if (e.rawErrno >= 0) "bridge_errno_${e.rawErrno}" else "bridge_io_error"
            }
            BridgeResult(false, err)
        } catch (t: Throwable) {
            safeLogWarn("RootBridgeClient write failed", t)
            BridgeResult(false, "bridge_io_error")
        }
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
        Files.isSymbolicLink(path) ||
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
            if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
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
