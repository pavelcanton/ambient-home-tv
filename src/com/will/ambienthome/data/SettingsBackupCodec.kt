package com.will.ambienthome.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.will.ambienthome.model.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

private val ATOMIC_TMP_SEQ = AtomicLong(0L)
private val ATOMIC_TMP_RNG = SecureRandom()
private val TRUSTED_OS_SYMLINK_ROOTS = setOf("/sdcard", "/mnt/sdcard", "/data/user/0", "/storage/self/primary")

@Volatile internal var isSymlinkPath: (Path) -> Boolean = { Files.isSymbolicLink(it) }
@Volatile internal var atomicWriteForce: (FileChannel) -> Unit = { it.force(true) }

private fun isSymlinkOrJunction(p: Path): Boolean {
    if (isSymlinkPath(p) || WebRemoteProtocol.isSymlinkPath(p)) return true
    return try {
        val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        a.isSymbolicLink || (a.isDirectory && a.isOther)
    } catch (_: Exception) { false }
}

private fun walkSymlinksToStop(startDir: Path, stopRoot: Path): Boolean {
    var cur: Path? = startDir
    while (cur != null) {
        if (isSymlinkOrJunction(cur)) return true
        if (cur == stopRoot) return false
        cur = cur.parent
    }
    return true
}

private fun hasDotDotSegment(p: Path): Boolean { for (i in 0 until p.nameCount) if (p.getName(i).toString() == "..") return true; return false }

private fun hasSymlinkDirectoryAncestor(dir: Path, trustedRoot: Path? = null): Boolean {
    if (hasDotDotSegment(dir)) return true
    val normDir = dir.toAbsolutePath().normalize()
    if (trustedRoot != null) {
        if (hasDotDotSegment(trustedRoot)) return true
        val normRoot = trustedRoot.toAbsolutePath().normalize()
        if (normDir.startsWith(normRoot)) return walkSymlinksToStop(normDir, normRoot)
        val realRoot = try { normRoot.toRealPath() } catch (_: Exception) { null }
        return realRoot == null || !normDir.startsWith(realRoot) || walkSymlinksToStop(normDir, realRoot)
    }
    if (isSymlinkOrJunction(dir)) return true
    var cur: Path? = normDir
    while (cur != null) {
        if (cur.toString().replace('\\', '/') in TRUSTED_OS_SYMLINK_ROOTS) return false
        if (isSymlinkOrJunction(cur)) return true
        cur = cur.parent
    }
    return false
}

internal fun safeLogWarn(tag: String, msg: String, t: Throwable? = null) {
    try { if (t != null) Log.w(tag, msg, t) else Log.w(tag, msg) } catch (_: Throwable) {}
}

internal fun safeLogInfo(tag: String, msg: String) { try { Log.i(tag, msg) } catch (_: Throwable) {} }

internal fun atomicMoveReplace(tmp: File, target: File) {
    val src = tmp.toPath(); val dst = target.toPath()
    var lastErr: Throwable? = null
    for (attempt in 0 until 16) {
        try {
            try { Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: UnsupportedOperationException) { Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING) }
            return
        } catch (e: FileSystemException) {
            lastErr = e
            if (target.isDirectory || attempt == 15) throw e
            try { Thread.sleep(3L * (attempt + 1)) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw e }
        }
    }
    if (lastErr != null) throw lastErr
}

internal fun atomicWriteUtf8(target: File, content: String) = atomicWriteUtf8(target, content, null)

