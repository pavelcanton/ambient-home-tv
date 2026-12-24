package com.will.ambienthome.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import com.will.ambienthome.R
import com.will.ambienthome.model.BoundedHeaderCache
import com.will.ambienthome.model.HttpDeadlineSupport
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WallpaperWeatherHelpers
import com.will.ambienthome.model.WebRemoteProtocol
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Загрузка и полное фоновое запекание обоев (1920x1080 + затемнение + ночной янтарный оттенок + скримы)
 * строго вне UI-потока. Ноль GPU-шейдеров в простое и ночном кино-режиме.
 */
object WallpaperRepository {

    private const val TAG = "AmbientHome"
    private const val UPLOADED_DIR_NAME = "uploaded_wallpapers"
    private const val MAX_UPLOADED_FILES = 60
    private const val MAX_UPLOADED_TOTAL_BYTES = 150L * 1024L * 1024L
    private const val MAX_CUSTOM_SCAN_FILES = 500
    private const val MAX_PER_DIR_FILES = 150
    private const val MAX_CUSTOM_FILE_BYTES = 35_000_000L
    private const val SIG_CACHE_TTL_MS = 2_000L
    private const val FNV64_OFFSET: Long = -3750763034362895579L; private const val FNV64_PRIME: Long = 1099511628211L

    private val sigCacheLock = Any()
    private val uploadIoLock = Any()
    private val uploadTmpSeq = AtomicLong(0L)
    private val uploadTmpRng = SecureRandom()
    private val headerCache = BoundedHeaderCache(maxEntries = 512)
    private var cachedSigDir: String = ""
    private var cachedSigValue: String = ""
    private var cachedSigElapsedMs: Long = Long.MIN_VALUE
    private var sigCacheEpoch: Long = 0L

