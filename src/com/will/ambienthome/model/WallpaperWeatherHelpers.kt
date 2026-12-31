package com.will.ambienthome.model

import java.io.*
import java.lang.ref.*
import java.net.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import javax.net.ssl.*
import kotlin.math.*

/** Потокобезопасный ограниченный LRU-кэш результатов проверки заголовков обоев (NOFOLLOW_LINKS + post-verifier TOCTOU guard). */
class BoundedHeaderCache(maxEntries: Int = 512) {
    private val capacity = maxEntries.coerceAtLeast(1)
    private class Entry(val mtime: FileTime, val length: Long, val fileKey: Any?, val valid: Boolean)
    private val map = object : LinkedHashMap<String, Entry>(minOf(capacity, 64), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > capacity
    }
    private val lock = Any()

    fun isValid(file: File, verifier: (File) -> Boolean): Boolean = isValid(file, null, verifier)

    fun isValid(file: File, trustedRoot: Path?, verifier: (File) -> Boolean): Boolean {
        val path = try { file.toPath() } catch (_: Exception) { return false }
        if (hasUnsafeCacheAncestor(path, trustedRoot)) return false
        val pre = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return false }
        if (!pre.isRegularFile || pre.isSymbolicLink || pre.isOther) return false
        val mtime = pre.lastModifiedTime(); val len = pre.size(); val fkey = pre.fileKey()
        val key = try { path.toAbsolutePath().normalize().toString() } catch (_: Exception) { return false }
        synchronized(lock) {
            val hit = map[key]
            if (hit != null && hit.mtime == mtime && hit.length == len && hit.fileKey == fkey) return hit.valid
        }
        val ok = verifier(file)
        val postUnsafe = hasUnsafeCacheAncestor(path, trustedRoot)
        val post = if (postUnsafe) null else try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { null }
        val unchanged = !postUnsafe && post != null && post.isRegularFile && !post.isSymbolicLink && !post.isOther &&
            post.lastModifiedTime() == mtime && post.size() == len && post.fileKey() == fkey
        synchronized(lock) { if (unchanged) map[key] = Entry(mtime, len, fkey, ok) else map.remove(key) }
        return unchanged && ok
    }

    private fun hasUnsafeCacheAncestor(path: Path, trustedRoot: Path?): Boolean {
        val abs = try { path.toAbsolutePath() } catch (_: Exception) { return true }
        if (WallpaperWeatherHelpers.isSymlinkOrJunction(abs)) return true
        if (WallpaperWeatherHelpers.hasDotDotSegment(abs)) {
            if (trustedRoot != null && WallpaperWeatherHelpers.hasDotDotSegment(trustedRoot)) return true
            val stopRaw = try { trustedRoot?.toAbsolutePath()?.normalize() } catch (_: Exception) { return true }
            val parts = abs.root?.let { root ->
                var acc = root
                for (i in 0 until abs.nameCount) {
                    val seg = abs.getName(i).toString()
                    if (seg == ".") continue
                    if (seg == "..") {
                        if (stopRaw != null && acc == stopRaw) return true
                        acc = acc.parent ?: return true
                        continue
                    }
                    acc = acc.resolve(seg)
                    if ((stopRaw == null || (acc.startsWith(stopRaw) && acc != stopRaw)) && WallpaperWeatherHelpers.isSymlinkOrJunction(acc)) return true
                }
                acc
            } ?: return true
            return WallpaperWeatherHelpers.hasUnsafeAncestor(parts, trustedRoot)
        }
        return WallpaperWeatherHelpers.hasUnsafeAncestor(abs, trustedRoot)
    }

    fun clear() = synchronized(lock) { map.clear() }
    fun size(): Int = synchronized(lock) { map.size }
}

/**
 * Чистые вспомогательные алгоритмы M8/M9 (0 android.* зависимостей):
 * JPEG-валидатор, ceiling-бюджет декодирования (power-of-2), center-crop, URL/SSRF, HTTP-дедлайн и NOFOLLOW-чтение.
 */
object WallpaperWeatherHelpers {

