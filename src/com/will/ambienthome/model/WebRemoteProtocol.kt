package com.will.ambienthome.model

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Чистые валидаторы HTTP-протокола, файловых сигнатур и per-IP rate limiter для LAN Web-пульта.
 * 0 Android-зависимостей (100% JVM-тестируемость).
 */
object WebRemoteProtocol {

    const val MAX_JSON_BYTES = 64 * 1024; const val MAX_BACKUP_BYTES = 256 * 1024
    const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024; const val MAX_SCREENSHOT_BYTES = 8 * 1024 * 1024
    const val MAX_URI_BYTES = 8 * 1024; const val MAX_OPEN_URL_BYTES = 2048
    const val MAX_AUTH_FAILURES = 5; const val AUTH_LOCKOUT_MS = 15_000L
    const val GLOBAL_AUTH_MAX_FAILURES = 30; const val GLOBAL_AUTH_WINDOW_MS = 60_000L; const val GLOBAL_AUTH_LOCKOUT_MS = 30_000L
    const val MAX_RATE_LIMIT_IPS = 64; const val MAX_TEXT_CHARS = 2000; const val MIN_UPLOAD_IMAGE_BYTES = 64
    const val MAX_IMAGE_AXIS = ImageContainerValidator.MAX_IMAGE_AXIS
    const val MAX_IMAGE_PIXELS = ImageContainerValidator.MAX_IMAGE_PIXELS
    private const val MAX_QUERY_PARAMS = 64
    private const val MIN_PNG_BYTES = ImageContainerValidator.MIN_PNG_BYTES
    private const val MAX_ZERO_READS = 16

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val SAFE_FILENAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}\\.(jpg|jpeg|png|webp)$")
    private val WINDOWS_RESERVED_BASENAME_REGEX = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])$")
    private val QVALUE_REGEX = Regex("^(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)$")
    private val TOKEN_CHAR = BooleanArray(128) { i -> val c = i.toChar(); c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~" }
    private val MONO_ORIGIN_NS = System.nanoTime()

    @Volatile
    @get:JvmName("getIsSymlinkPath")
    @set:JvmName("setIsSymlinkPath")
    internal var isSymlinkPath: (Path) -> Boolean = { Files.isSymbolicLink(it) }

    fun isSymlinkOrJunctionPath(p: Path): Boolean {
        if (isSymlinkPath(p) || Files.isSymbolicLink(p)) return true
        return try {
            val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            a.isSymbolicLink || (a.isDirectory && a.isOther)
        } catch (_: Exception) { false }
    }

    /**
     * Потокобезопасный fail-closed rate limiter (V-01 P0):
     * - IPv6 канонизируется по /64 префиксу (::ffff:a.b.c.d -> IPv4, ::1 -> ::1);
     * - активные блокировки НИКОГДА не вытесняются (при заполнении 64/64 -> fail-closed 429);
     * - глобальный кросс-IP лимит (30 ошибок / 60с -> 30с глобальный cooldown).
     */
    class IpRateLimiter(
        maxFailures: Int = MAX_AUTH_FAILURES,
        lockoutMs: Long = AUTH_LOCKOUT_MS,
        maxEntries: Int = MAX_RATE_LIMIT_IPS,
        globalMaxFailures: Int = GLOBAL_AUTH_MAX_FAILURES,
        globalWindowMs: Long = GLOBAL_AUTH_WINDOW_MS,
        globalLockoutMs: Long = GLOBAL_AUTH_LOCKOUT_MS,
        private val clockMs: () -> Long = { (System.nanoTime() - MONO_ORIGIN_NS) / 1_000_000L }
    ) {
        private val failureLimit = maxFailures.coerceAtLeast(1); private val lockoutDurationMs = lockoutMs.coerceAtLeast(1L)
        private val capacity = maxEntries.coerceAtLeast(1); private val globalFailureLimit = globalMaxFailures.coerceAtLeast(1)
        private val globalWindowDurationMs = globalWindowMs.coerceAtLeast(1L); private val globalLockoutDurationMs = globalLockoutMs.coerceAtLeast(1L)

        private class Entry(var failures: Int = 0, var locked: Boolean = false, var lockoutStartMs: Long = 0L)
        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
        private val globalFailTimes = java.util.ArrayDeque<Long>()
        private var globalLocked: Boolean = false; private var globalLockoutStartMs: Long = 0L
        private var clockInit: Boolean = false; private var lastNowMs: Long = 0L

        private fun nowLocked(): Long {
            val raw = clockMs()
            if (!clockInit) { clockInit = true; lastNowMs = raw; return raw }
            if (raw > lastNowMs) lastNowMs = raw
            return lastNowMs
        }
        private fun remainingMs(now: Long, start: Long, durationMs: Long): Long {
            if (now < start) return durationMs
            val elapsed = now - start
            return if (elapsed < 0L) 0L else (durationMs - elapsed).coerceAtLeast(0L)
        }
        private fun ceilSecondsSat(remMs: Long): Int =
            ((remMs / 1000L) + if (remMs % 1000L > 0L) 1L else 0L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

        @Synchronized
        fun isLocked(remoteIp: String): Boolean {
            val now = nowLocked()
            if (isGlobalLockedLocked(now)) return true
            val existing = entries[normalizeIpKey(remoteIp)]
            if (existing != null) return existing.locked && remainingMs(now, existing.lockoutStartMs, lockoutDurationMs) > 0L
            if (entries.size >= capacity) {
                pruneExpiredLocked(now)
                if (entries.size >= capacity && entries.values.all { it.locked }) return true
            }
            return false
        }

        @Synchronized
        fun retryAfterSec(remoteIp: String): Int {
            val now = nowLocked()
            val gRem = if (isGlobalLockedLocked(now)) remainingMs(now, globalLockoutStartMs, globalLockoutDurationMs) else 0L
            val existing = entries[normalizeIpKey(remoteIp)]
            val ipRem = if (existing != null && existing.locked) remainingMs(now, existing.lockoutStartMs, lockoutDurationMs) else 0L
            var capRem = 0L
            if (gRem == 0L && ipRem == 0L && existing == null && entries.size >= capacity) {
                pruneExpiredLocked(now)
                if (entries.size >= capacity && entries.values.all { it.locked }) {
                    capRem = entries.values.minOfOrNull { remainingMs(now, it.lockoutStartMs, lockoutDurationMs) } ?: 0L
                }
            }
            val rem = maxOf(gRem, ipRem, capRem)
            return if (rem > 0L) ceilSecondsSat(rem) else 0
        }

        @Synchronized
        fun evaluate(remoteIp: String, isAuthorized: () -> Boolean): Int {
            val now = nowLocked()
            if (isGlobalLockedLocked(now)) return 429
            val key = normalizeIpKey(remoteIp); val existing = entries[key]
            if (existing != null && existing.locked) {
                if (remainingMs(now, existing.lockoutStartMs, lockoutDurationMs) > 0L) return 429
                existing.locked = false; existing.failures = 0
            }
            if (existing == null && entries.size >= capacity) {
                pruneExpiredLocked(now)
                if (entries.size >= capacity && entries.values.all { it.locked }) return 429
            }
            if (isAuthorized()) { entries.remove(key); return 0 }
            recordGlobalFailure(now)
            val entry = existing ?: run { if (!evictToFit(now)) return 429; Entry().also { entries[key] = it } }
            if (++entry.failures >= failureLimit) { entry.locked = true; entry.lockoutStartMs = now }
            return 401
        }

        @Synchronized fun trackedIpCount(): Int = entries.size
        private fun isGlobalLockedLocked(now: Long): Boolean {
            if (!globalLocked) return false
            if (remainingMs(now, globalLockoutStartMs, globalLockoutDurationMs) > 0L) return true
            globalLocked = false; globalFailTimes.clear(); return false
        }
        private fun recordGlobalFailure(now: Long) {
            while (globalFailTimes.isNotEmpty() && remainingMs(now, globalFailTimes.peekFirst()!!, globalWindowDurationMs) == 0L) globalFailTimes.pollFirst()
            globalFailTimes.addLast(now)
            if (globalFailTimes.size >= globalFailureLimit) { globalLocked = true; globalLockoutStartMs = now; globalFailTimes.clear() }
        }
        private fun pruneExpiredLocked(now: Long) {
            val it = entries.entries.iterator()
            while (it.hasNext()) { val e = it.next().value; if (e.locked && remainingMs(now, e.lockoutStartMs, lockoutDurationMs) == 0L) it.remove() }
        }
        private fun evictToFit(now: Long): Boolean {
            if (entries.size < capacity) return true
            pruneExpiredLocked(now)
            if (entries.size < capacity) return true
            val it = entries.entries.iterator()
            while (entries.size >= capacity && it.hasNext()) if (!it.next().value.locked) it.remove()
            return entries.size < capacity
        }
        internal fun normalizeIpKey(raw: String): String = canonicalizeRateLimitKey(raw)
    }

    fun hasControlChar(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }
    internal fun hasForbiddenTextChar(s: String): Boolean = s.any {
        val c = it.code; c < 0x20 || c == 0x7F || c in 0x80..0x9F || c == 0x2028 || c == 0x2029 || c in 0x202A..0x202E || c in 0x2066..0x2069
    }
    fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) { null }

    /** Сравнение строк за постоянное время (защита от timing-атак на PIN). */
    fun constantTimeEquals(expected: String, actual: String): Boolean {
        val a = expected.toByteArray(Charsets.UTF_8); val b = actual.toByteArray(Charsets.UTF_8)
        var diff = a.size xor b.size
        for (i in 0 until maxOf(a.size, b.size)) diff = diff or ((if (i < a.size) a[i].toInt() else 0) xor (if (i < b.size) b[i].toInt() else 0))
        return diff == 0 && a.isNotEmpty()
    }
    fun isValidPackageName(pkg: String): Boolean = pkg.length in 3..128 && SAFE_PKG_REGEX.matches(pkg)
    fun extractWallpaperFilename(headers: Map<String, String>, query: Map<String, String>): String? {
        var headerVal: String? = null; var seen = 0
        for ((k, v) in headers) if (k.equals("X-Filename", ignoreCase = true)) { seen++; headerVal = v }
        return if (seen > 1) null else sanitizeWallpaperFilename(headerVal ?: query["name"].orEmpty())
    }

    private fun asciiLower(s: String): String {
        var hasUpper = false
        for (i in 0 until s.length) if (s[i] in 'A'..'Z') { hasUpper = true; break }
        if (!hasUpper) return s
        val out = CharArray(s.length)
        for (i in 0 until s.length) {
            val ch = s[i]
            out[i] = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
        }
        return String(out)
    }

    /** Строгая санитизация имени файла обоев: только ASCII jpg/jpeg/png/webp; запрещает U+212A, .., /, \, пробелы и CTL. */
    fun sanitizeWallpaperFilename(raw: String): String? {
        if (hasControlChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty() || trimmed.length > 70 || trimmed.any { it.code !in 0x21..0x7E } ||
            trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')
        ) return null
        val lower = asciiLower(trimmed)
        if (!SAFE_FILENAME_REGEX.matches(lower)) return null
        val dot = trimmed.lastIndexOf('.'); val stem = trimmed.substring(0, dot)
        if (WINDOWS_RESERVED_BASENAME_REGEX.matches(asciiLower(stem))) return null
        return "$stem.${lower.substring(dot + 1)}"
    }

    fun isPngMagic(bytes: ByteArray): Boolean = ImageContainerValidator.isPngMagic(bytes)

    /** Проверка сигнатурных байтов JPEG (FF D8 FF), PNG (89 50 4E 47...) или WebP (RIFF....WEBP). */
    internal fun imageMagicMinBytes(safeFileName: String?): Int = when (safeFileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> 3
        "png" -> 8
        "webp" -> 12
        else -> 0
    }

    fun hasValidImageMagic(bytes: ByteArray, safeFileName: String): Boolean = when (safeFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> bytes.size >= 3 && u8(bytes, 0) == 0xFF && u8(bytes, 1) == 0xD8 && u8(bytes, 2) == 0xFF
        "png" -> isPngMagic(bytes)
        "webp" -> bytes.size >= 12 && ImageContainerValidator.hasAscii4(bytes, 0, 'R', 'I', 'F', 'F') && ImageContainerValidator.hasAscii4(bytes, 8, 'W', 'E', 'B', 'P')
        else -> false
    }

    private fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF

    /** Структурная проверка PNG (W3C PNG §5.4-5.6, §11.2): делегирует в ImageContainerValidator. */
    fun isValidPngStructure(bytes: ByteArray): Boolean = ImageContainerValidator.isValidPngStructure(bytes)

    private fun isValidJpegStructure(bytes: ByteArray): Boolean = ImageContainerValidator.isValidJpegStructure(bytes)

    private fun isValidWebpStructure(bytes: ByteArray): Boolean = ImageContainerValidator.isValidWebpStructure(bytes)

    fun hasValidImageUpload(bytes: ByteArray, safeFileName: String): Boolean = bytes.size >= MIN_UPLOAD_IMAGE_BYTES && when (safeFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "png" -> isValidPngStructure(bytes); "jpg", "jpeg" -> isValidJpegStructure(bytes); "webp" -> isValidWebpStructure(bytes); else -> false
    }

    fun hasValidImageFileHeader(file: File, minBytes: Long = 64L, maxBytes: Long = 35_000_000L): Boolean {
        if (minBytes < 0L || maxBytes < minBytes) return false
        val path = try { file.toPath() } catch (_: Exception) { return false }
        if (isSymlinkPath(path)) return false
        val attrs = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { return false }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() !in minBytes..maxBytes) return false
        val head = ByteArray(12)
        val read = try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { s ->
                var off = 0; var zeros = 0
                while (off < head.size) {
                    val n = s.read(head, off, head.size - off)
                    if (n < 0) break
                    if (n == 0) { if (++zeros > MAX_ZERO_READS) return false; continue }
                    zeros = 0; off += n
                }
                off
            }
        } catch (_: Exception) { return false }
        return hasValidImageMagic(head.copyOf(read), file.name)
    }

    private fun hasDotDotSegment(path: Path): Boolean {
        for (i in 0 until path.nameCount) if (path.getName(i).toString() == "..") return true
        return false
    }

    /** Безопасное чтение PNG-скриншота: запрещает symlink/каталоги/../выход за dir, проверяет структуру PNG (IHDR+IDAT+IEND) и <= 8 MiB. */
    fun readValidatedScreenshotPng(expectedDir: File, shotFile: File, maxBytes: Int = MAX_SCREENSHOT_BYTES): ByteArray? = try {
        val dirPath = expectedDir.toPath(); val path = shotFile.toPath(); val shotParent = path.toAbsolutePath().parent
        if (maxBytes < MIN_PNG_BYTES || shotParent == null || hasDotDotSegment(path) ||
            isSymlinkPath(dirPath) || isSymlinkPath(path) || isSymlinkPath(shotParent) || path.parent?.let { isSymlinkPath(it) } == true
        ) null else {
            val dirAttrs = Files.readAttributes(dirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val fileAttrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val declaredLen = fileAttrs.size()
            if (!dirAttrs.isDirectory || dirAttrs.isSymbolicLink || !fileAttrs.isRegularFile || fileAttrs.isSymbolicLink ||
                shotParent.toRealPath() != dirPath.toRealPath() || declaredLen !in MIN_PNG_BYTES.toLong()..maxBytes.toLong()
            ) null else {
                val out = ByteArrayOutputStream(minOf(declaredLen.toInt(), 65_536))
                val buf = ByteArray(8192); var total = 0L; var overflow = false; var zeros = 0; val maxL = maxBytes.toLong()
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { stream ->
                    while (true) {
                        val n = stream.read(buf); if (n < 0) break
                        if (n == 0) { if (++zeros > MAX_ZERO_READS) { overflow = true; break }; continue }
                        zeros = 0
                        total += n.toLong(); if (total > maxL) { overflow = true; break }
                        out.write(buf, 0, n)
                    }
                }
                if (overflow) null else out.toByteArray().takeIf { isValidPngStructure(it) }
            }
        }
    } catch (_: Exception) { null }

    /** RFC 3986 / RFC 9110 синтаксическая проверка Host (невалидный синтаксис -> 400). */
    fun isValidHttpHostSyntax(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 255 || raw.any { it.code !in 0x21..0x7E || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) return false
        if (raw[0] == '[') {
            val close = raw.indexOf(']')
            if (close <= 1 || !isValidIpv6Literal(raw.substring(1, close))) return false
            return close == raw.length - 1 || (raw[close + 1] == ':' && isValidPort(raw.substring(close + 2)))
        }
        if (raw.indexOf('[') >= 0 || raw.indexOf(']') >= 0) return false
        val colon = raw.indexOf(':')
        val hostPart = if (colon >= 0) {
            if (raw.indexOf(':', colon + 1) >= 0 || !isValidPort(raw.substring(colon + 1))) return false
            raw.substring(0, colon)
        } else raw
        if (hostPart.isEmpty() || hostPart.startsWith('.') || hostPart.contains("..")) return false
        val hasTrailingDot = hostPart.endsWith('.'); val clean = if (hasTrailingDot) hostPart.dropLast(1) else hostPart
        if (clean.isEmpty()) return false
        val labels = clean.split('.')
        val last = labels.last()
        val endsInNumber = last.isNotEmpty() && (
            last.all { it in '0'..'9' } ||
                (last.length >= 2 && (last.startsWith("0x") || last.startsWith("0X")) && last.drop(2).all { hexVal(it) >= 0 })
            )
        if (endsInNumber) return !hasTrailingDot && isCanonicalIpv4(clean)
        return labels.all { lbl -> lbl.length in 1..63 && !lbl.startsWith('-') && !lbl.endsWith('-') && lbl.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' } }
    }

    /** V-26: строгий allowlist Host (защита от DNS rebinding) — только localhost/127.0.0.1/[::1] и LAN IPv4/IPv6. */
    fun isValidHttpHost(raw: String): Boolean {
        if (!isValidHttpHostSyntax(raw)) return false
        if (raw[0] == '[') return parseIpv6Bytes(raw.substring(1, raw.indexOf(']')))?.let { isAllowedLanBytes(it) } == true
        val colon = raw.indexOf(':')
        val hostPart = (if (colon >= 0) raw.substring(0, colon) else raw).lowercase(Locale.ROOT)
        val clean = if (hostPart.endsWith('.')) hostPart.dropLast(1) else hostPart
        return clean == "localhost" || parseIpv4Bytes(clean)?.let { isAllowedLanBytes(it) } == true
    }

    /** RFC 1918 / 4193 / 4291 проверка LAN-адреса (127/8, 10/8, 172.16/12, 192.168/16, 169.254/16, ::1, fc00::/7, fe80::/10, ::ffff:LAN). */
    fun isAllowedLanBytes(bytes: ByteArray): Boolean = when (bytes.size) { 4 -> isAllowedIpv4Bytes(bytes, 0); 16 -> isAllowedIpv6Bytes(bytes); else -> false }

    private fun isAllowedIpv4Bytes(b: ByteArray, off: Int): Boolean {
        val a = u8(b, off); val c = u8(b, off + 1)
        return a == 127 || a == 10 || (a == 172 && c in 16..31) || (a == 192 && c == 168) || (a == 169 && c == 254)
    }

    private fun isAllowedIpv6Bytes(b: ByteArray): Boolean {
        val zeros10 = (0 until 10).all { b[it].toInt() == 0 }
        if (zeros10 && u8(b, 10) == 0xFF && u8(b, 11) == 0xFF) return isAllowedIpv4Bytes(b, 12)
        if (zeros10 && (10 until 15).all { b[it].toInt() == 0 } && b[15].toInt() == 1) return true
        val b0 = u8(b, 0); val b1 = u8(b, 1)
        return (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)
    }

    /** Strict RFC 9112 origin-form target + fail-closed UTF-8 query decoder (no #, no %00, no HPP dup keys). */
    fun splitAndDecodeTarget(raw: String): Pair<String, Map<String, String>>? {
        if (raw.isEmpty() || !raw.startsWith("/") || raw.any { it.code !in 0x21..0x7E || it == '#' } || raw.contains("%00", ignoreCase = true)) return null
        val qIdx = raw.indexOf('?'); val path = if (qIdx < 0) raw else raw.substring(0, qIdx)
        val decodedPath = decodePercentUtf8(path, plusAsSpace = false) ?: return null
        if (decodedPath.indexOf('\u0000') >= 0) return null
        if (qIdx < 0) return path to emptyMap()
        val qs = raw.substring(qIdx + 1); if (qs.isEmpty()) return path to emptyMap()
        val pairs = qs.split('&'); if (pairs.size > MAX_QUERY_PARAMS) return null
        val params = LinkedHashMap<String, String>()
        for (pair in pairs) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = decodePercentUtf8(if (eq >= 0) pair.substring(0, eq) else pair, plusAsSpace = true) ?: return null
            val v = decodePercentUtf8(if (eq >= 0) pair.substring(eq + 1) else "", plusAsSpace = true) ?: return null
            if (k.isEmpty() || k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0 || params.containsKey(k)) return null
            params[k] = v
        }
        return path to params
    }

    private fun isValidPort(s: String): Boolean = s.length in 1..5 && s[0] != '0' && s.all { it in '0'..'9' } && (s.toIntOrNull() ?: 0) in 1..65535
    private fun isCanonicalIpv4(s: String): Boolean {
        val parts = s.split('.')
        return parts.size == 4 && parts.all { p -> p.length in 1..3 && (p.length == 1 || p[0] != '0') && p.all { it in '0'..'9' } && (p.toIntOrNull() ?: -1) in 0..255 }
    }
    private fun isValidIpv6Literal(s: String): Boolean {
        if (s.length < 2 || !s.contains(':') || s.contains(":::")) return false
        val dbl = s.indexOf("::"); if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return false
        val halves = if (dbl >= 0) listOf(s.substring(0, dbl), s.substring(dbl + 2)) else listOf(s)
        var groups = 0
        for (hIdx in halves.indices) {
            val part = halves[hIdx]; if (part.isEmpty()) continue
            if (part.startsWith(':') || part.endsWith(':')) return false
            val segs = part.split(':')
            for (i in segs.indices) {
                val seg = segs[i]
                if (seg.contains('.')) { if (hIdx != halves.lastIndex || i != segs.lastIndex || !isCanonicalIpv4(seg)) return false; groups += 2 }
                else { if (seg.length !in 1..4 || seg.any { hexVal(it) < 0 }) return false; groups++ }
            }
        }
        return if (dbl >= 0) groups < 8 else groups == 8
    }

    private fun decodePercentUtf8(s: String, plusAsSpace: Boolean): String? {
        val out = ByteArrayOutputStream(s.length); var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '+' && plusAsSpace) { out.write(' '.code); i++ }
            else if (ch == '%') {
                if (i + 2 >= s.length) return null
                val hi = hexVal(s[i + 1]); val lo = hexVal(s[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo); i += 3
            } else { out.write(ch.code); i++ }
        }
        return decodeUtf8Strict(out.toByteArray())
    }

    private fun hexVal(c: Char): Int = when (c) { in '0'..'9' -> c - '0'; in 'a'..'f' -> c - 'a' + 10; in 'A'..'F' -> c - 'A' + 10; else -> -1 }
    /** V-01: IPv6 -> /64 префикс (::ffff:IPv4 -> IPv4, ::1 -> ::1), IPv4 -> as-is. */
    internal fun canonicalizeRateLimitKey(raw: String): String {
        val t = raw.trim()
        val stripped = if (t.startsWith("[")) {
            val close = t.indexOf(']')
            if (close > 1) {
                val after = t.substring(close + 1)
                if (after.isEmpty() || (after.startsWith(':') && isValidPort(after.substring(1)))) t.substring(1, close) else t
            } else t
        } else {
            val colon = t.indexOf(':')
            if (colon > 0 && t.indexOf(':', colon + 1) < 0 && isValidPort(t.substring(colon + 1))) t.substring(0, colon) else t
        }
        val cleaned = stripped.substringBefore('%').trim()
        if (cleaned.isEmpty()) return "local"
        if (!cleaned.contains(':')) return cleaned.lowercase(Locale.ROOT).take(64)
        val b = parseIpv6Bytes(cleaned) ?: return cleaned.lowercase(Locale.ROOT).take(64)
        val zeros10 = (0 until 10).all { b[it].toInt() == 0 }
        if (zeros10 && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF) {
            return "${b[12].toInt() and 0xFF}.${b[13].toInt() and 0xFF}.${b[14].toInt() and 0xFF}.${b[15].toInt() and 0xFF}"
        }
        if (zeros10 && (10 until 15).all { b[it].toInt() == 0 } && b[15].toInt() == 1) return "::1"
        val sb = StringBuilder(24)
        for (i in 0 until 4) {
            if (i > 0) sb.append(':')
            sb.append(String.format(Locale.US, "%04x", ((b[i * 2].toInt() and 0xFF) shl 8) or (b[i * 2 + 1].toInt() and 0xFF)))
        }
        return sb.append("/64").toString()
    }

    private fun parseIpv4Bytes(s: String): ByteArray? =
        if (!isCanonicalIpv4(s)) null else s.split('.').let { p -> byteArrayOf(p[0].toInt().toByte(), p[1].toInt().toByte(), p[2].toInt().toByte(), p[3].toInt().toByte()) }

    internal fun parseIpv6Bytes(s: String): ByteArray? {
        if (!isValidIpv6Literal(s)) return null
        val dbl = s.indexOf("::")
        val left = (if (dbl >= 0) parseV6Half(s.substring(0, dbl)) else parseV6Half(s)) ?: return null
        val right = (if (dbl >= 0) parseV6Half(s.substring(dbl + 2)) else emptyList()) ?: return null
        val missing = 8 - (left.size + right.size)
        if (missing < 0 || (dbl < 0 && missing != 0)) return null
        val out = ByteArray(16); var pos = 0
        for (g in left) { out[pos++] = (g ushr 8).toByte(); out[pos++] = g.toByte() }
        pos += missing * 2
        for (g in right) { out[pos++] = (g ushr 8).toByte(); out[pos++] = g.toByte() }
        return out
    }

    private fun parseV6Half(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val out = ArrayList<Int>(8)
        for (seg in part.split(':')) {
            if (seg.contains('.')) {
                val v4 = parseIpv4Bytes(seg) ?: return null
                out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
            } else out.add(seg.toIntOrNull(16) ?: return null)
        }
        return out
    }

    /** Проверяет Accept-Encoding на наличие gzip/x-gzip с валидным RFC 9110 §12.4.2 ненулевым q-значением. */
    fun acceptsGzip(headers: Map<String, String>): Boolean {
        var accepted = false
        for ((k, v) in headers) {
            if (!k.equals("Accept-Encoding", ignoreCase = true)) continue
            for (part in v.split(',')) {
                val segs = part.split(';'); val coding = segs[0].trim { it == ' ' || it == '\t' }.lowercase(Locale.ROOT)
                if (coding != "gzip" && coding != "x-gzip") continue
                var qVal = 1.0; var valid = true; var seenQ = false
                for (i in 1 until segs.size) {
                    val kv = segs[i].trim { it == ' ' || it == '\t' }
                    if (kv.startsWith("q=", ignoreCase = true) && !seenQ && QVALUE_REGEX.matches(kv.substring(2))) {
                        seenQ = true; qVal = kv.substring(2).toDouble()
                    } else { valid = false; break }
                }
                if (!valid) continue; if (qVal == 0.0) return false; if (qVal > 0.0) accepted = true
            }
        }
        return accepted
    }

    fun gzipCompress(raw: ByteArray): ByteArray = ByteArrayOutputStream(maxOf(64, raw.size / 3)).also { out ->
        GZIPOutputStream(out).use { it.write(raw) }
    }.toByteArray()

    /** Строгий валидатор POST /api/open_url: только http:// и https://, <= 2048 B, валидный хост, 0 CTL/BiDi/userinfo. */
    fun validateOpenUrl(raw: String): Pair<String?, String> {
        if (raw.isEmpty() || hasForbiddenTextChar(raw) || raw.any { it.isWhitespace() }) return null to "invalid_url"
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_OPEN_URL_BYTES) return null to "url_too_long"
        val lower = raw.lowercase(Locale.ROOT)
        val (canonScheme, schemeLen) = when {
            lower.startsWith("https://") -> "https://" to 8
            lower.startsWith("http://") -> "http://" to 7
            else -> return null to "invalid_url"
        }
        val rest = raw.substring(schemeLen)
        val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authEnd)
        if (authority.isEmpty() || authority.indexOf('@') >= 0 || !isValidHttpHostSyntax(authority)) return null to "invalid_url"
        return (canonScheme + rest) to ""
    }

    private val HTTP_DOW = arrayOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
    private val HTTP_MON = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    internal fun formatRfc1123Utc(epochSec: Long): String {
        val days = Math.floorDiv(epochSec, 86_400L); val sod = Math.floorMod(epochSec, 86_400L).toInt()
        val dow = HTTP_DOW[Math.floorMod(days, 7L).toInt()]
        val z = days + 719_468L; val era = Math.floorDiv(z, 146_097L); val doe = z - era * 146_097L
        val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146_096L) / 365L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L); val mp = (5L * doy + 2L) / 153L
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt(); val m = (mp + if (mp < 10L) 3L else -9L).toInt()
        val yr = (yoe + era * 400L + if (m <= 2) 1L else 0L).coerceIn(0L, 9999L).toInt()
        val mon = HTTP_MON[m - 1]; val b = CharArray(29)
        fun p2(i: Int, v: Int) { b[i] = ('0'.code + v / 10).toChar(); b[i + 1] = ('0'.code + v % 10).toChar() }
        b[0] = dow[0]; b[1] = dow[1]; b[2] = dow[2]; b[3] = ','; b[4] = ' '; p2(5, d); b[7] = ' '
        b[8] = mon[0]; b[9] = mon[1]; b[10] = mon[2]; b[11] = ' '; p2(12, yr / 100); p2(14, yr % 100); b[16] = ' '
        p2(17, sod / 3600); b[19] = ':'; p2(20, (sod % 3600) / 60); b[22] = ':'; p2(23, sod % 60)
        b[25] = ' '; b[26] = 'G'; b[27] = 'M'; b[28] = 'T'; return String(b)
    }

    internal fun isHttpToken(s: String): Boolean {
        if (s.isEmpty()) return false
        for (i in 0 until s.length) { val c = s[i].code; if (c >= 128 || !TOKEN_CHAR[c]) return false }
        return true
    }

    internal fun isValidChunkExt(line: String, start: Int): Boolean {
        var i = start; val n = line.length
        while (i < n) {
            while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
            if (i >= n || line[i] != ';') return false
            i++; while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
            val nameStart = i
            while (i < n && line[i].code < 128 && TOKEN_CHAR[line[i].code]) i++
            if (i == nameStart) return false
            val afterName = i; while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
            if (i < n && line[i] == '=') {
                i++; while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
                if (i >= n) return false
                if (line[i] == '"') {
                    i++; var closed = false
                    while (i < n) {
                        val c = line[i++].code
                        if (c == '"'.code) { closed = true; break }
                        if (c == '\\'.code) { if (i >= n) return false; val e = line[i++].code; if (e != 0x09 && e !in 0x20..0x7E && e !in 0x80..0xFF) return false }
                        else if (c != 0x09 && c != 0x20 && c != 0x21 && c !in 0x23..0x5B && c !in 0x5D..0x7E && c !in 0x80..0xFF) return false
                    }
                    if (!closed) return false
                } else {
                    val vs = i; while (i < n && line[i].code < 128 && TOKEN_CHAR[line[i].code]) i++
                    if (i == vs) return false
                }
            } else if ((i < n && line[i] != ';') || (i >= n && i != afterName)) return false
        }
        return true
    }
}