    @Volatile internal var headerVerifier: (File) -> Boolean = { WebRemoteProtocol.hasValidImageFileHeader(it) }
    @Volatile internal var onBeforePruneForTest: (() -> Unit)? = null
    @Volatile internal var pinnedStreamOpener: (File) -> FileInputStream? = { openPinnedRegularImageStream(it) }
    @Volatile internal var bakeItemHook: ((Context, Int?, File?, Int, Int, Boolean, Int, Int) -> Pair<Bitmap, Boolean>)? = null
    internal class OpenedOsFd(val fd: FileDescriptor, val isRegular: Boolean, val sizeBytes: Long)
    @Volatile internal var osFdCloser: (FileDescriptor) -> Unit = { fd -> Os.close(fd) }
    @Volatile internal var osFdOpener: (File) -> OpenedOsFd? = { f ->
        val fd = Os.open(f.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        try {
            val st = Os.fstat(fd)
            OpenedOsFd(fd, OsConstants.S_ISREG(st.st_mode), st.st_size)
        } catch (t: Throwable) { try { osFdCloser(fd) } catch (_: Throwable) {}; throw t }
    }

    data class UploadedWallpaperInfo(val name: String, val sizeBytes: Long, val modifiedMs: Long)
    internal class CustomScanSnapshot(val files: List<File>, val signature: String)
    data class BakedWallpaper(
        val bitmap: Bitmap, val resolvedIndex: Int, val playlistSize: Int,
        val isFallback: Boolean = false, val caption: String = "", val sourceFile: File? = null
    )

    private val BUILTIN_RES = intArrayOf(R.drawable.w1, R.drawable.w2, R.drawable.w3, R.drawable.w4, R.drawable.w5)
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")

    @Suppress("DEPRECATION")
    private fun externalCustomDirs(): List<File> = try {
        val pics = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        listOfNotNull(pics?.let { File(it, "Wallpapers") }, pics, dl?.let { File(it, "Wallpapers") })
    } catch (_: Throwable) { emptyList() }

    private class GradientSpec(val linearColors: IntArray, val linearStops: FloatArray, val radialX: Float, val radialY: Float, val radialRadius: Float, val radialColor: Int)
    private val GRADIENT_PRESETS = arrayOf(
        GradientSpec(intArrayOf(0xFF07111F.toInt(), 0xFF0E2136.toInt(), 0xFF09131D.toInt()), floatArrayOf(0f, 0.48f, 1f), 0.72f, 0.24f, 0.55f, 0x363A9D8F),
        GradientSpec(intArrayOf(0xFF0B0E16.toInt(), 0xFF131B2A.toInt(), 0xFF090C12.toInt()), floatArrayOf(0f, 0.5f, 1f), 0.30f, 0.32f, 0.50f, 0x305865F2),
        GradientSpec(intArrayOf(0xFF141114.toInt(), 0xFF1E1920.toInt(), 0xFF0C0B0E.toInt()), floatArrayOf(0f, 0.5f, 1f), 0.65f, 0.30f, 0.52f, 0x28D4895E)
    )
    private sealed class WallpaperItem {
        data class Builtin(val resId: Int) : WallpaperItem()
        data class CustomFile(val file: File, val caption: String = "") : WallpaperItem()
        data class Gradient(val preset: Int) : WallpaperItem()
    }
    private class ResolvedPlaylist(val items: List<WallpaperItem>, val isFallback: Boolean)
    fun requiredMediaPermission(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
    fun hasMediaPermission(ctx: Context): Boolean = ctx.checkSelfPermission(requiredMediaPermission()) == PackageManager.PERMISSION_GRANTED
    fun uploadedDir(ctx: Context): File = File(ctx.filesDir, UPLOADED_DIR_NAME).apply { mkdirs() }

    fun invalidateCustomCache() {
        headerCache.clear()
        synchronized(sigCacheLock) { sigCacheEpoch++; cachedSigElapsedMs = Long.MIN_VALUE; cachedSigValue = "" }
    }

    private fun hasValidHeaderCached(file: File): Boolean = headerCache.isValid(file, headerVerifier)
    fun listUploadedWallpapers(ctx: Context): List<UploadedWallpaperInfo> = listUploadedInDir(uploadedDir(ctx))

    internal fun listUploadedInDir(dir: File): List<UploadedWallpaperInfo> {
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return emptyList()
        val entries = try { dir.listFiles() } catch (_: Throwable) { null } ?: return emptyList()
        val out = ArrayList<UploadedWallpaperInfo>(entries.size)
        for (f in entries) {
            if (WebRemoteProtocol.sanitizeWallpaperFilename(f.name) != f.name || !WallpaperWeatherHelpers.isSafeRegularFile(f) || !hasValidHeaderCached(f)) continue
            out.add(UploadedWallpaperInfo(f.name, f.length().coerceAtLeast(0L), f.lastModified()))
        }
        out.sortWith(compareByDescending<UploadedWallpaperInfo> { it.modifiedMs }.thenBy { it.name.lowercase(Locale.ROOT) })
        return out
    }

    fun resolveUploadedWallpaper(ctx: Context, rawFileName: String): File? = resolveUploadedInDir(uploadedDir(ctx), rawFileName)

    internal fun resolveUploadedInDir(dir: File, rawFileName: String): File? {
        val clean = WebRemoteProtocol.sanitizeWallpaperFilename(rawFileName) ?: return null
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return null
        val target = File(dir, clean)
        if (!WallpaperWeatherHelpers.isSafeRegularFile(target)) return null
        val dirCanon = try { dir.canonicalFile } catch (_: Throwable) { return null }
        val targetCanon = try { target.canonicalFile } catch (_: Throwable) { return null }
        if (targetCanon.parentFile != dirCanon) return null
        return if (hasValidHeaderCached(target)) target else null
    }

    fun selectUploadedWallpaperIndex(ctx: Context, source: WallpaperSource, rawFileName: String): Int {
        val file = resolveUploadedWallpaper(ctx, rawFileName) ?: return -1
        return indexOfCustomFile(ctx, source, file)
    }

    fun deleteUploadedWallpaper(ctx: Context, rawFileName: String): Boolean =
        deleteUploadedInDir(uploadedDir(ctx), rawFileName).also { if (it) invalidateCustomCache() }

    internal fun deleteUploadedInDir(dir: File, rawFileName: String): Boolean {
        val clean = WebRemoteProtocol.sanitizeWallpaperFilename(rawFileName) ?: return false
        return synchronized(uploadIoLock) {
            if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return@synchronized false
            val target = File(dir, clean)
            val tPath = try { target.toPath() } catch (_: Exception) { return@synchronized false }
            if (!WallpaperWeatherHelpers.isSafeRegularFile(target)) return@synchronized false
            val dirCanon = try { dir.canonicalFile } catch (_: Throwable) { return@synchronized false }
            val targetCanon = try { target.canonicalFile } catch (_: Throwable) { return@synchronized false }
            if (targetCanon.parentFile != dirCanon) return@synchronized false
            try { Files.deleteIfExists(tPath) } catch (_: Throwable) { false }
        }
    }

    fun saveUploadedWallpaper(ctx: Context, safeFileName: String, bytes: ByteArray): File? =
        saveBytesToDir(uploadedDir(ctx), safeFileName, bytes)?.also { invalidateCustomCache() }

    internal fun saveBytesToDir(
        dir: File, safeFileName: String, bytes: ByteArray,
        maxFiles: Int = MAX_UPLOADED_FILES, maxTotalBytes: Long = MAX_UPLOADED_TOTAL_BYTES
    ): File? {
        val cleanName = WebRemoteProtocol.sanitizeWallpaperFilename(safeFileName) ?: return null
        if (bytes.size !in 64..WebRemoteProtocol.MAX_UPLOAD_BYTES || !WebRemoteProtocol.hasValidImageUpload(bytes, cleanName)) return null
        return synchronized(uploadIoLock) {
            val dirPath = try { dir.toPath() } catch (_: Exception) { return@synchronized null }
            if (WallpaperWeatherHelpers.hasSymlinkAncestor(dirPath)) return@synchronized null
            if (Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return@synchronized null
            } else {
                if (!dir.mkdirs() || !WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return@synchronized null
            }
            val target = File(dir, cleanName)
            val targetPath = try { target.toPath() } catch (_: Exception) { return@synchronized null }
            if (WallpaperWeatherHelpers.isSymlinkOrJunction(targetPath)) return@synchronized null
            val dirCanon = try { dir.canonicalFile } catch (_: Throwable) { return@synchronized null }
            val targetCanon = try { target.canonicalFile } catch (_: Throwable) { return@synchronized null }
            if (targetCanon.parentFile != dirCanon) return@synchronized null
            var committed = false
            for (attempt in 0 until 4) {
                val nonce = java.lang.Long.toUnsignedString(uploadTmpRng.nextLong(), 16)
                val tmp = File(dir, ".wp_up_${uploadTmpSeq.incrementAndGet()}_$nonce.tmp"); val tmpPath = tmp.toPath()
                if (WallpaperWeatherHelpers.isSymlinkOrJunction(tmpPath)) return@synchronized null
                var created = false; var moved = false
                try {
                    FileChannel.open(tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                        created = true
                        val buf = ByteBuffer.wrap(bytes); while (buf.hasRemaining()) ch.write(buf)
                        try { ch.force(true) } catch (_: Throwable) {}
                    }
                    if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir) || WallpaperWeatherHelpers.isSymlinkOrJunction(targetPath)) return@synchronized null
                    atomicMoveReplace(tmp, target); moved = true; committed = true; break
                } catch (_: FileAlreadyExistsException) {
                    if (attempt == 3) return@synchronized null
                } catch (t: Throwable) {
                    safeLogWarn(TAG, "saveBytesToDir failed for $cleanName", t); return@synchronized null
                } finally {
                    if (created && !moved) try { Files.deleteIfExists(tmpPath) } catch (_: Throwable) {}
                }
            }
            if (!committed) return@synchronized null
            try { onBeforePruneForTest?.invoke(); pruneUploadedDirLocked(dir, cleanName, maxFiles, maxTotalBytes) }
            catch (t: Throwable) { safeLogWarn(TAG, "post-commit prune failed for $cleanName", t) }
            target
        }
    }

    private fun pruneUploadedDirLocked(dir: File, keepName: String, maxFiles: Int, maxTotalBytes: Long) {
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return
        val entries = dir.listFiles() ?: return
        val images = ArrayList<Triple<File, Long, Long>>(); var totalBytes = 0L
        for (f in entries) {
            if (!WallpaperWeatherHelpers.isSafeRegularFile(f)) continue
            val p = try { f.toPath() } catch (_: Exception) { continue }
            if (f.name.endsWith(".tmp")) { try { Files.deleteIfExists(p) } catch (_: Throwable) {}; continue }
            val len = f.length().coerceAtLeast(0L)
            images.add(Triple(f, len, f.lastModified())); totalBytes += len
        }
        if (images.size <= maxFiles && totalBytes <= maxTotalBytes) return
        var count = images.size
        for ((f, len, _) in images.sortedWith(compareBy<Triple<File, Long, Long>> { it.third }.thenBy { it.first.name })) {
            if (count <= maxFiles && totalBytes <= maxTotalBytes) break
            if (f.name == keepName) continue
            if (try { if (WallpaperWeatherHelpers.isSafeRegularFile(f)) Files.deleteIfExists(f.toPath()) else false } catch (_: Throwable) { false }) {
                count--; totalBytes = (totalBytes - len).coerceAtLeast(0L)
            }
        }
    }

    fun saveDailyToCustom(ctx: Context, dailyFile: File): File? =
        saveDailyFileToDir(uploadedDir(ctx), dailyFile)?.also { invalidateCustomCache() }

    internal fun saveDailyFileToDir(targetDir: File, dailyFile: File): File? {
        val bytes = WallpaperWeatherHelpers.readBoundedFileBytes(dailyFile, 64L, WebRemoteProtocol.MAX_UPLOAD_BYTES) ?: return null
        val ext = WallpaperWeatherHelpers.detectImageExtension(bytes) ?: return null
        val stem = dailyFile.nameWithoutExtension
            .filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }
            .take(48).ifEmpty { "daily" }
        return saveBytesToDir(targetDir, "saved_${stem}.$ext", bytes)
    }