internal fun atomicWriteUtf8(target: File, content: String, trustedRoot: Path?) {
    val rawPath = target.toPath()
    if (hasDotDotSegment(rawPath)) throw FileSystemException(target.path, null, "Target escapes parent directory")
    if (isSymlinkOrJunction(rawPath)) throw FileSystemException(target.path, null, "Refusing to overwrite symlink")
    val absPath = rawPath.toAbsolutePath()
    val rawParentPath = absPath.parent ?: throw FileSystemException(target.path, null, "Target escapes parent directory")
    val targetName = absPath.fileName?.toString() ?: throw FileSystemException(target.path, null, "Target escapes parent directory")
    if (targetName == "." || targetName == "..") throw FileSystemException(target.path, null, "Target escapes parent directory")
    if (hasSymlinkDirectoryAncestor(rawParentPath, trustedRoot)) {
        throw FileSystemException(rawParentPath.toString(), null, "Refusing to write inside symlink directory")
    }
    val parentFile = rawParentPath.toFile()
    if (!parentFile.exists()) parentFile.mkdirs()
    val parentCanon = parentFile.canonicalFile
    val normalized = File(parentCanon, targetName).toPath().normalize()
    if (normalized.parent != parentCanon.toPath() || isSymlinkOrJunction(normalized)) {
        throw FileSystemException(target.path, null, "Target escapes parent directory")
    }
    if (trustedRoot != null) {
        val rootCanon = try { trustedRoot.toFile().canonicalFile.toPath() } catch (_: Exception) { trustedRoot.toAbsolutePath().normalize() }
        if (!normalized.startsWith(rootCanon)) throw FileSystemException(target.path, null, "Target escapes trusted root")
    }
    val safeTarget = normalized.toFile()
    val bytes = content.toByteArray(Charsets.UTF_8)
    val tmpParent = safeTarget.parentFile ?: safeTarget.toPath().toAbsolutePath().parent?.toFile()
    var lastExists: FileAlreadyExistsException? = null
    for (attempt in 0 until 4) {
        val nonce = java.lang.Long.toUnsignedString(ATOMIC_TMP_RNG.nextLong(), 16)
        val tmp = File(tmpParent, ".${safeTarget.name}.${ATOMIC_TMP_SEQ.incrementAndGet()}.$nonce.tmp")
        val tmpPath = tmp.toPath()
        if (isSymlinkOrJunction(tmpPath)) throw FileSystemException(tmp.path, null, "Refusing to write temp symlink")
        var created = false; var moved = false
        try {
            FileChannel.open(tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                created = true
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                atomicWriteForce(ch)
            }
            atomicMoveReplace(tmp, safeTarget)
            moved = true
            return
        } catch (e: FileAlreadyExistsException) {
            lastExists = e
        } finally {
            if (created && !moved) try { Files.deleteIfExists(tmpPath) } catch (_: Throwable) {}
        }
    }
    throw lastExists ?: FileSystemException(safeTarget.path, null, "Failed to allocate exclusive temp file")
}

/**
 * Человекочитаемый JSON экспорт, импорт и атомарный откат настроек Ambient Home 3.2.1.
 * Чистый JSON-кодек вынесен в BackupSchemaCodec (model/); здесь — durable I/O, MediaStore и блокировки.
 */
object SettingsBackupCodec {

