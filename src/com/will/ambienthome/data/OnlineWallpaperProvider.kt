package com.will.ambienthome.data

import android.content.Context
import com.will.ambienthome.model.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

/** Поставщик «Фото дня» (Bing RU HPImageArchive + резервный Wikimedia Commons POTD; кэш <= 3 JPEG в cacheDir/wp_daily/). */
object OnlineWallpaperProvider {
    private const val TAG = "AmbientHome"; private const val MAX_CACHED_IMAGES = 3
    internal const val REFRESH_INTERVAL_MS = 12L * 3600L * 1000L; internal const val FAILURE_BACKOFF_MS = 15L * 60L * 1000L
    internal const val MAX_HTTP_JSON_BYTES = 262_144; private const val CONNECT_TIMEOUT_MS = 6000; private const val READ_TIMEOUT_MS = 8000
    internal const val JSON_TOTAL_TIMEOUT_MS = 12_000L; private const val IMAGE_TOTAL_TIMEOUT_MS = 25_000L; private const val BATCH_BUDGET_MS = 25_000L
    private const val MAX_CONSECUTIVE_FAILURES = 2; private const val MAX_DOWNLOAD_ATTEMPTS = 4; private const val MAX_PARSED_METAS = 32
    private const val MAX_ZERO_READS = HttpDeadlineSupport.MAX_ZERO_READS
    private const val MIN_VALID_JPEG_BYTES = 8_000L; private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    internal const val USER_AGENT = "AmbientHome/$APP_VERSION (https://github.com/pavelcanton/ambient-home-tv; AndroidTV)"
    private val ALLOWED_IMAGE_HOSTS = setOf("www.bing.com", "th.bing.com", "bing.com", "upload.wikimedia.org", "thumb.wikimedia.org")
    private val ALLOWED_API_HOSTS = setOf("www.bing.com", "commons.wikimedia.org")
    private const val BING_API = "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=7&mkt=ru-RU"
    internal const val WIKI_API =
        "https://commons.wikimedia.org/w/api.php?action=query&generator=images&titles=Template:Potd&gimlimit=4&prop=imageinfo&iiprop=url%7Cextmetadata%7Cdescriptionurl&iiextmetadatafilter=Artist%7CLicenseShortName%7CLicenseUrl%7CCredit%7CAttribution&iiurlwidth=1920&format=json"

    class CachedWallpaper(val file: File, val caption: String)
    class WallpaperAttribution(
        val title: String, val author: String, val licenseShortName: String, val licenseUrl: String, val sourceUrl: String,
        val modifications: String = "Cropped to 16:9 and dimmed for TV ambient display"
    ) {
        fun formatFullNotice(): String = buildString {
            if (title.isNotEmpty()) append(title)
            if (author.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                if (!author.startsWith("©") && !WallpaperWeatherHelpers.isPublicDomainLicense(licenseShortName)) append("© ")
                append(author)
            }
            if (licenseShortName.isNotEmpty()) { if (isNotEmpty()) append(" · "); append(licenseShortName) }
            if (licenseUrl.isNotEmpty()) { if (isNotEmpty()) append(" ("); append(licenseUrl); append(')') }
            if (sourceUrl.isNotEmpty()) { if (isNotEmpty()) append(" · Source: "); append(sourceUrl) }
            if (modifications.isNotEmpty()) { if (isNotEmpty()) append(" · Modified: "); append(modifications) }
        }
    }
    internal class DailyScanSnapshot(val items: List<CachedWallpaper>, val signature: String)
    internal enum class RefreshOutcome { UPDATED, UP_TO_DATE, SKIPPED_THROTTLED, FAILED, CANCELLED }
    private class SnapFile(val file: File, val len: Long, val mtime: Long)
    private class ThrottleState(val hasLastSuccess: Boolean = false, val lastSuccessElapsedMs: Long = 0L, val hasLastFailure: Boolean = false, val lastFailureElapsedMs: Long = 0L)
    private class DownloadBatch(val attempted: Int, val downloaded: Int, val readyCount: Int, val captionUpdates: Map<String, String>, val attributionUpdates: Map<String, WallpaperAttribution> = emptyMap())
    private val refreshLock = ReentrantLock(); private val cacheIoLock = Any(); private val tmpRng = SecureRandom()
    @Volatile private var throttle = ThrottleState()
    @Volatile internal var elapsedClockMs: () -> Long = { safeElapsedMs() }

    fun listCached(ctx: Context): List<CachedWallpaper> = scanDailySnapshot(ctx).items
    internal fun listCachedInDir(dir: File): List<CachedWallpaper> = scanDailySnapshotInDir(dir).items
    internal fun scanDailySnapshot(ctx: Context): DailyScanSnapshot = scanDailySnapshotInDir(cacheDir(ctx))