    fun playlistSize(ctx: Context, source: WallpaperSource): Int = resolvePlaylist(ctx, source).items.size

    fun indexOfCustomFile(ctx: Context, source: WallpaperSource, target: File): Int {
        val canon = try { target.canonicalPath } catch (_: Throwable) { target.absolutePath }
        return resolvePlaylist(ctx, source).items.indexOfFirst { item ->
            item is WallpaperItem.CustomFile && (try { item.file.canonicalPath } catch (_: Throwable) { item.file.absolutePath }) == canon
        }
    }

    fun listCustomFiles(ctx: Context? = null): List<File> {
        val extraDir = ctx?.let { File(it.filesDir, UPLOADED_DIR_NAME) }
        return collectCustomFilesFromDirs(buildCustomDirs(extraDir), verifyHeader = true)
            .sortedWith(compareBy<File> { it.name.lowercase(Locale.ROOT) }.thenBy { it.absolutePath })
    }

    internal fun scanCustomSnapshot(ctx: Context): CustomScanSnapshot {
        val extraDir = File(ctx.filesDir, UPLOADED_DIR_NAME)
        return scanCustomSnapshotForDirs(buildCustomDirs(extraDir), extraDir.absolutePath, safeElapsedMs(), MAX_PER_DIR_FILES, null)
    }

