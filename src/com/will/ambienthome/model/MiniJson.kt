package com.will.ambienthome.model

import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Компактный RFC-8259 JSON парсер и сериализатор на чистом Kotlin (0 зависимостей).
 * Работает идентично на Android 8+ и в автономных JVM unit-тестах (без Stub! в android.jar).
 * Дублирующиеся после toString() и санитизации суррогатов ключи объектов дедуплицируются last-write-wins.
 */
object MiniJson {

    private const val MAX_DEPTH = 32
    private const val MAX_PARSE_CHARS = 2 * 1024 * 1024
    private const val MAX_PARSE_NODES = 48_000
    private const val MAX_NUMBER_LEN = 1024
    private const val MAX_STRINGIFY_VISITS = 48_000
    private const val MAX_STRINGIFY_CHARS = 2 * 1024 * 1024
    private val BIG_INT_MIN = BigInteger.valueOf(Int.MIN_VALUE.toLong())
    private val BIG_INT_MAX = BigInteger.valueOf(Int.MAX_VALUE.toLong())

    private class NonIntegralNumber(private val value: Double, val raw: String) : Number() {
        override fun toDouble(): Double = value; override fun toFloat(): Float = value.toFloat()
        override fun toLong(): Long = value.toLong(); override fun toInt(): Int = value.toInt()
        override fun toShort(): Short = value.toInt().toShort(); override fun toByte(): Byte = value.toInt().toByte()
        override fun toString(): String = raw
        override fun equals(other: Any?): Boolean = other is NonIntegralNumber && raw == other.raw && value.toBits() == other.value.toBits()
        override fun hashCode(): Int = 31 * value.toBits().hashCode() + raw.hashCode()
    }

    sealed class ParseResult {
        data class Ok(val value: Any?) : ParseResult()
        data object Invalid : ParseResult()
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?>? {
        val value = parseAny(text)
        return value as? Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun parseArray(text: String): List<Any?>? {
        val value = parseAny(text)
        return value as? List<Any?>
    }

    fun parseAnyResult(text: String): ParseResult {
        if (text.length > MAX_PARSE_CHARS) return ParseResult.Invalid
        val clean = if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text
        val p = Parser(clean)
        return try {
            p.skipWs()
            val v = p.readValue(0)
            p.skipWs()
            if (p.hasMore()) ParseResult.Invalid else ParseResult.Ok(v)
        } catch (_: IllegalArgumentException) {
            ParseResult.Invalid
        }
    }

    fun parseAny(text: String): Any? = (parseAnyResult(text) as? ParseResult.Ok)?.value

    fun stringify(value: Any?, pretty: Boolean = false): String {
        val sb = StringBuilder(128)
        writeValue(sb, value, pretty, 0, ArrayList(8), intArrayOf(0))
        return sb.toString()
    }

    fun escapeString(s: String): String {
        val sb = StringBuilder(s.length + 8)
        appendEscaped(sb, s)
        return sb.toString()
    }

    fun asDouble(v: Any?): Double? {
        val d = when (v) {
            is Double -> v
            is Number -> v.toDouble()
            else -> return null
        }
        return if (d.isFinite()) d else null
    }

    fun asInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
        is Short -> v.toInt()
        is Byte -> v.toInt()
        is AtomicInteger -> v.get()
        is AtomicLong -> v.get().let { if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else null }
        is BigInteger -> if (v >= BIG_INT_MIN && v <= BIG_INT_MAX) v.toInt() else null
        is BigDecimal -> asExactBigDecimalInt(v)
        is NonIntegralNumber -> null
        is Double -> if (v.isFinite() && v % 1.0 == 0.0 && v >= Int.MIN_VALUE.toDouble() && v <= Int.MAX_VALUE.toDouble()) v.toInt() else null
        is Float -> if (v.isFinite() && v % 1.0f == 0.0f && v.toDouble() >= Int.MIN_VALUE.toDouble() && v.toDouble() <= Int.MAX_VALUE.toDouble()) v.toInt() else null
        else -> null
    }

    private fun asExactBigDecimalInt(v: BigDecimal): Int? {
        if (v.signum() == 0) return 0
        val mag = v.precision().toLong() - v.scale().toLong()
        if (mag !in 1L..10L) return null
        return try { v.intValueExact() } catch (_: ArithmeticException) { null }
    }

    private fun pushActive(active: ArrayList<Any>, container: Any) {
        for (i in 0 until active.size) {
            if (active[i] === container) {
                throw IllegalArgumentException("Cyclic structure in MiniJson.stringify")
            }
        }
        active.add(container)
    }