    internal fun scanDailySnapshotInDir(dir: File): DailyScanSnapshot = synchronized(cacheIoLock) {
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return@synchronized DailyScanSnapshot(emptyList(), "daily:0")
        val raw = dir.listFiles() ?: return@synchronized DailyScanSnapshot(emptyList(), "daily:0")
        val snaps = ArrayList<SnapFile>(raw.size)
        for (f in raw) {
            if (f.extension.lowercase(Locale.ROOT) != "jpg") continue
            if (!WallpaperWeatherHelpers.hasValidJpegFileHeader(f, MIN_VALID_JPEG_BYTES + 1L, MAX_IMAGE_BYTES.toLong())) continue
            snaps.add(SnapFile(f, f.length(), f.lastModified()))
        }
        if (snaps.isEmpty()) return@synchronized DailyScanSnapshot(emptyList(), "daily:0")
        val top = snaps.sortedWith(compareByDescending<SnapFile> { it.mtime }.thenByDescending { it.file.name }).take(MAX_CACHED_IMAGES)
        val captions = readCaptionsLocked(dir)
        val attrs = readAttributionsLocked(dir)
        val items = ArrayList<CachedWallpaper>(top.size)
        val sigParts = ArrayList<String>(top.size)
        for (s in top) {
            val cap = attrs[s.file.name]?.formatFullNotice()?.takeIf { it.isNotEmpty() } ?: captions[s.file.name].orEmpty()
            items.add(CachedWallpaper(s.file, cap))
            val capHash = java.lang.Long.toUnsignedString(WallpaperWeatherHelpers.fnv64String(cap), 16)
            sigParts.add("${s.file.name}:${s.len}:${s.mtime}:$capHash")
        }
        DailyScanSnapshot(items, "daily:" + sigParts.joinToString("|"))
    }

    fun cacheSignature(ctx: Context): String = scanDailySnapshot(ctx).signature
    fun refreshIfDue(ctx: Context, force: Boolean = false): Boolean = refreshIfDueDetailed(ctx, force) == RefreshOutcome.UPDATED
    internal fun refreshIfDueDetailed(ctx: Context, force: Boolean = false): RefreshOutcome =
        runBudgetedRefreshDetailed(cacheDir(ctx), force, BATCH_BUDGET_MS, null, null, null, useDefaultFallback = true)

    internal fun nextRefreshDelayMs(hasCache: Boolean, nowElapsedMs: Long = elapsedClockMs()): Long {
        val st = throttle
        if (st.hasLastFailure && (!st.hasLastSuccess || st.lastFailureElapsedMs >= st.lastSuccessElapsedMs)) {
            val failEl = nowElapsedMs - st.lastFailureElapsedMs
            if (failEl in 0L until FAILURE_BACKOFF_MS) return (FAILURE_BACKOFF_MS - failEl).coerceIn(1_000L, FAILURE_BACKOFF_MS)
            if (hasCache && st.hasLastSuccess) {
                val succEl = nowElapsedMs - st.lastSuccessElapsedMs
                if (succEl in 0L until REFRESH_INTERVAL_MS) return (REFRESH_INTERVAL_MS - succEl).coerceIn(1_000L, REFRESH_INTERVAL_MS)
            }
            return FAILURE_BACKOFF_MS
        }
        if (hasCache && st.hasLastSuccess) {
            val succEl = nowElapsedMs - st.lastSuccessElapsedMs
            return if (succEl in 0L until REFRESH_INTERVAL_MS) (REFRESH_INTERVAL_MS - succEl).coerceIn(1_000L, REFRESH_INTERVAL_MS) else FAILURE_BACKOFF_MS
        }
        return REFRESH_INTERVAL_MS
    }

    internal fun refreshInDir(dir: File, force: Boolean = false, fetchMetas: () -> List<DailyWallpaperMeta>, downloader: (String, File) -> Boolean): Boolean =
        refreshInDir(dir, force, fetchMetas, downloader, null)
    internal fun refreshInDir(dir: File, force: Boolean, fetchMetas: () -> List<DailyWallpaperMeta>, downloader: (String, File) -> Boolean, fetchFallbackMetas: (() -> List<DailyWallpaperMeta>)?): Boolean =
        refreshInDirBudgeted(dir, force, BATCH_BUDGET_MS, { fetchMetas() }, { u, f, _ -> downloader(u, f) }, fetchFallbackMetas?.let { fb -> { fb() } })
    internal fun refreshInDirBudgeted(dir: File, force: Boolean, totalBudgetMs: Long, fetchMetas: (Long) -> List<DailyWallpaperMeta>, downloader: (String, File, Long) -> Boolean, fetchFallbackMetas: ((Long) -> List<DailyWallpaperMeta>)?): Boolean =
        runBudgetedRefreshDetailed(dir, force, totalBudgetMs, fetchMetas, downloader, fetchFallbackMetas, useDefaultFallback = false) == RefreshOutcome.UPDATED

    private fun remBudgetMs(deadlineNs: Long): Long = (deadlineNs - System.nanoTime()) / 1_000_000L