    internal fun scanCustomSnapshotForDirs(
        dirs: List<File>, dirKey: String, nowElapsedMs: Long, perDirCap: Int, onBeforeCommit: (() -> Unit)?
    ): CustomScanSnapshot {
        val scanEpoch = synchronized(sigCacheLock) { sigCacheEpoch }
        val rawFiles = collectCustomFilesFromDirs(dirs, verifyHeader = true, perDirCap = perDirCap)
        val sortedFiles = rawFiles.sortedWith(compareBy<File> { it.name.lowercase(Locale.ROOT) }.thenBy { it.absolutePath })
        val sig = computeFilesSignature(rawFiles)
        onBeforeCommit?.invoke()
        synchronized(sigCacheLock) {
            if (sigCacheEpoch == scanEpoch) { cachedSigDir = dirKey; cachedSigValue = sig; cachedSigElapsedMs = nowElapsedMs }
        }
        return CustomScanSnapshot(sortedFiles, sig)
    }

    fun customFilesSignature(ctx: Context? = null): String {
        val extraDir = ctx?.let { File(it.filesDir, UPLOADED_DIR_NAME) }
        return customFilesSignatureForDirs(buildCustomDirs(extraDir), extraDir?.absolutePath.orEmpty(), safeElapsedMs(), MAX_PER_DIR_FILES, null)
    }

