package com.will.ambienthome.model

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/**
 * Чистые валидаторы HTTP-протокола, файловых сигнатур и per-IP rate limiter для LAN Web-пульта.
 * 0 Android-зависимостей (100% JVM-тестируемость).
 */
object WebRemoteProtocol {

    const val MAX_JSON_BYTES = 64 * 1024
    const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024
    const val MAX_SCREENSHOT_BYTES = 8 * 1024 * 1024
    const val MAX_AUTH_FAILURES = 5
    const val AUTH_LOCKOUT_MS = 15_000L
    const val MAX_RATE_LIMIT_IPS = 64
    const val MAX_TEXT_CHARS = 2000
    private const val MAX_QUERY_PARAMS = 64

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]{3,128}$")
    private val SAFE_FILENAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}\\.(jpg|jpeg|png|webp)$")
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /**
     * Потокобезопасный per-IP rate limiter с ограниченным LRU-кэшем (maxEntries, по умолчанию 64).
     * 5 ошибок с одного IP блокируют на 15s (429) только этот IP, без DoS других устройств в LAN.
     */
    class IpRateLimiter(
        maxFailures: Int = MAX_AUTH_FAILURES,
        lockoutMs: Long = AUTH_LOCKOUT_MS,
        maxEntries: Int = MAX_RATE_LIMIT_IPS,
        private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) {
        private val failureLimit = maxFailures.coerceAtLeast(1)
        private val lockoutDurationMs = lockoutMs.coerceAtLeast(1L)
        private val capacity = maxEntries.coerceAtLeast(1)

        private data class Entry(
            var failures: Int = 0,
            var locked: Boolean = false,
            var lockoutStartMs: Long = 0L
        )

        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

        @Synchronized
        fun evaluate(remoteIp: String, isAuthorized: () -> Boolean): Int {
            val now = clockMs()
            val key = normalizeIpKey(remoteIp)
            val existing = entries[key]
            if (existing != null && existing.locked) {
                if ((now - existing.lockoutStartMs) in 0L until lockoutDurationMs) {
                    return 429
                }
                existing.locked = false
                existing.failures = 0
            }
            if (isAuthorized()) {
                entries.remove(key)
                return 0
            }
            val entry = existing ?: run {
                evictToFit()
                Entry().also { entries[key] = it }
            }
            if (++entry.failures >= failureLimit) {
                entry.locked = true
                entry.lockoutStartMs = now
            }
            return 401
        }

        @Synchronized
        fun trackedIpCount(): Int = entries.size

        private fun evictToFit() {
            val it = entries.entries.iterator()
            while (entries.size >= capacity && it.hasNext()) {
                it.next()
                it.remove()
            }
        }

        private fun normalizeIpKey(raw: String): String =
            raw.trim().ifEmpty { "local" }.take(64)
    }

    fun hasControlChar(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }

    fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** Сравнение строк за постоянное время (защита от timing-атак на PIN). */
    fun constantTimeEquals(expected: String, actual: String): Boolean {
        val a = expected.toByteArray(Charsets.UTF_8)
        val b = actual.toByteArray(Charsets.UTF_8)
        var diff = a.size xor b.size
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = if (i < a.size) a[i].toInt() else 0
            val y = if (i < b.size) b[i].toInt() else 0
            diff = diff or (x xor y)
        }
        return diff == 0 && a.isNotEmpty()
    }

    fun isValidPackageName(pkg: String): Boolean =
        SAFE_PKG_REGEX.matches(pkg) &&
            pkg.contains('.') &&
            !pkg.startsWith('.') &&
            !pkg.endsWith('.') &&
            !pkg.contains("..")

    fun extractWallpaperFilename(headers: Map<String, String>, query: Map<String, String>): String? {
        var headerVal: String? = null
        var seen = 0
        for ((k, v) in headers) {
            if (k.equals("X-Filename", ignoreCase = true)) {
                seen++
                headerVal = v
            }
        }
        if (seen > 1) return null
        return sanitizeWallpaperFilename(headerVal ?: query["name"].orEmpty())
    }

    /** Строгая санитизация имени файла обоев: jpg/jpeg/png/webp; запрещает .., /, \, пробелы и CTL. */
    fun sanitizeWallpaperFilename(raw: String): String? {
        if (hasControlChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty() || trimmed.length > 70) return null
        if (trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) return null
        if (!SAFE_FILENAME_REGEX.matches(trimmed.lowercase(Locale.ROOT))) return null
        val dot = trimmed.lastIndexOf('.')
        return "${trimmed.substring(0, dot)}.${trimmed.substring(dot + 1).lowercase(Locale.ROOT)}"
    }

    fun isPngMagic(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    /** Проверка сигнатурных байтов JPEG (FF D8 FF), PNG (89 50 4E 47...) или WebP (RIFF....WEBP). */
    fun hasValidImageMagic(bytes: ByteArray, safeFileName: String): Boolean {
        val ext = safeFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "jpg", "jpeg" -> bytes.size >= 3 &&
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            "png" -> isPngMagic(bytes)
            "webp" -> bytes.size >= 12 &&
                bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
                bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
                bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
                bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
            else -> false
        }
    }

    fun hasValidImageFileHeader(file: File, minBytes: Long = 64L, maxBytes: Long = 35_000_000L): Boolean {
        if (!file.isFile || !file.canRead() || file.length() !in minBytes..maxBytes) return false
        val head = ByteArray(12)
        val read = try {
            FileInputStream(file).use { s ->
                var off = 0
                while (off < head.size) { val n = s.read(head, off, head.size - off); if (n <= 0) break; off += n }
                off
            }
        } catch (_: Throwable) { return false }
        return hasValidImageMagic(head.copyOf(read), file.name)
    }

    /** Безопасное чтение PNG-скриншота: запрещает symlink/каталоги/выход за dir, проверяет PNG magic и <= 8 MiB. */
    fun readValidatedScreenshotPng(
        expectedDir: File,
        shotFile: File,
        maxBytes: Int = MAX_SCREENSHOT_BYTES
    ): ByteArray? = try {
        val dirPath = expectedDir.toPath()
        val path = shotFile.toPath()
        if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            shotFile.parentFile?.canonicalPath != expectedDir.canonicalPath
        ) null else {
            val declaredLen = Files.size(path)
            if (declaredLen !in PNG_MAGIC.size.toLong()..maxBytes.toLong()) null else {
                val out = ByteArrayOutputStream(minOf(declaredLen.toInt(), 65_536))
                val buf = ByteArray(8192)
                var total = 0
                var overflow = false
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { stream ->
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        total += n
                        if (total > maxBytes) { overflow = true; break }
                        out.write(buf, 0, n)
                    }
                }
                if (overflow) null else out.toByteArray().takeIf { isPngMagic(it) }
            }
        }
    } catch (_: Throwable) { null }

    /** RFC 3986 / RFC 9110 Host header validator: hostname / IPv4 / [IPv6] with optional :port (1..65535). */
    fun isValidHttpHost(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 255) return false
        if (raw.any { it.code !in 0x21..0x7E || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
            return false
        }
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
        val clean = if (hostPart.endsWith('.')) hostPart.dropLast(1) else hostPart
        if (clean.isEmpty()) return false
        val labels = clean.split('.')
        if (labels.all { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }) return isCanonicalIpv4(clean)
        return labels.all { lbl ->
            lbl.length in 1..63 && !lbl.startsWith('-') && !lbl.endsWith('-') &&
                lbl.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' }
        }
    }

    /** Strict RFC 9112 origin-form target + fail-closed UTF-8 query decoder (no #, no %00, no HPP dup keys). */
    fun splitAndDecodeTarget(raw: String): Pair<String, Map<String, String>>? {
        if (raw.isEmpty() || !raw.startsWith("/")) return null
        if (raw.any { it.code !in 0x21..0x7E || it == '#' } || raw.contains("%00", ignoreCase = true)) return null
        val qIdx = raw.indexOf('?')
        val path = if (qIdx < 0) raw else raw.substring(0, qIdx)
        val decodedPath = decodePercentUtf8(path, plusAsSpace = false) ?: return null
        if (decodedPath.indexOf('\u0000') >= 0) return null
        if (qIdx < 0) return path to emptyMap()
        val qs = raw.substring(qIdx + 1)
        if (qs.isEmpty()) return path to emptyMap()
        val pairs = qs.split('&')
        if (pairs.size > MAX_QUERY_PARAMS) return null
        val params = LinkedHashMap<String, String>()
        for (pair in pairs) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = decodePercentUtf8(if (eq >= 0) pair.substring(0, eq) else pair, plusAsSpace = true)
                ?: return null
            val v = decodePercentUtf8(if (eq >= 0) pair.substring(eq + 1) else "", plusAsSpace = true)
                ?: return null
            if (k.isEmpty() || k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) return null
            if (params.containsKey(k)) return null
            params[k] = v
        }
        return path to params
    }

    private fun isValidPort(s: String): Boolean =
        s.length in 1..5 && s[0] != '0' && s.all { it in '0'..'9' } && (s.toIntOrNull() ?: 0) in 1..65535

    private fun isCanonicalIpv4(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.length in 1..3 && (p.length == 1 || p[0] != '0') &&
                p.all { it in '0'..'9' } && (p.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isValidIpv6Literal(s: String): Boolean {
        if (s.length < 2 || !s.contains(':') || s.contains(":::")) return false
        val dbl = s.indexOf("::")
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return false
        val halves = if (dbl >= 0) listOf(s.substring(0, dbl), s.substring(dbl + 2)) else listOf(s)
        var groups = 0
        for (hIdx in halves.indices) {
            val part = halves[hIdx]
            if (part.isEmpty()) continue
            if (part.startsWith(':') || part.endsWith(':')) return false
            val segs = part.split(':')
            for (i in segs.indices) {
                val seg = segs[i]
                if (seg.contains('.')) {
                    if (hIdx != halves.lastIndex || i != segs.lastIndex || !isCanonicalIpv4(seg)) return false
                    groups += 2
                } else {
                    if (seg.length !in 1..4 || seg.any { hexVal(it) < 0 }) return false
                    groups++
                }
            }
        }
        return if (dbl >= 0) groups < 8 else groups == 8
    }

    private fun decodePercentUtf8(s: String, plusAsSpace: Boolean): String? {
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '+' && plusAsSpace) {
                out.write(' '.code); i++
            } else if (ch == '%') {
                if (i + 2 >= s.length) return null
                val hi = hexVal(s[i + 1]); val lo = hexVal(s[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo); i += 3
            } else {
                out.write(ch.code); i++
            }
        }
        return decodeUtf8Strict(out.toByteArray())
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