    private fun checkOutputCap(sb: StringBuilder, extra: Int = 0) {
        if (sb.length.toLong() + extra.toLong() > MAX_STRINGIFY_CHARS.toLong()) {
            throw IllegalArgumentException("Max JSON stringify output limit ($MAX_STRINGIFY_CHARS) exceeded")
        }
    }

    private fun writeValue(sb: StringBuilder, value: Any?, pretty: Boolean, depth: Int, active: ArrayList<Any>, visits: IntArray) {
        if (++visits[0] > MAX_STRINGIFY_VISITS) throw IllegalArgumentException("Max JSON stringify node limit ($MAX_STRINGIFY_VISITS) exceeded")
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Byte, is Short, is Int, is Long -> sb.append(value.toString())
            is Double -> sb.append(if (value.isFinite()) value.toString() else "null")
            is Float -> sb.append(if (value.isFinite()) value.toString() else "null")
            is BigInteger -> value.toString().let { checkOutputCap(sb, it.length); sb.append(it) }
            is BigDecimal -> value.toString().let { checkOutputCap(sb, it.length); sb.append(it) }
            is NonIntegralNumber -> { checkOutputCap(sb, value.raw.length); sb.append(value.raw) }
            is Number -> {
                val raw = value.toString()
                if (!isValidJsonNumberToken(raw)) throw IllegalArgumentException("Invalid Number representation in MiniJson.stringify")
                checkOutputCap(sb, raw.length); sb.append(raw)
            }
            is String -> { checkOutputCap(sb, value.length + 2); appendEscaped(sb, value) }
            is Map<*, *> -> writeObject(sb, value, pretty, depth, active, visits)
            is Iterable<*> -> writeArray(sb, value, pretty, depth, active, visits)
            is Array<*> -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is IntArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is LongArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is DoubleArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is FloatArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is BooleanArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is ShortArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is ByteArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it] }
            is CharArray -> writeArrayContainer(sb, value, value.size, pretty, depth, active, visits) { value[it].toString() }
            else -> value.toString().let { checkOutputCap(sb, it.length + 2); appendEscaped(sb, it) }
        }
        checkOutputCap(sb)
    }

    private inline fun writeArrayContainer(
        sb: StringBuilder, container: Any, size: Int, pretty: Boolean, depth: Int, active: ArrayList<Any>, visits: IntArray, elementAt: (Int) -> Any?
    ) {
        if (depth >= MAX_DEPTH) throw IllegalArgumentException("Max JSON nesting depth ($MAX_DEPTH) exceeded")
        pushActive(active, container)
        try {
            if (size == 0) { sb.append("[]"); return }
            sb.append('[')
            for (i in 0 until size) {
                if (i > 0) sb.append(','); if (pretty) appendIndent(sb, depth + 1)
                writeValue(sb, elementAt(i), pretty, depth + 1, active, visits)
            }
            if (pretty) appendIndent(sb, depth); sb.append(']')
        } finally { active.removeAt(active.size - 1) }
    }

    private fun writeObject(sb: StringBuilder, map: Map<*, *>, pretty: Boolean, depth: Int, active: ArrayList<Any>, visits: IntArray) {
        if (depth >= MAX_DEPTH) throw IllegalArgumentException("Max JSON nesting depth ($MAX_DEPTH) exceeded")
        pushActive(active, map)
        try {
            if (map.isEmpty()) { sb.append("{}"); return }
            val sz = map.size
            if (sz < 0 || sz > MAX_STRINGIFY_VISITS - visits[0]) {
                throw IllegalArgumentException("Max JSON stringify node limit ($MAX_STRINGIFY_VISITS) exceeded")
            }
            val fastUnique = when {
                sz == 1 -> true
                map.javaClass == LinkedHashMap::class.java || map.javaClass == HashMap::class.java -> {
                    var scanned = 0; var allClean = true
                    for (k in map.keys) {
                        scanned++
                        if (k !is String || hasLoneSurrogate(k)) { allClean = false; break }
                    }
                    if (!allClean) {
                        visits[0] += scanned
                        if (visits[0] > MAX_STRINGIFY_VISITS) throw IllegalArgumentException("Max JSON stringify node limit ($MAX_STRINGIFY_VISITS) exceeded")
                    }
                    allClean
                }
                else -> false
            }
            val entries: Map<*, *> = if (fastUnique) map else LinkedHashMap<String, Any?>(minOf(sz, MAX_STRINGIFY_VISITS)).apply {
                for ((k, v) in map) {
                    val ck = sanitizeKeySurrogates(k.toString())
                    if (containsKey(ck)) {
                        if (++visits[0] > MAX_STRINGIFY_VISITS) throw IllegalArgumentException("Max JSON stringify node limit ($MAX_STRINGIFY_VISITS) exceeded")
                    } else if (visits[0] + size + 1 > MAX_STRINGIFY_VISITS) {
                        throw IllegalArgumentException("Max JSON stringify node limit ($MAX_STRINGIFY_VISITS) exceeded")
                    }
                    put(ck, v)
                }
            }
            sb.append('{'); var first = true
            for ((k, v) in entries) {
                if (!first) sb.append(','); first = false
                if (pretty) appendIndent(sb, depth + 1)
                val ks = k.toString(); checkOutputCap(sb, ks.length + 3); appendEscaped(sb, ks)
                sb.append(if (pretty) ": " else ":")
                writeValue(sb, v, pretty, depth + 1, active, visits)
            }
            if (pretty) appendIndent(sb, depth); sb.append('}')
        } finally { active.removeAt(active.size - 1) }
    }

    private fun writeArray(sb: StringBuilder, items: Iterable<*>, pretty: Boolean, depth: Int, active: ArrayList<Any>, visits: IntArray) {
        if (depth >= MAX_DEPTH) throw IllegalArgumentException("Max JSON nesting depth ($MAX_DEPTH) exceeded")
        pushActive(active, items)
        try {
            val iter = items.iterator(); if (!iter.hasNext()) { sb.append("[]"); return }
            sb.append('['); var first = true
            while (iter.hasNext()) {
                if (!first) sb.append(','); first = false
                if (pretty) appendIndent(sb, depth + 1)
                writeValue(sb, iter.next(), pretty, depth + 1, active, visits)
            }
            if (pretty) appendIndent(sb, depth); sb.append(']')
        } finally { active.removeAt(active.size - 1) }
    }

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        val len = s.length
        while (i < len) {
            val ch = s[i++]
            if (ch.isHighSurrogate()) {
                if (i >= len || !s[i].isLowSurrogate()) return true
                i++
            } else if (ch.isLowSurrogate()) return true
        }
        return false
    }

    private fun sanitizeKeySurrogates(s: String): String {
        if (!hasLoneSurrogate(s)) return s
        val out = StringBuilder(s.length)
        var i = 0
        val len = s.length
        while (i < len) {
            val ch = s[i++]
            when {
                ch.isHighSurrogate() -> if (i < len && s[i].isLowSurrogate()) out.append(ch).append(s[i++]) else out.append('\uFFFD')
                ch.isLowSurrogate() -> out.append('\uFFFD')
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun isValidJsonNumberToken(s: String): Boolean {
        val len = s.length
        if (len == 0 || len > MAX_NUMBER_LEN) return false
        var i = 0
        if (s[i] == '-') i++
        if (i >= len || s[i] !in '0'..'9') return false
        if (s[i] == '0') i++ else while (i < len && s[i] in '0'..'9') i++
        if (i < len && s[i] == '.') {
            i++
            if (i >= len || s[i] !in '0'..'9') return false
            while (i < len && s[i] in '0'..'9') i++
        }
        if (i < len && (s[i] == 'e' || s[i] == 'E')) {
            i++
            if (i < len && (s[i] == '+' || s[i] == '-')) i++
            if (i >= len || s[i] !in '0'..'9') return false
            while (i < len && s[i] in '0'..'9') i++
        }
        return i == len
    }

    private fun appendIndent(sb: StringBuilder, depth: Int) {
        sb.append('\n')
        repeat(depth * 2) { sb.append(' ') }
    }

    private fun appendEscaped(sb: StringBuilder, s: String) {
        sb.append('"')
        var i = 0
        val len = s.length
        while (i < len) {
            val ch = s[i++]
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\b' -> sb.append("\\b")
                ch == '\u000C' -> sb.append("\\f")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> {
                    sb.append("\\u")
                    sb.append(ch.code.toString(16).padStart(4, '0'))
                }
                ch.isHighSurrogate() -> {
                    if (i < len && s[i].isLowSurrogate()) {
                        sb.append(ch).append(s[i++])
                    } else {
                        sb.append('\uFFFD')
                    }
                }
                ch.isLowSurrogate() -> sb.append('\uFFFD')
                else -> sb.append(ch)
            }
            if (sb.length > MAX_STRINGIFY_CHARS) throw IllegalArgumentException("Max JSON stringify output limit ($MAX_STRINGIFY_CHARS) exceeded")
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var pos = 0
        private var nodes = 0

        fun hasMore(): Boolean = pos < s.length

        fun skipWs() {
            while (pos < s.length && isWs(s[pos])) pos++
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH || pos >= s.length || ++nodes > MAX_PARSE_NODES) fail()
            return when (s[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> fail()
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            if (depth > MAX_DEPTH) fail()
            pos++
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return emptyMap()
            }
            val map = LinkedHashMap<String, Any?>(2)
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') fail()
                val key = readString()
                skipWs()
                if (pos >= s.length || s[pos] != ':') fail()
                pos++
                skipWs()
                map[key] = readValue(depth)
                skipWs()
                if (pos >= s.length) fail()
                when (s[pos++]) {
                    ',' -> continue
                    '}' -> return map
                    else -> fail()
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            if (depth > MAX_DEPTH) fail()
            pos++
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return emptyList()
            }
            val list = ArrayList<Any?>(2)
            while (true) {
                skipWs()
                list.add(readValue(depth))
                skipWs()
                if (pos >= s.length) fail()
                when (s[pos++]) {
                    ',' -> continue
                    ']' -> return list
                    else -> fail()
                }
            }
        }

        private fun readString(): String {
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> readEscapeInto(sb)
                    ch.code < 0x20 -> fail()
                    ch.isLowSurrogate() -> fail()
                    ch.isHighSurrogate() -> {
                        if (pos >= s.length) fail()
                        val low = s[pos++]
                        if (!low.isLowSurrogate()) fail()
                        sb.append(ch).append(low)
                    }
                    else -> sb.append(ch)
                }
            }
            fail()
        }

        private fun readEscapeInto(sb: StringBuilder) {
            if (pos >= s.length) fail()
            when (val e = s[pos++]) {
                '"', '\\', '/' -> sb.append(e)
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    val c1 = readUnicodeEscape()
                    if (c1.isLowSurrogate()) fail()
                    if (c1.isHighSurrogate()) {
                        if (pos + 6 > s.length || s[pos] != '\\' || s[pos + 1] != 'u') fail()
                        pos += 2
                        val c2 = readUnicodeEscape()
                        if (!c2.isLowSurrogate()) fail()
                        sb.append(c1).append(c2)
                    } else {
                        sb.append(c1)
                    }
                }
                else -> fail()
            }
        }

        private fun readUnicodeEscape(): Char {
            if (pos + 4 > s.length) fail()
            var code = 0
            for (i in 0 until 4) {
                val ch = s[pos + i]
                val digit = when (ch) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> fail()
                }
                code = (code shl 4) or digit
            }
            pos += 4
            return code.toChar()
        }

        private fun readLiteral(expected: String, result: Any?): Any? {
            if (!s.startsWith(expected, pos)) fail()
            pos += expected.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length || s[pos] !in '0'..'9') fail()
            val intStart = pos
            if (s[pos] == '0') pos++ else while (pos < s.length && s[pos] in '0'..'9') pos++
            val intEnd = pos
            var isFloat = false
            var fracStart = -1; var fracEnd = -1
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') fail()
                fracStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                fracEnd = pos
            }
            var expNeg = false; var expStart = -1; var expEnd = -1
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) {
                    expNeg = s[pos] == '-'
                    pos++
                }
                if (pos >= s.length || s[pos] !in '0'..'9') fail()
                expStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                expEnd = pos
            }
            if (pos - start > MAX_NUMBER_LEN) fail()
            val token = s.substring(start, pos)
            if (isFloat) {
                val d = token.toDoubleOrNull() ?: fail()
                if (!d.isFinite()) fail()
                if (d % 1.0 == 0.0 && !isExactJsonInteger(intStart, intEnd, fracStart, fracEnd, expNeg, expStart, expEnd)) {
                    return NonIntegralNumber(d, token)
                }
                return d
            }
            token.toLongOrNull()?.let { return it }
            val d = token.toDoubleOrNull() ?: fail()
            if (!d.isFinite()) fail()
            return d
        }

        private fun isExactJsonInteger(
            intStart: Int, intEnd: Int,
            fracStart: Int, fracEnd: Int,
            expNeg: Boolean, expStart: Int, expEnd: Int
        ): Boolean {
            var hasNonZero = false
            var trailingIntZeros = 0L
            for (i in intStart until intEnd) {
                if (s[i] != '0') { hasNonZero = true; trailingIntZeros = 0L } else if (hasNonZero) trailingIntZeros++
            }
            var lastNonZeroFrac = 0L
            if (fracStart >= 0) {
                for (i in fracStart until fracEnd) {
                    if (s[i] != '0') { hasNonZero = true; lastNonZeroFrac = (i - fracStart + 1).toLong() }
                }
            }
            if (!hasNonZero) return true
            val minExp = if (lastNonZeroFrac > 0L) lastNonZeroFrac else -trailingIntZeros
            var exp = 0L
            if (expStart >= 0) {
                for (i in expStart until expEnd) {
                    exp = if (exp > 1_000_000_000L) 1_000_000_000L else exp * 10L + (s[i] - '0')
                }
                if (expNeg) exp = -exp
            }
            return exp >= minExp
        }

        private fun isWs(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'
        private fun fail(): Nothing = throw IllegalArgumentException("Invalid JSON at $pos")
    }
}