    private fun runBudgetedRefreshDetailed(
        dir: File, force: Boolean, totalBudgetMs: Long, fetchMetas: ((Long) -> List<DailyWallpaperMeta>)?,
        downloader: ((String, File, Long) -> Boolean)?, fetchFallbackMetas: ((Long) -> List<DailyWallpaperMeta>)?, useDefaultFallback: Boolean
    ): RefreshOutcome {
        if (Thread.currentThread().isInterrupted || totalBudgetMs <= 0L) return RefreshOutcome.CANCELLED
        try { refreshLock.lockInterruptibly() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return RefreshOutcome.CANCELLED }
        try {
            if (Thread.currentThread().isInterrupted) return RefreshOutcome.CANCELLED
            if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return RefreshOutcome.FAILED
            val hasCache = listCachedInDir(dir).isNotEmpty()
            if (!shouldAttemptRefresh(elapsedClockMs(), hasCache, force)) return RefreshOutcome.SKIPPED_THROTTLED
            val overallDeadlineNs = HttpDeadlineSupport.computeDeadlineNs(totalBudgetMs)
            val primaryMetaRem = minOf(JSON_TOTAL_TIMEOUT_MS, remBudgetMs(overallDeadlineNs))
            val metas = if (primaryMetaRem > 0L) (if (fetchMetas != null) fetchMetas(primaryMetaRem) else fetchBingMetas(primaryMetaRem)) else emptyList()
            if (Thread.currentThread().isInterrupted) return RefreshOutcome.CANCELLED
            val primaryBatch = if (metas.isNotEmpty() && remBudgetMs(overallDeadlineNs) > 0L) downloadMissing(dir, metas, overallDeadlineNs, downloader) else DownloadBatch(0, 0, 0, emptyMap())
            var batch = primaryBatch; val primaryCacheHit = metas.isNotEmpty() && primaryBatch.attempted == 0 && primaryBatch.readyCount > 0; var fallbackCacheHit = false
            if (!Thread.currentThread().isInterrupted && (metas.isEmpty() || (batch.downloaded == 0 && batch.readyCount == 0)) && (useDefaultFallback || fetchFallbackMetas != null) && remBudgetMs(overallDeadlineNs) > 0L) {
                val fbMetaRem = minOf(JSON_TOTAL_TIMEOUT_MS, remBudgetMs(overallDeadlineNs))
                var wikiAttrs: Map<String, WallpaperAttribution> = emptyMap()
                val fbMetas = if (fbMetaRem > 0L) {
                    if (fetchFallbackMetas != null) fetchFallbackMetas(fbMetaRem) else {
                        val rawJson = httpGetStringFrom(WIKI_API, totalTimeoutMs = minOf(JSON_TOTAL_TIMEOUT_MS, fbMetaRem))
                        if (rawJson != null) { wikiAttrs = parseWikimediaAttributions(rawJson); parseWikimediaJson(rawJson) } else emptyList()
                    }
                } else emptyList()
                if (!Thread.currentThread().isInterrupted && fbMetas.isNotEmpty() && remBudgetMs(overallDeadlineNs) > 0L) {
                    val fbBatch = downloadMissing(dir, fbMetas, overallDeadlineNs, downloader, wikiAttrs)
                    fallbackCacheHit = fbBatch.attempted == 0 && fbBatch.readyCount > 0
                    val mergedCaps = LinkedHashMap(batch.captionUpdates).apply { putAll(fbBatch.captionUpdates) }
                    val mergedAttrs = LinkedHashMap(batch.attributionUpdates).apply { putAll(fbBatch.attributionUpdates) }
                    batch = DownloadBatch(batch.attempted + fbBatch.attempted, batch.downloaded + fbBatch.downloaded, fbBatch.readyCount, mergedCaps, mergedAttrs)
                }
            }
            if (Thread.currentThread().isInterrupted) { if (batch.downloaded > 0) finalizeCommittedCache(dir, batch); return RefreshOutcome.CANCELLED }
            if (metas.isEmpty() && batch.attempted == 0 && batch.readyCount == 0) { recordAttemptResult(elapsedClockMs(), success = false); return RefreshOutcome.FAILED }
            val captionsChanged = if (batch.downloaded > 0 || batch.captionUpdates.isNotEmpty() || batch.attributionUpdates.isNotEmpty()) finalizeCommittedCache(dir, batch) else false
            if (Thread.currentThread().isInterrupted) return RefreshOutcome.CANCELLED
            val succeeded = batch.downloaded > 0 || (batch.readyCount > 0 && (primaryCacheHit || fallbackCacheHit))
            recordAttemptResult(elapsedClockMs(), success = succeeded)
            return when { batch.downloaded > 0 || captionsChanged -> RefreshOutcome.UPDATED; succeeded -> RefreshOutcome.UP_TO_DATE; else -> RefreshOutcome.FAILED }
        } finally { refreshLock.unlock() }
    }