    const val MAX_DECODED_AXIS: Long = 16_384L
    const val MAX_CENTER_CROP_SCALE: Double = 64.0
    const val MAX_HTTP_URL_CHARS: Int = 4096
    private const val MAX_ZERO_READS = HttpDeadlineSupport.MAX_ZERO_READS
    private const val FNV64_OFFSET: Long = -3750763034362895579L
    private const val FNV64_PRIME: Long = 1099511628211L
    private val TRUSTED_OS_SYMLINK_ROOTS = setOf("/sdcard", "/mnt/sdcard", "/data/data", "/data/user/0", "/storage/self/primary")
    private val HTML_SCRIPT_STYLE_REGEX = Regex("(?is)<(script|style)\\b[^>]*>(?:.*?)</\\1>|<(?i:script|style)\\b[^>]*>.*$")
    private val HTML_TAG_REGEX = Regex("<[^>]*>|<[^>]*$")
    private val HTML_ENTITY_REGEX = Regex("&(?:#x([0-9a-fA-F]{1,6})|#([0-9]{1,7})|([a-zA-Z]{2,10}));")
    private val MULTI_WS_REGEX = Regex("\\s+")
    @Volatile internal var dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }

    fun fnv64String(s: String): Long {
        var h = FNV64_OFFSET
        for (i in 0 until s.length) {
            val ch = s[i].code
            h = ((h xor (ch and 0xFF).toLong()) * FNV64_PRIME xor ((ch ushr 8) and 0xFF).toLong()) * FNV64_PRIME
        }
        return (h xor 0xFFL) * FNV64_PRIME
    }

    fun hasDotDotSegment(p: Path): Boolean {
        for (i in 0 until p.nameCount) if (p.getName(i).toString() == "..") return true
        return false
    }

    fun isSymlinkOrJunction(p: Path): Boolean {
        if (WebRemoteProtocol.isSymlinkPath(p) || Files.isSymbolicLink(p)) return true
        return try {
            val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            a.isSymbolicLink || (a.isDirectory && a.isOther)
        } catch (_: Exception) { false }
    }

    fun hasSymlinkAncestor(p: Path): Boolean {
        if (hasDotDotSegment(p) || isSymlinkOrJunction(p)) return true
        var cur: Path? = try { p.toAbsolutePath().normalize() } catch (_: Exception) { return true }
        while (cur != null) {
            if (cur.parent == null) return false
            if (cur.toString().replace('\\', '/') in TRUSTED_OS_SYMLINK_ROOTS) return false
            if (isSymlinkOrJunction(cur)) return true
            cur = cur.parent
        }
        return false
    }

    fun hasUnsafeAncestor(path: Path, trustedRoot: Path? = null): Boolean {
        if (hasDotDotSegment(path) || isSymlinkOrJunction(path)) return true
        if (trustedRoot == null) return hasSymlinkAncestor(path)
        if (hasDotDotSegment(trustedRoot)) return true
        val norm = try { path.toAbsolutePath().normalize() } catch (_: Exception) { return true }
        val normRoot = try { trustedRoot.toAbsolutePath().normalize() } catch (_: Exception) { return true }
        val stopRoot = if (norm.startsWith(normRoot)) normRoot else {
            val realRoot = try { normRoot.toRealPath() } catch (_: Exception) { return true }
            if (!norm.startsWith(realRoot)) return true else realRoot
        }
        var cur: Path? = norm
        while (cur != null) { if (cur == stopRoot) return false; if (isSymlinkOrJunction(cur)) return true; cur = cur.parent }
        return true
    }

    @JvmOverloads
    fun isSafeNonSymlinkDir(dir: File, trustedRoot: Path? = null): Boolean {
        val p = try { dir.toPath() } catch (_: Exception) { return false }
        if (hasUnsafeAncestor(p, trustedRoot)) return false
        val a = try { Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return false }
        return a.isDirectory && !a.isSymbolicLink && !a.isOther
    }

    @JvmOverloads
    fun isSafeRegularFile(file: File, trustedRoot: Path? = null): Boolean {
        val p = try { file.toPath() } catch (_: Exception) { return false }
        if (hasUnsafeAncestor(p, trustedRoot)) return false
        val a = try { Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return false }
        return a.isRegularFile && !a.isSymbolicLink && !a.isOther
    }

    fun stripHtmlToPlainText(raw: String, maxLen: Int): String {
        if (maxLen <= 0 || raw.isEmpty()) return ""
        val bounded = if (raw.length > 4096) raw.substring(0, 4096) else raw
        val noTags = HTML_TAG_REGEX.replace(HTML_SCRIPT_STYLE_REGEX.replace(bounded, " "), " ")
        val decoded = HTML_ENTITY_REGEX.replace(noTags) { m ->
            val hex = m.groupValues[1]; val dec = m.groupValues[2]; val name = m.groupValues[3].lowercase(Locale.ROOT)
            when {
                hex.isNotEmpty() -> decodeSafeHtmlCodePoint(hex.toIntOrNull(16))
                dec.isNotEmpty() -> decodeSafeHtmlCodePoint(dec.toIntOrNull(10))
                name == "amp" -> "&"; name == "quot" -> "\""; name == "apos" -> "'"; name == "nbsp" -> " "
                name == "copy" -> "©"; name == "ndash" -> "–"; name == "mdash" -> "—"
                name == "lt" || name == "gt" -> " "
                else -> ""
            }
        }
        return sanitizeAndTruncateText(MULTI_WS_REGEX.replace(decoded.replace('<', ' ').replace('>', ' '), " ").trim(), maxLen)
    }

    private fun decodeSafeHtmlCodePoint(cp: Int?): String =
        if (cp == null || cp !in 0x20..0x10FFFF || cp == '<'.code || cp == '>'.code || cp == 0x7F || cp in 0x80..0x9F || cp in 0xD800..0xDFFF) ""
        else String(Character.toChars(cp))

    internal fun isPublicDomainLicense(cleanLicense: String): Boolean {
        val lc = cleanLicense.lowercase(Locale.ROOT)
        return lc.contains("public domain") || lc == "pd" || lc.startsWith("pd-") || lc.startsWith("pd ") ||
            lc == "cc0" || lc.startsWith("cc0 ") || lc.startsWith("cc0-") || lc.contains("cc0 ")
    }

    fun formatAttributedCaption(title: String, artist: String, license: String, maxLen: Int = 120): String {
        val cleanTitle = sanitizeAndTruncateText(title, maxLen)
        val cleanArtist = stripHtmlToPlainText(artist, 48); val cleanLicense = stripHtmlToPlainText(license, 32)
        if (cleanArtist.isEmpty() && cleanLicense.isEmpty()) return cleanTitle
        val artistPart = if (cleanArtist.isEmpty()) "" else if (cleanArtist.startsWith("©") || isPublicDomainLicense(cleanLicense)) cleanArtist else "© $cleanArtist"
        val credit = when {
            artistPart.isNotEmpty() && cleanLicense.isNotEmpty() -> "$artistPart ($cleanLicense)"
            artistPart.isNotEmpty() -> artistPart
            else -> "($cleanLicense)"
        }
        if (cleanTitle.isEmpty()) return sanitizeAndTruncateText(credit, maxLen)
        val full = "$cleanTitle · $credit"
        if (full.length <= maxLen) return sanitizeAndTruncateText(full, maxLen)
        val availTitle = maxLen - credit.length - 3
        if (availTitle >= 8) sanitizeAndTruncateText(cleanTitle, availTitle).takeIf { it.isNotEmpty() }?.let { return sanitizeAndTruncateText("$it · $credit", maxLen) }
        return sanitizeAndTruncateText(credit, maxLen)
    }

    fun formatBingCaption(title: String, copyright: String, maxLen: Int = 120): String {
        val cleanTitle = sanitizeAndTruncateText(title, maxLen); val rawCopy = sanitizeAndTruncateText(copyright, 240)
        val parenIdx = if (rawCopy.endsWith(")")) rawCopy.lastIndexOf(" (") else -1
        val desc = if (parenIdx >= 0) rawCopy.substring(0, parenIdx).trim() else rawCopy
        val credit = if (parenIdx >= 0) rawCopy.substring(parenIdx + 1).trim() else ""
        val body = when {
            cleanTitle.isNotEmpty() && desc.isNotEmpty() && !desc.contains(cleanTitle, ignoreCase = true) -> "$cleanTitle · $desc"
            desc.isNotEmpty() -> desc
            else -> cleanTitle
        }
        if (credit.isEmpty()) return sanitizeAndTruncateText(body, maxLen)
        if (body.isEmpty()) return sanitizeAndTruncateText(credit, maxLen)
        val full = "$body $credit"
        if (full.length <= maxLen) return sanitizeAndTruncateText(full, maxLen)
        val availBody = maxLen - credit.length - 1
        if (availBody >= 8) sanitizeAndTruncateText(body, availBody).takeIf { it.isNotEmpty() }?.let { return sanitizeAndTruncateText("$it $credit", maxLen) }
        return sanitizeAndTruncateText(credit, maxLen)
    }

    fun isDecodeWithinPixelBudget(outW: Int, outH: Int, sampleSize: Int): Boolean {
        if (outW <= 0 || outH <= 0 || sampleSize <= 0) return false
        val s = Integer.highestOneBit(sampleSize).toLong()
        val sw = (outW.toLong() + s - 1L) / s; val sh = (outH.toLong() + s - 1L) / s
        return sw <= MAX_DECODED_AXIS && sh <= MAX_DECODED_AXIS && sw <= WallpaperSource.MAX_DECODE_PIXELS / sh
    }

    fun computeCenterCropSrcRect(srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray? {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return null
        val scale = maxOf(dstW.toDouble() / srcW.toDouble(), dstH.toDouble() / srcH.toDouble())
        if (!scale.isFinite() || scale > MAX_CENTER_CROP_SCALE) return null
        val dstAspect = dstW.toDouble() / dstH.toDouble(); val srcAspect = srcW.toDouble() / srcH.toDouble()
        val cropW = if (srcAspect > dstAspect) (srcH.toDouble() * dstAspect).roundToInt().coerceIn(1, srcW) else srcW
        val cropH = if (srcAspect > dstAspect) srcH else (srcW.toDouble() / dstAspect).roundToInt().coerceIn(1, srcH)
        val left = ((srcW - cropW) / 2).coerceIn(0, srcW - cropW); val top = ((srcH - cropH) / 2).coerceIn(0, srcH - cropH)
        return intArrayOf(left, top, left + cropW, top + cropH)
    }

    fun isLegalJpegStartMarker(marker: Int): Boolean = ImageContainerValidator.isLegalJpegStartMarker(marker)
    fun detectImageExtension(bytes: ByteArray): String? = ImageContainerValidator.detectImageExtension(bytes)

    @JvmOverloads
    fun hasValidJpegFileHeader(file: File, minBytes: Long, maxBytes: Long, trustedRoot: Path? = null): Boolean {
        if (minBytes < 0L || maxBytes < minBytes || !isSafeRegularFile(file, trustedRoot)) return false
        val path = try { file.toPath() } catch (_: Exception) { return false }
        val attrs = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return false }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther || attrs.size() !in minBytes..maxBytes) return false
        val head = ByteArray(16)
        val read = try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { s ->
                var off = 0; var zeros = 0
                while (off < head.size) {
                    val n = s.read(head, off, head.size - off); if (n < 0) break
                    if (n == 0) { if (++zeros > MAX_ZERO_READS) return false; continue }
                    zeros = 0; off += n
                }
                off
            }
        } catch (_: Exception) { return false }
        return ImageContainerValidator.hasValidJpegHeaderPrefix(head, read)
    }

    @JvmOverloads
    fun readBoundedFileBytes(file: File, minBytes: Long, maxBytes: Int, trustedRoot: Path? = null): ByteArray? {
        if (minBytes < 0L || maxBytes <= 0 || minBytes > maxBytes.toLong() || !isSafeRegularFile(file, trustedRoot)) return null
        val path = try { file.toPath() } catch (_: Exception) { return null }
        val attrs = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return null }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther || attrs.size() !in minBytes..maxBytes.toLong()) return null
        return try {
            val out = ByteArrayOutputStream(minOf(attrs.size().toInt(), 65_536))
            val buf = ByteArray(8192); var total = 0L; var zeros = 0
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { stream ->
                while (true) {
                    val n = stream.read(buf); if (n < 0) break
                    if (n == 0) { if (++zeros > MAX_ZERO_READS) return null; continue }
                    zeros = 0; total += n.toLong(); if (total > maxBytes.toLong()) return null
                    out.write(buf, 0, n)
                }
            }
            if (total < minBytes) null else out.toByteArray()
        } catch (_: Exception) { null }
    }

    /** O(1)-RAM потоковый структурный валидатор JPEG (делегирует в ImageContainerValidator). */
    class StreamingJpegValidator @JvmOverloads constructor(allowTrailingAfterEoi: Boolean = true) {
        private val core = ImageContainerValidator.StreamingJpegValidatorCore(allowTrailingAfterEoi)
        fun feed(buf: ByteArray, off: Int, len: Int): Boolean = core.feed(buf, off, len)
        fun isCompleteValid(): Boolean = core.isCompleteValid()
    }

    fun hasUrlControlChar(raw: String): Boolean = raw.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }

    fun isValidDnsHost(host: String): Boolean {
        val norm = host.lowercase(Locale.ROOT)
        if (norm.isEmpty() || norm.length > 253 || norm.startsWith('.') || norm.endsWith('.') || norm.contains("..")) return false
        for (lbl in norm.split('.')) {
            if (lbl.isEmpty() || lbl.length > 63 || lbl.first() == '-' || lbl.last() == '-') return false
            if (lbl.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }) return false
        }
        return true
    }

    private fun isForbiddenIpv4(b: ByteArray, off: Int = 0): Boolean {
        val a = b[off].toInt() and 0xFF; val x = b[off + 1].toInt() and 0xFF; val c = b[off + 2].toInt() and 0xFF
        return a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && (x and 0xC0) == 64) || (a == 169 && x == 254) ||
            (a == 172 && x in 16..31) || (a == 192 && x == 0 && (c == 0 || c == 2)) || (a == 192 && x == 168) ||
            (a == 198 && (x == 18 || x == 19 || (x == 51 && c == 100))) || (a == 203 && x == 0 && c == 113)
    }

    internal fun isForbiddenSsrfAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) return true
        val raw = addr.address ?: return true
        if (raw.size == 4) return isForbiddenIpv4(raw, 0)
        if (raw.size != 16) return true
        val b0 = raw[0].toInt() and 0xFF; val b1 = raw[1].toInt() and 0xFF
        if (raw.all { it == 0.toByte() }) return true
        if ((0 until 15).all { raw[it] == 0.toByte() } && raw[15] == 1.toByte()) return true
        if (b0 == 0xFF || (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80) || (b0 == 0xFE && (b1 and 0xC0) == 0xC0)) return true
        val isV4Mapped = (0 until 10).all { raw[it] == 0.toByte() } &&
            ((raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()) || (raw[10] == 0.toByte() && raw[11] == 0.toByte()))
        return if (isV4Mapped) isForbiddenIpv4(raw, 12) else false
    }

    private class PinnedDnsSslSocketFactory(
        private val delegate: SSLSocketFactory, private val sniHost: String,
        private val pinnedAddrs: List<InetAddress>, private val connectTimeoutMs: Int
    ) : SSLSocketFactory() {
        private inner class PinnedTcpSocket : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val ep = endpoint as? InetSocketAddress ?: throw IOException("Unsupported endpoint")
                val target = pinnedAddrs.firstOrNull()?.takeUnless { isForbiddenSsrfAddress(it) } ?: throw IOException("SSRF target blocked")
                super.connect(InetSocketAddress(target, ep.port), if (timeout > 0) timeout else connectTimeoutMs.coerceAtLeast(1000))
            }
        }
        private fun isPinnedSafePeer(peer: InetAddress?): Boolean {
            val raw = peer?.address ?: return false
            return !isForbiddenSsrfAddress(peer) && pinnedAddrs.any { it.address?.contentEquals(raw) == true }
        }
        private fun openPinned(port: Int, localAddr: InetAddress? = null, localPort: Int = 0): Socket {
            val tcp = PinnedTcpSocket()
            try {
                if (localAddr != null) tcp.bind(InetSocketAddress(localAddr, localPort))
                tcp.connect(InetSocketAddress(pinnedAddrs[0], port), connectTimeoutMs.coerceAtLeast(1000))
                return createSocket(tcp, sniHost, port, true)
            } catch (t: Throwable) { try { tcp.close() } catch (_: Throwable) {}; throw t }
        }
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = PinnedTcpSocket()
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            if (!s.isConnected || !isPinnedSafePeer(s.inetAddress)) {
                try { s.close() } catch (_: Throwable) {}; throw IOException("Unpinned/SSRF peer blocked")
            }
            return delegate.createSocket(s, sniHost, port, autoClose)
        }
        override fun createSocket(host: String, port: Int): Socket = openPinned(port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = openPinned(port, localHost, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = openPinned(port)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = openPinned(port, localAddress, localPort)
    }

    private fun pinnedHv(orig: HostnameVerifier, host: String): HostnameVerifier = HostnameVerifier { _, sess -> orig.verify(host, sess) }

    internal fun prepareOutboundConnection(conn: HttpURLConnection, urlStr: String, requireHttps: Boolean): Boolean {
        val host = try { URL(urlStr).host?.lowercase(Locale.ROOT).orEmpty() } catch (_: Throwable) { "" }
        if (host.isEmpty()) return false
        if (!requireHttps && (host == "127.0.0.1" || host == "localhost")) return true
        val addrs = (try { dnsResolver(host) } catch (_: Throwable) { return false }).toList()
        if (addrs.isEmpty() || addrs.any { isForbiddenSsrfAddress(it) }) return false
        if (conn is HttpsURLConnection) {
            try {
                conn.sslSocketFactory = PinnedDnsSslSocketFactory(conn.sslSocketFactory, host, addrs, conn.connectTimeout)
                conn.hostnameVerifier = pinnedHv(conn.hostnameVerifier, host)
            } catch (_: Throwable) { return false }
        }
        return true
    }

    fun isAllowedHttpUrl(urlStr: String, allowedHosts: Set<String>, requireHttps: Boolean): Boolean {
        if (urlStr.isEmpty() || urlStr.length > MAX_HTTP_URL_CHARS ||
            urlStr.any { it.code <= 0x20 || it.code == 0x7F || it.code in 0x80..0x9F || it == '\\' }
        ) return false
        val schemeEnd = urlStr.indexOf("://"); if (schemeEnd <= 0) return false
        val afterScheme = urlStr.substring(schemeEnd + 3)
        val authEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
        val rawAuthority = afterScheme.substring(0, authEnd)
        if (rawAuthority.isEmpty() || rawAuthority.contains('@') || rawAuthority.endsWith(':') || rawAuthority.contains(":/")) return false
        val colonIdx = rawAuthority.indexOf(':')
        if (colonIdx >= 0) {
            if (rawAuthority.indexOf(':', colonIdx + 1) >= 0) return false
            val portStr = rawAuthority.substring(colonIdx + 1)
            if (portStr.isEmpty() || portStr.length > 5 || portStr[0] == '0' || !portStr.all { it in '0'..'9' }) return false
            if ((portStr.toIntOrNull() ?: return false) !in 1..65535) return false
        }
        val uri = try { URI(urlStr) } catch (_: Throwable) { return false }
        val parsed = try { URL(urlStr) } catch (_: Throwable) { return false }
        val proto = parsed.protocol.lowercase(Locale.ROOT)
        if (!uri.scheme.equals(proto, ignoreCase = true) || (parsed.port != -1 && parsed.port !in 1..65535)) return false
        if (requireHttps) { if (proto != "https" || (parsed.port != -1 && parsed.port != 443)) return false }
        else if (proto != "http" && proto != "https") return false
        if (parsed.userInfo != null || uri.rawUserInfo != null) return false
        val uriHost = uri.host ?: return false; val urlHost = parsed.host ?: return false
        if (!uriHost.equals(urlHost, ignoreCase = true) || uri.port != parsed.port) return false
        val host = urlHost.lowercase(Locale.ROOT)
        return !host.endsWith('.') && isValidDnsHost(host) && host in allowedHosts
    }

    /** Настенный дедлайн для HttpURLConnection (делегирует в HttpDeadlineSupport). */
    class HttpDeadlineGuard(conn: HttpURLConnection, totalTimeoutMs: Long) : AutoCloseable {
        private val core = HttpDeadlineSupport.HttpDeadlineGuardCore(conn, totalTimeoutMs)
        fun wrapStream(stream: InputStream): InputStream = core.wrapStream(stream)
        fun remainingMs(): Long = core.remainingMs()
        fun isTimedOut(): Boolean = core.isTimedOut()
        override fun close() = core.close()
    }

    fun readBoundedUtf8(input: InputStream, maxBytes: Int, totalTimeoutMs: Long): String? =
        HttpDeadlineSupport.readBoundedUtf8(input, maxBytes, totalTimeoutMs)
}