    internal fun customFilesSignatureForDirs(
        dirs: List<File>, dirKey: String, nowElapsedMs: Long, perDirCap: Int, onBeforeCommit: (() -> Unit)?
    ): String {
        val scanEpoch = synchronized(sigCacheLock) {
            if (cachedSigDir == dirKey && cachedSigValue.isNotEmpty() && (nowElapsedMs - cachedSigElapsedMs) in 0L until SIG_CACHE_TTL_MS) {
                return cachedSigValue
            }
            sigCacheEpoch
        }
        val files = collectCustomFilesFromDirs(dirs, verifyHeader = true, perDirCap = perDirCap)
        val sig = computeFilesSignature(files)
        onBeforeCommit?.invoke()
        synchronized(sigCacheLock) {
            if (sigCacheEpoch == scanEpoch) { cachedSigDir = dirKey; cachedSigValue = sig; cachedSigElapsedMs = nowElapsedMs }
        }
        return sig
    }

    private fun computeFilesSignature(files: List<File>): String {
        if (files.isEmpty()) return "0:0"
        val entries = files.map { Triple(it.absolutePath, it.length(), it.lastModified()) }.sortedBy { it.first }
        var hash = FNV64_OFFSET
        for ((path, len, mod) in entries) hash = fnvUpdateLong(fnvUpdateLong(fnvUpdateString(hash, path), len), mod)
        return "${entries.size}:${java.lang.Long.toUnsignedString(hash, 16)}"
    }

    internal fun isDecodeWithinPixelBudget(outW: Int, outH: Int, sampleSize: Int): Boolean =
        WallpaperWeatherHelpers.isDecodeWithinPixelBudget(outW, outH, sampleSize)

    private fun fnvUpdateString(seed: Long, s: String): Long {
        var h = seed
        for (i in 0 until s.length) {
            val ch = s[i].code
            h = ((h xor (ch and 0xFF).toLong()) * FNV64_PRIME xor ((ch ushr 8) and 0xFF).toLong()) * FNV64_PRIME
        }
        return (h xor 0xFFL) * FNV64_PRIME
    }
    private fun fnvUpdateLong(seed: Long, v: Long): Long {
        var h = seed; for (shift in 0 until 64 step 8) h = (h xor ((v ushr shift) and 0xFFL)) * FNV64_PRIME; return h
    }