    private fun finalizeCommittedCache(dir: File, batch: DownloadBatch): Boolean {
        val wasInterrupted = Thread.interrupted()
        return try {
            synchronized(cacheIoLock) {
                val root = try { dir.toPath() } catch (_: Exception) { return@synchronized false }
                if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir, root)) return@synchronized false
                val prev = readCaptionsLocked(dir)
                val captions = prev.toMutableMap()
                captions.putAll(batch.captionUpdates)
                pruneOldCache(dir, captions)
                val changed = captions != prev
                if (batch.downloaded > 0 || changed) writeCaptionsLocked(dir, captions)
                var attrsChanged = false
                if (batch.attributionUpdates.isNotEmpty() || batch.downloaded > 0 || changed) {
                    val prevAttrs = readAttributionsLocked(dir)
                    val attrs = prevAttrs.toMutableMap()
                    attrs.putAll(batch.attributionUpdates)
                    attrs.keys.retainAll(captions.keys)
                    attrsChanged = attrs != prevAttrs
                    if (batch.downloaded > 0 || attrsChanged) writeAttributionsLocked(dir, attrs)
                }
                changed || attrsChanged
            }
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    fun parseBingJson(json: String): List<DailyWallpaperMeta> {
        val root = MiniJson.parseObject(json) ?: return emptyList()
        val images = root["images"] as? List<*> ?: return emptyList()
        val out = ArrayList<DailyWallpaperMeta>(minOf(images.size, MAX_PARSED_METAS))
        for (raw in images) {
            if (out.size >= MAX_PARSED_METAS) break
            val obj = raw as? Map<*, *> ?: continue
            val rawRelUrl = obj["url"] as? String ?: continue
            if (WallpaperWeatherHelpers.hasUrlControlChar(rawRelUrl)) continue
            val relUrl = rawRelUrl.trim { it == ' ' }
            if (relUrl.isEmpty() || relUrl.startsWith("//")) continue
            val fullUrl = when {
                relUrl.startsWith("https://") -> relUrl
                relUrl.startsWith("/") -> "https://www.bing.com$relUrl"
                else -> continue
            }
            if (!isAllowedImageHost(fullUrl)) continue
            val dateKey = (obj["startdate"] as? String)?.trim().orEmpty().ifEmpty { "img${out.size}" }
            val caption = WallpaperWeatherHelpers.formatBingCaption((obj["title"] as? String).orEmpty(), (obj["copyright"] as? String).orEmpty(), 120)
            out.add(DailyWallpaperMeta(fullUrl, caption, dateKey))
        }
        return out
    }

    fun parseWikimediaJson(json: String): List<DailyWallpaperMeta> {
        val root = MiniJson.parseObject(json) ?: return emptyList()
        val query = root["query"] as? Map<*, *> ?: return emptyList()
        val pages = query["pages"] as? Map<*, *> ?: return emptyList()
        val out = ArrayList<DailyWallpaperMeta>()
        for ((id, rawPage) in pages) {
            if (out.size >= MAX_PARSED_METAS) break
            val page = rawPage as? Map<*, *> ?: continue
            val infos = page["imageinfo"] as? List<*> ?: continue
            val info = infos.firstOrNull() as? Map<*, *> ?: continue
            val url = pickValidWikimediaJpegUrl(info) ?: continue
            val rawTitle = (page["title"] as? String)?.removePrefix("File:")?.substringBeforeLast('.').orEmpty()
            val ext = info["extmetadata"] as? Map<*, *>
            val artist = extPlain(ext, "Artist", 48).ifEmpty { extPlain(ext, "Attribution", 48) }.ifEmpty { extPlain(ext, "Credit", 48) }
            val caption = WallpaperWeatherHelpers.formatAttributedCaption(rawTitle, artist, extPlain(ext, "LicenseShortName", 32), 120)
            out.add(DailyWallpaperMeta(url, caption, "wiki_$id"))
        }
        return out
    }