/** Метаданные часового пояса города, ISO-дат и эпох прогноза погоды (без смешения device TZ и city TZ). */
data class WeatherForecastMeta(
    val timezoneId: String, val utcOffsetSeconds: Int?, val dailyIsoDates: List<String>,
    val dailySunTimes: Map<String, Pair<String, String>>, val hourlyEpochMs: List<Long>,
    val baseCityEpochMs: Long, val hasCurrentTime: Boolean
)

object WeatherTimeCodec {
    private const val MAX_META_CACHE = 512; private const val MAX_OFFSET_SEC = 18 * 3600
    private const val RTC_SKEW_THRESHOLD_MS = 2L * 3_600_000L; private const val MIN_SANE_EPOCH_MS = 1_577_836_800_000L
    private val LOCALE_RU: Locale = Locale.forLanguageTag("ru")
    private val HHMM_ONLY_REGEX = Regex("^([01]\\d|2[0-3]):([0-5]\\d)(?::[0-5]\\d)?$")
    private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val ISO_LOCAL_DT_REGEX = Regex("^(\\d{4}-\\d{2}-\\d{2})T([01]\\d|2[0-3]):([0-5]\\d)(?::([0-5]\\d)(?:\\.\\d{1,9})?)?$")
    private val ISO_OFFSET_DT_REGEX = Regex("^(\\d{4}-\\d{2}-\\d{2})T([01]\\d|2[0-3]):([0-5]\\d)(?::([0-5]\\d)(?:\\.\\d{1,9})?)?(Z|[+-](?:(?:0\\d|1[0-7]):[0-5]\\d|18:00))$")
    private val COMPACT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, d MMM", LOCALE_RU)
    private val HHMM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    private class IdentityWeakKey(referent: WeatherSnapshot, queue: ReferenceQueue<WeatherSnapshot>?) : WeakReference<WeatherSnapshot>(referent, queue) {
        val identityHash: Int = System.identityHashCode(referent)
        override fun hashCode(): Int = identityHash
        override fun equals(other: Any?): Boolean = this === other || (other is IdentityWeakKey && get().let { a -> a != null && a === other.get() })
    }
    private val metaLock = Any(); private val metaQueue = ReferenceQueue<WeatherSnapshot>()
    private val metaCache = object : LinkedHashMap<IdentityWeakKey, WeatherForecastMeta>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<IdentityWeakKey, WeatherForecastMeta>?): Boolean = size > MAX_META_CACHE
    }
    private fun drainMetaQueueLocked() { while (true) metaCache.remove(metaQueue.poll() ?: break) }
    fun attachMeta(snap: WeatherSnapshot, meta: WeatherForecastMeta) = synchronized(metaLock) { drainMetaQueueLocked(); metaCache[IdentityWeakKey(snap, metaQueue)] = meta }
    fun resolveSnapshotMeta(snap: WeatherSnapshot): WeatherForecastMeta? = synchronized(metaLock) { drainMetaQueueLocked(); metaCache[IdentityWeakKey(snap, null)] }
    internal fun lookupMeta(snap: WeatherSnapshot): WeatherForecastMeta? = resolveSnapshotMeta(snap)
    fun clearMetaCacheForTest() = synchronized(metaLock) { metaCache.clear(); while (metaQueue.poll() != null) Unit }

    fun resolveCityZone(timezoneId: String?, utcOffsetSeconds: Int?): ZoneId {
        val cleanTz = timezoneId?.trim().orEmpty()
        val isGenericUtc = cleanTz.equals("UTC", true) || cleanTz.equals("GMT", true) || cleanTz.equals("Etc/UTC", true) || cleanTz.equals("Etc/GMT", true)
        if (cleanTz.isNotEmpty() && (!isGenericUtc || utcOffsetSeconds == null || utcOffsetSeconds == 0)) {
            try { ZoneId.of(cleanTz) } catch (_: Throwable) { null }?.let { return it }
        }
        return if (utcOffsetSeconds != null && utcOffsetSeconds in -MAX_OFFSET_SEC..MAX_OFFSET_SEC) ZoneOffset.ofTotalSeconds(utcOffsetSeconds) else ZoneOffset.UTC
    }
    fun formatEpochHm(epochMs: Long, zone: ZoneId): String = HHMM_FMT.format(Instant.ofEpochMilli(epochMs).atZone(zone))
    fun parseLocalDateOrNull(isoDate: String): LocalDate? = if (!ISO_DATE_REGEX.matches(isoDate)) null else try { LocalDate.parse(isoDate) } catch (_: Throwable) { null }

    fun extractIsoTime(raw: String?): String {
        val t = raw?.trim().orEmpty(); if (t.isEmpty()) return ""
        if (t.contains('T')) {
            val m = ISO_LOCAL_DT_REGEX.matchEntire(t) ?: ISO_OFFSET_DT_REGEX.matchEntire(t) ?: return ""
            return if (parseLocalDateOrNull(m.groupValues[1]) == null) "" else "${m.groupValues[2]}:${m.groupValues[3]}"
        }
        val hm = HHMM_ONLY_REGEX.matchEntire(t) ?: return ""
        return "${hm.groupValues[1]}:${hm.groupValues[2]}"
    }
    fun extractIsoDate(raw: String?): String {
        val t = raw?.trim().orEmpty(); if (t.isEmpty()) return ""
        val datePart = if (t.contains('T')) (ISO_LOCAL_DT_REGEX.matchEntire(t) ?: ISO_OFFSET_DT_REGEX.matchEntire(t))?.groupValues?.get(1) ?: return ""
        else if (ISO_DATE_REGEX.matches(t)) t else return ""
        return if (parseLocalDateOrNull(datePart) != null) datePart else ""
    }

    fun formatCompactIsoDate(isoDate: String): String {
        val d = parseLocalDateOrNull(isoDate) ?: return isoDate
        val raw = COMPACT_DATE_FMT.format(d).replace(".", "").trim()
        return if (raw.isEmpty()) isoDate else (raw.substring(0, 1).uppercase(LOCALE_RU) + raw.substring(1)).take(16)
    }

    fun resolveDayLabel(isoDate: String, todayIsoDate: String, fallbackIndex: Int = -1): String {
        val target = parseLocalDateOrNull(isoDate); val today = parseLocalDateOrNull(todayIsoDate)
        if (target != null && today != null) {
            return when (ChronoUnit.DAYS.between(today, target)) { 0L -> "Сегодня"; 1L -> "Завтра"; else -> formatCompactIsoDate(isoDate) }
        }
        return when (fallbackIndex) { 0 -> "Сегодня"; 1 -> "Завтра"; else -> formatCompactIsoDate(isoDate) }
    }

    fun parseCityEpochMs(isoDateTime: String, zone: ZoneId, exactOffsetSec: Int? = null, prevEpochMs: Long = Long.MIN_VALUE): Long? {
        val clean = isoDateTime.trim(); if (clean.isEmpty()) return null
        if (ISO_OFFSET_DT_REGEX.matches(clean)) return try { OffsetDateTime.parse(clean).toInstant().toEpochMilli() } catch (_: Throwable) { null }
        if (!ISO_LOCAL_DT_REGEX.matches(clean)) return null
        val ldt = try { LocalDateTime.parse(clean) } catch (_: Throwable) { return null }
        val offsets = zone.rules.getValidOffsets(ldt)
        val instant = when {
            offsets.size == 1 -> ldt.toInstant(offsets[0])
            offsets.size >= 2 -> {
                val matched = if (exactOffsetSec != null) offsets.firstOrNull { it.totalSeconds == exactOffsetSec } else null
                if (matched != null) ldt.toInstant(matched)
                else if (prevEpochMs != Long.MIN_VALUE) {
                    val earlier = ldt.toInstant(offsets[0])
                    if (earlier.toEpochMilli() > prevEpochMs) earlier else ldt.toInstant(offsets.last())
                } else ldt.toInstant(offsets[0])
            }
            else -> ldt.atZone(zone).toInstant()
        }
        return instant.toEpochMilli()
    }

    fun floorToLocalHourEpochMs(isoDateTime: String, zone: ZoneId, exactOffsetSec: Int? = null): Long? {
        val ep = parseCityEpochMs(isoDateTime, zone, exactOffsetSec) ?: return null
        return Instant.ofEpochMilli(ep).atZone(zone).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
    }

    private fun resolveEffectiveNowMs(meta: WeatherForecastMeta, fetchedAtMs: Long, nowEpochMs: Long): Long {
        if (!meta.hasCurrentTime || meta.baseCityEpochMs < MIN_SANE_EPOCH_MS) return nowEpochMs
        if (nowEpochMs < MIN_SANE_EPOCH_MS) {
            val elapsed = if (fetchedAtMs >= 0L && nowEpochMs > fetchedAtMs) nowEpochMs - fetchedAtMs else 0L
            return meta.baseCityEpochMs + elapsed
        }
        if (fetchedAtMs < 0L) return nowEpochMs
        val skewAtFetch = fetchedAtMs < MIN_SANE_EPOCH_MS || abs(fetchedAtMs - meta.baseCityEpochMs) > RTC_SKEW_THRESHOLD_MS
        if (!skewAtFetch) return nowEpochMs
        if (fetchedAtMs >= MIN_SANE_EPOCH_MS && fetchedAtMs < meta.baseCityEpochMs) {
            return if (nowEpochMs < meta.baseCityEpochMs) meta.baseCityEpochMs + maxOf(0L, nowEpochMs - fetchedAtMs) else nowEpochMs
        }
        val distFromFetch = if (nowEpochMs >= fetchedAtMs) nowEpochMs - fetchedAtMs else fetchedAtMs - nowEpochMs
        val deltaFromBase = if (nowEpochMs >= meta.baseCityEpochMs) nowEpochMs - meta.baseCityEpochMs else meta.baseCityEpochMs - nowEpochMs
        return if (distFromFetch < deltaFromBase) meta.baseCityEpochMs + maxOf(0L, nowEpochMs - fetchedAtMs) else nowEpochMs
    }

    fun resolveDynamicSnapshot(snap: WeatherSnapshot, nowEpochMs: Long = System.currentTimeMillis()): WeatherSnapshot {
        val meta = resolveSnapshotMeta(snap) ?: return snap
        if (!meta.hasCurrentTime && meta.timezoneId.isEmpty() && meta.utcOffsetSeconds == null) return snap
        val zone = resolveCityZone(meta.timezoneId, meta.utcOffsetSeconds)
        val cityNow = Instant.ofEpochMilli(resolveEffectiveNowMs(meta, snap.fetchedAtMs, nowEpochMs)).atZone(zone)
        val todayDate = cityNow.toLocalDate(); val todayIso = todayDate.toString()
        val hourFloorMs = cityNow.withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()

        val newDaily = ArrayList<DailyForecast>(snap.daily.size); val newDailyIsos = ArrayList<String>(snap.daily.size)
        for (i in snap.daily.indices) {
            val d = snap.daily[i]; val iso = meta.dailyIsoDates.getOrNull(i).orEmpty()
            val itemDate = parseLocalDateOrNull(iso)
            if (itemDate != null && itemDate.isBefore(todayDate)) continue
            val lbl = if (itemDate != null) resolveDayLabel(iso, todayIso, i) else d.dayLabel
            newDaily.add(if (lbl == d.dayLabel) d else d.copy(dayLabel = lbl))
            newDailyIsos.add(iso)
        }
        val newHourly = ArrayList<HourlyForecast>(snap.hourly.size); val newHourlyEpochs = ArrayList<Long>(snap.hourly.size)
        for (i in snap.hourly.indices) {
            val ep = meta.hourlyEpochMs.getOrNull(i)
            if (ep != null && ep < hourFloorMs) continue
            newHourly.add(snap.hourly[i])
            if (ep != null) newHourlyEpochs.add(ep)
        }
        val sunPair = meta.dailySunTimes[todayIso]
        val newSunrise = sunPair?.first ?: snap.sunrise; val newSunset = sunPair?.second ?: snap.sunset
        val todayDailyIdx = newDailyIsos.indexOf(todayIso)
        val todayDailyPrecip = if (todayDailyIdx >= 0) newDaily.getOrNull(todayDailyIdx)?.precipProb?.takeIf { it >= 0 } else null
        val rolled = newDaily != snap.daily || newHourly != snap.hourly
        val newPrecipProb = if (rolled) {
            newHourly.firstOrNull()?.precipProb?.takeIf { it >= 0 }
                ?: todayDailyPrecip
                ?: if (snap.hourly.any { it.precipProb >= 0 } || snap.daily.any { it.precipProb >= 0 }) -1 else snap.precipProb
        } else snap.precipProb

        if (!rolled && newSunrise == snap.sunrise && newSunset == snap.sunset && newPrecipProb == snap.precipProb) return snap
        val projected = snap.copy(daily = newDaily, hourly = newHourly, sunrise = newSunrise, sunset = newSunset, precipProb = newPrecipProb)
        attachMeta(projected, meta.copy(dailyIsoDates = newDailyIsos, hourlyEpochMs = newHourlyEpochs))
        return projected
    }

    fun formatUpdatedTime(snap: WeatherSnapshot): String {
        val meta = resolveSnapshotMeta(snap)
        val zone = if (meta != null) resolveCityZone(meta.timezoneId, meta.utcOffsetSeconds) else ZoneId.systemDefault()
        val epochMs = when {
            meta != null && meta.hasCurrentTime &&
                (snap.fetchedAtMs < MIN_SANE_EPOCH_MS || abs(snap.fetchedAtMs - meta.baseCityEpochMs) > RTC_SKEW_THRESHOLD_MS) ->
                meta.baseCityEpochMs
            snap.fetchedAtMs > 0L -> snap.fetchedAtMs
            else -> return ""
        }
        return HHMM_FMT.format(Instant.ofEpochMilli(epochMs).atZone(zone))
    }
}
