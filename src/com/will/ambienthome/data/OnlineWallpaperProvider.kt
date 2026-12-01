package com.will.ambienthome.data

import android.content.Context
import android.os.SystemClock
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.DailyWallpaperMeta
import com.will.ambienthome.model.MiniJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.SyncFailedException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.util.Locale

/**
 * Поставщик «Фото дня» (Bing RU HPImageArchive + резервный Wikimedia Commons POTD).
 * Проверяет обновления не чаще 1 раза в 12 часов (и с backoff 15 мин при оффлайне) строго пока HOME активен;
 * кэш ограничен максимум 3 JPEG в cacheDir/wp_daily/ с оффлайн-фолбэком на встроенные обои.
 */
object OnlineWallpaperProvider {

    private const val TAG = "AmbientHome"
    private const val MAX_CACHED_IMAGES = 3
    internal const val REFRESH_INTERVAL_MS = 12L * 3600L * 1000L
    internal const val FAILURE_BACKOFF_MS = 15L * 60L * 1000L
    internal const val MAX_HTTP_JSON_BYTES = 262_144
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000
    private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    private const val BING_API = "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=7&mkt=ru-RU"
    private const val WIKI_API =
        "https://commons.wikimedia.org/w/api.php?action=query&generator=images&titles=Template:Potd&gimlimit=4&prop=imageinfo&iiprop=url|extmetadata&iiurlwidth=1920&format=json"

    data class CachedWallpaper(
        val file: File,
        val caption: String
    )

    private data class ThrottleState(
        val hasLastSuccess: Boolean = false,
        val lastSuccessElapsedMs: Long = 0L,
        val hasLastFailure: Boolean = false,
        val lastFailureElapsedMs: Long = 0L
    )

    private data class DownloadBatch(
        val attempted: Int,
        val downloaded: Int,
        val captionUpdates: Map<String, String>
    )

    private val refreshLock = Any()
    private val cacheIoLock = Any()

    @Volatile
    private var throttle = ThrottleState()

    internal var elapsedClockMs: () -> Long = { safeElapsedMs() }

    fun listCached(ctx: Context): List<CachedWallpaper> = listCachedInDir(cacheDir(ctx))

    internal fun listCachedInDir(dir: File): List<CachedWallpaper> = synchronized(cacheIoLock) {
        val files = dir.listFiles { f ->
            f.isFile && f.extension.lowercase(Locale.ROOT) == "jpg" && f.length() > 8_000L
        } ?: return@synchronized emptyList()
        val captions = readCaptionsLocked(dir)
        val sorted = files.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        sorted.take(MAX_CACHED_IMAGES).map { f ->
            CachedWallpaper(f, captions[f.name].orEmpty())
        }
    }

    fun cacheSignature(ctx: Context): String {
        val items = listCached(ctx)
        if (items.isEmpty()) return "daily:0"
        return "daily:" + items.joinToString("|") { "${it.file.name}:${it.file.length()}" }
    }

    fun refreshIfDue(ctx: Context, force: Boolean = false): Boolean =
        refreshInDir(cacheDir(ctx), force, ::fetchDailyMetas, ::downloadJpeg)

    internal fun refreshInDir(
        dir: File,
        force: Boolean = false,
        fetchMetas: () -> List<DailyWallpaperMeta>,
        downloader: (String, File) -> Boolean
    ): Boolean = synchronized(refreshLock) {
        val checkNow = elapsedClockMs()
        val hasCache = listCachedInDir(dir).isNotEmpty()
        if (!shouldAttemptRefresh(checkNow, hasCache, force)) {
            return@synchronized false
        }
        val metas = fetchMetas()
        if (metas.isEmpty()) {
            recordAttemptResult(elapsedClockMs(), success = false)
            return@synchronized false
        }
        val batch = downloadMissing(dir, metas, downloader)
        synchronized(cacheIoLock) {
            val captions = readCaptionsLocked(dir).toMutableMap()
            captions.putAll(batch.captionUpdates)
            pruneOldCache(dir, captions)
            writeCaptionsLocked(dir, captions)
        }
        val succeeded = batch.downloaded > 0 || (batch.attempted == 0 && listCachedInDir(dir).isNotEmpty())
        recordAttemptResult(elapsedClockMs(), success = succeeded)
        batch.downloaded > 0
    }

