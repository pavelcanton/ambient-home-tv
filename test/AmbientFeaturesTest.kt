package com.will.ambienthome.model

import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.SleepTriggerState
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent RFC 8259, exhaustive minute-of-day arithmetic, deterministic fake-clock
 * state-machine, and geometry test suite for:
 * MiniJson, NightSchedule, SleepTimerController / SleepTriggerState, and AmbientModels.
 * Standalone JVM runner executed automatically by launcher/build.ps1.
 */
object AmbientFeaturesTest {

    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
        } else {
            failed++
            System.err.println("  FAIL [$name]${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
    }

    private fun <T> checkEq(name: String, expected: T, actual: T) {
        check(name, expected == actual, "expected=$expected actual=$actual")
    }

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        println("TEST_FILE=$fileName TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (onlyId != null) {
            printTestFileSha256("AmbientFeaturesTest.kt")
            when (onlyId) {
                "MATH-002" -> testCc7Math002MiniJsonExactFractionality()
                "PROTO-013" -> testCc7Proto013MiniJsonUniqueObjectKeys()
                "PROTO-014" -> testCc7Proto014MiniJsonBigNumbersAndCustomNumber()
                "SEC-040" -> testCc7Sec040MiniJsonBoundedStringifyAndParse()
                "BUG-127" -> testCc7R2Bug127MediaRoutingDeadPlaybackStates()
                "BUG-129" -> testCc7R2Bug129WeatherConfigBidiControlCityName()
                "SEC-028" -> testCc7R2Sec028SleepTimerFifoTraversalAndPrecheck()
                "FEAT-QW-04" -> testCc7R2FeatQw04NightScheduleSolarWindow()
                "CC7P42_PERF_011" -> testCc7P42Perf011MiniJsonDagKeyDedupAndMapSizeBudget()
                else -> {
                    System.err.println("Unknown --only ID for AmbientFeaturesTest: $onlyId")
                    System.exit(2)
                }
            }
            println("AmbientFeaturesTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
        testMiniJsonRfc8259ControlCharsAndEscapes()
        testMiniJsonRfc8259SurrogatePairsAndUnpairedRejection()
        testMiniJsonRfc8259NumbersAndConversions()
        testMiniJsonRfc8259GrammarWhitespaceAndDeepNesting()
        testMiniJsonFiveHundredRandomAstRoundTripFuzz()
        testNightScheduleExhaustiveAll576Schedules1440Minutes()
        testNightScheduleInvalidInputsAndDimStatusClamping()
        testSleepTimerDeterministicFakeClockLifecycleAndOverflow()
        testSleepTriggerStateMachineRandomWalkAndConcurrency()
        testAmbientModelsBoundariesZeroAllocAndClockLayout()
        testMiniJsonCyclesDepth32AllUtf16NumericAndConcurrency()
        testAmbientClockLayoutAdversarialAndModelsContracts()
        testCc7Math002MiniJsonExactFractionality()
        testCc7Proto013MiniJsonUniqueObjectKeys()
        testCc7Proto014MiniJsonBigNumbersAndCustomNumber()
        testCc7Sec040MiniJsonBoundedStringifyAndParse()
        testCc7R2Bug127MediaRoutingDeadPlaybackStates()
        testCc7R2Bug129WeatherConfigBidiControlCityName()
        testCc7R2Sec028SleepTimerFifoTraversalAndPrecheck()
        testCc7R2FeatQw04NightScheduleSolarWindow()
        testCc7P42Perf011MiniJsonDagKeyDedupAndMapSizeBudget()

        println("AmbientFeaturesTest: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // =========================================================================
    // 1. MiniJson — Brutal RFC 8259 Independent Oracle
    // =========================================================================

    private fun testMiniJsonRfc8259ControlCharsAndEscapes() {
        // RFC 8259 §7: ALL 32 ASCII control chars 0x00..0x1F MUST be rejected unescaped
        // and MUST be escaped by stringify and round-trip losslessly.
        var allRejected = true
        var allEscapedAndRoundTripped = true
        var detail = ""

        for (code in 0x00..0x1F) {
            val ch = code.toChar()
            val rawStringJson = "\"a${ch}b\""
            val rawKeyJson = "{\"k${ch}\":1}"
            val rawValJson = "{\"k\":\"v${ch}\"}"
            if (MiniJson.parseAny(rawStringJson) != null ||
                MiniJson.parseObject(rawKeyJson) != null ||
                MiniJson.parseObject(rawValJson) != null
            ) {
                allRejected = false
                detail = "unescaped control char 0x${code.toString(16)} was accepted"
                break
            }

            val original = "x${ch}y"
            val encoded = MiniJson.stringify(original)
            if (encoded.any { it.code < 0x20 }) {
                allEscapedAndRoundTripped = false
                detail = "stringify leaked raw control char 0x${code.toString(16)}: $encoded"
                break
            }
            val decoded = MiniJson.parseAny(encoded)
            if (decoded != original) {
                allEscapedAndRoundTripped = false
                detail = "round-trip failed for 0x${code.toString(16)}: encoded=$encoded decoded=$decoded"
                break
            }

            // Explicit \u00XX lowercase and uppercase hex escape parsing
            val hexLo = code.toString(16).padStart(4, '0')
            val hexHi = hexLo.uppercase()
            if (MiniJson.parseAny("\"\\u$hexLo\"") != ch.toString() ||
                MiniJson.parseAny("\"\\u$hexHi\"") != ch.toString()
            ) {
                allEscapedAndRoundTripped = false
                detail = "explicit \\u$hexLo parse failed"
                break
            }
        }
        check("RFC 8259 §7: ALL 32 unescaped control chars 0x00..0x1F rejected on parse", allRejected, detail)
        check("RFC 8259 §7: ALL 32 control chars 0x00..0x1F escaped on stringify & round-trip cleanly", allEscapedAndRoundTripped, detail)

        // All 8 single-char escapes including escaped solidus \/
        checkEq("standard escapes decode", "\"\\/\b\u000C\n\r\t", MiniJson.parseAny("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\""))
        checkEq("escaped quotes & backslash round-trip", "a\"b\\c/d", MiniJson.parseAny(MiniJson.stringify("a\"b\\c/d")))

        // Invalid escape sequences MUST be rejected
        val badEscapes = listOf(
            "\"\\a\"", "\"\\v\"", "\"\\0\"", "\"\\'\"", "\"\\x41\"",
            "\"\\u\"", "\"\\u0\"", "\"\\u01\"", "\"\\u012\"",
            "\"\\u-001\"", "\"\\u+001\"", "\"\\u 041\"", "\"\\u041g\"", "\"\\u041G\"",
            "\"unterminated\\", "\"\\\""
        )
        for (bad in badEscapes) {
            checkEq("invalid escape rejected: $bad", null, MiniJson.parseAny(bad))
        }
    }

    private fun testMiniJsonRfc8259SurrogatePairsAndUnpairedRejection() {
        // Valid UTF-16 surrogate pairs -> exact Unicode supplementary scalar values
        val grin = MiniJson.parseAny("\"\\uD83D\\uDE00\"") as? String
        checkEq("surrogate pair \\uD83D\\uDE00 -> U+1F600", 0x1F600, grin?.codePointAt(0))
        checkEq("surrogate pair length == 2 UTF-16 units", 2, grin?.length)

        val clef = MiniJson.parseAny("\"\\uD834\\uDD1E\"") as? String
        checkEq("surrogate pair \\uD834\\uDD1E -> U+1D11E", 0x1D11E, clef?.codePointAt(0))

        val minSupp = MiniJson.parseAny("\"\\uD800\\uDC00\"") as? String
        checkEq("min supplementary pair U+10000", 0x10000, minSupp?.codePointAt(0))

        val maxSupp = MiniJson.parseAny("\"\\uDBFF\\uDFFF\"") as? String
        checkEq("max supplementary pair U+10FFFF", 0x10FFFF, maxSupp?.codePointAt(0))

        val adjacent = MiniJson.parseAny("\"A\\uD83D\\uDE00\\uD83D\\uDE80Z\"") as? String
        checkEq("adjacent surrogate pairs decode accurately", "A\uD83D\uDE00\uD83D\uDE80Z", adjacent)

        // Raw literal emoji round-trip
        val rawEmoji = "Привет \uD83D\uDE00\uD83D\uDE80 мир"
        checkEq("literal supplementary emoji round-trips", rawEmoji, MiniJson.parseAny(MiniJson.stringify(rawEmoji)))

        // Lone / unpaired / malformed surrogates MUST be rejected on parse (RFC 8259 §8.1 UTF-8 scalar validity)
        val badSurrogates = listOf(
            "\"\\uD800\"" to "lone high U+D800 at EOF",
            "\"\\uD83D\"" to "lone high U+D83D at EOF",
            "\"\\uDBFF\"" to "lone high U+DBFF at EOF",
            "\"\\uD83Dx\"" to "high surrogate followed by ASCII char",
            "\"\\uD83D\\u0041\"" to "high surrogate followed by BMP escape",
            "\"\\uD83D\\uD83D\"" to "two consecutive high surrogates",
            "\"\\uD83D\\n\"" to "high surrogate followed by \\n escape",
            "\"\\uDC00\"" to "lone low U+DC00",
            "\"\\uDE00\"" to "lone low U+DE00",
            "\"\\uDFFF\"" to "lone low U+DFFF",
            "\"\\uDE00\\uD83D\"" to "reversed low+high surrogates",
            "\"\uD83D\"" to "raw literal lone high surrogate",
            "\"\uDE00\"" to "raw literal lone low surrogate",
            "\"\uD83Dx\"" to "raw literal high surrogate + ASCII",
            "\"\\uD83D\uDE00\"" to "escaped high + raw literal low surrogate",
            "\"\uD83D\\uDE00\"" to "raw literal high + escaped low surrogate",
            "{\"\\uD83D\":1}" to "lone surrogate in object key"
        )
        for ((payload, label) in badSurrogates) {
            checkEq("reject unpaired surrogate ($label)", null, MiniJson.parseAny(payload))
        }
    }

    private fun testMiniJsonRfc8259NumbersAndConversions() {
        // Valid RFC 8259 numbers
        checkEq("0 -> 0L", 0L, MiniJson.parseAny("0"))
        checkEq("-0 -> 0L", 0L, MiniJson.parseAny("-0"))
        checkEq("0.0 -> 0.0", 0.0, MiniJson.parseAny("0.0"))
        checkEq("1e-5", 1e-5, MiniJson.parseAny("1e-5"))
        checkEq("1E+10", 1e10, MiniJson.parseAny("1E+10"))
        checkEq("-1.25e+2", -125.0, MiniJson.parseAny("-1.25e+2"))
        checkEq("0e5 -> 0.0", 0.0, MiniJson.parseAny("0e5"))
        checkEq("Long.MAX_VALUE exact", Long.MAX_VALUE, MiniJson.parseAny(Long.MAX_VALUE.toString()))
        checkEq("Long.MIN_VALUE exact", Long.MIN_VALUE, MiniJson.parseAny(Long.MIN_VALUE.toString()))
        val beyondLong = MiniJson.parseAny("9223372036854775808")
        check("integer > Long.MAX_VALUE parses as finite Double", beyondLong is Double && beyondLong.isFinite())

        // Invalid RFC 8259 numbers (MUST reject!)
        val badNumbers = listOf(
            "01", "00", "-01", "-00", "00.5", "[01]", "{\"a\":01}", "{\"a\":-01}",
            "+1", "+0", ".5", "-.5", "1.", "-0.", "-",
            "1e", "1E", "1e+", "1e-", "1.e5",
            "0x10", "0XFF", "1e309", "-1e400", "9".repeat(400),
            "NaN", "Infinity", "-Infinity"
        )
        for (bad in badNumbers) {
            checkEq("RFC 8259 §6 invalid number rejected: $bad", null, MiniJson.parseAny(bad))
        }

        // Strict asInt & asDouble contracts (overflow, IEEE-754 Float 2^31f, fractional rejection, non-finite)
        checkEq("asInt(Int.MAX_VALUE.toLong())", Int.MAX_VALUE, MiniJson.asInt(Int.MAX_VALUE.toLong()))
        checkEq("asInt(Int.MIN_VALUE.toLong())", Int.MIN_VALUE, MiniJson.asInt(Int.MIN_VALUE.toLong()))
        checkEq("asInt(Int.MAX_VALUE + 1L) -> null", null, MiniJson.asInt(Int.MAX_VALUE.toLong() + 1L))
        checkEq("asInt(Int.MIN_VALUE - 1L) -> null", null, MiniJson.asInt(Int.MIN_VALUE.toLong() - 1L))
        checkEq("asInt(4294967319L) wrap-around -> null", null, MiniJson.asInt(4_294_967_319L))
        checkEq("asInt(2^31 as Float 2147483648.0f) MUST be null (IEEE-754 boundary)", null, MiniJson.asInt(2_147_483_648.0f))
        checkEq("asInt(2147483648.0 Double) -> null", null, MiniJson.asInt(2_147_483_648.0))
        checkEq("asInt(exact integer Double 42.0) -> 42", 42, MiniJson.asInt(42.0))
        checkEq("asInt(-0.0) -> 0", 0, MiniJson.asInt(-0.0))
        checkEq("asInt(fractional Double 3.7) MUST be null", null, MiniJson.asInt(3.7))
        checkEq("asInt(fractional Double -2.1) MUST be null", null, MiniJson.asInt(-2.1))
        checkEq("asInt(fractional Float 23.9f) MUST be null", null, MiniJson.asInt(23.9f))
        checkEq("asInt(NaN) -> null", null, MiniJson.asInt(Double.NaN))
        checkEq("asInt(+Infinity) -> null", null, MiniJson.asInt(Double.POSITIVE_INFINITY))
        checkEq("asInt(-Infinity) -> null", null, MiniJson.asInt(Double.NEGATIVE_INFINITY))
        checkEq("asInt(String) -> null", null, MiniJson.asInt("42"))
        checkEq("asDouble(NaN) -> null", null, MiniJson.asDouble(Double.NaN))
        checkEq("asDouble(+Infinity) -> null", null, MiniJson.asDouble(Double.POSITIVE_INFINITY))
        checkEq("asDouble(-Infinity) -> null", null, MiniJson.asDouble(Double.NEGATIVE_INFINITY))
        checkEq("asDouble(Float.NaN) -> null", null, MiniJson.asDouble(Float.NaN))

        // Non-finite numbers stringify safely to JSON null
        checkEq("stringify Double.NaN -> null", "null", MiniJson.stringify(Double.NaN))
        checkEq("stringify Double.+Inf -> null", "null", MiniJson.stringify(Double.POSITIVE_INFINITY))
        checkEq("stringify Double.-Inf -> null", "null", MiniJson.stringify(Double.NEGATIVE_INFINITY))
        checkEq("stringify Float.NaN -> null", "null", MiniJson.stringify(Float.NaN))
        checkEq("stringify Float.+Inf -> null", "null", MiniJson.stringify(Float.POSITIVE_INFINITY))
    }

    private fun testMiniJsonRfc8259GrammarWhitespaceAndDeepNesting() {
        // Trailing commas, trailing garbage, syntax violations
        val malformed = listOf(
            "", "   ", "\t\r\n",
            "[1,]", "[,]", "[1,,2]", "[1 2]", "[1", "]",
            "{\"a\":1,}", "{,}", "{\"a\":1 \"b\":2}", "{\"a\" 1}", "{a:1}", "{'a':1}", "{\"a\":}", "{\"a\":1", "}",
            "{} garbage", "[] 1", "123 456", "\"a\"\"b\"", "true false", "null null",
            "True", "FALSE", "NULL", "undefined", "tru", "fals", "nul",
            "/*comment*/{}", "//comment\n{}",
            // Non-RFC 8259 whitespace chars MUST be rejected (mid-document BOM still rejected)
            "\u000B{}", "\u000C{}", "\u00A0{}", "{\uFEFF\"a\":1}", "{\u000C\"a\":1}", "[\u00A01]"
        )
        for (bad in malformed) {
            checkEq("malformed JSON rejected: ${bad.replace("\n", "\\n")}", null, MiniJson.parseAny(bad))
        }
        // Leading UTF-8 BOM stripped for Windows/PowerShell JSON compatibility (V-48)
        checkEq("leading UTF-8 BOM parsed cleanly", 1L, MiniJson.parseObject("\uFEFF{\"a\":1}")?.get("a"))

        // Valid RFC 8259 whitespace (SP, HTAB, LF, CR) accepted everywhere
        val wsJson = " \t\r\n{\t\n \"a\" \r\n:\t [ \n1 ,\r2\t] }\r\n "
        val wsParsed = MiniJson.parseObject(wsJson)
        checkEq("RFC whitespace parsed cleanly", listOf(1L, 2L), wsParsed?.get("a"))

        // Duplicate keys: last value wins cleanly without error
        val dupObj = MiniJson.parseObject("""{"a":1,"b":2,"a":3}""")
        checkEq("duplicate key last-value-wins", 3L, dupObj?.get("a"))
        checkEq("duplicate key preserves sibling", 2L, dupObj?.get("b"))

        // Deep nesting MUST NOT throw StackOverflowError (200 & 1000 arrays/objects)
        for (depth in intArrayOf(33, 40, 200, 1000)) {
            val deepArr = "[".repeat(depth) + "]".repeat(depth)
            val deepArrVal = "[".repeat(depth) + "1" + "]".repeat(depth)
            val deepObj = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth)
            val deepEmptyObj = "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1)
            checkEq("depth $depth empty array rejected safely", null, MiniJson.parseArray(deepArr))
            checkEq("depth $depth value array rejected safely", null, MiniJson.parseArray(deepArrVal))
            checkEq("depth $depth nested object rejected safely", null, MiniJson.parseObject(deepObj))
            checkEq("depth $depth empty nested object rejected safely", null, MiniJson.parseObject(deepEmptyObj))
        }
    }

    /** Independent recursive AST structural comparator (handles Long/Double equality and key order). */
    private fun astEquals(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return when {
            a is Boolean && b is Boolean -> a == b
            a is String && b is String -> a == b
            a is Long && b is Long -> a == b
            a is Number && b is Number -> {
                val da = a.toDouble()
                val db = b.toDouble()
                if (da == 0.0 && db == 0.0) true else kotlin.math.abs(da - db) <= 1e-9 * maxOf(1.0, kotlin.math.abs(da))
            }
            a is List<*> && b is List<*> -> {
                if (a.size != b.size) return false
                for (i in a.indices) if (!astEquals(a[i], b[i])) return false
                true
            }
            a is Map<*, *> && b is Map<*, *> -> {
                if (a.size != b.size) return false
                val itA = a.entries.iterator()
                val itB = b.entries.iterator()
                while (itA.hasNext()) {
                    val ea = itA.next()
                    val eb = itB.next()
                    if (ea.key.toString() != eb.key.toString()) return false
                    if (!astEquals(ea.value, eb.value)) return false
                }
                true
            }
            else -> false
        }
    }

    private fun testMiniJsonFiveHundredRandomAstRoundTripFuzz() {
        val rng = Random(0x8259_2026L)

        fun randString(): String {
            val len = rng.nextInt(14)
            val sb = StringBuilder(len + 4)
            repeat(len) {
                when (rng.nextInt(10)) {
                    0 -> sb.append(rng.nextInt(0x20).toChar()) // all 32 control chars
                    1 -> sb.append(charArrayOf('"', '\\', '/', '\b', '\u000C', '\n', '\r', '\t')[rng.nextInt(8)])
                    2 -> sb.append(charArrayOf('П', 'р', 'и', 'в', 'е', 'т', 'Ё', 'Я')[rng.nextInt(8)])
                    3 -> {
                        // Valid Unicode supplementary code point (emoji / symbol)
                        val cp = 0x1F600 + rng.nextInt(64)
                        sb.append(Character.toChars(cp))
                    }
                    else -> sb.append((0x20 + rng.nextInt(95)).toChar())
                }
            }
            return sb.toString()
        }

        fun randAst(depth: Int): Any? {
            val kind = if (depth >= 5) rng.nextInt(5) else rng.nextInt(7)
            return when (kind) {
                0 -> null
                1 -> rng.nextBoolean()
                2 -> when (rng.nextInt(5)) {
                    0 -> 0L
                    1 -> Long.MAX_VALUE
                    2 -> Long.MIN_VALUE
                    else -> rng.nextLong() / 1000L
                }
                3 -> when (rng.nextInt(4)) {
                    0 -> 0.0
                    1 -> -3.14159265358979
                    2 -> 1.25e-7
                    else -> (rng.nextDouble() - 0.5) * 1e9
                }
                4 -> randString()
                5 -> List(rng.nextInt(5)) { randAst(depth + 1) }
                else -> {
                    val m = LinkedHashMap<String, Any?>()
                    repeat(rng.nextInt(5)) {
                        m[randString()] = randAst(depth + 1)
                    }
                    m
                }
            }
        }

        var allCompactOk = true
        var allPrettyOk = true
        var allIdempotent = true
        var failDetail = ""

        for (i in 0 until 500) {
            // Ensure root is non-null so null return always indicates parse failure
            val root: Any = if (i % 2 == 0) {
                LinkedHashMap<String, Any?>().apply {
                    repeat(1 + rng.nextInt(4)) { put(randString(), randAst(1)) }
                }
            } else {
                List(rng.nextInt(6)) { randAst(1) }
            }

            val compact = MiniJson.stringify(root, pretty = false)
            if (compact.any { it.code < 0x20 }) {
                allCompactOk = false
                failDetail = "trial=$i compact leaked control char"
                break
            }
            val parsedCompact = MiniJson.parseAny(compact)
            if (!astEquals(root, parsedCompact)) {
                allCompactOk = false
                failDetail = "trial=$i compact mismatch json=$compact"
                break
            }
            if (MiniJson.stringify(parsedCompact, pretty = false) != compact) {
                allIdempotent = false
                failDetail = "trial=$i compact stringify not idempotent"
                break
            }

            val pretty = MiniJson.stringify(root, pretty = true)
            val parsedPretty = MiniJson.parseAny(pretty)
            if (!astEquals(root, parsedPretty)) {
                allPrettyOk = false
                failDetail = "trial=$i pretty mismatch"
                break
            }
            if (MiniJson.stringify(parsedPretty, pretty = true) != pretty) {
                allIdempotent = false
                failDetail = "trial=$i pretty stringify not idempotent"
                break
            }
        }

        check("MiniJson 500 random nested ASTs round-trip cleanly (compact)", allCompactOk, failDetail)
        check("MiniJson 500 random nested ASTs round-trip cleanly (pretty)", allPrettyOk, failDetail)
        check("MiniJson 500 random nested ASTs stringify is strictly idempotent", allIdempotent, failDetail)
    }

    // =========================================================================
    // 2. NightSchedule — Exhaustive Exact Minute-of-Day Arithmetic Oracle
    // =========================================================================

    /** Independent modular minute-of-day oracle on Z/1440Z. */
    private fun referenceNightWindow(hour: Int, minute: Int, startHour: Int, endHour: Int): Boolean {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val s = startHour.coerceIn(0, 23) * 60
        val e = endHour.coerceIn(0, 23) * 60
        if (s == e) return false
        val now = h * 60 + m
        val windowLen = (e - s + 1440) % 1440
        val offset = (now - s + 1440) % 1440
        return offset < windowLen
    }

    private fun testNightScheduleExhaustiveAll576Schedules1440Minutes() {
        var all829440Match = true
        var allCountsExact = true
        var allComplementsHold = true
        var allEdgesSharp = true
        var detail = ""

        // Exhaustively verify ALL 24 * 24 = 576 (startHour, endHour) schedules over ALL 1440 minutes of the day!
        for (startH in 0..23) {
            for (endH in 0..23) {
                val cfg = NightConfig(mode = NightMode.AUTO, startHour = startH, endHour = endH, nightDimPercent = 55)
                val rev = NightConfig(mode = NightMode.AUTO, startHour = endH, endHour = startH, nightDimPercent = 55)
                var activeMinutes = 0
                for (t in 0 until 1440) {
                    val h = t / 60
                    val m = t % 60
                    val actual = NightSchedule.isNightActive(h, m, cfg)
                    val expected = referenceNightWindow(h, m, startH, endH)
                    if (actual != expected) {
                        all829440Match = false
                        detail = "s=$startH e=$endH at $h:$m expected=$expected actual=$actual"
                        break
                    }
                    if (actual) activeMinutes++
                    if (startH != endH) {
                        val actualRev = NightSchedule.isNightActive(h, m, rev)
                        if (actual == actualRev) {
                            allComplementsHold = false
                            detail = "complement failed for ($startH,$endH) at $h:$m"
                            break
                        }
                    }
                }
                if (!all829440Match || !allComplementsHold) break

                val expectedMinutes = if (startH == endH) 0 else ((endH - startH + 24) % 24) * 60
                if (activeMinutes != expectedMinutes) {
                    allCountsExact = false
                    detail = "s=$startH e=$endH activeMinutes=$activeMinutes expected=$expectedMinutes"
                    break
                }

                // Exact minute-edge sharpness at startHour:00 and endHour:00
                if (startH != endH) {
                    val beforeStartH = (startH + 23) % 24
                    val beforeEndH = (endH + 23) % 24
                    if (NightSchedule.isNightActive(beforeStartH, 59, cfg) ||
                        !NightSchedule.isNightActive(startH, 0, cfg) ||
                        !NightSchedule.isNightActive(beforeEndH, 59, cfg) ||
                        NightSchedule.isNightActive(endH, 0, cfg)
                    ) {
                        allEdgesSharp = false
                        detail = "edge sharpness failed for ($startH,$endH)"
                        break
                    }
                }
            }
            if (!all829440Match || !allComplementsHold || !allCountsExact || !allEdgesSharp) break
        }

        check("NightSchedule matches independent mod-1440 oracle across ALL 576 schedules x 1440 min (829,440 checks)", all829440Match, detail)
        check("NightSchedule active-minute counts exact for all 576 schedules (including equal start==end -> 0)", allCountsExact, detail)
        check("NightSchedule complement symmetry (s,e) == !(e,s) holds at every minute", allComplementsHold, detail)
        check("NightSchedule boundary edges sharp at start:00 (in) and end:00 (out)", allEdgesSharp, detail)

        // Manual ON / OFF override across all 1440 minutes
        val onCfg = NightConfig(mode = NightMode.ON, startHour = 22, endHour = 22)
        val offCfg = NightConfig(mode = NightMode.OFF, startHour = 0, endHour = 23)
        var manualOk = true
        for (t in 0 until 1440) {
            if (!NightSchedule.isNightActive(t / 60, t % 60, onCfg)) manualOk = false
            if (NightSchedule.isNightActive(t / 60, t % 60, offCfg)) manualOk = false
        }
        check("NightMode.ON always true & NightMode.OFF always false across all 1440 min", manualOk)
    }

    private fun testNightScheduleInvalidInputsAndDimStatusClamping() {
        val overnight = NightConfig(mode = NightMode.AUTO, startHour = 22, endHour = 7)
        // Out-of-range hour & minute inputs clamped cleanly to [0..23] and [0..59]
        checkEq("hour=-1 clamped to 00:xx (night)", true, NightSchedule.isNightActive(-1, 30, overnight))
        checkEq("hour=24 clamped to 23:xx (night)", true, NightSchedule.isNightActive(24, 0, overnight))
        checkEq("hour=999 clamped to 23:xx (night)", true, NightSchedule.isNightActive(999, 999, overnight))
        checkEq("minute=-5 at 07:-5 -> 07:00 (day)", false, NightSchedule.isNightActive(7, -5, overnight))
        checkEq("minute=60 at 06:60 -> 06:59 (night)", true, NightSchedule.isNightActive(6, 60, overnight))
        checkEq("minute=999 at 21:999 -> 21:59 (day)", false, NightSchedule.isNightActive(21, 999, overnight))
        checkEq("out-of-range schedule hours clamped in formatSchedule", "00:00–23:00", NightSchedule.formatSchedule(NightConfig(NightMode.AUTO, -5, 99)))
        checkEq("formatSchedule 09..17", "09:00–17:00", NightSchedule.formatSchedule(NightConfig(NightMode.AUTO, 9, 17)))

        // Exhaustive effectiveDimPercent clamping & night >= day monotonicity
        var dimOk = true
        for (base in -20..120 step 5) {
            for (nightDim in -20..120 step 5) {
                val cfg = NightConfig(nightDimPercent = nightDim)
                val day = NightSchedule.effectiveDimPercent(base, false, cfg)
                val night = NightSchedule.effectiveDimPercent(base, true, cfg)
                val expDay = base.coerceIn(0, 70)
                val expNight = maxOf(expDay, nightDim.coerceIn(30, 82))
                if (day != expDay || night != expNight || night < day || day !in 0..70 || night !in 30..82) {
                    dimOk = false
                }
            }
        }
        check("effectiveDimPercent exact clamping & night>=day monotonicity across full grid", dimOk)

        // describeStatus MUST clamp nightDimPercent consistently with effectiveDimPercent
        val hiStatus = NightSchedule.describeStatus(NightConfig(mode = NightMode.ON, nightDimPercent = 999), true)
        val loStatus = NightSchedule.describeStatus(NightConfig(mode = NightMode.ON, nightDimPercent = -50), true)
        check("describeStatus(ON, 999) clamps display to 82% (got: $hiStatus)", hiStatus.contains("82%") && !hiStatus.contains("999"))
        check("describeStatus(ON, -50) clamps display to 30% (got: $loStatus)", loStatus.contains("30%") && !loStatus.contains("-50"))
        checkEq("describeStatus(OFF)", "Выкл", NightSchedule.describeStatus(NightConfig(mode = NightMode.OFF), false))
        check("describeStatus(AUTO active)", NightSchedule.describeStatus(overnight, true).contains("активен"))
        check("describeStatus(AUTO idle)", NightSchedule.describeStatus(overnight, false).contains("ожидание"))

        check("warm tint non-zero at night", NightSchedule.warmTintColor(true) != 0)
        checkEq("warm tint 0 during day", 0, NightSchedule.warmTintColor(false))
        check("clock luminance dimmer at night", NightSchedule.clockLuminanceAlpha(true) < NightSchedule.clockLuminanceAlpha(false))
    }

    // =========================================================================
    // 3. SleepTimerController & SleepTriggerState — Fake-Clock & Concurrency
    // =========================================================================

    private fun testSleepTimerDeterministicFakeClockLifecycleAndOverflow() {
        // Boundary ticks around 0, 1ms, 15s warning, 60s window transition, and negative inputs
        checkEq("remMs=0 -> 0", 0L, SleepTimerController.nextTickDelayMs(0L))
        checkEq("remMs=-1 -> 0", 0L, SleepTimerController.nextTickDelayMs(-1L))
        checkEq("remMs=Long.MIN_VALUE -> 0", 0L, SleepTimerController.nextTickDelayMs(Long.MIN_VALUE))
        checkEq("remMs=1ms -> 26ms", 26L, SleepTimerController.nextTickDelayMs(1L))
        checkEq("remMs=999ms -> 1024ms", 1024L, SleepTimerController.nextTickDelayMs(999L))
        checkEq("remMs=1000ms -> 1025ms", 1025L, SleepTimerController.nextTickDelayMs(1000L))
        checkEq("remMs=15001ms aligns past 15s warning -> 26ms", 26L, SleepTimerController.nextTickDelayMs(15_001L))
        checkEq("remMs=60000ms -> 1025ms (1s window)", 1025L, SleepTimerController.nextTickDelayMs(60_000L))
        checkEq("remMs=60001ms -> 200ms anti-spin", 200L, SleepTimerController.nextTickDelayMs(60_001L))
        checkEq("remMs=150000ms -> 30050ms", 30_050L, SleepTimerController.nextTickDelayMs(150_000L))
        checkEq("remMs=5400000ms (90m) -> 60050ms", 60_050L, SleepTimerController.nextTickDelayMs(5_400_000L))

        // Huge remMs MUST NOT overflow Long+999L or Int truncation into the <=60s fast-tick branch!
        val huge3T = 3_000_000_000_000L // exact multiple of 60_000L -> must delay 60_050ms!
        checkEq("remMs=3e12ms uses minute cadence (60050ms, no Int overflow)", 60_050L, SleepTimerController.nextTickDelayMs(huge3T))
        val hugeMax = Long.MAX_VALUE
        val maxSubMin = hugeMax % 60_000L
        val expectedMaxDelay = ((if (maxSubMin == 0L) 60_000L else maxSubMin) + 50L).coerceAtLeast(200L)
        checkEq("remMs=Long.MAX_VALUE uses minute cadence (no Long+999 overflow)", expectedMaxDelay, SleepTimerController.nextTickDelayMs(hugeMax))

        // Deterministic fake-clock end-to-end simulation for durations 1m, 2m, 15m, 60m, 90m, 240m
        var simAllOk = true
        var simDetail = ""
        for (mins in intArrayOf(1, 2, 15, 60, 90, 240)) {
            var clock = 100_000L
            val deadline = clock + mins * 60_000L
            var ticks = 0
            var sawWarning = false
            var prevRemSec = Int.MAX_VALUE
            while (clock < deadline) {
                val remMs = deadline - clock
                val remSec = ((remMs + 999L) / 1000L).toInt()
                val st = SleepTimerState(active = true, remainingSec = remSec, warningActive = remSec <= 15)
                if (st.warningActive) sawWarning = true
                if (remSec > prevRemSec) {
                    simAllOk = false; simDetail = "mins=$mins remSec went backwards $prevRemSec -> $remSec"; break
                }
                if (st.badgeText.isEmpty()) {
                    simAllOk = false; simDetail = "mins=$mins empty badge while active remSec=$remSec"; break
                }
                prevRemSec = remSec
                val delay = SleepTimerController.nextTickDelayMs(remMs)
                if (delay <= 0L) {
                    simAllOk = false; simDetail = "mins=$mins non-positive delay=$delay at remMs=$remMs"; break
                }
                clock += delay
                ticks++
                if (ticks > mins + 120) {
                    simAllOk = false; simDetail = "mins=$mins spin loop detected ticks=$ticks"; break
                }
            }
            if (!sawWarning && simAllOk) {
                simAllOk = false; simDetail = "mins=$mins missed 15s warning window"
            }
        }
        check("fake-clock sleep lifecycle reaches 0ms with warning & zero spin across 1m..240m", simAllOk, simDetail)
    }

    private fun testSleepTriggerStateMachineRandomWalkAndConcurrency() {
        // 1. Strict idempotency of completeFade & rejection when not fading
        val st1 = SleepTriggerState()
        val (armGen, _) = st1.arm(50_000L)
        checkEq("completeFade before tryBeginSleep MUST fail", false, st1.completeFade(armGen))
        val fireGen = st1.tryBeginSleep()
        check("tryBeginSleep succeeds after arm", fireGen > armGen)
        st1.recordOriginalVolume(fireGen, 14)
        checkEq("first completeFade succeeds", true, st1.completeFade(fireGen))
        checkEq("second completeFade on same gen MUST fail (idempotent)", false, st1.completeFade(fireGen))

        // 2. Post-fade volume restore window: cancelling before restore completes MUST return savedVolume
        val (_, postFadeRestore) = st1.cancel()
        checkEq("cancel during post-fade restore window returns savedVolume 14", 14, postFadeRestore)
        checkEq("second cancel does not double-restore volume", -1, st1.cancel().second)

        // 2b. consumeSavedVolume consumes volume once for current gen only, clearing it for subsequent cancel
        val st2 = SleepTriggerState()
        val (arm2, _) = st2.arm(80_000L)
        val fire2 = st2.tryBeginSleep()
        st2.recordOriginalVolume(fire2, 12)
        checkEq("st2 completeFade succeeds", true, st2.completeFade(fire2))
        checkEq("consumeSavedVolume rejects stale gen", -1, st2.consumeSavedVolume(arm2))
        checkEq("consumeSavedVolume returns saved volume 12 once", 12, st2.consumeSavedVolume(fire2))
        checkEq("consumeSavedVolume second call returns -1", -1, st2.consumeSavedVolume(fire2))
        checkEq("cancel after consumeSavedVolume returns -1", -1, st2.cancel().second)

        // 3. Signed-Long monotonic-clock & Long? disarmed contract (0L / negative / Long.MIN_VALUE arm cleanly; cancel disarms)
        val stMono = SleepTriggerState()
        checkEq("fresh SleepTriggerState snapshotDeadline is null", null, stMono.snapshotDeadline())
        checkEq("fresh SleepTriggerState tryBeginSleep returns -1L", -1L, stMono.tryBeginSleep())

        for (dl in longArrayOf(0L, -5_000L, Long.MIN_VALUE)) {
            val (gArm, _) = stMono.arm(dl)
            checkEq("arm($dl) preserves exact signed snapshotDeadline", dl, stMono.snapshotDeadline())
            val gFire = stMono.tryBeginSleep()
            check("arm($dl) allows tryBeginSleep to fire once", gFire > gArm)
            checkEq("tryBeginSleep after arm($dl) resets snapshotDeadline to null", null, stMono.snapshotDeadline())
            checkEq("double tryBeginSleep after arm($dl) rejected (-1L)", -1L, stMono.tryBeginSleep())
        }

        stMono.arm(42_000L)
        stMono.cancel()
        checkEq("cancel() clears snapshotDeadline to null", null, stMono.snapshotDeadline())
        checkEq("tryBeginSleep after cancel() returns -1L", -1L, stMono.tryBeginSleep())

        // 3b. expectedGen & nowElapsedMs premature/tolerance guard (including near Long.MAX_VALUE without overflow)
        val stGuard = SleepTriggerState()
        val (gGuard, _) = stGuard.arm(50_000L)
        checkEq("tryBeginSleep rejects stale expectedGen", -1L, stGuard.tryBeginSleep(expectedGen = gGuard - 1L, nowElapsedMs = 50_000L))
        checkEq("stale expectedGen keeps timer armed", 50_000L, stGuard.snapshotDeadline())
        checkEq("tryBeginSleep rejects premature alarm (47999ms < 50000-2000)", -1L, stGuard.tryBeginSleep(expectedGen = gGuard, nowElapsedMs = 47_999L, toleranceMs = 2_000L))
        checkEq("premature alarm keeps timer armed", 50_000L, stGuard.snapshotDeadline())
        val gGuardFire = stGuard.tryBeginSleep(expectedGen = gGuard, nowElapsedMs = 48_000L, toleranceMs = 2_000L)
        check("tryBeginSleep fires at exact tolerance boundary 48000ms", gGuardFire > gGuard)
        checkEq("fired timer clears snapshotDeadline to null", null, stGuard.snapshotDeadline())

        val (gMax1, _) = stGuard.arm(Long.MAX_VALUE)
        checkEq("Long.MAX_VALUE deadline rejects now=MAX-2001 (no overflow)", -1L, stGuard.tryBeginSleep(expectedGen = gMax1, nowElapsedMs = Long.MAX_VALUE - 2_001L, toleranceMs = 2_000L))
        val gMaxFire1 = stGuard.tryBeginSleep(expectedGen = gMax1, nowElapsedMs = Long.MAX_VALUE - 2_000L, toleranceMs = 2_000L)
        check("Long.MAX_VALUE deadline fires at exact tolerance boundary MAX-2000", gMaxFire1 > gMax1)
        val (gMax2, _) = stGuard.arm(Long.MAX_VALUE)
        val gMaxFire2 = stGuard.tryBeginSleep(expectedGen = gMax2, nowElapsedMs = Long.MAX_VALUE - 1L, toleranceMs = 2_000L)
        checkEq("Long.MAX_VALUE deadline fires at MAX-1 without Long addition overflow", true, gMaxFire2 > gMax2)

        // 3c. V-08: SleepTriggerState.restore & earlyDeadline for inexact alarm re-arm & process recovery
        val stRestore = SleepTriggerState()
        checkEq("restore(deadline, gen=10) returns restored gen when idle", 10L, stRestore.restore(90_000L, 10L))
        checkEq("restore sets snapshotDeadline", 90_000L, stRestore.snapshotDeadline())
        checkEq("restore rejects second restore while armed", -1L, stRestore.restore(95_000L, 20L))
        checkEq("earlyDeadline returns (deadline, gen) when alarm fires >2s early", 90_000L to 10L, stRestore.earlyDeadline(10L, 85_000L, 2_000L))
        checkEq("earlyDeadline returns null within 2s tolerance window", null, stRestore.earlyDeadline(10L, 88_000L, 2_000L))
        checkEq("earlyDeadline returns null on stale gen", null, stRestore.earlyDeadline(9L, 85_000L, 2_000L))
        check("restored timer fires on exact restored gen", stRestore.tryBeginSleep(expectedGen = 10L, nowElapsedMs = 88_000L, toleranceMs = 2_000L) > 10L)

        // 4. 500-step randomized state-machine walk checked against independent reference model
        val rng = Random(0x51EE_2026L)
        val sut = SleepTriggerState()
        var refArmed = false
        var refFading = false
        var refDeadline: Long? = null
        var refGen = 0L
        var refSavedVol = -1
        val knownGens = mutableListOf(0L)
        var walkOk = true
        var walkDetail = ""

        for (step in 0 until 500) {
            when (rng.nextInt(7)) {
                0 -> { // positive monotonic arm
                    val dl = 1000L + rng.nextInt(500_000).toLong()
                    val (g, rv) = sut.arm(dl)
                    val expRv = if (refSavedVol > 0) refSavedVol else -1
                    refGen++
                    refArmed = true
                    refFading = false
                    refDeadline = dl
                    refSavedVol = -1
                    knownGens.add(g)
                    if (g != refGen || rv != expRv) {
                        walkOk = false; walkDetail = "step=$step arm got=($g,$rv) exp=($refGen,$expRv)"; break
                    }
                }
                1 -> { // zero / negative signed monotonic arm (valid deadline!)
                    val signedDl = when (rng.nextInt(3)) {
                        0 -> 0L
                        1 -> -(1L + rng.nextInt(10_000))
                        else -> Long.MIN_VALUE
                    }
                    val (g, rv) = sut.arm(signedDl)
                    val expRv = if (refSavedVol > 0) refSavedVol else -1
                    refGen++
                    refArmed = true
                    refFading = false
                    refDeadline = signedDl
                    refSavedVol = -1
                    knownGens.add(g)
                    if (g != refGen || rv != expRv) {
                        walkOk = false; walkDetail = "step=$step signed arm($signedDl) got=($g,$rv) exp=($refGen,$expRv)"; break
                    }
                }
                2 -> { // tryBeginSleep
                    val g = sut.tryBeginSleep()
                    val exp = if (!refArmed || refFading) {
                        -1L
                    } else {
                        refArmed = false
                        refDeadline = null
                        refFading = true
                        refGen++
                        refGen
                    }
                    if (g > 0L) knownGens.add(g)
                    if (g != exp) {
                        walkOk = false; walkDetail = "step=$step tryBeginSleep got=$g exp=$exp"; break
                    }
                }
                3 -> { // recordOriginalVolume with current or stale gen
                    val g = if (rng.nextBoolean()) refGen else knownGens[rng.nextInt(knownGens.size)]
                    val vol = rng.nextInt(16)
                    sut.recordOriginalVolume(g, vol)
                    if (g == refGen && refFading) refSavedVol = vol
                }
                4 -> { // completeFade with current or stale gen
                    val g = if (rng.nextBoolean()) refGen else knownGens[rng.nextInt(knownGens.size)]
                    val ok = sut.completeFade(g)
                    val exp = if (g == refGen && refFading) {
                        refFading = false
                        true
                    } else {
                        false
                    }
                    if (ok != exp) {
                        walkOk = false; walkDetail = "step=$step completeFade($g) got=$ok exp=$exp"; break
                    }
                }
                5 -> { // cancel
                    val (g, rv) = sut.cancel()
                    val expRv = if (refSavedVol > 0) refSavedVol else -1
                    refGen++
                    refArmed = false
                    refFading = false
                    refDeadline = null
                    refSavedVol = -1
                    knownGens.add(g)
                    if (g != refGen || rv != expRv) {
                        walkOk = false; walkDetail = "step=$step cancel got=($g,$rv) exp=($refGen,$expRv)"; break
                    }
                }
                6 -> { // query isCurrent + snapshotDeadline
                    val g = if (rng.nextBoolean()) refGen else knownGens[rng.nextInt(knownGens.size)]
                    val reqFade = rng.nextBoolean()
                    val expCur = (g == refGen) && (!reqFade || refFading)
                    val expDl: Long? = if (refArmed) refDeadline else null
                    if (sut.isCurrent(g, reqFade) != expCur || sut.snapshotDeadline() != expDl) {
                        walkOk = false; walkDetail = "step=$step query mismatch"; break
                    }
                }
            }
        }
        check("SleepTriggerState 500-step randomized walk matches independent oracle", walkOk, walkDetail)

        // 5. Multi-threaded concurrency race: 8 threads racing tryBeginSleep across 150 rounds
        var allRacesSingleWinner = true
        var raceError: Throwable? = null
        var anyAlive = false
        val threadsCount = 8
        for (round in 0 until 150) {
            val shared = SleepTriggerState()
            shared.arm(10_000L + round)
            val ready = CountDownLatch(threadsCount)
            val go = CountDownLatch(1)
            val done = CountDownLatch(threadsCount)
            val winners = AtomicInteger(0)
            val errRef = AtomicReference<Throwable?>(null)
            val workers = (0 until threadsCount).map {
                Thread {
                    try {
                        ready.countDown()
                        if (!go.await(2, TimeUnit.SECONDS)) throw AssertionError("round=$round go timeout")
                        if (shared.tryBeginSleep() > 0L) winners.incrementAndGet()
                    } catch (t: Throwable) {
                        errRef.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }.apply { isDaemon = true; start() }
            }
            val readyOk = ready.await(2, TimeUnit.SECONDS)
            go.countDown()
            val doneOk = done.await(2, TimeUnit.SECONDS)
            workers.forEach { it.join(1_000L) }
            if (workers.any { it.isAlive }) anyAlive = true
            if (errRef.get() != null) raceError = errRef.get()
            if (!readyOk || !doneOk || winners.get() != 1 || raceError != null || anyAlive) {
                allRacesSingleWinner = false
                break
            }
        }
        check("SleepTriggerState 8-thread race x 150 rounds: strictly 1 winner per round", allRacesSingleWinner && raceError == null && !anyAlive, "err=$raceError alive=$anyAlive")
    }

    // =========================================================================
    // 4. AmbientModels — Exhaustive Boundaries, Zero-Alloc, & Clock Safe-Zone
    // =========================================================================

    private fun testAmbientModelsBoundariesZeroAllocAndClockLayout() {
        // AmbientClockStyle & NightMode enum cycles & round-trips
        checkEq("4 clock styles", 4, AmbientClockStyle.entries.size)
        for (st in AmbientClockStyle.entries) checkEq("clockStyle round-trip ${st.name}", st, AmbientClockStyle.fromCode(st.code))
        checkEq("clockStyle unknown -> THIN", AmbientClockStyle.THIN, AmbientClockStyle.fromCode(-99))
        var cs = AmbientClockStyle.THIN
        repeat(AmbientClockStyle.entries.size) { cs = AmbientClockStyle.next(cs) }
        checkEq("AmbientClockStyle.next full cycle", AmbientClockStyle.THIN, cs)

        checkEq("3 night modes", 3, NightMode.entries.size)
        for (nm in NightMode.entries) checkEq("nightMode round-trip ${nm.name}", nm, NightMode.fromCode(nm.code))
        checkEq("nightMode unknown -> AUTO", NightMode.AUTO, NightMode.fromCode(42))
        var nm = NightMode.AUTO
        repeat(NightMode.entries.size) { nm = NightMode.next(nm) }
        checkEq("NightMode.next full cycle", NightMode.AUTO, nm)

        // SleepTimerState badgeText boundaries + Int.MAX_VALUE overflow check!
        checkEq("sleep inactive -> empty", "", SleepTimerState(false, 600).badgeText)
        checkEq("sleep 0s -> empty", "", SleepTimerState(true, 0).badgeText)
        checkEq("sleep -10s -> empty", "", SleepTimerState(true, -10).badgeText)
        checkEq("sleep 1s -> 1с", "1с", SleepTimerState(true, 1).badgeText)
        checkEq("sleep 60s -> 60с", "60с", SleepTimerState(true, 60).badgeText)
        checkEq("sleep 61s -> 2м (ceil)", "2м", SleepTimerState(true, 61).badgeText)
        checkEq("sleep 120s -> 2м", "2м", SleepTimerState(true, 120).badgeText)
        checkEq("sleep 121s -> 3м", "3м", SleepTimerState(true, 121).badgeText)
        checkEq("sleep 2520s -> 42м", "42м", SleepTimerState(true, 2520).badgeText)
        checkEq("sleep Int.MAX_VALUE MUST NOT overflow to negative", "35791395м", SleepTimerState(true, Int.MAX_VALUE).badgeText)

        // WeatherConfig boundary coordinates
        checkEq("valid coords configured", true, WeatherConfig("Казань", 55.79, 49.11).isConfigured)
        checkEq("exact poles & antimeridian valid", true, WeatherConfig("Pole", -90.0, 180.0).isConfigured)
        checkEq("exact +90 / -180 valid", true, WeatherConfig("North", 90.0, -180.0).isConfigured)
        checkEq("lat > 90 rejected", false, WeatherConfig("Bad", 90.0001, 0.0).isConfigured)
        checkEq("lat < -90 rejected", false, WeatherConfig("Bad", -90.0001, 0.0).isConfigured)
        checkEq("lon > 180 rejected", false, WeatherConfig("Bad", 0.0, 180.0001).isConfigured)
        checkEq("lon < -180 rejected", false, WeatherConfig("Bad", 0.0, -180.0001).isConfigured)
        checkEq("NaN coords rejected", false, WeatherConfig("Bad", Double.NaN, 0.0).isConfigured)
        checkEq("+Infinity coords rejected", false, WeatherConfig("Bad", Double.POSITIVE_INFINITY, 0.0).isConfigured)
        checkEq("blank city rejected", false, WeatherConfig("   ", 55.0, 49.0).isConfigured)

        // Precomputed zero-alloc refs
        val both = NowPlayingState("org.smarttube.stable", "SmartTube", "Live 4K", "Nature Channel", true)
        checkEq("NowPlaying displayTitle", "Live 4K", both.displayTitle)
        checkEq("NowPlaying displaySubtitle", "Nature Channel · SmartTube", both.displaySubtitle)
        check("NowPlaying displayTitle stored val", both.displayTitle === both.displayTitle)
        check("NowPlaying displaySubtitle stored val", both.displaySubtitle === both.displaySubtitle)
        checkEq("NowPlaying artist only", "Artist", NowPlayingState("p", "", "Song", "Artist", true).displaySubtitle)
        checkEq("NowPlaying fallback to appLabel", "Kinopoisk", NowPlayingState("p", "Kinopoisk", "", "", false).displayTitle)

        val snapPos = WeatherSnapshot("Казань", 4, 2, 10, WeatherIcon.CLEAR, "Ясно")
        val snapZero = WeatherSnapshot("Казань", 0, -1, 5, WeatherIcon.FOG, "Туман")
        val snapNeg = WeatherSnapshot("Казань", -12, -16, 8, WeatherIcon.SNOW, "Снег")
        checkEq("positive temp prefix", "+4°", snapPos.pillTempText)
        checkEq("zero temp no plus", "0°", snapZero.pillTempText)
        checkEq("negative temp", "-12°", snapNeg.pillTempText)
        check("pillTempText stored val", snapPos.pillTempText === snapPos.pillTempText)
        check("ambientSummary stored val", snapPos.ambientSummary === snapPos.ambientSummary)

        val ov = AmbientOverlayData(showClock = false, blackout = true)
        checkEq("blackout decoupled from showClock", true, ov.blackout && !ov.showClock)
        checkEq("WolTarget invalid MAC -> isConfigured=false", false, WolTarget(mac = "00:00:00:00:00:00").isConfigured)
        checkEq("WolTarget valid MAC -> isConfigured=true", true, WolTarget(mac = "10:20:30:40:50:60").isConfigured)

        // AmbientClockLayout safe-zone geometry across 720p, 1080p, 1440p, 4K, ultrawide & edge ticks
        val resolutions = listOf(
            1280f to 720f,
            1920f to 1080f,
            2560f to 1440f,
            3840f to 2160f,
            2560f to 1080f
        )
        for ((w, h) in resolutions) {
            var allSafe = true
            var worstBottomU = 0f
            var minTextW = Float.MAX_VALUE
            val cornersSeen = HashSet<Int>()
            for (style in AmbientClockStyle.entries) {
                for (tick in listOf(-10, Int.MIN_VALUE, Int.MAX_VALUE) + (0 until 120).toList()) {
                    val l = AmbientClockLayout.compute(w, h, tick, style)
                    if (tick in 0 until 60) cornersSeen.add(l.corner)
                    if (!l.anchorX.isFinite() || !l.anchorY.isFinite() || !l.subY.isFinite() || !l.nowPlayingY.isFinite() || !l.maxTextWidth.isFinite()) {
                        allSafe = false
                    }
                    val bottomU = (l.nowPlayingY + 12f * l.u) / l.u
                    if (bottomU > worstBottomU) worstBottomU = bottomU
                    if (bottomU > 1044f) allSafe = false
                    val edgeMarginU = if (l.rightAligned) (w - l.anchorX) / l.u else l.anchorX / l.u
                    if (edgeMarginU < 68f) allSafe = false
                    val twU = l.maxTextWidth / l.u
                    if (twU < minTextW) minTextW = twU
                    if (style == AmbientClockStyle.ANALOG) {
                        val topU = (l.analogCy - l.analogRadius) / l.u
                        val botU = (l.analogCy + l.analogRadius) / l.u
                        val leftU = (l.analogCx - l.analogRadius) / l.u
                        val rightU = (l.analogCx + l.analogRadius) / l.u
                        if (topU < 44f || botU > 920f || leftU < 64f || rightU > (w / l.u) - 64f) {
                            allSafe = false
                        }
                    }
                }
            }
            val label = "${w.toInt()}x${h.toInt()}"
            check("$label all 4 corners visited in 60-min cycle", cornersSeen == setOf(0, 1, 2, 3))
            check("$label clock layout safe-zone & finite (worstBot=$worstBottomU minTextW=$minTextW)", allSafe && minTextW >= 500f)
        }
    }

    // =========================================================================
    // 5. MiniJson — Cycles, Depth 32/33 Exact Boundary, 65,536 UTF-16, Numeric, Concurrency
    // =========================================================================

    private fun testMiniJsonCyclesDepth32AllUtf16NumericAndConcurrency() {
        fun assertThrowsIae(name: String, block: () -> Unit) {
            var threwIae = false
            try {
                block()
            } catch (_: IllegalArgumentException) {
                threwIae = true
            } catch (t: Throwable) {
                check(name, false, "unexpected throwable: ${t::class.java.simpleName}: ${t.message}")
                return
            }
            check(name, threwIae, "expected IllegalArgumentException but succeeded")
        }

        // 1. Direct & indirect cycles MUST throw IllegalArgumentException (NEVER StackOverflowError)
        val selfMap = LinkedHashMap<String, Any?>()
        selfMap["self"] = selfMap
        val selfList = ArrayList<Any?>()
        selfList.add(selfList)
        val selfSet = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        selfSet.add(selfSet)

        // Indirect 3-node cycle: Map -> List -> Set -> Map
        val indMap = LinkedHashMap<String, Any?>()
        val indList = ArrayList<Any?>()
        val indSet = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        indSet.add(indMap)
        indList.add(indSet)
        indMap["next"] = indList

        // Custom cyclic Iterable yielding itself
        val selfIterable = object : Iterable<Any?> {
            override fun iterator(): Iterator<Any?> = listOf<Any?>(this).iterator()
        }

        for (pretty in booleanArrayOf(false, true)) {
            assertThrowsIae("cyclic Map throws IAE (pretty=$pretty)") { MiniJson.stringify(selfMap, pretty) }
            assertThrowsIae("cyclic List throws IAE (pretty=$pretty)") { MiniJson.stringify(selfList, pretty) }
            assertThrowsIae("cyclic Set throws IAE (pretty=$pretty)") { MiniJson.stringify(selfSet, pretty) }
            assertThrowsIae("indirect Map->List->Set->Map cycle throws IAE (pretty=$pretty)") { MiniJson.stringify(indMap, pretty) }
            assertThrowsIae("custom cyclic Iterable throws IAE (pretty=$pretty)") { MiniJson.stringify(selfIterable, pretty) }
        }

        // 2. Shared DAG siblings MUST succeed cleanly (not falsely flagged as cycle!)
        val sharedLeaf = listOf(1L, 2L)
        val sharedObj = linkedMapOf<String, Any?>("nums" to sharedLeaf, "dup" to sharedLeaf)
        val dag = linkedMapOf<String, Any?>("a" to sharedObj, "b" to sharedObj, "c" to listOf(sharedLeaf, sharedLeaf))
        val dagJson = MiniJson.stringify(dag)
        val dagParsed = MiniJson.parseObject(dagJson)
        check("shared DAG siblings stringify & round-trip cleanly", astEquals(dag, dagParsed))

        // 3. Exact MAX_DEPTH=32 accepted & depth=33 rejected on BOTH parseAny and stringify (incl. empty leaves!)
        fun buildNestedList(depth: Int, leaf: Any?): List<Any?> {
            var cur: List<Any?> = if (leaf === Unit) emptyList() else listOf(leaf)
            repeat(depth - 1) { cur = listOf(cur) }
            return cur
        }
        fun buildNestedMap(depth: Int, emptyLeaf: Boolean): Map<String, Any?> {
            var cur: Map<String, Any?> = if (emptyLeaf) emptyMap() else mapOf("v" to 1L)
            repeat(depth - 1) { cur = mapOf("a" to cur) }
            return cur
        }
        fun buildMixed(depth: Int): Any {
            var cur: Any = emptyMap<String, Any?>()
            for (lvl in 1 until depth) {
                cur = if (lvl % 2 == 1) listOf(cur) else mapOf("k" to cur)
            }
            return cur
        }

        val list32Empty = buildNestedList(32, Unit)
        val list32Val = buildNestedList(32, 1L)
        val map32Empty = buildNestedMap(32, emptyLeaf = true)
        val map32Val = buildNestedMap(32, emptyLeaf = false)
        val mixed32 = buildMixed(32)

        for ((label, obj) in listOf(
            "depth-32 empty list" to list32Empty,
            "depth-32 scalar list" to list32Val,
            "depth-32 empty map" to map32Empty,
            "depth-32 scalar map" to map32Val,
            "depth-32 mixed map/list" to mixed32
        )) {
            val encoded = MiniJson.stringify(obj)
            val decoded = MiniJson.parseAny(encoded)
            check("$label stringifies AND parses non-null", decoded != null && astEquals(obj, decoded))
        }

        val list33Empty = buildNestedList(33, Unit)
        val list33Val = buildNestedList(33, 1L)
        val map33Empty = buildNestedMap(33, emptyLeaf = true)
        val map33Val = buildNestedMap(33, emptyLeaf = false)
        val mixed33 = buildMixed(33)

        assertThrowsIae("depth-33 empty list throws IAE on stringify") { MiniJson.stringify(list33Empty) }
        assertThrowsIae("depth-33 scalar list throws IAE on stringify") { MiniJson.stringify(list33Val) }
        assertThrowsIae("depth-33 empty map throws IAE on stringify") { MiniJson.stringify(map33Empty) }
        assertThrowsIae("depth-33 scalar map throws IAE on stringify") { MiniJson.stringify(map33Val) }
        assertThrowsIae("depth-33 mixed map/list throws IAE on stringify") { MiniJson.stringify(mixed33) }

        // Exact depth 32 raw JSON parse acceptance vs depth 33 rejection
        check("parseAny accepts exact depth-32 empty array", MiniJson.parseArray("[".repeat(32) + "]".repeat(32)) != null)
        check("parseAny accepts exact depth-32 scalar array", MiniJson.parseArray("[".repeat(32) + "1" + "]".repeat(32)) != null)
        check("parseAny accepts exact depth-32 empty object", MiniJson.parseObject("{\"a\":".repeat(31) + "{}" + "}".repeat(31)) != null)
        check("parseAny accepts exact depth-32 scalar object", MiniJson.parseObject("{\"a\":".repeat(32) + "1" + "}".repeat(32)) != null)

        // 4. Exhaustive ALL 65,536 UTF-16 code units (0x0000..0xFFFF) via stringify & escapeString
        var all65536Ok = true
        var utfDetail = ""
        for (code in 0x0000..0xFFFF) {
            val ch = code.toChar()
            val s = ch.toString()
            val strJson = MiniJson.stringify(s)
            val escJson = MiniJson.escapeString(s)
            if (strJson != escJson) {
                all65536Ok = false
                utfDetail = "stringify != escapeString at U+${code.toString(16)}"
                break
            }
            val parsed = MiniJson.parseAny(strJson) as? String
            val expected = if (code in 0xD800..0xDFFF) "\uFFFD" else s
            if (parsed != expected) {
                all65536Ok = false
                utfDetail = "round-trip mismatch at U+${code.toString(16)}: exp=$expected got=$parsed json=$strJson"
                break
            }
        }
        check("ALL 65,536 UTF-16 code units self-parse via stringify/escapeString (lone surrogates->U+FFFD, 0x7F & BMP lossless)", all65536Ok, utfDetail)

        // Compound surrogate sanitization in values AND object keys (e.g. String.take splitting emoji)
        val truncatedEmoji = "🎬".substring(0, 1)
        checkEq("truncated emoji value sanitized to U+FFFD", "\uFFFD", MiniJson.parseAny(MiniJson.stringify(truncatedEmoji)))
        checkEq("suffix lone high sanitized", "Song \uFFFD", MiniJson.parseAny(MiniJson.stringify("Song \uD83D")))
        checkEq("reversed surrogates sanitized to double U+FFFD", "\uFFFD\uFFFD", MiniJson.parseAny(MiniJson.stringify("\uDE00\uD83D")))
        checkEq("high + valid pair recovers pair", "\uFFFD\uD83D\uDE00", MiniJson.parseAny(MiniJson.stringify("\uD83D\uD83D\uDE00")))
        checkEq("valid pair + lone high preserves pair", "\uD83D\uDE00\uFFFD", MiniJson.parseAny(MiniJson.stringify("\uD83D\uDE00\uD83D")))
        val surrogateKeyObj = MiniJson.parseObject(MiniJson.stringify(mapOf("k\uD83D" to "v\uDE00")))
        checkEq("lone surrogate in object key & value sanitized and parseable", "v\uFFFD", surrogateKeyObj?.get("k\uFFFD"))

        // 5. Numeric, container & null-key edge cases
        checkEq("asInt(-2147483648.0f) == Int.MIN_VALUE", Int.MIN_VALUE, MiniJson.asInt(-2_147_483_648.0f))
        checkEq("asInt(-2147483904.0f) -> null", null, MiniJson.asInt(-2_147_483_904.0f))
        checkEq("asInt(-2147483649.0) -> null", null, MiniJson.asInt(-2_147_483_649.0))
        checkEq("asInt(2147483520.0f) exact Float < Int.MAX", 2_147_483_520, MiniJson.asInt(2_147_483_520.0f))
        checkEq("asInt(1e-300) -> null", null, MiniJson.asInt(1e-300))
        checkEq("asInt(Short 42) -> 42", 42, MiniJson.asInt(42.toShort()))
        checkEq("asInt(Byte -7) -> -7", -7, MiniJson.asInt((-7).toByte()))
        checkEq("asDouble(Short 42) -> 42.0", 42.0, MiniJson.asDouble(42.toShort()))
        checkEq("asDouble(Byte -7) -> -7.0", -7.0, MiniJson.asDouble((-7).toByte()))
        checkEq("asDouble(Float 1.5f) -> 1.5", 1.5, MiniJson.asDouble(1.5f))
        checkEq("asDouble(Long 123L) -> 123.0", 123.0, MiniJson.asDouble(123L))

        val negZeroParsed = MiniJson.parseAny(MiniJson.stringify(-0.0)) as? Double
        check(
            "-0.0 sign bit preserved through stringify & parseAny",
            negZeroParsed != null && java.lang.Double.doubleToRawLongBits(negZeroParsed) == java.lang.Double.doubleToRawLongBits(-0.0)
        )
        checkEq("0e99999999 parses to 0.0", 0.0, MiniJson.parseAny("0e99999999"))
        val underflowTiny = MiniJson.parseAny("1e-99999999")
        checkEq("1e-99999999 underflows cleanly to 0.0 asDouble", 0.0, MiniJson.asDouble(underflowTiny))
        checkEq("1e-99999999 preserves non-integrality for asInt", null, MiniJson.asInt(underflowTiny))
        checkEq("Double.MAX_VALUE round-trip", Double.MAX_VALUE, MiniJson.parseAny(MiniJson.stringify(Double.MAX_VALUE)))
        checkEq("Double.MIN_VALUE round-trip", Double.MIN_VALUE, MiniJson.parseAny(MiniJson.stringify(Double.MIN_VALUE)))

        val setJson = MiniJson.stringify(linkedSetOf("alpha", "beta"))
        checkEq("Set stringifies as JSON array", listOf("alpha", "beta"), MiniJson.parseArray(setJson))
        val seqIterable = Iterable { listOf(10L, 20L).iterator() }
        checkEq("non-List Iterable stringifies as JSON array", listOf(10L, 20L), MiniJson.parseArray(MiniJson.stringify(seqIterable)))
        val nullKeyMap = LinkedHashMap<String?, Any?>().apply {
            put(null, 1L)
            put("ok", true)
        }
        val parsedNullKey = MiniJson.parseObject(MiniJson.stringify(nullKeyMap))
        checkEq("null-key Map stringifies key as 'null'", 1L, parsedNullKey?.get("null"))
        checkEq("null-key Map preserves sibling key", true, parsedNullKey?.get("ok"))

        // 6. 8-thread concurrent stringify + parseObject stress
        val threadCount = 8
        val ready = CountDownLatch(threadCount)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val errors = AtomicInteger(0)
        val workers = (0 until threadCount).map { t ->
            Thread {
                try {
                    ready.countDown()
                    if (!go.await(5, TimeUnit.SECONDS)) {
                        errors.incrementAndGet()
                        return@Thread
                    }
                    for (iter in 0 until 200) {
                        val payload = linkedMapOf<String, Any?>(
                            "tid" to t.toLong(),
                            "iter" to iter.toLong(),
                            "text" to "Привет \uD83D\uDE00 #$t:$iter\t\"\\",
                            "nums" to listOf(-1L, 0.5, Long.MAX_VALUE)
                        )
                        val json = MiniJson.stringify(payload, pretty = (iter % 2 == 0))
                        val parsed = MiniJson.parseObject(json)
                        if (!astEquals(payload, parsed)) {
                            errors.incrementAndGet()
                            break
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        val readyOk = ready.await(5, TimeUnit.SECONDS)
        go.countDown()
        val finished = done.await(15, TimeUnit.SECONDS)
        workers.forEach { it.join(2_000L) }
        check("MiniJson 8-thread x 200-iter concurrent stringify/parseObject zero errors", readyOk && finished && errors.get() == 0 && workers.none { it.isAlive }, "ready=$readyOk finished=$finished errors=${errors.get()}")
    }

    // =========================================================================
    // 6. AmbientClockLayout Adversarial Geometry & AmbientModels / NightSchedule Contracts
    // =========================================================================

    private fun testAmbientClockLayoutAdversarialAndModelsContracts() {
        // 1. Exact bit-for-bit parity on 720p..4K & 21:9 against original landscape TV formula
        val tvResolutions = listOf(
            1280f to 720f,
            1920f to 1080f,
            2560f to 1440f,
            3840f to 2160f,
            2560f to 1080f
        )
        var tvBitExact = true
        var tvDetail = ""
        for ((w, h) in tvResolutions) {
            for (style in AmbientClockStyle.entries) {
                for (tick in 0 until 120) {
                    val got = AmbientClockLayout.compute(w, h, tick, style)
                    val expU = h / 1080f
                    val expCorner = (tick / 15) % 4
                    val expDx = (kotlin.math.sin(tick * 0.45) * 24.0).toFloat() * expU
                    val expDy = (kotlin.math.cos(tick * 0.35) * 18.0).toFloat() * expU
                    val expRight = expCorner == 2 || expCorner == 3
                    val expTop = expCorner == 1 || expCorner == 2
                    val expAx = (if (expRight) w - 96f * expU else 96f * expU) + expDx
                    val expAy = (if (expTop) 232f * expU else h - 220f * expU) + expDy
                    if (got.u != expU || got.anchorX != expAx || got.anchorY != expAy) {
                        tvBitExact = false
                        tvDetail = "${w}x${h} tick=$tick style=$style mismatch"
                        break
                    }
                }
                if (!tvBitExact) break
            }
            if (!tvBitExact) break
        }
        check("AmbientClockLayout bit-exact parity across 720p/1080p/1440p/4K/21:9", tvBitExact, tvDetail)

        // 2. Non-finite / zero / negative dims fall back cleanly to 1920x1080 with finite interior coords & maxTextWidth >= 1f
        val invalidDims = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -0.0f, -100f, -Float.MAX_VALUE)
        val ref1080 = AmbientClockLayout.compute(1920f, 1080f, 17, AmbientClockStyle.ANALOG)
        var fallbackOk = true
        for (bad in invalidDims) {
            val lBoth = AmbientClockLayout.compute(bad, bad, 17, AmbientClockStyle.ANALOG)
            val lW = AmbientClockLayout.compute(bad, 1080f, 17, AmbientClockStyle.ANALOG)
            val lH = AmbientClockLayout.compute(1920f, bad, 17, AmbientClockStyle.ANALOG)
            if (lBoth != ref1080 || lW != ref1080 || lH != ref1080 || lBoth.maxTextWidth < 1f) {
                fallbackOk = false
                break
            }
        }
        check("AmbientClockLayout non-finite/<=0 dims fall back cleanly to 1920x1080", fallbackOk)

        // 3. Extreme, tiny, portrait, 8K & Float.MAX_VALUE canvases: finite, u>0, maxTextWidth>0, strict interior safe-zone
        val extremeCanvases = listOf(
            1e-30f to 1e-30f,
            1f to 1f,
            160f to 90f,
            320f to 240f,
            640f to 480f,
            480f to 854f,
            1080f to 1920f,
            7680f to 4320f,
            Float.MAX_VALUE to 1080f,
            1920f to Float.MAX_VALUE,
            Float.MAX_VALUE to Float.MAX_VALUE
        )
        val edgeTicks = intArrayOf(Int.MIN_VALUE, -15, -1, 0, 15, 30, 45, Int.MAX_VALUE)
        var extremeSafeOk = true
        var extDetail = ""
        for ((w, h) in extremeCanvases) {
            val safeW = w.coerceIn(1f, 1e6f)
            val safeH = h.coerceIn(1f, 1e6f)
            for (style in AmbientClockStyle.entries) {
                val t0 = AmbientClockLayout.compute(w, h, 0, style)
                if (AmbientClockLayout.compute(w, h, -10, style) != t0 ||
                    AmbientClockLayout.compute(w, h, Int.MIN_VALUE, style) != t0
                ) {
                    extremeSafeOk = false
                    extDetail = "negative tick not equal to tick=0 for ${w}x${h}"
                    break
                }
                for (tick in edgeTicks) {
                    val l = AmbientClockLayout.compute(w, h, tick, style)
                    val finite = l.u.isFinite() && l.anchorX.isFinite() && l.anchorY.isFinite() &&
                        l.analogRadius.isFinite() && l.analogCx.isFinite() && l.analogCy.isFinite() &&
                        l.subY.isFinite() && l.nowPlayingY.isFinite() && l.maxTextWidth.isFinite()
                    val interior = l.u > 0f && l.maxTextWidth > 0f && l.maxTextWidth <= safeW &&
                        l.anchorX > 0f && l.anchorX < safeW &&
                        l.anchorY > 0f && l.anchorY < safeH &&
                        l.nowPlayingY + 12f * l.u < safeH
                    val analogOk = (style != AmbientClockStyle.ANALOG) || (
                        l.analogCx - l.analogRadius > 0f &&
                            l.analogCx + l.analogRadius < safeW &&
                            l.analogCy - l.analogRadius > 0f &&
                            l.analogCy + l.analogRadius < safeH
                        )
                    if (!finite || !interior || !analogOk) {
                        extremeSafeOk = false
                        extDetail = "unsafe layout (${w}x${h}, tick=$tick, $style): $l"
                        break
                    }
                }
                if (!extremeSafeOk) break
            }
            if (!extremeSafeOk) break
        }
        check("AmbientClockLayout strictly finite, interior & negative-tick deterministic across tiny/portrait/8K/Float.MAX", extremeSafeOk, extDetail)

        // 4. WeatherSnapshot blank condition, === identity & .copy() recomputation
        val blankCond = WeatherSnapshot("Казань", 4, 2, 10, WeatherIcon.CLEAR, "")
        val wsCond = WeatherSnapshot("Казань", 4, 2, 10, WeatherIcon.CLEAR, "   ")
        val paddedCond = WeatherSnapshot("Казань", 4, 2, 10, WeatherIcon.CLEAR, "  Ясно  ")
        checkEq("WeatherSnapshot empty condition omits separator", "+4°", blankCond.ambientSummary)
        checkEq("WeatherSnapshot blank condition omits separator", "+4°", wsCond.ambientSummary)
        checkEq("WeatherSnapshot trims padded condition", "+4° · Ясно", paddedCond.ambientSummary)
        check("WeatherSnapshot blank ambientSummary stored val ===", blankCond.ambientSummary === blankCond.ambientSummary)
        checkEq("WeatherSnapshot .copy() recomputes ambientSummary", "+4° · Дождь", blankCond.copy(condition = "Дождь").ambientSummary)

        // 5. NowPlayingState blank fallbacks, === identity & .copy() recomputation
        val allBlankNp = NowPlayingState("com.app", "   ", "   ", "   ", true)
        checkEq("NowPlayingState all-blank displayTitle is empty", "", allBlankNp.displayTitle)
        checkEq("NowPlayingState all-blank displaySubtitle is empty", "", allBlankNp.displaySubtitle)
        check("NowPlayingState all-blank displayTitle stored val ===", allBlankNp.displayTitle === allBlankNp.displayTitle)
        check("NowPlayingState all-blank displaySubtitle stored val ===", allBlankNp.displaySubtitle === allBlankNp.displaySubtitle)
        checkEq("NowPlayingState .copy() recomputes displayTitle", "Track", allBlankNp.copy(title = "Track").displayTitle)
        checkEq("NowPlayingState .copy() recomputes displaySubtitle", "Band · App", allBlankNp.copy(artist = "Band", appLabel = "App").displaySubtitle)

        // 6. SleepTimerState.copy() recomputation & WeatherConfig -Infinity / NaN reflexivity
        val sl = SleepTimerState(active = true, remainingSec = 30)
        checkEq("SleepTimerState .copy() recomputes badgeText", "2м", sl.copy(remainingSec = 120).badgeText)
        checkEq("WeatherConfig -Infinity lat rejected", false, WeatherConfig("Bad", Double.NEGATIVE_INFINITY, 0.0).isConfigured)
        checkEq("WeatherConfig -Infinity lon rejected", false, WeatherConfig("Bad", 0.0, Double.NEGATIVE_INFINITY).isConfigured)
        val nanCfg = WeatherConfig("City", Double.NaN, Double.NaN)
        check("WeatherConfig NaN equality & hashCode reflexivity", nanCfg == nanCfg && nanCfg.hashCode() == nanCfg.hashCode())

        // 7. NightSchedule extreme Int.MIN_VALUE / Int.MAX_VALUE boundaries
        val minCfg = NightConfig(NightMode.AUTO, Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE)
        val maxCfg = NightConfig(NightMode.ON, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
        checkEq("NightSchedule formatSchedule extreme Int.MIN/MAX", "00:00–23:00", NightSchedule.formatSchedule(minCfg))
        checkEq("NightSchedule isNightActive extreme Int.MIN/MAX", true, NightSchedule.isNightActive(Int.MIN_VALUE, Int.MIN_VALUE, minCfg))
        checkEq("NightSchedule isNightActive at Int.MAX clamped 23:59 outside 00..23", false, NightSchedule.isNightActive(Int.MAX_VALUE, Int.MAX_VALUE, minCfg))
        checkEq("NightSchedule effectiveDimPercent Int.MIN day", 0, NightSchedule.effectiveDimPercent(Int.MIN_VALUE, false, minCfg))
        checkEq("NightSchedule effectiveDimPercent Int.MAX day", 70, NightSchedule.effectiveDimPercent(Int.MAX_VALUE, false, minCfg))
        checkEq("NightSchedule effectiveDimPercent Int.MIN night", 30, NightSchedule.effectiveDimPercent(Int.MIN_VALUE, true, minCfg))
        checkEq("NightSchedule effectiveDimPercent Int.MAX night", 82, NightSchedule.effectiveDimPercent(Int.MAX_VALUE, true, maxCfg))
        check("NightSchedule describeStatus ON Int.MAX clamps to 82%", NightSchedule.describeStatus(maxCfg, true).contains("82%"))
        check("NightSchedule describeStatus ON Int.MIN clamps to 30%", NightSchedule.describeStatus(minCfg.copy(mode = NightMode.ON), true).contains("30%"))
    }

    // =========================================================================
    // 7. CC7 4_2A MiniJson Hardening (MATH-002, PROTO-013, PROTO-014, SEC-040)
    // =========================================================================

    private fun testCc7Math002MiniJsonExactFractionality() {
        // Non-integer JSON numbers that round/underflow to exact integer in IEEE-754 Double MUST return null from asInt
        val fractionalTokens = listOf(
            "42.00000000000000001" to 42.0,
            "2147483647.0000000001" to 2_147_483_647.0,
            "-2147483648.00000000000000001" to -2_147_483_648.0,
            "1e-324" to 0.0,
            "1e-400" to 0.0,
            "-1e-400" to -0.0,
            "1e-99999999" to 0.0,
            "100e-3" to 0.1,
            "21474836479999999999e-10" to 2_147_483_648.0,
            "0.00000000000000001" to 1e-17
        )
        for ((tok, expectedDouble) in fractionalTokens) {
            val parsed = MiniJson.parseAny(tok)
            check("[MATH-002] parseAny('$tok') succeeds", parsed != null, "got=null")
            checkEq("[MATH-002] asInt(parseAny('$tok')) MUST be null", null, MiniJson.asInt(parsed))
            val gotD = MiniJson.asDouble(parsed)
            check("[MATH-002] asDouble(parseAny('$tok')) matches IEEE-754 $expectedDouble (got=$gotD)",
                gotD != null && (if (expectedDouble == 0.0) gotD == 0.0 else kotlin.math.abs(gotD - expectedDouble) <= 1e-9 * maxOf(1.0, kotlin.math.abs(expectedDouble))))
            val restr = MiniJson.stringify(parsed)
            check("[MATH-002] stringify(parseAny('$tok')) emits valid JSON ($restr)", MiniJson.parseAnyResult(restr) is MiniJson.ParseResult.Ok)
        }

        // Direct BigDecimal / BigInteger exactness in MiniJson.asInt
        checkEq("[MATH-002] asInt(BigDecimal('1.00000000000000001')) -> null", null, MiniJson.asInt(BigDecimal("1.00000000000000001")))
        checkEq("[MATH-002] asInt(BigDecimal('1e-400')) -> null", null, MiniJson.asInt(BigDecimal("1e-400")))
        checkEq("[MATH-002] asInt(BigDecimal('1e99999999')) -> null without OOM", null, MiniJson.asInt(BigDecimal("1e99999999")))
        checkEq("[MATH-002] asInt(BigDecimal('42.000')) -> 42", 42, MiniJson.asInt(BigDecimal("42.000")))
        checkEq("[MATH-002] asInt(BigDecimal('0e99999999')) -> 0", 0, MiniJson.asInt(BigDecimal("0e99999999")))
        checkEq("[MATH-002] asInt(BigInteger('42')) -> 42", 42, MiniJson.asInt(BigInteger("42")))
        checkEq("[MATH-002] asInt(BigInteger(Int.MAX+1)) -> null", null, MiniJson.asInt(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1L)))
        checkEq("[MATH-002] asInt(BigInteger(Int.MIN-1)) -> null", null, MiniJson.asInt(BigInteger.valueOf(Int.MIN_VALUE.toLong() - 1L)))

        // Valid integral JSON numbers remain accepted
        val validIntTokens = listOf(
            "42" to 42,
            "-0" to 0,
            "0" to 0,
            "42.0" to 42,
            "-0.0" to 0,
            "0.000" to 0,
            "0e-400" to 0,
            "100e-2" to 1,
            "-1.25e+2" to -125,
            "21474836470000000000e-10" to Int.MAX_VALUE,
            Int.MAX_VALUE.toString() to Int.MAX_VALUE,
            Int.MIN_VALUE.toString() to Int.MIN_VALUE
        )
        for ((tok, exp) in validIntTokens) {
            checkEq("[MATH-002] valid integral '$tok' -> asInt=$exp", exp, MiniJson.asInt(MiniJson.parseAny(tok)))
        }
    }

    private fun testCc7Proto013MiniJsonUniqueObjectKeys() {
        fun countTopLevelKeys(json: String): List<String> {
            // Independent top-level JSON object key extractor to detect duplicate emitted keys in raw text
            val keys = ArrayList<String>()
            var i = 0
            while (i < json.length && json[i] != '{') i++
            if (i >= json.length) return keys
            i++
            var depth = 1
            var expectKey = true
            while (i < json.length && depth > 0) {
                val ch = json[i]
                when {
                    ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' -> i++
                    ch == '"' -> {
                        val sb = StringBuilder()
                        i++
                        while (i < json.length && json[i] != '"') {
                            if (json[i] == '\\' && i + 1 < json.length) {
                                sb.append(json[i]).append(json[i + 1]); i += 2
                            } else {
                                sb.append(json[i++])
                            }
                        }
                        if (i < json.length) i++
                        if (depth == 1 && expectKey) {
                            keys.add(sb.toString())
                            expectKey = false
                        }
                    }
                    ch == '{' || ch == '[' -> { depth++; i++ }
                    ch == '}' || ch == ']' -> { depth--; i++ }
                    ch == ',' -> { if (depth == 1) expectKey = true; i++ }
                    else -> i++
                }
            }
            return keys
        }

        // 1. Lone-surrogate sanitization key collisions MUST NOT emit duplicate keys
        val surrMap = linkedMapOf<String, Any?>("k\uD83D" to "first", "k\uDE00" to "second")
        val surrJson = MiniJson.stringify(surrMap)
        val surrKeys = countTopLevelKeys(surrJson)
        checkEq("[PROTO-013] lone-surrogate colliding keys emit exactly 1 unique key ($surrJson)", 1, surrKeys.size)
        checkEq("[PROTO-013] lone-surrogate collision last-write-wins value", "second", MiniJson.parseObject(surrJson)?.get("k\uFFFD"))

        // High-surrogate colliding with pre-existing U+FFFD key in both orders
        val fffdFirst = MiniJson.stringify(linkedMapOf<String, Any?>("k\uFFFD" to "a", "k\uD800" to "b"))
        checkEq("[PROTO-013] U+FFFD then lone-high emits 1 key ($fffdFirst)", 1, countTopLevelKeys(fffdFirst).size)
        checkEq("[PROTO-013] U+FFFD then lone-high last-write-wins", "b", MiniJson.parseObject(fffdFirst)?.get("k\uFFFD"))
        val surrFirst = MiniJson.stringify(linkedMapOf<String, Any?>("k\uD800" to "a", "k\uFFFD" to "b"))
        checkEq("[PROTO-013] lone-high then U+FFFD emits 1 key ($surrFirst)", 1, countTopLevelKeys(surrFirst).size)
        checkEq("[PROTO-013] lone-high then U+FFFD last-write-wins", "b", MiniJson.parseObject(surrFirst)?.get("k\uFFFD"))

        // 2. toString() key collisions (Int 1 vs String "1", null vs "null") MUST emit unique keys only
        val toStrMap = linkedMapOf<Any?, Any?>(1 to "intVal", "1" to "strVal", null to "nullVal", "null" to "strNullVal", "keep" to true)
        val toStrJson = MiniJson.stringify(toStrMap)
        val toStrKeys = countTopLevelKeys(toStrJson)
        checkEq("[PROTO-013] toString() colliding keys emit 3 unique keys ($toStrJson)", listOf("1", "null", "keep"), toStrKeys)
        val reparsed = MiniJson.parseObject(toStrJson)
        checkEq("[PROTO-013] toString() collision key '1' last-write-wins", "strVal", reparsed?.get("1"))
        checkEq("[PROTO-013] toString() collision key 'null' last-write-wins", "strNullVal", reparsed?.get("null"))

        // 3. IdentityHashMap with two distinct equal String instances MUST deduplicate
        val idMap = IdentityHashMap<String, Any?>()
        idMap[String("dup".toCharArray())] = "v1"
        idMap[String("dup".toCharArray())] = "v2"
        val idJson = MiniJson.stringify(idMap)
        checkEq("[PROTO-013] IdentityHashMap duplicate equal String keys emit 1 key ($idJson)", 1, countTopLevelKeys(idJson).size)

        // 4. Deterministic key order preserved on valid unique LinkedHashMap (pretty=false & pretty=true)
        val ordered = linkedMapOf<String, Any?>("zeta" to 1, "alpha" to 2, "mid" to 3)
        checkEq("[PROTO-013] unique LinkedHashMap preserves exact key order", listOf("zeta", "alpha", "mid"), countTopLevelKeys(MiniJson.stringify(ordered)))
        checkEq("[PROTO-013] unique LinkedHashMap pretty preserves order", listOf("zeta", "alpha", "mid"), countTopLevelKeys(MiniJson.stringify(ordered, pretty = true)))
    }

    private fun testCc7Proto014MiniJsonBigNumbersAndCustomNumber() {
        // 1. Finite BigInteger and BigDecimal > Double.MAX_VALUE MUST NOT turn into null
        val bigInt400 = BigInteger("9".repeat(400))
        val negBigInt = BigInteger("-12345678901234567890123456789012345678901234567890")
        val bigDecPos = BigDecimal("1e400")
        val bigDecNeg = BigDecimal("-1e309")
        val bigDecPrecise = BigDecimal("123456789012345678901234567890.000000000000000001")

        checkEq("[PROTO-014] BigInteger 400 digits stringifies verbatim (not null)", "9".repeat(400), MiniJson.stringify(bigInt400))
        checkEq("[PROTO-014] negative BigInteger stringifies verbatim", negBigInt.toString(), MiniJson.stringify(negBigInt))
        val bdPosJson = MiniJson.stringify(bigDecPos)
        check("[PROTO-014] BigDecimal(1e400) does not stringify to null (got=$bdPosJson)", bdPosJson != "null" && bdPosJson == bigDecPos.toString())
        val bdNegJson = MiniJson.stringify(bigDecNeg)
        check("[PROTO-014] BigDecimal(-1e309) does not stringify to null (got=$bdNegJson)", bdNegJson != "null" && bdNegJson == bigDecNeg.toString())
        checkEq("[PROTO-014] high-precision BigDecimal preserves digits", bigDecPrecise.toString(), MiniJson.stringify(bigDecPrecise))

        // 2. Valid JDK Number subclasses (AtomicInteger, AtomicLong) emit valid JSON numbers
        checkEq("[PROTO-014] AtomicInteger stringifies as JSON integer", "42", MiniJson.stringify(AtomicInteger(42)))
        checkEq("[PROTO-014] AtomicLong stringifies as JSON integer", "-9876543210", MiniJson.stringify(AtomicLong(-9_876_543_210L)))

        // 3. Hostile custom Number subclasses MUST NOT emit invalid JSON
        for (badRaw in listOf("NOT_JSON", "1,0", "01", "+5", "NaN", "Infinity", "1.2.3", "{}")) {
            val customNum = object : Number() {
                override fun toDouble(): Double = 1.0
                override fun toFloat(): Float = 1.0f
                override fun toLong(): Long = 1L
                override fun toInt(): Int = 1
                override fun toShort(): Short = 1
                override fun toByte(): Byte = 1
                override fun toString(): String = badRaw
            }
            var ok = false
            try {
                val out = MiniJson.stringify(mapOf("n" to customNum))
                // If not rejected with IAE, output MUST at least be strictly valid RFC 8259 JSON
                ok = MiniJson.parseObject(out) != null
            } catch (_: IllegalArgumentException) {
                ok = true
            }
            check("[PROTO-014] custom Number('$badRaw') rejected or safely formatted as valid JSON", ok)
        }

        // 4. Negative criteria: Double/Float NaN and +/-Infinity STILL serialize to 'null'
        checkEq("[PROTO-014] Double.NaN -> null", "null", MiniJson.stringify(Double.NaN))
        checkEq("[PROTO-014] Double.+Inf -> null", "null", MiniJson.stringify(Double.POSITIVE_INFINITY))
        checkEq("[PROTO-014] Double.-Inf -> null", "null", MiniJson.stringify(Double.NEGATIVE_INFINITY))
        checkEq("[PROTO-014] Float.NaN -> null", "null", MiniJson.stringify(Float.NaN))
        checkEq("[PROTO-014] Float.+Inf -> null", "null", MiniJson.stringify(Float.POSITIVE_INFINITY))
        checkEq("[PROTO-014] Float.-Inf -> null", "null", MiniJson.stringify(Float.NEGATIVE_INFINITY))
    }

    private fun testCc7Sec040MiniJsonBoundedStringifyAndParse() {
        // 1. Depth-20 acyclic binary DAG MUST fail closed with IllegalArgumentException before OOM
        var dagNode: Any = listOf(1L)
        repeat(20) { dagNode = listOf(dagNode, dagNode) }
        var dagRejected = false
        val t0 = System.nanoTime()
        try {
            MiniJson.stringify(dagNode)
        } catch (_: IllegalArgumentException) {
            dagRejected = true
        }
        val dagMs = (System.nanoTime() - t0) / 1_000_000L
        check("[SEC-040] depth-20 acyclic DAG fails closed with IAE fast (rejected=$dagRejected, ${dagMs}ms)", dagRejected && dagMs < 2_000L)

        // 2. Oversized stringify output (> 2 MiB chars) fails closed with IAE
        var bigStrRejected = false
        try {
            MiniJson.stringify(listOf("A".repeat(1_500_000), "B".repeat(1_500_000)))
        } catch (_: IllegalArgumentException) {
            bigStrRejected = true
        }
        check("[SEC-040] oversized stringify >2MiB fails closed with IAE", bigStrRejected)

        // 3. Oversized 4 MB input to parseAnyResult fails closed immediately
        val fourMbJson = "\"" + "a".repeat(3_500_000) + "\""
        val fourMbRes = MiniJson.parseAnyResult(fourMbJson)
        check("[SEC-040] 3.5MB JSON string rejected by parseAnyResult (got=${fourMbRes::class.simpleName})", fourMbRes == MiniJson.ParseResult.Invalid)

        // 4. 256 KB hostile array of tiny objects (32,760 x {"a":1} = 65,521 nodes) fails closed (no 42x heap amplification)
        val hostileObjs256k = "[" + "{\"a\":1},".repeat(32_760) + "{\"a\":1}]"
        check("[SEC-040] hostile 256KB object array <= 270KB", hostileObjs256k.length <= 270_000)
        val objsRes = MiniJson.parseAnyResult(hostileObjs256k)
        check("[SEC-040] 256KB 65k-node object array rejected by parseAnyResult (got=${objsRes::class.simpleName})", objsRes == MiniJson.ParseResult.Invalid)

        // 256 KB hostile empty-array flood (87,360 x []) rejected by node cap
        val hostileArrs256k = "[" + "[],".repeat(87_360) + "[]]"
        val arrsRes = MiniJson.parseAnyResult(hostileArrs256k)
        check("[SEC-040] 256KB 87k-node empty array flood rejected by parseAnyResult (got=${arrsRes::class.simpleName})", arrsRes == MiniJson.ParseResult.Invalid)

        // 256 KB single decimal number DoS token fails closed fast
        val longDecimal = "0." + "5".repeat(200_000)
        val tDec = System.nanoTime()
        val decRes = MiniJson.parseAnyResult(longDecimal)
        val decMs = (System.nanoTime() - tDec) / 1_000_000L
        check("[SEC-040] 200KB single decimal token fails closed fast (res=$decRes, ${decMs}ms)", decRes == MiniJson.ParseResult.Invalid && decMs < 500L)

        // 5. Legitimate empty containers and moderate payloads remain fast & valid
        checkEq("[SEC-040] empty object parses cleanly", emptyMap<String, Any?>(), MiniJson.parseObject("{}"))
        checkEq("[SEC-040] empty array parses cleanly", emptyList<Any?>(), MiniJson.parseArray("[]"))
        val moderateList = (1..2_000).map { "item-$it" }
        val modParsed = MiniJson.parseArray(MiniJson.stringify(moderateList))
        checkEq("[SEC-040] legitimate 2000-item list round-trips cleanly", moderateList, modParsed)
    }

    private fun testCc7R2Bug127MediaRoutingDeadPlaybackStates() {
        val actions = listOf(
            "media_play", "media_pause", "media_play_pause",
            "media_next", "media_prev", "media_rewind", "media_ff", "media_stop"
        )
        for (act in actions) {
            checkEq("[BUG-127] decideTransportOp('$act', null) == ''", "", MediaRoutingPolicy.decideTransportOp(act, null))
            checkEq("[BUG-127] decideTransportOp('$act', STATE_ERROR=7) == ''", "", MediaRoutingPolicy.decideTransportOp(act, 7))
        }
        // Valid active/paused/stopped states preserved
        checkEq("[BUG-127] media_play on PAUSED(2) -> play", "play", MediaRoutingPolicy.decideTransportOp("media_play", 2))
        checkEq("[BUG-127] media_play on PLAYING(3) -> noop", "noop", MediaRoutingPolicy.decideTransportOp("media_play", 3))
        checkEq("[BUG-127] media_pause on PLAYING(3) -> pause", "pause", MediaRoutingPolicy.decideTransportOp("media_pause", 3))
        checkEq("[BUG-127] media_pause on STOPPED(1) -> pause", "pause", MediaRoutingPolicy.decideTransportOp("media_pause", 1))
        checkEq("[BUG-127] media_pause on PAUSED(2) -> noop", "noop", MediaRoutingPolicy.decideTransportOp("media_pause", 2))
        checkEq("[BUG-127] media_play_pause on PAUSED(2) -> play", "play", MediaRoutingPolicy.decideTransportOp("media_play_pause", 2))
        checkEq("[BUG-127] media_next on PAUSED(2) -> next", "next", MediaRoutingPolicy.decideTransportOp("media_next", 2))
    }

    private fun testCc7R2Bug129WeatherConfigBidiControlCityName() {
        for (badCity in listOf("\u202E", "\u0007", "\uD800", "\uDC00", " \u202A\u2066\u0085 ", "\u0000\t\r\n")) {
            checkEq("[BUG-129] WeatherConfig('$badCity') isConfigured == false", false,
                WeatherConfig(badCity, 55.75, 37.61).isConfigured)
        }
        checkEq("[BUG-129] valid Cyrillic city isConfigured == true", true, WeatherConfig("Москва", 55.75, 37.61).isConfigured)
        checkEq("[BUG-129] valid Latin accented city isConfigured == true", true, WeatherConfig("São Paulo", -23.55, -46.63).isConfigured)
    }

    private fun testCc7R2Sec028SleepTimerFifoTraversalAndPrecheck() {
        val sandbox = java.nio.file.Files.createTempDirectory("cc7_sec028_").toFile()
        try {
            java.io.File(sandbox, "sub").mkdirs()
            val badNames = listOf(
                "", ".", "..", "../remote.fifo", "..\\remote.fifo",
                "sub/../remote.fifo", "sub\\..\\remote.fifo",
                "a/b", "a\\b", "/remote.fifo", "evil\u0000.fifo", "remote\n.fifo"
            )
            for (bad in badNames) {
                checkEq("[SEC-028] resolveSafeSleepFifo rejects '$bad'", null, SleepTimerPolicy.resolveSafeSleepFifo(sandbox, bad))
            }
            val validResolved = SleepTimerPolicy.resolveSafeSleepFifo(sandbox, "remote.fifo")
            check("[SEC-028] resolveSafeSleepFifo accepts clean 'remote.fifo' with normalized parent == sandbox",
                validResolved != null && validResolved.toPath().toAbsolutePath().normalize().parent == sandbox.toPath().toAbsolutePath().normalize())

            var nulThrew = false
            val nulErr = try {
                SleepTimerPolicy.precheckSleepFifo(java.io.File(sandbox, "evil\u0000.fifo"))
            } catch (_: Throwable) {
                nulThrew = true
                null
            }
            check("[SEC-028] precheckSleepFifo catches InvalidPathException/NUL without throwing (err=$nulErr)",
                !nulThrew && nulErr != null)
        } finally {
            sandbox.walkBottomUp().forEach { f -> try { f.delete() } catch (_: Throwable) {} }
        }
    }

    private fun testCc7R2FeatQw04NightScheduleSolarWindow() {
        val ncClass = NightConfig::class.java
        val useSunGetter = ncClass.declaredMethods.firstOrNull { it.name == "getUseSunSchedule" && it.parameterCount == 0 }?.apply { isAccessible = true }
        val solarMethod = NightSchedule::class.java.declaredMethods.firstOrNull {
            it.name == "isNightActive" && it.parameterCount == 5 &&
                it.parameterTypes[3] == String::class.java && it.parameterTypes[4] == String::class.java
        }?.apply { isAccessible = true }
        val withSolarM = NightSchedule::class.java.declaredMethods.firstOrNull {
            it.name == "withSolarTimes" && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[FEAT-QW-04] NightConfig exposes useSunSchedule and NightSchedule exposes solar isNightActive/withSolarTimes",
            useSunGetter != null && solarMethod != null && withSolarM != null)
        if (useSunGetter == null || solarMethod == null || withSolarM == null) return

        val defCfg = NightConfig()
        checkEq("[FEAT-QW-04] NightConfig default useSunSchedule == false", false, useSunGetter.invoke(defCfg))

        val ctor7 = ncClass.constructors.firstOrNull { it.parameterCount == 7 }
        check("[FEAT-QW-04] NightConfig 7-arg constructor available", ctor7 != null)
        if (ctor7 == null) return

        val sunAuto = ctor7.newInstance(NightMode.AUTO, 22, 7, 55, true, -1, -1) as NightConfig
        val sr = "2026-12-26T08:47"
        val ss = "2026-12-26T15:58"
        checkEq("[FEAT-QW-04] 15:57 before sunset -> day (false)", false, solarMethod.invoke(NightSchedule, 15, 57, sunAuto, sr, ss))
        checkEq("[FEAT-QW-04] 15:58 exact sunset -> night (true)", true, solarMethod.invoke(NightSchedule, 15, 58, sunAuto, sr, ss))
        checkEq("[FEAT-QW-04] 21:00 after early winter sunset -> night (true)", true, solarMethod.invoke(NightSchedule, 21, 0, sunAuto, sr, ss))
        checkEq("[FEAT-QW-04] 08:46 before sunrise -> night (true)", true, solarMethod.invoke(NightSchedule, 8, 46, sunAuto, sr, ss))
        checkEq("[FEAT-QW-04] 08:47 exact sunrise -> day (false)", false, solarMethod.invoke(NightSchedule, 8, 47, sunAuto, sr, ss))

        // Cached solar times via withSolarTimes work with 3-arg isNightActive on offline cold-boot
        val cachedCfg = withSolarM.invoke(NightSchedule, sunAuto, sr, ss) as NightConfig
        checkEq("[FEAT-QW-04] cached solar config active at 16:10 via 3-arg isNightActive", true, NightSchedule.isNightActive(16, 10, cachedCfg))
        checkEq("[FEAT-QW-04] cached solar config inactive at 09:00 via 3-arg isNightActive", false, NightSchedule.isNightActive(9, 0, cachedCfg))

        // Missing solar times seamlessly fall back to startHour=22 / endHour=7 (EVEN when config holds stale cached solar mins, and never splice half-ISO!)
        checkEq("[FEAT-QW-04] missing solar times on cachedCfg fallback 17:00 -> false", false, solarMethod.invoke(NightSchedule, 17, 0, cachedCfg, "", ""))
        checkEq("[FEAT-QW-04] half-ISO solar times on cachedCfg never splice (05:00 -> true via 22..7)", true,
            solarMethod.invoke(NightSchedule, 5, 0, cachedCfg, "2026-06-21T04:15", ""))
        checkEq("[FEAT-QW-04] missing solar times fallback 17:00 -> false", false, solarMethod.invoke(NightSchedule, 17, 0, sunAuto, "", ""))
        checkEq("[FEAT-QW-04] missing solar times fallback 22:30 -> true", true, solarMethod.invoke(NightSchedule, 22, 30, sunAuto, "", ""))
        checkEq("[FEAT-QW-04] missing solar times fallback 06:30 -> true", true, solarMethod.invoke(NightSchedule, 6, 30, sunAuto, "", ""))
        checkEq("[FEAT-QW-04] missing solar times fallback 07:15 -> false", false, solarMethod.invoke(NightSchedule, 7, 15, sunAuto, "", ""))

        // Clearing weather via RemoteApiHelpers or restoring unconfigured weather via BackupSchemaCodec resets stale solar cache
        val hasSolarGetter = ncClass.declaredMethods.firstOrNull { it.name == "getHasSolarWindow" && it.parameterCount == 0 }?.apply { isAccessible = true }
        check("[FEAT-QW-04] NightConfig exposes hasSolarWindow", hasSolarGetter != null)
        val configuredCur = LauncherState(
            features = FeatureState(night = cachedCfg, weather = WeatherConfig("Москва", 55.75, 37.61))
        )
        val (clearedSt, clearCode) = RemoteApiHelpers.applyRemoteConfigPatchDetailed(
            configuredCur, mapOf("weatherCity" to "")
        ) { null to "city_not_found" }
        check("[FEAT-QW-04] clearing weatherCity resets NightConfig solar cache (code=$clearCode)",
            clearedSt != null && hasSolarGetter?.invoke(clearedSt.features.night) == false && !NightSchedule.isNightActive(17, 0, clearedSt.features.night))

        val unconfigBackupJson = BackupSchemaCodec.encode(LauncherState(features = FeatureState(night = sunAuto, weather = WeatherConfig())))
        val decodedUnconfig = BackupSchemaCodec.decodeParsed(MiniJson.parseObject(unconfigBackupJson)!!, configuredCur)
        val mergedUnconfig = decodedUnconfig?.let { BackupSchemaCodec.mergeRestoredState(it, configuredCur) }
        check("[FEAT-QW-04] restoring unconfigured weather backup clears stale solar cache",
            mergedUnconfig != null && hasSolarGetter?.invoke(mergedUnconfig.features.night) == false && !NightSchedule.isNightActive(17, 0, mergedUnconfig.features.night))

        val sameCityBackupJson = BackupSchemaCodec.encode(LauncherState(features = FeatureState(night = sunAuto, weather = WeatherConfig("Москва", 55.75, 37.61))))
        val mergedSameCity = BackupSchemaCodec.decodeParsed(MiniJson.parseObject(sameCityBackupJson)!!, configuredCur)
            ?.let { BackupSchemaCodec.mergeRestoredState(it, configuredCur) }
        check("[FEAT-QW-04] restoring same-city backup preserves valid solar cache",
            mergedSameCity != null && hasSolarGetter?.invoke(mergedSameCity.features.night) == true && NightSchedule.isNightActive(17, 0, mergedSameCity.features.night))

        // BackupSchemaCodec round-trip for night.useSunSchedule
        val stWithSun = LauncherState(features = FeatureState(night = sunAuto))
        val rt = BackupSchemaCodec.decodeParsed(MiniJson.parseObject(BackupSchemaCodec.encode(stWithSun))!!, LauncherState())
        checkEq("[FEAT-QW-04] BackupSchemaCodec round-trips night.useSunSchedule=true", true, rt?.features?.night?.let { useSunGetter.invoke(it) })
    }

    private fun testCc7P42Perf011MiniJsonDagKeyDedupAndMapSizeBudget() {
        // 1. Custom non-LinkedHashMap with 2,000 colliding StringBuilder keys -> 1 unique key after sanitizeKeySurrogates.
        // Referencing that DAG node 100 times inspects 200,000 entries (> MAX_STRINGIFY_VISITS = 131_072) and MUST fail fast!
        val collidingEntries = (0 until 2_000).map {
            java.util.AbstractMap.SimpleImmutableEntry<Any, Any?>(StringBuilder("dupKey"), it)
        }
        val collidingMap = object : java.util.AbstractMap<Any, Any?>() {
            override val entries: MutableSet<MutableMap.MutableEntry<Any, Any?>> =
                object : java.util.AbstractSet<MutableMap.MutableEntry<Any, Any?>>() {
                    override val size: Int get() = collidingEntries.size
                    override fun iterator(): MutableIterator<MutableMap.MutableEntry<Any, Any?>> {
                        val it = collidingEntries.iterator()
                        return object : MutableIterator<MutableMap.MutableEntry<Any, Any?>> {
                            override fun hasNext(): Boolean = it.hasNext()
                            override fun next(): MutableMap.MutableEntry<Any, Any?> = it.next()
                            override fun remove() = throw UnsupportedOperationException()
                        }
                    }
                }
        }
        val dagRoot = (0 until 100).map { collidingMap }
        var dagThrew = false
        val t0 = System.nanoTime()
        try {
            MiniJson.stringify(dagRoot)
        } catch (_: IllegalArgumentException) {
            dagThrew = true
        }
        val dagMs = (System.nanoTime() - t0) / 1_000_000L
        check("[PERF-011] DAG colliding-key map loop bounded by shared MAX_STRINGIFY_VISITS (threw=$dagThrew, ${dagMs}ms)",
            dagThrew && dagMs < 1_500L)

        // 2. LinkedHashMap whose size exceeds MAX_STRINGIFY_VISITS MUST reject BEFORE scanning all keys in fastUnique!
        val keyScanCount = java.util.concurrent.atomic.AtomicInteger(0)
        val hugeFastMap = LinkedHashMap<Any, Any?>(4)
        // Build a custom Map reporting size = 200_000 and counting key iterations, plus a real LinkedHashMap DAG check
        val dagFastMap = LinkedHashMap<String, Int>(2_000).apply {
            for (i in 0 until 2_000) put("k$i", i)
        }
        // LinkedHashMap of 132_000 keys MUST fail before scanning keys when map.size > MAX_STRINGIFY_VISITS
        val overCapMap = LinkedHashMap<String, Int>(135_000).apply {
            for (i in 0 until 132_000) put("m$i", 1)
            // Put non-String at end: previously fastUnique scanned all 131,999 keys BEFORE visits[0] was ever checked!
        }
        val inspectedBeforeFail = java.util.concurrent.atomic.AtomicInteger(0)
        val countingOversizedMap = object : LinkedHashMap<Any, Any?>() {
            override val size: Int get() = 200_000
            override fun isEmpty(): Boolean = false
            override val keys: MutableSet<Any>
                get() {
                    inspectedBeforeFail.incrementAndGet()
                    return super.keys
                }
        }
        hugeFastMap.clear()
        var overCapThrew = false
        try {
            MiniJson.stringify(overCapMap)
        } catch (_: IllegalArgumentException) {
            overCapThrew = true
        }
        checkEq("[PERF-011] oversized LinkedHashMap (>MAX_STRINGIFY_VISITS) throws IllegalArgumentException", true, overCapThrew)

        var countingThrew = false
        try {
            MiniJson.stringify(countingOversizedMap)
        } catch (_: IllegalArgumentException) {
            countingThrew = true
        }
        check("[PERF-011] map.size > remaining MAX_STRINGIFY_VISITS checked BEFORE scanning map.keys (scans=${inspectedBeforeFail.get()})",
            countingThrew && keyScanCount.get() == 0 && inspectedBeforeFail.get() == 0 && dagFastMap.size == 2_000)

        // 3. Valid small duplicate-key custom map still deduplicates with last-wins semantics
        val smallDup = object : java.util.AbstractMap<Any, Any?>() {
            private val list = listOf(
                java.util.AbstractMap.SimpleImmutableEntry<Any, Any?>(StringBuilder("a"), 1),
                java.util.AbstractMap.SimpleImmutableEntry<Any, Any?>(StringBuilder("b"), 2),
                java.util.AbstractMap.SimpleImmutableEntry<Any, Any?>(StringBuilder("a"), 99)
            )
            override val entries: MutableSet<MutableMap.MutableEntry<Any, Any?>> =
                java.util.LinkedHashSet(list)
        }
        checkEq("[PERF-011] small duplicate-key map preserves last-wins JSON", """{"a":99,"b":2}""", MiniJson.stringify(smallDup))
    }
}