    fun loadAndBakeDelta(
        ctx: Context, source: WallpaperSource, currentIndex: Int, delta: Int,
        forceReloadIfSingle: Boolean = false, previousWasFallback: Boolean = false,
        dimPercent: Int, targetW: Int, targetH: Int,
        nightActive: Boolean = false, nightConfig: NightConfig = NightConfig(),
        preScannedCustomFiles: List<File>? = null,
        preScannedDailyItems: List<OnlineWallpaperProvider.CachedWallpaper>? = null
    ): BakedWallpaper? {
        val resolved = resolvePlaylist(ctx, source, preScannedCustomFiles, preScannedDailyItems)
        val playlist = resolved.items; if (playlist.isEmpty()) return null
        val exitingFallback = previousWasFallback && !resolved.isFallback
        if (delta != 0 && playlist.size < 2 && !forceReloadIfSingle && !exitingFallback) return null

        val effDim = NightSchedule.effectiveDimPercent(dimPercent, nightActive, nightConfig)
        val warmTint = NightSchedule.warmTintColor(nightActive)
        val stepDir = if (delta < 0) -1 else 1
        var candidateIdx = WallpaperSource.nextIndex(currentIndex, playlist.size, delta)
        val maxTries = minOf(playlist.size, 8)
        val hook = bakeItemHook
        var lastBmp: Bitmap? = null; var lastFallback = true; var lastItem = playlist[candidateIdx]; var finalIdx = candidateIdx
        for (attempt in 0 until maxTries) {
            val item = playlist[candidateIdx]
            val (bmp, decodeFellBack) = if (hook != null) {
                hook(ctx, (item as? WallpaperItem.Builtin)?.resId, (item as? WallpaperItem.CustomFile)?.file, effDim, warmTint, nightActive, targetW, targetH)
            } else bakeItem(ctx, item, effDim, warmTint, nightActive, targetW, targetH)
            if (!decodeFellBack || attempt == maxTries - 1 || playlist.size <= 1) {
                lastBmp = bmp; lastFallback = decodeFellBack; lastItem = item; finalIdx = candidateIdx; break
            }
            try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Throwable) {}
            candidateIdx = WallpaperSource.nextIndex(candidateIdx, playlist.size, stepDir)
        }
        val bmp = lastBmp ?: return null
        val caption = if (!lastFallback && lastItem is WallpaperItem.CustomFile) lastItem.caption else ""
        val srcFile = if (!lastFallback && lastItem is WallpaperItem.CustomFile) lastItem.file else null
        return BakedWallpaper(bmp, finalIdx, playlist.size, resolved.isFallback || lastFallback, caption, srcFile)
    }

    internal fun collectCustomFilesFromDirs(
        dirs: List<File>, verifyHeader: Boolean, perDirCap: Int = MAX_PER_DIR_FILES, totalCap: Int = MAX_CUSTOM_SCAN_FILES
    ): List<File> {
        val out = ArrayList<File>(); val seenDirs = HashSet<Any>(); val seenFiles = HashSet<Any>()
        for (dir in dirs) {
            if (out.size >= totalCap) break
            if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) continue
            val dPath = try { dir.toPath() } catch (_: Exception) { continue }
            val dKey = try { Files.readAttributes(dPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey() } catch (_: Exception) { null }
            val dCanon = try { dir.canonicalPath } catch (_: Exception) { continue }
            if (dCanon in seenDirs || (dKey != null && dKey in seenDirs)) continue
            seenDirs.add(dCanon); if (dKey != null) seenDirs.add(dKey)
            val children = try { dir.listFiles() } catch (t: Throwable) { safeLogWarn(TAG, "listFiles failed for ${dir.path}", t); null } ?: continue
            children.sortBy { it.name.lowercase(Locale.ROOT) }
            var addedInDir = 0
            for (f in children) {
                if (out.size >= totalCap || addedInDir >= perDirCap) break
                if (!WallpaperWeatherHelpers.isSafeRegularFile(f) || !f.canRead() || f.extension.lowercase(Locale.ROOT) !in IMAGE_EXTS) continue
                val fPath = try { f.toPath() } catch (_: Exception) { continue }
                val fAttrs = try { Files.readAttributes(fPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { continue }
                if (!fAttrs.isRegularFile || fAttrs.isSymbolicLink || fAttrs.isOther || fAttrs.size() !in 64L..MAX_CUSTOM_FILE_BYTES) continue
                if (verifyHeader && !hasValidHeaderCached(f)) continue
                val fCanon = try { f.canonicalPath } catch (_: Exception) { continue }
                val fKey = fAttrs.fileKey()
                if (fCanon in seenFiles || (fKey != null && fKey in seenFiles)) continue
                seenFiles.add(fCanon); if (fKey != null) seenFiles.add(fKey)
                out.add(f); addedInDir++
            }
        }
        return out
    }

    private fun buildCustomDirs(extraDir: File?): List<File> = ArrayList<File>(4).apply {
        if (extraDir != null && extraDir.isDirectory) add(extraDir)
        addAll(externalCustomDirs())
    }

    private fun resolvePlaylist(
        ctx: Context, source: WallpaperSource,
        preScannedCustomFiles: List<File>? = null,
        preScannedDailyItems: List<OnlineWallpaperProvider.CachedWallpaper>? = null
    ): ResolvedPlaylist = when (source) {
        WallpaperSource.GRADIENT -> ResolvedPlaylist(listOf(WallpaperItem.Gradient(0), WallpaperItem.Gradient(1), WallpaperItem.Gradient(2)), false)
        WallpaperSource.CUSTOM -> {
            val custom = (preScannedCustomFiles ?: listCustomFiles(ctx)).map { WallpaperItem.CustomFile(it) }
            if (custom.isNotEmpty()) ResolvedPlaylist(custom, false) else ResolvedPlaylist(BUILTIN_RES.map { WallpaperItem.Builtin(it) }, true)
        }
        WallpaperSource.ALL -> ResolvedPlaylist(
            (preScannedCustomFiles ?: listCustomFiles(ctx)).map { WallpaperItem.CustomFile(it) } + BUILTIN_RES.map { WallpaperItem.Builtin(it) },
            false
        )
        WallpaperSource.ONLINE_DAILY -> {
            val daily = (preScannedDailyItems ?: OnlineWallpaperProvider.listCached(ctx)).map { WallpaperItem.CustomFile(it.file, it.caption) }
            if (daily.isNotEmpty()) ResolvedPlaylist(daily, false) else ResolvedPlaylist(BUILTIN_RES.map { WallpaperItem.Builtin(it) }, true)
        }
        WallpaperSource.BUILTIN -> ResolvedPlaylist(BUILTIN_RES.map { WallpaperItem.Builtin(it) }, false)
    }

    private fun bakeItem(ctx: Context, item: WallpaperItem, dimPercent: Int, warmTintArgb: Int, nightActive: Boolean, targetW: Int, targetH: Int): Pair<Bitmap, Boolean> {
        val w = targetW.coerceIn(640, 1920); val h = targetH.coerceIn(360, 1080)
        val out = Bitmap.createBitmap(w, h, if (item is WallpaperItem.Gradient) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565)
        try {
            val canvas = Canvas(out)
            val fellBack = drawWallpaperBase(ctx, canvas, item, w, h)
            applyDimAndNightTint(canvas, item, fellBack, dimPercent, warmTintArgb, nightActive)
            drawWallpaperScrims(canvas, w, h)
            out.setHasAlpha(false)
            return out to fellBack
        } catch (t: Throwable) { out.recycle(); throw t }
    }

    private fun applyDimAndNightTint(canvas: Canvas, item: WallpaperItem, fellBack: Boolean, dimPercent: Int, warmTintArgb: Int, nightActive: Boolean) {
        if (item is WallpaperItem.Gradient || fellBack) {
            if (nightActive) { canvas.drawColor(Color.argb(90, 8, 5, 2)); if (warmTintArgb != 0) canvas.drawColor(warmTintArgb) }
            return
        }
        val dim = dimPercent.coerceIn(0, 82)
        if (dim > 0) canvas.drawColor(Color.argb(dim * 255 / 100, 0, 0, 0))
        if (warmTintArgb != 0) canvas.drawColor(warmTintArgb)
    }

    private fun drawWallpaperBase(ctx: Context, canvas: Canvas, item: WallpaperItem, w: Int, h: Int): Boolean = when (item) {
        is WallpaperItem.Gradient -> { drawGradientPreset(canvas, w, h, item.preset); false }
        is WallpaperItem.Builtin -> drawDecodedOrFallback(canvas, decodeResourceScaled(ctx, item.resId, w, h), w, h)
        is WallpaperItem.CustomFile -> drawDecodedOrFallback(canvas, decodeFileScaled(item.file, w, h), w, h)
    }

    private fun drawDecodedOrFallback(canvas: Canvas, raw: Bitmap?, w: Int, h: Int): Boolean {
        if (raw != null) {
            val drawn = try { drawCenterCrop(canvas, raw, w, h) } finally { raw.recycle() }
            if (drawn) return false
        }
        drawGradientPreset(canvas, w, h, 0)
        return true
    }

    private fun drawWallpaperScrims(canvas: Canvas, w: Int, h: Int) {
        val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        scrimPaint.shader = LinearGradient(0f, 0f, 0f, h * 0.30f, intArrayOf(0x9E000000.toInt(), 0x33000000, 0x00000000), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w.toFloat(), h * 0.30f, scrimPaint)
        scrimPaint.shader = LinearGradient(0f, h * 0.48f, 0f, h.toFloat(), intArrayOf(0x00000000, 0x7A000000, 0xDC000000.toInt()), floatArrayOf(0f, 0.58f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, h * 0.48f, w.toFloat(), h.toFloat(), scrimPaint)
    }

    private fun drawCenterCrop(canvas: Canvas, bmp: Bitmap, w: Int, h: Int): Boolean {
        val src = WallpaperWeatherHelpers.computeCenterCropSrcRect(bmp.width, bmp.height, w, h) ?: return false
        canvas.drawBitmap(bmp, Rect(src[0], src[1], src[2], src[3]), RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        return true
    }

    private fun drawGradientPreset(canvas: Canvas, w: Int, h: Int, preset: Int) {
        val spec = GRADIENT_PRESETS[preset.coerceAtLeast(0) % GRADIENT_PRESETS.size]
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG); val fw = w.toFloat(); val fh = h.toFloat()
        paint.shader = LinearGradient(0f, 0f, fw, fh, spec.linearColors, spec.linearStops, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, fw, fh, paint)
        paint.shader = RadialGradient(fw * spec.radialX, fh * spec.radialY, fw * spec.radialRadius, intArrayOf(spec.radialColor, 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, fw, fh, paint)
    }

    private fun newBitmapOptions(): BitmapFactory.Options = try {
        BitmapFactory.Options()
    } catch (e: RuntimeException) {
        if (e.message != "Stub!") throw e
        val u = Class.forName("sun.misc.Unsafe")
        val inst = u.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        u.getMethod("allocateInstance", Class::class.java).invoke(inst, BitmapFactory.Options::class.java) as BitmapFactory.Options
    }

    private fun decodeResourceScaled(ctx: Context, resId: Int, reqW: Int, reqH: Int): Bitmap? = try {
        val probe = newBitmapOptions().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(ctx.resources, resId, probe)
        if (probe.outWidth <= 0 || probe.outHeight <= 0) null else {
            val sample = WallpaperSource.computeSampleSize(probe.outWidth, probe.outHeight, reqW, reqH)
            if (!isDecodeWithinPixelBudget(probe.outWidth, probe.outHeight, sample)) null else {
                BitmapFactory.decodeResource(ctx.resources, resId, newBitmapOptions().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
            }
        }
    } catch (t: Throwable) { safeLogWarn(TAG, "decodeResourceScaled failed for resId=$resId", t); null }

    private class OwnedFdInputStream(
        private val ownedFd: FileDescriptor,
        private val fdCloser: (FileDescriptor) -> Unit
    ) : FileInputStream(ownedFd) {
        private val fdClosed = AtomicBoolean(false)
        override fun close() {
            try { super.close() } finally {
                if (fdClosed.compareAndSet(false, true)) try { fdCloser(ownedFd) } catch (_: Throwable) {}
            }
        }
    }

    internal fun openPinnedRegularImageStream(file: File): FileInputStream? {
        val path = try { file.toPath() } catch (_: Exception) { return null }
        if (WebRemoteProtocol.isSymlinkPath(path) || Files.isSymbolicLink(path)) return null
        val closer = osFdCloser
        val opened = try {
            osFdOpener(file)
        } catch (e: RuntimeException) { if (e.message == "Stub!") null else return null }
        catch (_: LinkageError) { null }
        catch (_: Throwable) { return null }
        if (opened != null) {
            if (!opened.isRegular || opened.sizeBytes !in 64L..MAX_CUSTOM_FILE_BYTES) {
                try { closer(opened.fd) } catch (_: Throwable) {}; return null
            }
            return try { OwnedFdInputStream(opened.fd, closer) }
            catch (_: Throwable) { try { closer(opened.fd) } catch (_: Throwable) {}; null }
        }
        val attrs = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return null }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() !in 64L..MAX_CUSTOM_FILE_BYTES) return null
        val fis = try { FileInputStream(file) } catch (_: Throwable) { return null }
        return try { if (fis.channel.size() !in 64L..MAX_CUSTOM_FILE_BYTES) { fis.close(); null } else fis }
        catch (_: Throwable) { try { fis.close() } catch (_: Throwable) {}; null }
    }

    internal fun decodePinnedStream(file: File, reqW: Int, reqH: Int, decoder: (FileDescriptor, BitmapFactory.Options) -> Bitmap?): Bitmap? {
        val fis = pinnedStreamOpener(file) ?: return null
        return try {
            fis.use { stream ->
                val head = ByteArray(12); var off = 0; var zeroReads = 0
                while (off < head.size) {
                    val n = stream.read(head, off, head.size - off)
                    if (n < 0) break
                    if (n == 0) { if (++zeroReads > HttpDeadlineSupport.MAX_ZERO_READS) return null; continue }
                    zeroReads = 0; off += n
                }
                if (!WebRemoteProtocol.hasValidImageMagic(head.copyOf(off), file.name)) return null
                stream.channel.position(0L)
                val probe = newBitmapOptions().apply { inJustDecodeBounds = true }
                decoder(stream.fd, probe)
                if (probe.outWidth <= 0 || probe.outHeight <= 0) return null
                val sample = WallpaperSource.computeSampleSize(probe.outWidth, probe.outHeight, reqW, reqH)
                if (!isDecodeWithinPixelBudget(probe.outWidth, probe.outHeight, sample)) return null
                stream.channel.position(0L)
                val opts = newBitmapOptions().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
                decoder(stream.fd, opts)
            }
        } catch (t: Throwable) { safeLogWarn(TAG, "decodeFileScaled failed for ${file.name}", t); null }
    }

    private fun decodeFileScaled(file: File, reqW: Int, reqH: Int): Bitmap? =
        decodePinnedStream(file, reqW, reqH) { fd, opts -> BitmapFactory.decodeFileDescriptor(fd, null, opts) }
}