    fun parseBingJson(json: String): List<DailyWallpaperMeta> {
        val root = MiniJson.parseObject(json) ?: return emptyList()
        val images = root["images"] as? List<*> ?: return emptyList()
        val out = ArrayList<DailyWallpaperMeta>(images.size)
        for (raw in images) {
            val obj = raw as? Map<*, *> ?: continue
            val rawRelUrl = obj["url"] as? String ?: continue
            if (hasUrlControlChar(rawRelUrl)) continue
            val relUrl = rawRelUrl.trim { it == ' ' }
            if (relUrl.isEmpty() || relUrl.startsWith("//")) continue
            val fullUrl = when {
                relUrl.startsWith("https://") -> relUrl
                relUrl.startsWith("/") -> "https://www.bing.com$relUrl"
                else -> continue
            }
            if (!isAllowedImageHost(fullUrl)) continue
            val dateKey = (obj["startdate"] as? String)?.trim().orEmpty().ifEmpty { "img${out.size}" }
            val title = LauncherStore.sanitizeTextField((obj["title"] as? String).orEmpty(), 120)
            val copyright = LauncherStore.sanitizeTextField((obj["copyright"] as? String)?.substringBefore(" (").orEmpty(), 120)
            val caption = LauncherStore.sanitizeTextField(
                when {
                    title.isNotEmpty() && copyright.isNotEmpty() && !copyright.contains(title, ignoreCase = true) ->
                        "$title · $copyright"
                    copyright.isNotEmpty() -> copyright
                    else -> title
                },
                120
            )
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
            val page = rawPage as? Map<*, *> ?: continue
            val infos = page["imageinfo"] as? List<*> ?: continue
            val info = infos.firstOrNull() as? Map<*, *> ?: continue
            val rawUrl = (info["thumburl"] as? String) ?: (info["url"] as? String) ?: continue
            if (hasUrlControlChar(rawUrl)) continue
            val url = rawUrl.trim { it == ' ' }
            if (!isAllowedImageHost(url)) continue
            val pathLower = try {
                URI(url).path?.lowercase(Locale.ROOT).orEmpty()
            } catch (_: Throwable) {
                ""
            }
            if (!pathLower.endsWith(".jpg") && !pathLower.endsWith(".jpeg")) continue
            val rawTitle = (page["title"] as? String)?.removePrefix("File:")?.substringBeforeLast('.').orEmpty()
            val title = LauncherStore.sanitizeTextField(rawTitle, 120)
            out.add(DailyWallpaperMeta(url, title, "wiki_$id"))
        }
        return out
    }