    fun parseWikimediaAttributions(json: String): Map<String, WallpaperAttribution> {
        val pages = ((MiniJson.parseObject(json)?.get("query") as? Map<*, *>)?.get("pages") as? Map<*, *>) ?: return emptyMap()
        val out = LinkedHashMap<String, WallpaperAttribution>()
        for ((id, rawPage) in pages) {
            if (out.size >= MAX_PARSED_METAS) break
            val page = rawPage as? Map<*, *> ?: continue
            val info = (page["imageinfo"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: continue
            if (pickValidWikimediaJpegUrl(info) == null) continue
            val rawTitle = LauncherStore.sanitizeTextField((page["title"] as? String)?.removePrefix("File:")?.substringBeforeLast('.').orEmpty(), 160)
            val ext = info["extmetadata"] as? Map<*, *>
            val author = extPlain(ext, "Artist", 120).ifEmpty { extPlain(ext, "Attribution", 120) }.ifEmpty { extPlain(ext, "Credit", 120) }
            val licShort = extPlain(ext, "LicenseShortName", 64)
            val licUrl = sanitizeHttpsUrl(((ext?.get("LicenseUrl") as? Map<*, *>)?.get("value") as? String).orEmpty())
            val srcUrl = sanitizeHttpsUrl((info["descriptionurl"] as? String).orEmpty())
            out["wiki_$id"] = WallpaperAttribution(rawTitle, author, licShort, licUrl, srcUrl)
        }
        return out
    }

    private fun sanitizeHttpsUrl(raw: String): String {
        val t = raw.trim()
        return if (t.startsWith("https://") && t.length <= 512 && !WallpaperWeatherHelpers.hasUrlControlChar(t)) t else ""
    }

    private fun extPlain(ext: Map<*, *>?, key: String, maxLen: Int): String =
        WallpaperWeatherHelpers.stripHtmlToPlainText(((ext?.get(key) as? Map<*, *>)?.get("value") as? String).orEmpty(), maxLen)

    private fun pickValidWikimediaJpegUrl(info: Map<*, *>): String? {
        val candidates = arrayOf(info["thumburl"] as? String, info["url"] as? String)
        for (rawUrl in candidates) {
            if (rawUrl == null || WallpaperWeatherHelpers.hasUrlControlChar(rawUrl)) continue
            val url = rawUrl.trim { it == ' ' }
            if (!isAllowedImageHost(url)) continue
            val pathLower = try { URI(url).path?.lowercase(Locale.ROOT).orEmpty() } catch (_: Throwable) { "" }
            if (pathLower.endsWith(".jpg") || pathLower.endsWith(".jpeg")) return url
        }
        return null
    }

    internal fun isAllowedImageHost(urlStr: String): Boolean = isAllowedHttpUrl(urlStr, ALLOWED_IMAGE_HOSTS, requireHttps = true)
    internal fun isAllowedHttpUrl(urlStr: String, allowedHosts: Set<String>, requireHttps: Boolean): Boolean = WallpaperWeatherHelpers.isAllowedHttpUrl(urlStr, allowedHosts, requireHttps)

    internal fun shouldAttemptRefresh(nowElapsedMs: Long, hasCache: Boolean, force: Boolean): Boolean {
        if (force) return true
        val st = throttle
        if (hasCache && st.hasLastSuccess && (nowElapsedMs - st.lastSuccessElapsedMs) in 0L until REFRESH_INTERVAL_MS) return false
        return !(st.hasLastFailure && (nowElapsedMs - st.lastFailureElapsedMs) in 0L until FAILURE_BACKOFF_MS)
    }

    internal fun recordAttemptResult(nowElapsedMs: Long, success: Boolean) {
        val cur = throttle
        throttle = if (success) ThrottleState(hasLastSuccess = true, lastSuccessElapsedMs = nowElapsedMs)
        else ThrottleState(cur.hasLastSuccess, cur.lastSuccessElapsedMs, hasLastFailure = true, lastFailureElapsedMs = nowElapsedMs)
    }

    internal fun resetRefreshThrottleForTest() { throttle = ThrottleState() }

    internal fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_HTTP_JSON_BYTES, totalTimeoutMs: Long = JSON_TOTAL_TIMEOUT_MS): String? =
        WallpaperWeatherHelpers.readBoundedUtf8(input, maxBytes, totalTimeoutMs)

    internal fun streamWithMagicCheck(input: InputStream, tmp: File, expectedContentLength: Long = -1L, totalTimeoutMs: Long = IMAGE_TOTAL_TIMEOUT_MS): Boolean = input.use { stream ->
        if (totalTimeoutMs <= 0L || expectedContentLength == 0L || expectedContentLength > MAX_IMAGE_BYTES.toLong()) return false
        val tmpPath = try { tmp.toPath() } catch (_: Exception) { return false }
        if (WallpaperWeatherHelpers.hasDotDotSegment(tmpPath) || WallpaperWeatherHelpers.isSymlinkOrJunction(tmpPath)) return false
        val deadlineNs = HttpDeadlineSupport.computeDeadlineNs(totalTimeoutMs); val buf = ByteArray(16384); val validator = WallpaperWeatherHelpers.StreamingJpegValidator()
        var total = 0; var zeroReads = 0; var created = false; var ok = false
        try {
            FileChannel.open(tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                created = true
                while (true) {
                    if (Thread.currentThread().isInterrupted || (deadlineNs - System.nanoTime()) <= 0L) return false
                    val n = stream.read(buf); if (n < 0) break
                    if (n == 0) { if (++zeroReads > MAX_ZERO_READS) return false; continue }
                    zeroReads = 0; if (!validator.feed(buf, 0, n)) return false
                    total += n; if (total > MAX_IMAGE_BYTES) return false
                    val bb = ByteBuffer.wrap(buf, 0, n); while (bb.hasRemaining()) ch.write(bb)
                }
                try { ch.force(true) } catch (_: SyncFailedException) {}
            }
            ok = total > MIN_VALID_JPEG_BYTES && (expectedContentLength <= 0L || total.toLong() == expectedContentLength) && validator.isCompleteValid(); ok
        } catch (_: FileAlreadyExistsException) { false
        } finally { if (created && !ok) try { Files.deleteIfExists(tmpPath) } catch (_: Throwable) {} }
    }

    internal fun saveStreamAsJpeg(input: InputStream, target: File, expectedContentLength: Long = -1L, totalTimeoutMs: Long = IMAGE_TOTAL_TIMEOUT_MS): Boolean = input.use { stream ->
        val parent = target.parentFile ?: return false
        val pPath = try { parent.toPath() } catch (_: Exception) { return false }
        val tPath = try { target.toPath() } catch (_: Exception) { return false }
        if (WallpaperWeatherHelpers.hasDotDotSegment(tPath) || WallpaperWeatherHelpers.hasDotDotSegment(pPath) || WallpaperWeatherHelpers.hasSymlinkAncestor(pPath) || WallpaperWeatherHelpers.isSymlinkOrJunction(tPath)) return false
        if (Files.exists(pPath, LinkOption.NOFOLLOW_LINKS)) { if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(parent)) return false }
        else { parent.mkdirs(); if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(parent)) return false }
        val parentCanon = try { parent.canonicalFile } catch (_: Exception) { return false }
        val targetCanon = try { target.canonicalFile } catch (_: Exception) { return false }
        if (targetCanon.parentFile != parentCanon) return false
        var tmp: File? = null
        for (attempt in 0 until 4) {
            val cand = File(parent, ".${target.name}.${System.nanoTime()}.${java.lang.Long.toUnsignedString(tmpRng.nextLong(), 16)}.tmp")
            if (!Files.exists(cand.toPath(), LinkOption.NOFOLLOW_LINKS)) { tmp = cand; break }
        }
        val tmpFile = tmp ?: return false
        var created = false; var moved = false
        try {
            if (!streamWithMagicCheck(stream, tmpFile, expectedContentLength, totalTimeoutMs)) return false
            created = true
            synchronized(cacheIoLock) {
                if (WallpaperWeatherHelpers.hasSymlinkAncestor(pPath) || !WallpaperWeatherHelpers.isSafeNonSymlinkDir(parent) ||
                    WallpaperWeatherHelpers.isSymlinkOrJunction(tPath) || (try { target.canonicalFile.parentFile != parent.canonicalFile } catch (_: Exception) { true })
                ) return false
                atomicMoveReplace(tmpFile, target); moved = true
            }
            true
        } catch (t: Throwable) { safeLogWarn(TAG, "OnlineWallpaper save failed", t); false
        } finally { if (created && !moved) try { Files.deleteIfExists(tmpFile.toPath()) } catch (_: Throwable) {} }
    }

    internal fun pruneOldCache(dir: File, captions: MutableMap<String, String>) {
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return
        val allFiles = dir.listFiles() ?: return
        val validJpgs = ArrayList<Pair<File, Long>>()
        for (f in allFiles) {
            if (!WallpaperWeatherHelpers.isSafeRegularFile(f)) continue
            val p = try { f.toPath() } catch (_: Exception) { continue }
            val ext = f.extension.lowercase(Locale.ROOT)
            if (ext == "tmp") try { Files.deleteIfExists(p) } catch (_: Throwable) {}
            else if (ext == "jpg") {
                if (f.length() <= MIN_VALID_JPEG_BYTES || !WallpaperWeatherHelpers.hasValidJpegFileHeader(f, MIN_VALID_JPEG_BYTES + 1L, MAX_IMAGE_BYTES.toLong())) {
                    captions.remove(f.name); try { Files.deleteIfExists(p) } catch (_: Throwable) {}
                } else validJpgs.add(f to f.lastModified())
            }
        }
        val sorted = validJpgs.sortedWith(compareByDescending<Pair<File, Long>> { it.second }.thenByDescending { it.first.name })
        for (i in MAX_CACHED_IMAGES until sorted.size) {
            val victim = sorted[i].first; captions.remove(victim.name)
            try { if (WallpaperWeatherHelpers.isSafeRegularFile(victim)) Files.deleteIfExists(victim.toPath()) } catch (_: Throwable) {}
        }
        captions.keys.retainAll(sorted.take(MAX_CACHED_IMAGES).mapTo(HashSet(MAX_CACHED_IMAGES)) { it.first.name })
    }

    internal fun readCaptionsInDir(dir: File): Map<String, String> = synchronized(cacheIoLock) { readCaptionsLocked(dir) }
    internal fun writeCaptionsInDir(dir: File, captions: Map<String, String>) = synchronized(cacheIoLock) { writeCaptionsLocked(dir, captions) }
    fun readAttributionsInDir(dir: File): Map<String, WallpaperAttribution> = synchronized(cacheIoLock) { readAttributionsLocked(dir) }
    fun writeAttributionsInDir(dir: File, attributions: Map<String, WallpaperAttribution>) = synchronized(cacheIoLock) { writeAttributionsLocked(dir, attributions) }

    private fun downloadMissing(
        dir: File, metas: List<DailyWallpaperMeta>, overallDeadlineNs: Long, downloader: ((String, File, Long) -> Boolean)?,
        attributionsByKey: Map<String, WallpaperAttribution> = emptyMap()
    ): DownloadBatch {
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) return DownloadBatch(0, 0, 0, emptyMap())
        var attempted = 0; var downloaded = 0; var consecutiveFailures = 0; var maxExistingMtime = 0L
        for (f in dir.listFiles().orEmpty()) {
            if (f.extension.equals("jpg", ignoreCase = true) &&
                WallpaperWeatherHelpers.hasValidJpegFileHeader(f, MIN_VALID_JPEG_BYTES + 1L, MAX_IMAGE_BYTES.toLong())
            ) {
                val lm = f.lastModified(); if (lm > maxExistingMtime) maxExistingMtime = lm
            }
        }
        val captionUpdates = LinkedHashMap<String, String>()
        val attrUpdates = LinkedHashMap<String, WallpaperAttribution>()
        val seenNames = HashSet<String>()
        val ready = ArrayList<File>(MAX_CACHED_IMAGES)
        for (meta in metas) {
            if (ready.size >= MAX_CACHED_IMAGES || Thread.currentThread().isInterrupted) break
            val cleanKey = sanitizeDateKey(meta.dateKey)
            val safeName = "daily_${cleanKey}.jpg"
            if (!seenNames.add(safeName)) continue
            val target = File(dir, safeName)
            val hadValid = WallpaperWeatherHelpers.hasValidJpegFileHeader(target, MIN_VALID_JPEG_BYTES + 1L, MAX_IMAGE_BYTES.toLong())
            var itemReady = hadValid
            if (!hadValid) {
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES || attempted >= MAX_DOWNLOAD_ATTEMPTS) break
                val remMs = (overallDeadlineNs - System.nanoTime()) / 1_000_000L
                if (remMs <= 0L) break
                attempted++
                val dlOk = if (downloader != null) downloader(meta.url, target, remMs) else downloadJpeg(meta.url, target, remMs)
                val wasInt = Thread.interrupted()
                val verified = try {
                    dlOk && WallpaperWeatherHelpers.hasValidJpegFileHeader(target, MIN_VALID_JPEG_BYTES + 1L, MAX_IMAGE_BYTES.toLong())
                } finally {
                    if (wasInt) Thread.currentThread().interrupt()
                }
                if (verified) { downloaded++; consecutiveFailures = 0; itemReady = true } else consecutiveFailures++
            }
            if (itemReady) {
                ready.add(target)
                if (!captionUpdates.containsKey(safeName)) {
                    val cleanCap = LauncherStore.sanitizeTextField(meta.caption, 120)
                    if (cleanCap.isNotEmpty()) captionUpdates[safeName] = cleanCap
                }
                attributionsByKey[meta.dateKey]?.let { attrUpdates[safeName] = it }
            }
            if (Thread.currentThread().isInterrupted) break
        }
        if (downloaded > 0 && ready.isNotEmpty()) {
            val wasInt = Thread.interrupted()
            try {
                synchronized(cacheIoLock) {
                    if (WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir)) {
                        val baseNow = maxOf(System.currentTimeMillis(), maxExistingMtime + 1_000L)
                        for (i in ready.indices) {
                            try { if (WallpaperWeatherHelpers.isSafeRegularFile(ready[i])) ready[i].setLastModified(baseNow + (ready.size - 1 - i) * 1_000L) } catch (_: Throwable) {}
                        }
                    }
                }
            } finally { if (wasInt) Thread.currentThread().interrupt() }
        }
        return DownloadBatch(attempted, downloaded, ready.size, captionUpdates, attrUpdates)
    }

    private fun fetchBingMetas(totalTimeoutMs: Long = JSON_TOTAL_TIMEOUT_MS): List<DailyWallpaperMeta> =
        httpGetStringFrom(BING_API, totalTimeoutMs = minOf(JSON_TOTAL_TIMEOUT_MS, totalTimeoutMs))?.let(::parseBingJson).orEmpty()

    private fun openHttpConnection(urlStr: String, budgetMs: Long): HttpURLConnection {
        val capMs = budgetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return (URL(urlStr).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = minOf(CONNECT_TIMEOUT_MS, capMs)
            readTimeout = minOf(READ_TIMEOUT_MS, capMs)
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
        }
    }

    internal fun httpGetStringFrom(
        urlStr: String, allowedHosts: Set<String> = ALLOWED_API_HOSTS, requireHttps: Boolean = true, totalTimeoutMs: Long = JSON_TOTAL_TIMEOUT_MS
    ): String? {
        if (totalTimeoutMs <= 0L || Thread.currentThread().isInterrupted || !isAllowedHttpUrl(urlStr, allowedHosts, requireHttps)) return null
        return try {
            val conn = openHttpConnection(urlStr, totalTimeoutMs)
            if (!WallpaperWeatherHelpers.prepareOutboundConnection(conn, urlStr, requireHttps)) { conn.disconnect(); return null }
            WallpaperWeatherHelpers.HttpDeadlineGuard(conn, totalTimeoutMs).use { guard ->
                val rc = conn.responseCode
                if (Thread.currentThread().isInterrupted || guard.isTimedOut() || rc != 200) {
                    if (rc != 200) safeLogWarn(TAG, "OnlineWallpaper GET HTTP $rc: $urlStr")
                    return null
                }
                if (!isAllowedHttpUrl(conn.url.toString(), allowedHosts, requireHttps)) return null
                val remMs = guard.remainingMs(); if (remMs <= 0L) return null
                readBoundedUtf8(guard.wrapStream(conn.inputStream), MAX_HTTP_JSON_BYTES, remMs)
            }
        } catch (t: Throwable) { safeLogWarn(TAG, "OnlineWallpaper GET failed: $urlStr", t); null }
    }

    private fun downloadJpeg(urlStr: String, target: File, totalTimeoutMs: Long = IMAGE_TOTAL_TIMEOUT_MS): Boolean =
        downloadJpegFrom(urlStr, target, ALLOWED_IMAGE_HOSTS, requireHttps = true, totalTimeoutMs = totalTimeoutMs)

    internal fun downloadJpegFrom(
        urlStr: String, target: File, allowedHosts: Set<String> = ALLOWED_IMAGE_HOSTS, requireHttps: Boolean = true, totalTimeoutMs: Long = IMAGE_TOTAL_TIMEOUT_MS
    ): Boolean {
        val budgetMs = minOf(IMAGE_TOTAL_TIMEOUT_MS, totalTimeoutMs)
        if (budgetMs <= 0L || Thread.currentThread().isInterrupted || !isAllowedHttpUrl(urlStr, allowedHosts, requireHttps)) return false
        return try {
            val conn = openHttpConnection(urlStr, budgetMs)
            if (!WallpaperWeatherHelpers.prepareOutboundConnection(conn, urlStr, requireHttps)) { conn.disconnect(); return false }
            WallpaperWeatherHelpers.HttpDeadlineGuard(conn, budgetMs).use { guard ->
                val rc = conn.responseCode
                if (Thread.currentThread().isInterrupted || guard.isTimedOut() || rc != 200) {
                    if (rc != 200) safeLogWarn(TAG, "OnlineWallpaper download HTTP $rc")
                    return false
                }
                if (!isAllowedHttpUrl(conn.url.toString(), allowedHosts, requireHttps)) return false
                val cl = conn.contentLengthLong; if (cl > MAX_IMAGE_BYTES.toLong()) return false
                val remMs = guard.remainingMs(); if (remMs <= 0L) return false
                saveStreamAsJpeg(guard.wrapStream(conn.inputStream), target, expectedContentLength = cl, totalTimeoutMs = remMs)
            }
        } catch (t: Throwable) { safeLogWarn(TAG, "OnlineWallpaper download failed", t); false }
    }

    private fun readCaptionsLocked(dir: File): Map<String, String> {
        val root = try { dir.toPath() } catch (_: Exception) { return emptyMap() }
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir, root)) return emptyMap()
        val bytes = WallpaperWeatherHelpers.readBoundedFileBytes(File(dir, "captions.json"), 2L, MAX_HTTP_JSON_BYTES, root) ?: return emptyMap()
        val map = WebRemoteProtocol.decodeUtf8Strict(bytes)?.let { MiniJson.parseObject(it) } ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in map) if (v is String) LauncherStore.sanitizeTextField(v, 120).takeIf { it.isNotEmpty() }?.let { out[k] = it }
        return out
    }

    private fun writeCaptionsLocked(dir: File, captions: Map<String, String>) {
        val root = try { dir.toPath() } catch (_: Exception) { return }
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir, root)) return
        try {
            val target = File(dir, "captions.json"); if (WallpaperWeatherHelpers.isSymlinkOrJunction(target.toPath())) return
            val sanitized = LinkedHashMap<String, String>(captions.size)
            for ((k, v) in captions) LauncherStore.sanitizeTextField(v, 120).takeIf { it.isNotEmpty() }?.let { sanitized[k] = it }
            atomicWriteUtf8(target, MiniJson.stringify(sanitized), root)
        } catch (t: Throwable) { safeLogWarn(TAG, "writeCaptions failed", t) }
    }

    private fun readAttributionsLocked(dir: File): Map<String, WallpaperAttribution> {
        val root = try { dir.toPath() } catch (_: Exception) { return emptyMap() }
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir, root)) return emptyMap()
        val bytes = WallpaperWeatherHelpers.readBoundedFileBytes(File(dir, "attributions.json"), 2L, MAX_HTTP_JSON_BYTES, root) ?: return emptyMap()
        val map = WebRemoteProtocol.decodeUtf8Strict(bytes)?.let { MiniJson.parseObject(it) } ?: return emptyMap()
        val out = LinkedHashMap<String, WallpaperAttribution>()
        for ((k, v) in map) {
            val m = v as? Map<*, *> ?: continue
            out[k] = WallpaperAttribution((m["title"] as? String).orEmpty().take(160), (m["author"] as? String).orEmpty().take(120), (m["licenseShortName"] as? String).orEmpty().take(64),
                sanitizeHttpsUrl((m["licenseUrl"] as? String).orEmpty()), sanitizeHttpsUrl((m["sourceUrl"] as? String).orEmpty()),
                (m["modifications"] as? String)?.take(160).orEmpty().ifEmpty { "Cropped to 16:9 and dimmed for TV ambient display" })
        }
        return out
    }

    private fun writeAttributionsLocked(dir: File, attributions: Map<String, WallpaperAttribution>) {
        val root = try { dir.toPath() } catch (_: Exception) { return }
        if (!WallpaperWeatherHelpers.isSafeNonSymlinkDir(dir, root)) return
        try {
            val target = File(dir, "attributions.json"); if (WallpaperWeatherHelpers.isSymlinkOrJunction(target.toPath())) return
            val payload = LinkedHashMap<String, Any>(attributions.size)
            for ((k, a) in attributions) payload[k] = linkedMapOf("title" to a.title, "author" to a.author, "licenseShortName" to a.licenseShortName, "licenseUrl" to a.licenseUrl, "sourceUrl" to a.sourceUrl, "modifications" to a.modifications)
            atomicWriteUtf8(target, MiniJson.stringify(payload), root)
        } catch (t: Throwable) { safeLogWarn(TAG, "writeAttributions failed", t) }
    }

    private fun cacheDir(ctx: Context): File = File(ctx.cacheDir, "wp_daily").apply { mkdirs() }
    private fun sanitizeDateKey(raw: String): String = raw.filter { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '_' }.take(24).ifEmpty { "0" }
}