    private const val TAG = "AmbientHome"
    internal const val BACKUP_FILENAME = "ambient_home_backup.json"
    private const val UNDO_FILENAME = "pre_import_undo.json"
    private const val MIN_BACKUP_BYTES = 10
    internal const val MAX_BACKUP_BYTES = 262_144
    private const val MSG_FUTURE_SCHEMA = "Бэкап создан в более новой версии приложения"
    private const val MEDIASTORE_DL_SEL = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?)"
    private val BACKUP_IO_LOCK = Any()

    enum class ImportStatus { APPLIED, NO_OP, INVALID_JSON, UNSUPPORTED_FUTURE_SCHEMA, UNDO_WRITE_FAILED }

    data class ImportApplyResult(val status: ImportStatus, val beforeState: LauncherState? = null, val afterState: LauncherState? = null, val warnings: List<String> = emptyList())

    data class BackupResult(
        val success: Boolean, val message: String, val state: LauncherState? = null, val sourceFile: File? = null,
        val mirrored: Boolean = false, val rawJson: String? = null, val notFound: Boolean = false,
        val unsupportedFutureSchema: Boolean = false, val previousState: LauncherState? = null
    )

    internal fun <T> withBackupIoLock(block: () -> T): T = synchronized(BACKUP_IO_LOCK, block)

    fun encode(state: LauncherState): String = BackupSchemaCodec.encode(state)

    internal fun isUnsupportedFutureSchema(json: String): Boolean =
        MiniJson.parseObject(json)?.let { BackupSchemaCodec.isUnsupportedFutureSchemaRoot(it) } ?: false

    fun decode(json: String, fallback: LauncherState = LauncherState()): LauncherState? =
        MiniJson.parseObject(json)?.let { BackupSchemaCodec.decodeParsed(it, fallback) }

    internal fun collectImportWarnings(json: String): List<String> =
        MiniJson.parseObject(json)?.let { BackupSchemaCodec.collectImportWarningsParsed(it) } ?: emptyList()

    fun mergeRestoredState(restored: LauncherState, cur: LauncherState): LauncherState =
        BackupSchemaCodec.mergeRestoredState(restored, cur)

    internal fun shouldUseMediaStoreDownloads(sdkInt: Int): Boolean = sdkInt >= 29

    fun exportToOutputStream(out: OutputStream, state: LauncherState): Boolean = try {
        out.write(encode(state).toByteArray(Charsets.UTF_8))
        out.flush()
        if (out is FileOutputStream) try { out.fd.sync() } catch (_: Throwable) {}
        true
    } catch (t: Throwable) { safeLogWarn(TAG, "exportToOutputStream failed", t); false }

    fun importFromInputStream(input: InputStream, current: LauncherState, sourceLabel: String = "SAF"): BackupResult {
        return try {
            val raw = readBoundedStrictUtf8Stream(input, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES)
                ?: return BackupResult(false, "Некорректный JSON бэкапа")
            val root = MiniJson.parseObject(raw) ?: return BackupResult(false, "Некорректный JSON бэкапа")
            if (BackupSchemaCodec.isUnsupportedFutureSchemaRoot(root)) {
                return BackupResult(false, MSG_FUTURE_SCHEMA, rawJson = raw, unsupportedFutureSchema = true)
            }
            val decoded = BackupSchemaCodec.decodeParsed(root, current) ?: return BackupResult(false, "Некорректный JSON бэкапа")
            BackupResult(true, "Импортировано из $sourceLabel", decoded, sourceFile = null, rawJson = raw)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "importFromInputStream failed", t)
            BackupResult(false, "Ошибка чтения бэкапа")
        }
    }

    fun exportToDisk(ctx: Context, state: LauncherState): BackupResult = synchronized(BACKUP_IO_LOCK) {
        val primary = primaryFile(ctx) ?: return@synchronized BackupResult(false, "Внешнее хранилище недоступно")
        val primaryRoot = primary.parentFile?.toPath()
        if (shouldUseMediaStoreDownloads(Build.VERSION.SDK_INT)) {
            val base = exportToFiles(primary, null, state, primaryRoot, null)
            if (!base.success) return@synchronized base
            val mirrored = tryMirrorToMediaStoreDownloads(ctx, state)
            val note = if (mirrored) " + Download/$BACKUP_FILENAME" else ""
            return@synchronized BackupResult(true, "Сохранено: ${primary.name}$note", state, mirrored = mirrored)
        }
        val downloadDir = legacyDownloadDir()
        val mirror = if (downloadDir != null && downloadDir.isDirectory && downloadDir.canWrite()) File(downloadDir, BACKUP_FILENAME) else null
        exportToFiles(primary, mirror, state, primaryRoot, downloadDir?.toPath())
    }

    internal fun exportToFiles(primary: File, mirror: File?, state: LauncherState, primaryRoot: Path? = null, mirrorRoot: Path? = null): BackupResult =
        synchronized(BACKUP_IO_LOCK) {
            val json = encode(state)
            try {
                atomicWriteUtf8(primary, json, primaryRoot)
                val mirrored = mirror != null && tryMirrorToFile(mirror, json, mirrorRoot)
                val note = if (mirrored) " + Download/$BACKUP_FILENAME" else ""
                BackupResult(true, "Сохранено: ${primary.name}$note", state, mirrored = mirrored)
            } catch (t: Throwable) { safeLogWarn(TAG, "exportToDisk failed", t); BackupResult(false, "Ошибка записи бэкапа") }
        }

    fun importFromDisk(ctx: Context, current: LauncherState): BackupResult = synchronized(BACKUP_IO_LOCK) {
        val primary = primaryFile(ctx); val primaryRoot = primary?.parentFile?.toPath()
        if (shouldUseMediaStoreDownloads(Build.VERSION.SDK_INT)) {
            val primaryRes = if (primary != null) importFromFiles(listOf(primary), current, if (primaryRoot != null) mapOf(primary to primaryRoot) else emptyMap())
                else BackupResult(false, "Файл $BACKUP_FILENAME не найден", notFound = true)
            return@synchronized selectNewestImportResult(primaryRes, primary?.lastModified() ?: 0L, tryImportFromMediaStoreDownloads(ctx, current))
        }
        val downloadDir = legacyDownloadDir(); val dlFile = downloadDir?.let { File(it, BACKUP_FILENAME) }
        val roots = LinkedHashMap<File, Path>(2)
        if (primary != null && primaryRoot != null) roots[primary] = primaryRoot
        if (dlFile != null) roots[dlFile] = downloadDir.toPath()
        importFromFiles(listOfNotNull(primary, dlFile), current, roots)
    }

    internal fun selectNewestImportResult(primaryRes: BackupResult, primaryModMs: Long, msRes: Pair<Long, BackupResult>?): BackupResult {
        if (msRes != null && msRes.second.unsupportedFutureSchema && (!primaryRes.success || msRes.first >= primaryModMs)) return msRes.second
        if (primaryRes.unsupportedFutureSchema && (msRes == null || !msRes.second.success || primaryModMs >= msRes.first)) return primaryRes
        return when {
            primaryRes.success && msRes != null && msRes.second.success && msRes.first > primaryModMs -> msRes.second
            primaryRes.success -> primaryRes
            msRes != null && msRes.second.success -> msRes.second
            primaryRes.notFound && msRes != null && !msRes.second.notFound -> msRes.second
            !primaryRes.notFound && msRes != null && !msRes.second.notFound && msRes.first > primaryModMs -> msRes.second
            else -> primaryRes
        }
    }

    internal fun mirrorToMediaStoreWithOps(
        state: LauncherState, queryIds: () -> List<Long>, insertPending: (Map<String, Any>) -> Long?,
        openOut: (Long) -> OutputStream?, publishPending: (Long) -> Boolean, renameToFinal: (Long) -> Boolean, deleteId: (Long) -> Boolean
    ): Boolean = mirrorToMediaStoreCore(state, queryIds, insertPending, openOut, publishPending, renameToFinal, deleteId, null)

    private fun mirrorToMediaStoreCore(
        state: LauncherState, queryIds: () -> List<Long>, insertPending: (Map<String, Any>) -> Long?, openOut: (Long) -> OutputStream?,
        publishPending: (Long) -> Boolean, renameToFinal: (Long) -> Boolean, deleteId: (Long) -> Boolean, queryDisplayName: ((Long) -> String?)?
    ): Boolean {
        val oldIds = try { queryIds() } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore queryIds failed", t); return false }
        val newId = try {
            insertPending(mapOf("displayName" to BACKUP_FILENAME, "mimeType" to "application/json", "relativePath" to "Download", "isPending" to 1))
        } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore insert failed", t); null } ?: return false
        val wrote = try { openOut(newId)?.use { exportToOutputStream(it, state) } ?: false } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore write failed", t); false }
        if (!wrote || !(try { publishPending(newId) } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore publish failed", t); false })) {
            try { deleteId(newId) } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore orphan delete failed", t) }; return false
        }
        var allDeleted = true
        for (old in oldIds) if (old != newId) {
            if (!(try { deleteId(old) } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore delete old $old failed", t); false })) allDeleted = false
        }
        if (!allDeleted) return false
        if (oldIds.isNotEmpty() && !(try { renameToFinal(newId) } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore rename failed", t); false })) return false
        if (queryDisplayName != null) {
            val finalName = try { queryDisplayName(newId) } catch (t: Throwable) { safeLogWarn(TAG, "MediaStore name check failed", t); null }
            if (finalName != BACKUP_FILENAME) return false
        }
        return true
    }

    internal fun importFromMediaStoreWithOps(current: LauncherState, rows: List<Pair<Long, Long>>, openIn: (Long) -> InputStream?): Pair<Long, BackupResult>? {
        if (rows.isEmpty()) return null
        var firstErrModMs = Long.MIN_VALUE; var hadIoError = false
        for ((id, modMs) in rows) {
            if (firstErrModMs == Long.MIN_VALUE) firstErrModMs = modMs
            try {
                val stream = openIn(id); if (stream == null) { hadIoError = true; continue }
                val res = stream.use { importFromInputStream(it, current, "Download/$BACKUP_FILENAME") }
                if (res.unsupportedFutureSchema || res.success) return modMs to res
                if (res.message == "Ошибка чтения бэкапа") hadIoError = true
            } catch (t: Throwable) { hadIoError = true; safeLogWarn(TAG, "MediaStore backup row $id read failed", t) }
        }
        return firstErrModMs to BackupResult(false, if (hadIoError) "Ошибка чтения бэкапа" else "Некорректный JSON бэкапа")
    }

    private fun mediaStoreDlArgs(): Array<String> = arrayOf(BACKUP_FILENAME, "${Environment.DIRECTORY_DOWNLOADS}/", Environment.DIRECTORY_DOWNLOADS)

    private fun tryMirrorToMediaStoreDownloads(ctx: Context, state: LauncherState): Boolean = try {
        val cr = ctx.contentResolver; val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI; val args = mediaStoreDlArgs()
        mirrorToMediaStoreCore(
            state,
            queryIds = { val ids = ArrayList<Long>(); cr.query(col, arrayOf(MediaStore.MediaColumns._ID), MEDIASTORE_DL_SEL, args, null)?.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }; ids },
            insertPending = { meta ->
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, meta["displayName"] as String); put(MediaStore.MediaColumns.MIME_TYPE, meta["mimeType"] as String)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                cr.insert(col, cv)?.let { ContentUris.parseId(it) }
            },
            openOut = { id -> cr.openOutputStream(ContentUris.withAppendedId(col, id), "w") },
            publishPending = { id -> cr.update(ContentUris.withAppendedId(col, id), ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) > 0 },
            renameToFinal = { id -> cr.update(ContentUris.withAppendedId(col, id), ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILENAME) }, null, null) > 0 },
            deleteId = { id -> cr.delete(ContentUris.withAppendedId(col, id), null, null) > 0 },
            queryDisplayName = { id -> cr.query(ContentUris.withAppendedId(col, id), arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }
        )
    } catch (t: Throwable) { safeLogWarn(TAG, "tryMirrorToMediaStoreDownloads failed", t); false }

    private fun tryImportFromMediaStoreDownloads(ctx: Context, current: LauncherState): Pair<Long, BackupResult>? = try {
        val cr = ctx.contentResolver; val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val rows = ArrayList<Pair<Long, Long>>()
        cr.query(col, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_MODIFIED), MEDIASTORE_DL_SEL, mediaStoreDlArgs(), "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
            while (c.moveToNext()) rows.add(c.getLong(0) to (c.getLong(1) * 1000L))
        }
        importFromMediaStoreWithOps(current, rows) { id -> cr.openInputStream(ContentUris.withAppendedId(col, id)) }
    } catch (t: Throwable) { safeLogWarn(TAG, "tryImportFromMediaStoreDownloads failed", t); null }

    internal fun importFromFiles(candidates: List<File>, current: LauncherState, trustedRoots: Map<File, Path> = emptyMap()): BackupResult = synchronized(BACKUP_IO_LOCK) {
        val readable = candidates.filter { isSafeRegularBackupFile(it, trustedRoots[it]) }
        if (readable.isEmpty()) return@synchronized BackupResult(false, "Файл $BACKUP_FILENAME не найден", notFound = true)
        var hadIoError = false
        for (source in readable.sortedByDescending { it.lastModified() }) {
            try {
                val raw = readBoundedStrictUtf8(source, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES, trustedRoots[source]) ?: continue
                val root = MiniJson.parseObject(raw) ?: continue
                if (BackupSchemaCodec.isUnsupportedFutureSchemaRoot(root)) return@synchronized BackupResult(false, MSG_FUTURE_SCHEMA, sourceFile = source, rawJson = raw, unsupportedFutureSchema = true)
                val decoded = BackupSchemaCodec.decodeParsed(root, current) ?: continue
                return@synchronized BackupResult(true, "Импортировано из ${formatSourceLabel(source)}", decoded, source, rawJson = raw)
            } catch (t: Throwable) { hadIoError = true; safeLogWarn(TAG, "importFromDisk failed for ${source.name}", t) }
        }
        BackupResult(false, if (hadIoError) "Ошибка чтения бэкапа" else "Некорректный JSON бэкапа")
    }

    fun savePreImportUndo(ctx: Context, current: LauncherState): Boolean = synchronized(BACKUP_IO_LOCK) {
        val (target, root) = resolveUndoFileLocked(ctx, migrateLegacy = false) ?: return@synchronized false
        val saved = savePreImportUndoToFile(target, current, root)
        if (saved) deleteLegacyExternalUndoLocked(ctx, root)
        saved
    }

    fun hasPreImportUndo(ctx: Context): Boolean = synchronized(BACKUP_IO_LOCK) {
        val (target, root) = resolveUndoFileLocked(ctx, migrateLegacy = true) ?: return@synchronized false
        hasPreImportUndoFile(target, root)
    }

    internal fun inspectPreImportUndo(ctx: Context, current: LauncherState): Pair<Boolean, WebRemoteConfig?> = synchronized(BACKUP_IO_LOCK) {
        val (target, root) = resolveUndoFileLocked(ctx, migrateLegacy = true) ?: return@synchronized (false to null)
        if (!hasPreImportUndoFile(target, root)) return@synchronized (false to null)
        val wr = try {
            val raw = readBoundedStrictUtf8(target, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES, root)
            val parsed = raw?.let { MiniJson.parseObject(it) }
            if (parsed != null && !BackupSchemaCodec.isUnsupportedFutureSchemaRoot(parsed)) {
                BackupSchemaCodec.decodeParsed(parsed, current)?.features?.webRemote?.copy(pin = "")
            } else null
        } catch (_: Throwable) { null }
        true to wr
    }

    internal fun hasPreImportUndoFile(file: File): Boolean = hasPreImportUndoFile(file, null)

    internal fun hasPreImportUndoFile(file: File, trustedRoot: Path?): Boolean = try {
        isSafeRegularBackupFile(file, trustedRoot) &&
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).size() in MIN_BACKUP_BYTES.toLong()..MAX_BACKUP_BYTES.toLong()
    } catch (_: Exception) { false }

    fun restorePreImportUndo(ctx: Context, store: LauncherStore): BackupResult = synchronized(BACKUP_IO_LOCK) {
        val (target, root) = resolveUndoFileLocked(ctx, migrateLegacy = true)
            ?: return@synchronized BackupResult(false, "Откат недоступен", notFound = true)
        restorePreImportUndoFromFileLocked(target, store, root).also { if (it.success) deleteLegacyExternalUndoLocked(ctx, root) }
    }

    internal fun restorePreImportUndoFromFile(file: File, store: LauncherStore): BackupResult =
        synchronized(BACKUP_IO_LOCK) { restorePreImportUndoFromFileLocked(file, store, null) }

    private fun restorePreImportUndoFromFileLocked(file: File, store: LauncherStore, trustedRoot: Path?): BackupResult {
        if (!hasPreImportUndoFile(file, trustedRoot)) return BackupResult(false, "Откат недоступен", notFound = true)
        return try {
            val raw = readBoundedStrictUtf8(file, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES, trustedRoot) ?: return BackupResult(false, "Некорректный JSON отката")
            val parsedRoot = MiniJson.parseObject(raw) ?: return BackupResult(false, "Некорректный JSON отката")
            if (BackupSchemaCodec.isUnsupportedFutureSchemaRoot(parsedRoot)) {
                return BackupResult(false, MSG_FUTURE_SCHEMA, sourceFile = file, rawJson = raw, unsupportedFutureSchema = true)
            }
            if (BackupSchemaCodec.decodeParsed(parsedRoot, LauncherState()) == null) return BackupResult(false, "Некорректный JSON отката")
            var decodeOk = false
            val (committed, before, applied) = store.replaceStateCommit { cur ->
                val fresh = BackupSchemaCodec.decodeParsed(parsedRoot, cur) ?: return@replaceStateCommit null
                decodeOk = true; BackupSchemaCodec.mergeRestoredState(fresh, cur)
            }
            if (!decodeOk) return BackupResult(false, "Некорректный JSON отката")
            if (!committed) return BackupResult(false, "Ошибка записи отката")
            try { if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file.toPath()) }
            catch (t: Throwable) { safeLogWarn(TAG, "consume pre_import_undo failed", t) }
            BackupResult(true, "Настройки откачены", applied, file, rawJson = raw, previousState = before)
        } catch (e: Exception) {
            safeLogWarn(TAG, "restorePreImportUndo failed", e)
            BackupResult(false, "Ошибка чтения отката")
        }
    }

    private fun resolveUndoFileLocked(ctx: Context, migrateLegacy: Boolean): Pair<File, Path>? {
        val privDir = try { ctx.filesDir } catch (_: Throwable) { null } ?: return null
        val privRoot = privDir.toPath(); val target = File(privDir, UNDO_FILENAME)
        if (migrateLegacy) migrateLegacyExternalUndoLocked(ctx, target, privRoot)
        return target to privRoot
    }

    private fun resolveLegacyUndoPath(ctx: Context, privateRoot: Path): Pair<File, Path>? {
        val extDir = try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null } ?: return null
        val extRoot = extDir.toPath()
        if (extRoot.toAbsolutePath().normalize() == privateRoot.toAbsolutePath().normalize()) return null
        val legacy = File(extDir, UNDO_FILENAME)
        return if (Files.exists(legacy.toPath(), LinkOption.NOFOLLOW_LINKS)) (legacy to extRoot) else null
    }

    private fun deleteLegacyExternalUndoLocked(ctx: Context, privateRoot: Path) {
        val (legacy, _) = resolveLegacyUndoPath(ctx, privateRoot) ?: return
        val lp = legacy.toPath()
        try { if (Files.isRegularFile(lp, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(lp)) Files.deleteIfExists(lp) }
        catch (t: Throwable) { safeLogWarn(TAG, "legacy undo delete failed", t) }
    }

    private fun migrateLegacyExternalUndoLocked(ctx: Context, privateTarget: File, privateRoot: Path) {
        val (legacy, extRoot) = resolveLegacyUndoPath(ctx, privateRoot) ?: return
        if (Files.exists(privateTarget.toPath(), LinkOption.NOFOLLOW_LINKS) || !isSafeRegularBackupFile(legacy, extRoot)) return
        val raw = try { readBoundedStrictUtf8(legacy, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES, extRoot) }
        catch (t: Throwable) { safeLogWarn(TAG, "legacy undo read failed", t); return }
        val parsed = raw?.let { MiniJson.parseObject(it) }
        if (parsed != null && BackupSchemaCodec.isUnsupportedFutureSchemaRoot(parsed)) return
        if (raw == null || parsed == null || BackupSchemaCodec.decodeParsed(parsed, LauncherState()) == null) {
            deleteLegacyExternalUndoLocked(ctx, privateRoot); return
        }
        try {
            atomicWriteUtf8(privateTarget, raw, privateRoot)
            deleteLegacyExternalUndoLocked(ctx, privateRoot)
        } catch (t: Throwable) { safeLogWarn(TAG, "legacy external undo migration failed", t) }
    }

    internal fun isSafeRegularBackupFile(file: File, trustedRoot: Path? = null): Boolean = try {
        val p = file.toPath(); val parent = p.toAbsolutePath().parent
        val baseOk = !hasDotDotSegment(p) && !isSymlinkOrJunction(p) && parent != null &&
            !hasSymlinkDirectoryAncestor(parent, trustedRoot) &&
            Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && file.canRead()
        if (!baseOk) false
        else if (trustedRoot == null) true
        else {
            val rootCanon = trustedRoot.toFile().canonicalFile.toPath()
            file.canonicalFile.toPath().startsWith(rootCanon)
        }
    } catch (_: Exception) { false }

    internal fun savePreImportUndoToFile(target: File, current: LauncherState, trustedRoot: Path? = null): Boolean = try {
        atomicWriteUtf8(target, encode(current), trustedRoot); true
    } catch (t: Throwable) { safeLogWarn(TAG, "savePreImportUndo failed", t); false }

    fun formatBackupSummary(state: LauncherState): String {
        val mode = if (state.appearance.homeMode == HomeMode.DOCK) "Док" else "Сетка"
        val weather = state.features.weather.cityName.ifEmpty { "выкл" }
        return "Экран: $mode · Обои: ${state.appearance.wallpaperSource.label}\nПогода: $weather · Избранных: ${state.layout.pinnedPackages.size} · Скрытых: ${state.layout.hiddenPackages.size}"
    }

    fun applyImportedState(store: LauncherStore, restored: LauncherState, undoFile: File? = null): LauncherState =
        applyImportedStateDetailed(store, restored, undoFile).afterState ?: store.readState()

    fun applyImportedStateDetailed(store: LauncherStore, restored: LauncherState, undoFile: File? = null): ImportApplyResult =
        synchronized(BACKUP_IO_LOCK) { applyCandidateLocked(store, emptyList(), undoFile, null) { restored } }

    fun applyImportedJson(store: LauncherStore, rawJson: String, undoFile: File? = null): LauncherState? {
        val res = applyImportedJsonDetailed(store, rawJson, undoFile)
        return if (res.status == ImportStatus.APPLIED || res.status == ImportStatus.NO_OP) res.afterState else null
    }

    fun applyImportedJsonDetailed(store: LauncherStore, rawJson: String, undoFile: File? = null): ImportApplyResult {
        val (parsedRoot, errStatus, warnings) = parseAndValidateOnce(rawJson)
        if (parsedRoot == null) return ImportApplyResult(errStatus)
        return synchronized(BACKUP_IO_LOCK) {
            applyCandidateLocked(store, warnings, undoFile, null) { cur -> BackupSchemaCodec.decodeParsed(parsedRoot, cur) }
        }
    }

    fun applyImportedJsonWithContext(ctx: Context, store: LauncherStore, rawJson: String): ImportApplyResult {
        val (parsedRoot, errStatus, warnings) = parseAndValidateOnce(rawJson)
        if (parsedRoot == null) return ImportApplyResult(errStatus)
        return synchronized(BACKUP_IO_LOCK) {
            val resolved = resolveUndoFileLocked(ctx, migrateLegacy = false) ?: return@synchronized ImportApplyResult(ImportStatus.UNDO_WRITE_FAILED)
            val res = applyCandidateLocked(store, warnings, resolved.first, resolved.second) { cur -> BackupSchemaCodec.decodeParsed(parsedRoot, cur) }
            if (res.status == ImportStatus.APPLIED) deleteLegacyExternalUndoLocked(ctx, resolved.second)
            res
        }
    }

    private fun parseAndValidateOnce(rawJson: String): Triple<Map<String, Any?>?, ImportStatus, List<String>> {
        val root = MiniJson.parseObject(rawJson) ?: return Triple(null, ImportStatus.INVALID_JSON, emptyList())
        if (BackupSchemaCodec.isUnsupportedFutureSchemaRoot(root)) return Triple(null, ImportStatus.UNSUPPORTED_FUTURE_SCHEMA, emptyList())
        if (BackupSchemaCodec.decodeParsed(root, LauncherState()) == null) return Triple(null, ImportStatus.INVALID_JSON, emptyList())
        return Triple(root, ImportStatus.APPLIED, BackupSchemaCodec.collectImportWarningsParsed(root))
    }

    private fun applyCandidateLocked(store: LauncherStore, warnings: List<String>, undoFile: File?, undoRoot: Path?, resolveTarget: (LauncherState) -> LauncherState?): ImportApplyResult {
        val (code, before, after) = store.replaceStateIfChanged(
            resolveCandidate = { cur -> resolveTarget(cur)?.let { BackupSchemaCodec.mergeRestoredState(it, cur) } },
            beforeCommit = { cur -> undoFile == null || savePreImportUndoToFile(undoFile, cur, undoRoot) },
            syncCommit = true
        )
        return when (code) {
            1 -> ImportApplyResult(ImportStatus.APPLIED, before, after, warnings)
            0 -> ImportApplyResult(ImportStatus.NO_OP, before, after, warnings)
            -2 -> ImportApplyResult(ImportStatus.UNDO_WRITE_FAILED, before, before)
            else -> ImportApplyResult(ImportStatus.INVALID_JSON, before, before)
        }
    }

    private fun primaryFile(ctx: Context): File? = ctx.getExternalFilesDir(null)?.let { File(it, BACKUP_FILENAME) }

    @Suppress("DEPRECATION")
    private fun legacyDownloadDir(): File? = try { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) } catch (_: Throwable) { null }

    private fun tryMirrorToFile(mirror: File, json: String, mirrorRoot: Path?): Boolean = try {
        val dir = mirror.parentFile
        if (dir == null || !dir.isDirectory || !dir.canWrite()) false else { atomicWriteUtf8(mirror, json, mirrorRoot); true }
    } catch (_: Throwable) { false }

    private fun formatSourceLabel(source: File): String =
        source.parentFile?.name.orEmpty().let { p -> if (p.isNotEmpty()) "$p/${source.name}" else source.name }

    private fun readBoundedStrictUtf8(file: File, minBytes: Int, maxBytes: Int, trustedRoot: Path? = null): String? {
        val path = file.toPath()
        if (!isSafeRegularBackupFile(file, trustedRoot)) return null
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isSymbolicLink) return null
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { readBoundedStrictUtf8Stream(it, minBytes, maxBytes) }
    }

    private fun readBoundedStrictUtf8Stream(stream: InputStream, minBytes: Int, maxBytes: Int): String? =
        HttpDeadlineSupport.readBoundedStrictUtf8Stream(stream, minBytes, maxBytes)
}