    internal fun isAllowedImageHost(urlStr: String): Boolean {
        if (urlStr.isEmpty() || urlStr.any {
                it.code <= 0x20 || it.code == 0x7F || it.code in 0x80..0x9F || it == '\\'
            }
        ) {
            return false
        }
        val schemeEnd = urlStr.indexOf("://")
        if (schemeEnd <= 0) return false
        val afterScheme = urlStr.substring(schemeEnd + 3)
        val authEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
        val rawAuthority = afterScheme.substring(0, authEnd)
        if (rawAuthority.isEmpty() || rawAuthority.contains('@') || rawAuthority.endsWith(':') || rawAuthority.contains(":/")) {
            return false
        }
        val uri = try {
            URI(urlStr)
        } catch (_: Throwable) {
            return false
        }
        val parsed = try {
            URL(urlStr)
        } catch (_: Throwable) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || !parsed.protocol.equals("https", ignoreCase = true)) {
            return false
        }
        if (parsed.userInfo != null || uri.rawUserInfo != null) return false
        val uriHost = uri.host ?: return false
        val urlHost = parsed.host ?: return false
        if (!uriHost.equals(urlHost, ignoreCase = true)) return false
        if (uri.port != parsed.port) return false
        if (parsed.port != -1 && parsed.port != 443) return false
        val rawHost = urlHost.lowercase(Locale.ROOT)
        val host = if (rawHost.endsWith('.')) rawHost.dropLast(1) else rawHost
        if (!isValidDnsHost(host)) return false
        return host == "bing.com" || host.endsWith(".bing.com") || host == "upload.wikimedia.org"
    }

    private fun hasUrlControlChar(raw: String): Boolean =
        raw.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }

    private fun isValidDnsHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        val labels = host.split('.')
        for (lbl in labels) {
            if (lbl.isEmpty() || lbl.length > 63) return false
            if (lbl.first() == '-' || lbl.last() == '-') return false
            for (ch in lbl) {
                val ok = ch in 'a'..'z' || ch in '0'..'9' || ch == '-'
                if (!ok) return false
            }
        }
        return true
    }

    internal fun shouldAttemptRefresh(nowElapsedMs: Long, hasCache: Boolean, force: Boolean): Boolean {
        if (force) return true
        val st = throttle
        if (hasCache && st.hasLastSuccess && (nowElapsedMs - st.lastSuccessElapsedMs) in 0L until REFRESH_INTERVAL_MS) {
            return false
        }
        if (st.hasLastFailure && (nowElapsedMs - st.lastFailureElapsedMs) in 0L until FAILURE_BACKOFF_MS) {
            return false
        }
        return true
    }

    internal fun recordAttemptResult(nowElapsedMs: Long, success: Boolean) {
        val prev = throttle
        throttle = if (success) {
            ThrottleState(
                hasLastSuccess = true,
                lastSuccessElapsedMs = nowElapsedMs,
                hasLastFailure = false,
                lastFailureElapsedMs = 0L
            )
        } else {
            prev.copy(
                hasLastFailure = true,
                lastFailureElapsedMs = nowElapsedMs
            )
        }
    }

    internal fun resetRefreshThrottleForTest() {
        throttle = ThrottleState()
    }

    internal fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_HTTP_JSON_BYTES): String? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    internal fun streamWithMagicCheck(input: InputStream, tmp: File): Boolean {
        val buf = ByteArray(16384)
        val magic = ByteArray(3)
        var magicLen = 0
        var headerChecked = false
        var total = 0
        input.use { stream ->
            FileOutputStream(tmp).use { out ->
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    if (!headerChecked) {
                        val take = minOf(3 - magicLen, n)
                        System.arraycopy(buf, 0, magic, magicLen, take)
                        magicLen += take
                        if (magicLen == 3) {
                            if (magic[0] != 0xFF.toByte() || magic[1] != 0xD8.toByte() || magic[2] != 0xFF.toByte()) {
                                return false
                            }
                            headerChecked = true
                        }
                    }
                    total += n
                    if (total > MAX_IMAGE_BYTES) return false
                    out.write(buf, 0, n)
                }
                out.flush()
                try {
                    out.fd.sync()
                } catch (_: SyncFailedException) {
                }
            }
        }
        return headerChecked && total > 8_000
    }

    internal fun saveStreamAsJpeg(input: InputStream, target: File): Boolean {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        var moved = false
        return try {
            if (!streamWithMagicCheck(input, tmp)) return false
            synchronized(cacheIoLock) {
                atomicMoveReplace(tmp, target)
                moved = true
            }
            true
        } catch (t: Throwable) {
            safeLogWarn(TAG, "OnlineWallpaper save failed", t)
            false
        } finally {
            if (!moved) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    internal fun pruneOldCache(dir: File, captions: MutableMap<String, String>) {
        val allFiles = dir.listFiles() ?: return
        val jpgs = ArrayList<File>()
        for (f in allFiles) {
            if (!f.isFile) continue
            val ext = f.extension.lowercase(Locale.ROOT)
            if (ext == "tmp") {
                try {
                    f.delete()
                } catch (_: Throwable) {
                }
            } else if (ext == "jpg") {
                jpgs.add(f)
            }
        }
        val sorted = jpgs.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        for (i in MAX_CACHED_IMAGES until sorted.size) {
            captions.remove(sorted[i].name)
            sorted[i].delete()
        }
    }

    internal fun readCaptionsInDir(dir: File): Map<String, String> = synchronized(cacheIoLock) {
        readCaptionsLocked(dir)
    }

    internal fun writeCaptionsInDir(dir: File, captions: Map<String, String>) = synchronized(cacheIoLock) {
        writeCaptionsLocked(dir, captions)
    }

    private fun downloadMissing(
        dir: File,
        metas: List<DailyWallpaperMeta>,
        downloader: (String, File) -> Boolean
    ): DownloadBatch {
        var attempted = 0
        var downloaded = 0
        val captionUpdates = LinkedHashMap<String, String>()
        for (meta in metas.take(MAX_CACHED_IMAGES)) {
            val safeName = "daily_${sanitizeDateKey(meta.dateKey)}.jpg"
            val target = File(dir, safeName)
            if (!target.exists() || target.length() <= 8_000L) {
                attempted++
                if (downloader(meta.url, target)) downloaded++
            }
            if (target.exists() && target.length() > 8_000L && meta.caption.isNotBlank()) {
                captionUpdates[safeName] = LauncherStore.sanitizeTextField(meta.caption, 120)
            }
        }
        return DownloadBatch(attempted, downloaded, captionUpdates)
    }

    private fun fetchDailyMetas(): List<DailyWallpaperMeta> {
        val bingBody = httpGetString(BING_API)
        if (bingBody != null) {
            val parsed = parseBingJson(bingBody)
            if (parsed.isNotEmpty()) return parsed
        }
        val wikiBody = httpGetString(WIKI_API)
        if (wikiBody != null) {
            return parseWikimediaJson(wikiBody)
        }
        return emptyList()
    }

    private fun httpGetString(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AmbientHome/$APP_VERSION (AndroidTV)")
            }
            if (conn.responseCode != 200) return null
            readBoundedUtf8(conn.inputStream, MAX_HTTP_JSON_BYTES)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "OnlineWallpaper GET failed: $urlStr", t)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadJpeg(urlStr: String, target: File): Boolean {
        if (!isAllowedImageHost(urlStr)) return false
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AmbientHome/$APP_VERSION (AndroidTV)")
            }
            if (conn.responseCode != 200) return false
            if (!isAllowedImageHost(conn.url.toString())) return false
            saveStreamAsJpeg(conn.inputStream, target)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "OnlineWallpaper download failed", t)
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun readCaptionsLocked(dir: File): Map<String, String> {
        val f = File(dir, "captions.json")
        if (!f.isFile) return emptyMap()
        val raw = try {
            readBoundedUtf8(Files.newInputStream(f.toPath()), MAX_HTTP_JSON_BYTES)
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()
        val map = MiniJson.parseObject(raw) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in map) {
            if (v is String) {
                val clean = LauncherStore.sanitizeTextField(v, 120)
                if (clean.isNotEmpty()) out[k] = clean
            }
        }
        return out
    }

    private fun writeCaptionsLocked(dir: File, captions: Map<String, String>) {
        try {
            val sanitized = LinkedHashMap<String, String>(captions.size)
            for ((k, v) in captions) {
                val clean = LauncherStore.sanitizeTextField(v, 120)
                if (clean.isNotEmpty()) sanitized[k] = clean
            }
            atomicWriteUtf8(File(dir, "captions.json"), MiniJson.stringify(sanitized))
        } catch (t: Throwable) {
            safeLogWarn(TAG, "writeCaptions failed", t)
        }
    }

    private fun cacheDir(ctx: Context): File = File(ctx.cacheDir, "wp_daily").apply { mkdirs() }

    private fun sanitizeDateKey(raw: String): String =
        raw.filter { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '_' }
            .take(24).ifEmpty { "0" }

    internal fun safeElapsedMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
    }
}
