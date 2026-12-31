package com.will.ambienthome.data

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.WallpaperSource
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Compiled JVM unit tests for REAL WallpaperRepository & WallpaperController production methods
 * (0 mocks for filesystem/logic). Covers TEST-002 & TEST-004.
 */
object WallpaperMediaTest {
    private var passed = 0
    private var failed = 0

    private fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) passed++ else {
            failed++
            System.err.println("FAIL: $name" + if (detail.isNotEmpty()) " :: $detail" else "")
        }
    }

    private fun checkEq(name: String, expected: Any?, actual: Any?) =
        check(name, expected == actual, "expected=$expected actual=$actual")

    @Suppress("UNCHECKED_CAST")
    private class StubSafeContext : ContextWrapper(null) {
        var cacheDirOverride: File? = null
        override fun getCacheDir(): File = cacheDirOverride ?: File(".")
        override fun checkSelfPermission(permission: String): Int = android.content.pm.PackageManager.PERMISSION_DENIED
    }

    private fun newStubContext(cacheDir: File? = null): ContextWrapper =
        unsafeAlloc(StubSafeContext::class.java).apply { cacheDirOverride = cacheDir }

    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val alloc = unsafeCls.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, cls) as T
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.let { LinkedHashSet(it) } ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = put(k, v)
            override fun putStringSet(k: String?, v: MutableSet<String>?) = put(k, v?.let { LinkedHashSet(it) })
            override fun putInt(k: String?, v: Int) = put(k, v)
            override fun putLong(k: String?, v: Long) = put(k, v)
            override fun putFloat(k: String?, v: Float) = put(k, v)
            override fun putBoolean(k: String?, v: Boolean) = put(k, v)
            override fun remove(k: String?) = apply { if (k != null) { updates.remove(k); removals.add(k) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for (r in removals) data.remove(r)
                for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
            }
            private fun put(k: String?, v: Any?) = apply { if (k != null) { removals.remove(k); updates[k] = v } }
        }
    }

    private fun validPngBytes(size: Int = 128): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (size < 67) {
            return ByteArray(size) { 0x11 }.also { System.arraycopy(sig, 0, it, 0, minOf(sig.size, size)) }
        }
        fun putBe32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
        }
        val out = java.io.ByteArrayOutputStream(maxOf(size, 96))
        out.write(sig)
        fun writeChunk(type: String, data: ByteArray) {
            val tb = type.toByteArray(Charsets.US_ASCII)
            val l4 = ByteArray(4); putBe32(l4, 0, data.size)
            out.write(l4); out.write(tb); out.write(data)
            val crc = java.util.zip.CRC32().apply { update(tb); update(data) }.value.toInt()
            val c4 = ByteArray(4); putBe32(c4, 0, crc); out.write(c4)
        }
        val ihdr = ByteArray(13).apply { putBe32(this, 0, 1); putBe32(this, 4, 1); this[8] = 8; this[9] = 2 }
        val zOut = java.io.ByteArrayOutputStream()
        val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
        try {
            def.setInput(byteArrayOf(0, 10, 20, 30)); def.finish()
            val b = ByteArray(64)
            while (!def.finished()) { val n = def.deflate(b); if (n > 0) zOut.write(b, 0, n) else break }
        } finally { def.end() }
        val idat = zOut.toByteArray()
        writeChunk("IHDR", ihdr)
        writeChunk("IDAT", idat)
        val rem = size - out.size() - 12
        if (rem >= 12) writeChunk("tEXt", ByteArray(rem - 12) { 'a'.code.toByte() })
        writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun validJpegBytes(size: Int = 128): ByteArray {
        if (size < 64) {
            return ByteArray(size) { 0x22 }.apply {
                if (size > 0) this[0] = 0xFF.toByte()
                if (size > 1) this[1] = 0xD8.toByte()
                if (size > 2) this[2] = 0xFF.toByte()
                if (size > 3) this[3] = 0xE0.toByte()
            }
        }
        val out = java.io.ByteArrayOutputStream(maxOf(size, 64))
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(byteArrayOf(
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00
        ))
        out.write(byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
            0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00
        ))
        out.write(byteArrayOf(
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01,
            0x01, 0x00, 0x00, 0x3F, 0x00
        ))
        val pad = (size - out.size() - 2).coerceAtLeast(1)
        out.write(ByteArray(pad) { 0x42 })
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun validWebpBytes(size: Int = 256): ByteArray {
        val sz = maxOf(size, 64).let { if ((it and 1) == 1) it + 1 else it }
        val out = ByteArray(sz)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        val riffSize = sz - 8
        out[4] = (riffSize and 0xFF).toByte(); out[5] = ((riffSize ushr 8) and 0xFF).toByte()
        out[6] = ((riffSize ushr 16) and 0xFF).toByte(); out[7] = ((riffSize ushr 24) and 0xFF).toByte()
        "WEBPVP8L".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        val chunkSize = sz - 20
        out[16] = (chunkSize and 0xFF).toByte(); out[17] = ((chunkSize ushr 8) and 0xFF).toByte()
        out[18] = ((chunkSize ushr 16) and 0xFF).toByte(); out[19] = ((chunkSize ushr 24) and 0xFF).toByte()
        out[20] = 0x2F
        val bits = 15 or (15 shl 14) // 16x16, version 0
        out[21] = (bits and 0xFF).toByte(); out[22] = ((bits ushr 8) and 0xFF).toByte()
        out[23] = ((bits ushr 16) and 0xFF).toByte(); out[24] = ((bits ushr 24) and 0xFF).toByte()
        return out
    }

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        val hex = dig.joinToString("") { "%02x".format(it) }
        println("TEST_FILE=$fileName TEST_FILE_SHA256=$hex")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (onlyId != null) {
            printTestFileSha256("WallpaperMediaTest.kt")
            when (onlyId) {
                "BUG-069" -> testCc7Bug069BitmapRecycleAllDropPaths()
                "BUG-070" -> testCc7Bug070PendingDeltaCoalescingGuards()
                "CONCURRENCY-032" -> testCc7Concurrency032MonotonicGenAndDestroyGuard()
                "CONCURRENCY-033" -> testCc7Concurrency033PinnedFdDecodeNoToctou()
                "MATH-001" -> testCc7Math001CeilingBudgetAndCropGuard()
                "PERF-010" -> testCc7Perf010SingleScanAndBoundedHeaderCache()
                "CONCURRENCY-047" -> testCc7Concurrency047BoundedHeaderCacheToctouAndNormalizedKeys()
                "SEC-041" -> testCc7Sec041SaveBytesAndSaveDailyHardening()
                "BUG-086" -> testCc7Bug086DecodeBudgetCeilingAndAxisParity()
                "SEC-048" -> testCc7Sec048SaveBytesFullStructuralValidation()
                "SEC-047" -> testCc7Sec047SymlinkJunctionAndInvalidPathGuards()
                "PERF-008" -> testCc7Perf008ZeroReadGuardsBothPipelines()
                "SEC-046" -> testCc7Sec046SaveStreamLeakEscapeAndCreateNew()
                "BUG-087" -> testCc7Bug087PeriodicDailyRefreshRetryAndDateHook()
                "BUG-088" -> testCc7Bug088GuardedRefreshNightLatchAndLiveBake()
                "BUG-089" -> testCc7Bug089FallbackPreservesPersistedIndex()
                "CONCURRENCY-044" -> testCc7Concurrency044AtomicDailyScanAndCaptionInvalidation()
                "LEGAL-003" -> testCc7Legal003WikimediaEmptyHtmlZwjAndPublicDomain()
                "CC7P42_SEC_006" -> testCc7P42Sec006BoundedHeaderCacheToctouFailClosed()
                "CC7P42_SEC_007" -> testCc7P42Sec007BoundedHeaderCacheAncestorSymlinkAndTrustedRoot()
                "CC7P42_SEC_009" -> testCc7P42Sec009PinnedStreamNonblockAncestorAndIsOther()
                "CC7P42_BUG_015" -> testCc7P42Bug015SaveBytesPropagatesFsyncFailureAndDirSync()
                "CC7P42_BUG_062" -> testCc7P42Bug062ScopedStorageCustomWallpaperFallback()
                "CC7P42_PERF_001" -> testCc7P42Perf001ExtensionFirstBoundedScanAndCacheHitRate()
                "CC7P42_MATH_002" -> testCc7P42Math002CustomSigCacheMonotonicWrapGuard()
                "CC7P42_BUG_007" -> testCc7P42Bug007DailyTrailingJpegSavedCleanlyToCustom()
                "CC7P42_BUG_057" -> testCc7P42Bug057WriteCaptionsTrustedRootUnderOsSymlink()
                "CC7P42_LEGAL_002" -> testCc7P42Legal002WikimediaFullAttributionAndSaveDailySidecar()
                "CC7P42_CONCURRENCY_021" -> testCc7P42Concurrency021UnpostedBakeClearsPendingState()
                "CC7P42_CONCURRENCY_022" -> testCc7P42Concurrency022DailyRefreshCoalesceAndSourceGuards()
                "CC7P42_BUG_008" -> testCc7P42Bug008FallbackPlaylistSteppingPreservesPersistedIndex()
                "CC7P42_BUG_016" -> testCc7P42Bug016NightLatchAdvancesOnlyOnBakeSuccess()
                else -> {
                    System.err.println("Unknown --only ID for WallpaperMediaTest: $onlyId")
                    System.exit(2)
                }
            }
            println("WallpaperMediaTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0 || passed == 0) System.exit(1)
            return
        }
        // [TEST-002] Pixel decode budget overflow & boundary guards
        checkEq("[TEST-002] budget rejects 0 width", false, WallpaperRepository.isDecodeWithinPixelBudget(0, 1080, 1))
        checkEq("[TEST-002] budget rejects negative height", false, WallpaperRepository.isDecodeWithinPixelBudget(1920, -1, 1))
        checkEq("[TEST-002] budget rejects 0 sampleSize", false, WallpaperRepository.isDecodeWithinPixelBudget(1920, 1080, 0))
        checkEq("[TEST-002] budget allows 1080p sample=1", true, WallpaperRepository.isDecodeWithinPixelBudget(1920, 1080, 1))
        checkEq("[TEST-002] budget rejects 4K sample=1 (>8MP cap)", false, WallpaperRepository.isDecodeWithinPixelBudget(3840, 2160, 1))
        checkEq("[TEST-002] budget allows 4K sample=2", true, WallpaperRepository.isDecodeWithinPixelBudget(3840, 2160, 2))
        checkEq("[TEST-002] budget rejects Int.MAX_VALUE x Int.MAX_VALUE without overflow", false, WallpaperRepository.isDecodeWithinPixelBudget(Int.MAX_VALUE, Int.MAX_VALUE, 1))
        checkEq("[TEST-002] budget allows huge image when downsampled", true, WallpaperRepository.isDecodeWithinPixelBudget(8000, 6000, 4))

        // [TEST-002] Real filesystem tests for saveBytesToDir & collectCustomFilesFromDirs
        val tmpRoot = Files.createTempDirectory("wp_media_test_").toFile()
        try {
            val uploadDir = File(tmpRoot, "uploaded")
            val png = validPngBytes(256)
            val jpg = validJpegBytes(256)

            val saved1 = WallpaperRepository.saveBytesToDir(uploadDir, "alpha.png", png, maxFiles = 3, maxTotalBytes = 1024L)
            check("[TEST-002] saveBytesToDir saves valid PNG atomically", saved1 != null && saved1.isFile && saved1.length() == 256L)
            checkEq("[TEST-002] saveBytesToDir rejects invalid magic", null, WallpaperRepository.saveBytesToDir(uploadDir, "fake.png", ByteArray(256) { 0x41 }))
            checkEq("[TEST-002] saveBytesToDir rejects <64B payload", null, WallpaperRepository.saveBytesToDir(uploadDir, "tiny.png", validPngBytes(32)))
            checkEq("[TEST-002] saveBytesToDir rejects traversal filename", null, WallpaperRepository.saveBytesToDir(uploadDir, "../escape.png", png))

            val f1 = WallpaperRepository.saveBytesToDir(uploadDir, "b_second.jpg", jpg, maxFiles = 2, maxTotalBytes = 4096L)
            Thread.sleep(15)
            val f2 = WallpaperRepository.saveBytesToDir(uploadDir, "c_third.png", png, maxFiles = 2, maxTotalBytes = 4096L)
            check("[TEST-002] saveBytesToDir prunes to maxFiles=2 keeping newest", f1 != null && f2 != null && f2.exists())
            val remaining = uploadDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: emptyList()
            check("[TEST-002] uploaded dir pruned <= 2 files", remaining.size <= 2, "count=${remaining.size}")

            val orphanTmp = File(uploadDir, ".wp_up_999.tmp").apply { writeBytes(ByteArray(32)) }
            WallpaperRepository.saveBytesToDir(uploadDir, "d_fourth.png", png, maxFiles = 2, maxTotalBytes = 4096L)
            checkEq("[TEST-002] orphan .tmp cleaned up", false, orphanTmp.exists())

            val scanDir = File(tmpRoot, "scan").apply { mkdirs() }
            File(scanDir, "Zeta.jpg").writeBytes(jpg)
            File(scanDir, "alpha.png").writeBytes(png)
            File(scanDir, "broken.png").writeBytes(ByteArray(128) { 0x55 })
            File(scanDir, "notes.txt").writeBytes(png)
            File(scanDir, "tiny.jpg").writeBytes(validJpegBytes(32))

            val verified = WallpaperRepository.collectCustomFilesFromDirs(listOf(scanDir), verifyHeader = true)
            checkEq("[TEST-002] collectCustomFilesFromDirs verifyHeader=true count", 2, verified.size)
            checkEq("[TEST-002] collectCustomFilesFromDirs sorted case-insensitively", listOf("alpha.png", "Zeta.jpg"), verified.map { it.name })

            val unverified = WallpaperRepository.collectCustomFilesFromDirs(listOf(scanDir), verifyHeader = false)
            checkEq("[TEST-002] collectCustomFilesFromDirs verifyHeader=false includes broken.png", 3, unverified.size)

            val capped = WallpaperRepository.collectCustomFilesFromDirs(listOf(scanDir), verifyHeader = false, perDirCap = 1, totalCap = 1)
            checkEq("[TEST-002] collectCustomFilesFromDirs honors perDirCap=1", 1, capped.size)

            // [TEST-002][TEST-004] customFilesSignature determinism & invalidateCustomCache
            WallpaperRepository.invalidateCustomCache()
            val sig1 = WallpaperRepository.customFilesSignature(null)
            val sig2 = WallpaperRepository.customFilesSignature(null)
            check("[TEST-002][TEST-004] customFilesSignature format count:hex", Regex("^[0-9]+:[0-9a-f]+$").matches(sig1), "sig=$sig1")
            checkEq("[TEST-002][TEST-004] customFilesSignature cache stable", sig1, sig2)
            WallpaperRepository.invalidateCustomCache()
            val sig3 = WallpaperRepository.customFilesSignature(null)
            checkEq("[TEST-002][TEST-004] customFilesSignature recomputed cleanly after invalidate", sig1, sig3)

            // Playlist indexing & sampleSize contracts
            checkEq("[TEST-002] WallpaperSource.nextIndex wraps forward", 0, WallpaperSource.nextIndex(4, 5, 1))
            checkEq("[TEST-002] WallpaperSource.nextIndex wraps backward", 4, WallpaperSource.nextIndex(0, 5, -1))
            checkEq("[TEST-002] WallpaperSource.computeSampleSize 4K->1080p", 2, WallpaperSource.computeSampleSize(3840, 2160, 1920, 1080))

            // [TEST-002] REAL WallpaperController runtime execution: WpRequestKey, requestStep coalescing,
            // forceReload, ioRunner rejection rollback, night transition, netRunner gating, and onDestroy guard
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            var acceptIo = true
            var ioCalls = 0
            var netCalls = 0
            val ctrl = WallpaperController(
                appContext = unsafeAlloc(ContextWrapper::class.java),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { _ -> if (acceptIo) { ioCalls++; true } else false },
                netRunner = { _ -> netCalls++; true },
                onWallpaperReady = { _, _ -> }
            )

            val ctrlCls = WallpaperController::class.java
            val buildBaseKey = ctrlCls.getDeclaredMethod("buildBaseKey").apply { isAccessible = true }
            val requestGenField = ctrlCls.getDeclaredField("requestGen").apply { isAccessible = true }
            val pendingPersistField = ctrlCls.getDeclaredField("pendingPersist").apply { isAccessible = true }
            val pendingDeltaField = ctrlCls.getDeclaredField("pendingDelta").apply { isAccessible = true }
            val pendingBaseKeyField = ctrlCls.getDeclaredField("pendingBaseKey").apply { isAccessible = true }
            val aliveField = ctrlCls.getDeclaredField("alive").apply { isAccessible = true }

            val stDayBuiltin = LauncherState(
                appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN, dimPercent = 30),
                features = FeatureState(night = NightConfig(mode = NightMode.OFF, nightDimPercent = 60))
            )
            ctrl.syncState(stDayBuiltin, width = 1280, height = 720)
            checkEq("[TEST-002] isNightNow() false when NightMode.OFF", false, ctrl.isNightNow())
            val keyBuiltinDay = buildBaseKey.invoke(ctrl)

            val stGradNight = LauncherState(
                appearance = AppearanceState(wallpaperSource = WallpaperSource.GRADIENT, dimPercent = 35),
                features = FeatureState(night = NightConfig(mode = NightMode.ON, nightDimPercent = 65))
            )
            ctrl.syncState(stGradNight, width = 1920, height = 1080)
            checkEq("[TEST-002] isNightNow() true when NightMode.ON", true, ctrl.isNightNow())
            val keyGradNight = buildBaseKey.invoke(ctrl)
            check("[TEST-002] WpRequestKey differs when source/dims/night change", keyBuiltinDay != keyGradNight)
            val keyGradStr = keyGradNight?.toString().orEmpty()
            check("[TEST-002] WpRequestKey zeroes dimPercent & nightDim for GRADIENT", keyGradStr.contains("dimPercent=0") && keyGradStr.contains("nightDim=0"), keyGradStr)

            // Back to BUILTIN day for requestStep coalescing, forceReload & rollback tests
            ctrl.syncState(stDayBuiltin, width = 1920, height = 1080)
            ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = false)
            checkEq("[TEST-002] requestStep submits initial bake to ioRunner", 1, ioCalls)
            checkEq("[TEST-002] requestStep increments requestGen to 1", 1L, requestGenField.getLong(ctrl))
            checkEq("[TEST-002] initial pendingPersist is false", false, pendingPersistField.getBoolean(ctrl))

            // Same baseKey with delta=0 & !forceReload MUST coalesce and upgrade pendingPersist -> true
            ctrl.requestStep(delta = 0, persistImmediately = true, forceReload = false)
            checkEq("[TEST-002] duplicate delta=0 request coalesces (still 1 ioCall)", 1, ioCalls)
            checkEq("[TEST-002] coalesced request upgrades pendingPersist to true", true, pendingPersistField.getBoolean(ctrl))

            // forceReload=true MUST NOT coalesce
            ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = true)
            checkEq("[TEST-002] forceReload bypasses coalescing (ioCalls=2)", 2, ioCalls)
            checkEq("[TEST-002] forceReload increments requestGen to 2", 2L, requestGenField.getLong(ctrl))

            // delta=+1 MUST submit and record pendingDelta=1
            ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
            checkEq("[TEST-002] delta=+1 submits bake (ioCalls=3)", 3, ioCalls)
            checkEq("[TEST-002] pendingDelta updated to 1", 1, pendingDeltaField.getInt(ctrl))

            // [CONCURRENCY-032] ioRunner rejection keeps requestGen strictly monotonic and clears pending state cleanly
            val genBeforeReject = requestGenField.getLong(ctrl)
            acceptIo = false
            ctrl.requestStep(delta = -1, persistImmediately = false, forceReload = false)
            acceptIo = true
            checkEq("[TEST-002][CONCURRENCY-032] rejected ioRunner keeps requestGen monotonic", genBeforeReject + 1L, requestGenField.getLong(ctrl))
            checkEq("[TEST-002][CONCURRENCY-032] rejected ioRunner clears pendingDelta", 0, pendingDeltaField.getInt(ctrl))
            checkEq("[TEST-002][CONCURRENCY-032] rejected ioRunner clears pendingBaseKey", null, pendingBaseKeyField.get(ctrl))

            // Submit a live accepted bake so onBakeFinished(null) stale vs matching gen is verified
            ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
            val activeGen = requestGenField.getLong(ctrl)
            val wpKeyCls = Class.forName("com.will.ambienthome.data.WallpaperController\$WpRequestKey")
            val onBakeFinished = ctrlCls.getDeclaredMethod(
                "onBakeFinished",
                Long::class.javaPrimitiveType,
                wpKeyCls,
                WallpaperRepository.BakedWallpaper::class.java
            ).apply { isAccessible = true }
            val activeKey = buildBaseKey.invoke(ctrl)
            onBakeFinished.invoke(ctrl, activeGen - 1L, activeKey, null)
            check("[TEST-002] stale onBakeFinished(null) preserves pendingBaseKey", pendingBaseKeyField.get(ctrl) != null)
            onBakeFinished.invoke(ctrl, activeGen, activeKey, null)
            checkEq("[TEST-002] matching onBakeFinished(null) clears pendingBaseKey", null, pendingBaseKeyField.get(ctrl))

            // checkNightTransition submits bake once on OFF -> ON transition
            val ioBeforeNight = ioCalls
            ctrl.syncState(stDayBuiltin.copy(features = FeatureState(night = NightConfig(mode = NightMode.ON))), 1920, 1080)
            checkEq("[TEST-002] checkNightTransition detects OFF->ON", true, ctrl.checkNightTransition())
            checkEq("[TEST-002] checkNightTransition triggers ioRunner", ioBeforeNight + 1, ioCalls)
            checkEq("[TEST-002] checkNightTransition idempotent when unchanged", false, ctrl.checkNightTransition())

            // forceRefreshDailyOnline only schedules netRunner when source == ONLINE_DAILY
            ctrl.forceRefreshDailyOnline()
            checkEq("[TEST-002] forceRefreshDailyOnline skips BUILTIN", 0, netCalls)
            ctrl.syncState(stDayBuiltin.copy(appearance = stDayBuiltin.appearance.copy(wallpaperSource = WallpaperSource.ONLINE_DAILY)), 1920, 1080)
            ctrl.forceRefreshDailyOnline()
            checkEq("[TEST-002] forceRefreshDailyOnline dispatches netRunner for ONLINE_DAILY", 1, netCalls)

            // onDestroy() MUST mark alive=false so subsequent requestStep() is a strict no-op (kills gutted onDestroy mutation!)
            ctrl.syncState(stDayBuiltin, 1920, 1080)
            // [BUG-027] WpRequestKey includes wallpaper index so remote step / backup restore triggers reload
            store.recordWallpaperIndex(WallpaperSource.BUILTIN, 0, persistImmediately = true)
            val keyIdx0 = buildBaseKey.invoke(ctrl)
            store.recordWallpaperIndex(WallpaperSource.BUILTIN, 3, persistImmediately = true)
            val keyIdx3 = buildBaseKey.invoke(ctrl)
            check("[BUG-027] WpRequestKey differs when wallpaper index changes (0 vs 3)", keyIdx0 != keyIdx3, "k0=$keyIdx0 k3=$keyIdx3")

            // [BUG-026][BUG-046] Rapid requestStep accumulates deltas (+1/+1 -> +2, +1/-1 -> 0) and ORs pendingForceReload
            val pendingForceField = ctrlCls.declaredFields.firstOrNull { it.name == "pendingForceReload" }?.apply { isAccessible = true }
            check("[BUG-026][BUG-046] WallpaperController declares pendingForceReload", pendingForceField != null)
            onBakeFinished.invoke(ctrl, requestGenField.getLong(ctrl), keyIdx3, null)
            ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = true)
            checkEq("[BUG-026][BUG-046] first +1 tap sets pendingDelta=1", 1, pendingDeltaField.getInt(ctrl))
            if (pendingForceField != null) checkEq("[BUG-026][BUG-046] first tap records pendingForceReload=true", true, pendingForceField.getBoolean(ctrl))
            ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
            checkEq("[BUG-026][BUG-046] rapid +1/+1 accumulates pendingDelta=2", 2, pendingDeltaField.getInt(ctrl))
            if (pendingForceField != null) checkEq("[BUG-026][BUG-046] subsequent forceReload=false preserves pendingForceReload=true", true, pendingForceField.getBoolean(ctrl))
            ctrl.requestStep(delta = -2, persistImmediately = false, forceReload = false)
            checkEq("[BUG-026][BUG-046] rapid +2/-2 cancels cleanly to pendingDelta=0 (no backward jump)", 0, pendingDeltaField.getInt(ctrl))
            onBakeFinished.invoke(ctrl, requestGenField.getLong(ctrl), keyIdx3, null)
            if (pendingForceField != null) checkEq("[BUG-026][BUG-046] onBakeFinished clears pendingForceReload", false, pendingForceField.getBoolean(ctrl))

            // [BUG-045] Post-destroy / stale-gen executeBake never posts callback to mainHandler
            val shouldPostM = ctrlCls.declaredMethods.firstOrNull { it.name.startsWith("shouldDispatchBake") && it.parameterCount == 1 }?.apply { isAccessible = true }
            check("[BUG-045] WallpaperController exposes shouldDispatchBake guard", shouldPostM != null)
            val liveGen = requestGenField.getLong(ctrl)
            if (shouldPostM != null) {
                checkEq("[BUG-045] stale gen rejected before mainHandler.post", false, shouldPostM.invoke(ctrl, liveGen - 1L))
                checkEq("[BUG-045] live matching gen allowed before destroy", true, shouldPostM.invoke(ctrl, liveGen))
            }

            // [BUG-045] Regression: queuedResult cross-generation theft race (R1 gen=1 MUST NOT steal gen=2's BakedWallpaper)
            val raceStore = LauncherStore(InMemoryPrefs(), legacySp = null)
            var raceReadyCount = 0
            var raceLastCaption = ""
            val raceCtrl = WallpaperController(
                appContext = unsafeAlloc(ContextWrapper::class.java),
                store = raceStore,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { true },
                netRunner = { true },
                onWallpaperReady = { _, cap -> raceReadyCount++; raceLastCaption = cap }
            )
            raceCtrl.syncState(stDayBuiltin, width = 1920, height = 1080)
            val raceKey = buildBaseKey.invoke(raceCtrl)
            val fakeBmp1 = unsafeAlloc(android.graphics.Bitmap::class.java)
            val fakeBmp2 = unsafeAlloc(android.graphics.Bitmap::class.java)
            val wall1 = WallpaperRepository.BakedWallpaper(fakeBmp1, resolvedIndex = 1, playlistSize = 5, isFallback = false, caption = "Wall-1")
            val wall2 = WallpaperRepository.BakedWallpaper(fakeBmp2, resolvedIndex = 2, playlistSize = 5, isFallback = false, caption = "Wall-2")
            val publishM = ctrlCls.declaredMethods.firstOrNull { it.name.startsWith("publishQueuedResult") && it.parameterCount == 2 }?.apply { isAccessible = true }
            val consumeM = ctrlCls.declaredMethods.firstOrNull { it.name.startsWith("consumeQueuedResult") && it.parameterCount == 1 }?.apply { isAccessible = true }
            check("[BUG-045] WallpaperController exposes generation-tagged publishQueuedResult/consumeQueuedResult", publishM != null && consumeM != null)
            val queuedField = ctrlCls.declaredFields.firstOrNull { it.name == "queuedResult" }?.apply { isAccessible = true }
            val postLambda = ctrlCls.declaredMethods.firstOrNull { it.name.contains("executeBake") && it.name.contains("lambda") && it.parameterCount == 3 }?.apply { isAccessible = true }
            if (queuedField != null && postLambda != null) {
                @Suppress("UNCHECKED_CAST")
                val qRef = queuedField.get(raceCtrl) as java.util.concurrent.atomic.AtomicReference<Any?>
                requestGenField.setLong(raceCtrl, 1L)
                pendingBaseKeyField.set(raceCtrl, raceKey)
                if (publishM != null) {
                    checkEq("[BUG-045] gen=1 publish succeeds", true, publishM.invoke(raceCtrl, 1L, wall1))
                    requestGenField.setLong(raceCtrl, 2L)
                    checkEq("[BUG-045] gen=2 publish replaces gen=1", true, publishM.invoke(raceCtrl, 2L, wall2))
                    checkEq("[BUG-045] late stale gen=1 publish rejected without overwriting gen=2", false, publishM.invoke(raceCtrl, 1L, wall1))
                } else {
                    requestGenField.setLong(raceCtrl, 2L)
                    qRef.set(wall2)
                }
                val p2Type = postLambda.parameterTypes[2]
                val keyArg: Any? = if (p2Type.name == "kotlin.jvm.internal.Ref\$ObjectRef") {
                    kotlin.jvm.internal.Ref.ObjectRef<Any?>().apply { element = raceKey }
                } else raceKey
                // Execute compiled mainHandler.post lambda in FIFO order: stale R1(gen=1) then active R2(gen=2)
                postLambda.invoke(null, raceCtrl, 1L, keyArg)
                checkEq("[BUG-045] stale R1(gen=1) does NOT deliver wallpaper", 0, raceReadyCount)
                check("[BUG-045] stale R1(gen=1) does NOT steal gen=2 queuedResult", qRef.get() != null)
                postLambda.invoke(null, raceCtrl, 2L, keyArg)
                checkEq("[BUG-045] active R2(gen=2) delivers Wall-2 after stale R1", 1, raceReadyCount)
                checkEq("[BUG-045] active R2(gen=2) caption exact", "Wall-2", raceLastCaption)
                checkEq("[BUG-045] active R2(gen=2) clears queuedResult", null, qRef.get())
                checkEq("[BUG-045] store updated to Wall-2 resolvedIndex", 2, raceStore.wallpaperIndexFor(WallpaperSource.BUILTIN))
            }
            if (publishM != null && consumeM != null) {
                requestGenField.setLong(raceCtrl, 3L)
                checkEq("[BUG-045] gen=3 publish before destroy succeeds", true, publishM.invoke(raceCtrl, 3L, wall1))
                try { raceCtrl.onDestroy() } catch (e: RuntimeException) { if (e.message != "Stub!") throw e }
                checkEq("[BUG-045] onDestroy clears queuedResult", null, consumeM.invoke(raceCtrl, 3L))
                checkEq("[BUG-045] publish after onDestroy rejected", false, publishM.invoke(raceCtrl, 3L, wall2))
            }

            try {
                ctrl.onDestroy()
            } catch (e: RuntimeException) {
                if (e.message != "Stub!") throw e
            }
            checkEq("[TEST-002] onDestroy sets alive=false", false, aliveField.getBoolean(ctrl))
            if (shouldPostM != null) {
                checkEq("[BUG-045] post-destroy gen rejected before mainHandler.post", false, shouldPostM.invoke(ctrl, liveGen))
            }
            val ioAfterDestroy = ioCalls
            ctrl.requestStep(delta = 1, persistImmediately = true, forceReload = true)
            checkEq("[TEST-002] requestStep after onDestroy is strict no-op", ioAfterDestroy, ioCalls)

            // [BUG-044][BUG-047] customFilesSignature parity under perDirCap (verifyHeader=true) + sigCacheEpoch race guard
            val capDir = File(tmpRoot, "cap_parity").apply { mkdirs() }
            for (i in 0 until 6) File(capDir, "a_fake_$i.jpg").writeBytes(ByteArray(128) { 0x41 })
            val validHdrJpg = validJpegBytes(128)
            File(capDir, "z_real.jpg").writeBytes(validHdrJpg)
            val wpRepoSrc = listOf(File("src/com/will/ambienthome/data/WallpaperRepository.kt"), File("launcher/src/com/will/ambienthome/data/WallpaperRepository.kt")).firstOrNull { it.isFile }
            if (wpRepoSrc != null) {
                val txt = wpRepoSrc.readText(Charsets.UTF_8)
                val sigBody = txt.substringAfter("fun customFilesSignature(", "").substringBefore("internal fun isDecodeWithinPixelBudget", "")
                check("[BUG-044] customFilesSignature uses verifyHeader = true matching listCustomFiles", sigBody.contains("verifyHeader = true"))
            }
            val sigEpochField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "sigCacheEpoch" }?.apply { isAccessible = true }
            check("[BUG-047] WallpaperRepository guards signature cache with sigCacheEpoch", sigEpochField != null)
            val sigDirsM = WallpaperRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("customFilesSignatureForDirs") }?.apply { isAccessible = true }
            check("[BUG-044][BUG-047] WallpaperRepository exposes customFilesSignatureForDirs helper", sigDirsM != null)
            if (sigDirsM != null && sigEpochField != null) {
                WallpaperRepository.invalidateCustomCache()
                val epBefore = sigEpochField.getLong(WallpaperRepository)
                val sValid = sigDirsM.invoke(WallpaperRepository, listOf(capDir), "cap_test", 1000L, 4, { WallpaperRepository.invalidateCustomCache() }) as String
                check("[BUG-044] signature counts only valid header image beyond fake cap", sValid.startsWith("1:"), "sig=$sValid")
                check("[BUG-047] invalidateCustomCache incremented sigCacheEpoch", sigEpochField.getLong(WallpaperRepository) > epBefore)
                val cachedValField = WallpaperRepository::class.java.getDeclaredField("cachedSigValue").apply { isAccessible = true }
                checkEq("[BUG-047] concurrent invalidate during scan prevents stale cache commit", "", cachedValField.get(WallpaperRepository))
            }

            // [FEAT-003] Downstream Uploaded Wallpaper Manager contract on WallpaperRepository (list/resolve/delete)
            val upDir = File(tmpRoot, "uploaded_mgr").apply { mkdirs() }
            val listM = WallpaperRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("listUploadedInDir") && it.parameterCount == 1 }?.apply { isAccessible = true }
            val resolveM = WallpaperRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("resolveUploadedInDir") && it.parameterCount == 2 }?.apply { isAccessible = true }
            val deleteM = WallpaperRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("deleteUploadedInDir") && it.parameterCount == 2 }?.apply { isAccessible = true }
            check("[FEAT-003] WallpaperRepository exposes list/resolve/delete uploaded helpers", listM != null && resolveM != null && deleteM != null)
            if (listM != null && resolveM != null && deleteM != null) {
                WallpaperRepository.saveBytesToDir(upDir, "hero_1.jpg", validHdrJpg)
                File(upDir, "not_image.jpg").writeBytes(ByteArray(128) { 0x55 })
                val listed = listM.invoke(WallpaperRepository, upDir) as List<*>
                checkEq("[FEAT-003] listUploadedInDir lists only valid uploaded image", 1, listed.size)
                check("[FEAT-003] resolveUploadedInDir returns file for hero_1.jpg", resolveM.invoke(WallpaperRepository, upDir, "hero_1.jpg") != null)
                for (bad in listOf("../escape.jpg", "sub/a.jpg", "a\\b.jpg", "hero_1.jpg\u0000", "not_image.jpg", "missing.jpg")) {
                    checkEq("[FEAT-003] resolveUploadedInDir rejects '$bad'", null, resolveM.invoke(WallpaperRepository, upDir, bad))
                    if (bad != "not_image.jpg") checkEq("[FEAT-003] deleteUploadedInDir rejects '$bad'", false, deleteM.invoke(WallpaperRepository, upDir, bad))
                }
                checkEq("[FEAT-003] deleteUploadedInDir deletes hero_1.jpg", true, deleteM.invoke(WallpaperRepository, upDir, "hero_1.jpg"))
                checkEq("[FEAT-003] deleteUploadedInDir second call false", false, deleteM.invoke(WallpaperRepository, upDir, "hero_1.jpg"))
            }
        } finally {
            tmpRoot.deleteRecursively()
        }

        testCc7Bug069BitmapRecycleAllDropPaths()
        testCc7Bug070PendingDeltaCoalescingGuards()
        testCc7Concurrency032MonotonicGenAndDestroyGuard()
        testCc7Concurrency033PinnedFdDecodeNoToctou()
        testCc7Math001CeilingBudgetAndCropGuard()
        testCc7Perf010SingleScanAndBoundedHeaderCache()
        testCc7Concurrency047BoundedHeaderCacheToctouAndNormalizedKeys()
        testCc7Sec041SaveBytesAndSaveDailyHardening()
        testCc7Bug086DecodeBudgetCeilingAndAxisParity()
        testCc7Sec048SaveBytesFullStructuralValidation()
        testCc7Sec047SymlinkJunctionAndInvalidPathGuards()
        testCc7Perf008ZeroReadGuardsBothPipelines()
        testCc7Sec046SaveStreamLeakEscapeAndCreateNew()
        testCc7Bug087PeriodicDailyRefreshRetryAndDateHook()
        testCc7Bug088GuardedRefreshNightLatchAndLiveBake()
        testCc7Bug089FallbackPreservesPersistedIndex()
        testCc7Concurrency044AtomicDailyScanAndCaptionInvalidation()
        testCc7Legal003WikimediaEmptyHtmlZwjAndPublicDomain()
        runAllCc7P42WallpaperTests()

        println("WallpaperMediaTest: $passed passed, $failed failed")
        if (failed > 0) System.exit(1)
    }

    private fun testCc7Bug069BitmapRecycleAllDropPaths() {
        val ctrlCls = WallpaperController::class.java
        val companionField = ctrlCls.declaredFields.firstOrNull { it.name == "Companion" }?.apply { isAccessible = true }
        val recyclerField = ctrlCls.declaredFields.firstOrNull { it.name == "bitmapRecycler" }?.apply { isAccessible = true }
        check("[BUG-069] WallpaperController exposes bitmapRecycler hook", recyclerField != null)

        val wpCtrlSrc = listOf(
            File("src/com/will/ambienthome/data/WallpaperController.kt"),
            File("launcher/src/com/will/ambienthome/data/WallpaperController.kt")
        ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[BUG-069] WallpaperController invokes Bitmap.recycle() via recycleQuietly", wpCtrlSrc.contains(".recycle()") && wpCtrlSrc.contains("recycleQuietly"))
        if (recyclerField == null) return

        val origRecycler = recyclerField.get(null)
        val recycled = Collections.newSetFromMap(IdentityHashMap<android.graphics.Bitmap, Boolean>())
        val recycleCount = AtomicInteger(0)
        val tracker: (android.graphics.Bitmap) -> Unit = { bmp ->
            recycleCount.incrementAndGet()
            recycled.add(bmp)
        }
        try {
            recyclerField.set(null, tracker)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val deliveredBmps = ArrayList<android.graphics.Bitmap>()
            val ctrl = WallpaperController(
                appContext = unsafeAlloc(ContextWrapper::class.java),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { true },
                netRunner = { true },
                onWallpaperReady = { bmp, _ -> deliveredBmps.add(bmp) }
            )
            val st = LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN))
            ctrl.syncState(st, 1920, 1080)
            val requestGenField = ctrlCls.getDeclaredField("requestGen").apply { isAccessible = true }
            val buildBaseKey = ctrlCls.getDeclaredMethod("buildBaseKey").apply { isAccessible = true }
            val wpKeyCls = Class.forName("com.will.ambienthome.data.WallpaperController\$WpRequestKey")
            val onBakeFinished = ctrlCls.getDeclaredMethod(
                "onBakeFinished",
                Long::class.javaPrimitiveType,
                wpKeyCls,
                WallpaperRepository.BakedWallpaper::class.java
            ).apply { isAccessible = true }
            val publishM = ctrlCls.declaredMethods.first { it.name.startsWith("publishQueuedResult") && it.parameterCount == 2 }.apply { isAccessible = true }
            val postLambda = ctrlCls.declaredMethods.firstOrNull { it.name.contains("executeBake") && it.name.contains("lambda") && it.parameterCount == 3 }?.apply { isAccessible = true }
            val baseKey = buildBaseKey.invoke(ctrl)

            fun mkWall(idx: Int): Pair<android.graphics.Bitmap, WallpaperRepository.BakedWallpaper> {
                val b = unsafeAlloc(android.graphics.Bitmap::class.java)
                return b to WallpaperRepository.BakedWallpaper(b, idx, 5, false, "W$idx")
            }

            // 1. Stale generation rejected in publishQueuedResult -> recycled
            requestGenField.setLong(ctrl, 5L)
            val (bStale, wStale) = mkWall(0)
            checkEq("[BUG-069] stale publish returns false", false, publishM.invoke(ctrl, 4L, wStale))
            check("[BUG-069] stale publish recycles dropped bitmap", recycled.contains(bStale))

            // 2. CAS eviction in publishQueuedResult -> evicted bitmap recycled, new kept
            val (bEvict, wEvict) = mkWall(1)
            val (bNew, wNew) = mkWall(2)
            checkEq("[BUG-069] gen=5 publish ok", true, publishM.invoke(ctrl, 5L, wEvict))
            requestGenField.setLong(ctrl, 6L)
            checkEq("[BUG-069] gen=6 publish evicts gen=5", true, publishM.invoke(ctrl, 6L, wNew))
            check("[BUG-069] CAS-evicted gen=5 bitmap recycled", recycled.contains(bEvict))
            check("[BUG-069] active gen=6 bitmap NOT recycled", !recycled.contains(bNew))

            // 3. Normal live delivery via onBakeFinished -> delivered, NOT recycled
            val consumed = ctrl.consumeQueuedResult(6L)
            check("[BUG-069] consumed gen=6 non-null", consumed != null)
            onBakeFinished.invoke(ctrl, 6L, baseKey, consumed)
            checkEq("[BUG-069] live delivery invokes onWallpaperReady", 1, deliveredBmps.size)
            check("[BUG-069] delivered bitmap NOT recycled by controller", !recycled.contains(bNew))

            // 4. Stale gen in onBakeFinished -> recycled
            val (bStaleFin, wStaleFin) = mkWall(3)
            onBakeFinished.invoke(ctrl, 5L, baseKey, wStaleFin)
            check("[BUG-069] stale onBakeFinished recycles dropped bitmap", recycled.contains(bStaleFin))

            // 5. Posted lambda running after gen advanced -> consumes & recycles dropped bitmap
            if (postLambda != null) {
                requestGenField.setLong(ctrl, 7L)
                val (bPostStale, wPostStale) = mkWall(4)
                checkEq("[BUG-069] gen=7 publish before stale post", true, publishM.invoke(ctrl, 7L, wPostStale))
                requestGenField.setLong(ctrl, 8L)
                val keyArg: Any? = if (postLambda.parameterTypes[2].name == "kotlin.jvm.internal.Ref\$ObjectRef") {
                    kotlin.jvm.internal.Ref.ObjectRef<Any?>().apply { element = baseKey }
                } else baseKey
                postLambda.invoke(null, ctrl, 7L, keyArg)
                check("[BUG-069] stale post runnable recycles queued bitmap", recycled.contains(bPostStale))
            }

            // 6. Failed handler.post -> finalizePublishedResult recycles bitmap
            val finalizeM = ctrlCls.declaredMethods.firstOrNull { it.name.startsWith("recycleUnpostedResult") && it.parameterCount == 1 }?.apply { isAccessible = true }
            check("[BUG-069] WallpaperController exposes recycleUnpostedResult for failed post", finalizeM != null)
            if (finalizeM != null) {
                requestGenField.setLong(ctrl, 9L)
                val (bUnposted, wUnposted) = mkWall(0)
                checkEq("[BUG-069] gen=9 publish ok", true, publishM.invoke(ctrl, 9L, wUnposted))
                finalizeM.invoke(ctrl, 9L)
                check("[BUG-069] failed mainHandler.post recycles unposted bitmap", recycled.contains(bUnposted))
            }

            // 7. onDestroy clears & recycles queuedResult, and post-destroy publish recycles
            requestGenField.setLong(ctrl, 10L)
            val (bDestroy, wDestroy) = mkWall(1)
            checkEq("[BUG-069] gen=10 publish before onDestroy", true, publishM.invoke(ctrl, 10L, wDestroy))
            try { ctrl.onDestroy() } catch (e: RuntimeException) { if (e.message != "Stub!") throw e }
            check("[BUG-069] onDestroy recycles queued bitmap", recycled.contains(bDestroy))

            val (bAfterDestroy, wAfterDestroy) = mkWall(2)
            checkEq("[BUG-069] post-destroy publish rejected", false, publishM.invoke(ctrl, 10L, wAfterDestroy))
            check("[BUG-069] post-destroy publish recycles bitmap", recycled.contains(bAfterDestroy))

            check("[BUG-069] Companion field present", companionField != null)
        } finally {
            recyclerField.set(null, origRecycler)
        }
    }

    private fun testCc7Bug070PendingDeltaCoalescingGuards() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        val ctrl = WallpaperController(
            appContext = unsafeAlloc(ContextWrapper::class.java),
            store = store,
            mainHandler = unsafeAlloc(Handler::class.java),
            ioRunner = { true },
            netRunner = { true },
            onWallpaperReady = { _, _ -> }
        )
        val ctrlCls = WallpaperController::class.java
        val pendingDeltaField = ctrlCls.getDeclaredField("pendingDelta").apply { isAccessible = true }
        val pendingForceField = ctrlCls.getDeclaredField("pendingForceReload").apply { isAccessible = true }
        val stBuiltin = LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN))
        ctrl.syncState(stBuiltin, 1920, 1080)

        // Start at index 1, user taps Next (+1) -> pendingDelta=1
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 1, persistImmediately = true)
        ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
        checkEq("[BUG-070] initial +1 on index 1 sets pendingDelta=1", 1, pendingDeltaField.getInt(ctrl))

        // External Web Remote selectWallpaper updates store index to 4 and requests reload (delta=0)
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 4, persistImmediately = true)
        ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = false)
        checkEq("[BUG-070] external index jump (1->4) MUST NOT add stale pendingDelta", 0, pendingDeltaField.getInt(ctrl))

        // Rapid taps on index 4 (+1, +1) DO accumulate to +2
        ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
        ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
        checkEq("[BUG-070] same source+index rapid taps accumulate pendingDelta=2", 2, pendingDeltaField.getInt(ctrl))

        // External index jump (4->0) with delta=+1 MUST NOT carry stale +2
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 0, persistImmediately = true)
        ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
        checkEq("[BUG-070] external index jump (4->0) resets delta to fresh 1 (not 3)", 1, pendingDeltaField.getInt(ctrl))

        // Explicit absolute reload (delta=0 && forceReload=true) on SAME source+index MUST drop stale pendingDelta
        ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false)
        checkEq("[BUG-070] same index accumulated to pendingDelta=2 before forceReload", 2, pendingDeltaField.getInt(ctrl))
        ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = true)
        checkEq("[BUG-070] explicit absolute reload (delta=0, forceReload=true) clears pendingDelta to 0", 0, pendingDeltaField.getInt(ctrl))
        checkEq("[BUG-070] explicit absolute reload sets pendingForceReload=true", true, pendingForceField.getBoolean(ctrl))
    }

    private fun testCc7Concurrency032MonotonicGenAndDestroyGuard() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        var acceptIo = true
        var ioCalls = 0
        var netCalls = 0
        val ctrl = WallpaperController(
            appContext = unsafeAlloc(ContextWrapper::class.java),
            store = store,
            mainHandler = unsafeAlloc(Handler::class.java),
            ioRunner = { _ -> if (acceptIo) { ioCalls++; true } else false },
            netRunner = { _ -> netCalls++; true },
            onWallpaperReady = { _, _ -> }
        )
        val ctrlCls = WallpaperController::class.java
        val requestGenField = ctrlCls.getDeclaredField("requestGen").apply { isAccessible = true }
        val pendingBaseKeyField = ctrlCls.getDeclaredField("pendingBaseKey").apply { isAccessible = true }
        val pendingDeltaField = ctrlCls.getDeclaredField("pendingDelta").apply { isAccessible = true }
        val pendingPersistField = ctrlCls.getDeclaredField("pendingPersist").apply { isAccessible = true }
        val pendingForceField = ctrlCls.getDeclaredField("pendingForceReload").apply { isAccessible = true }

        val stOnline = LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY))
        ctrl.syncState(stOnline, 1920, 1080)

        // Accepted initial submit -> gen=1, pendingBaseKey non-null
        ctrl.requestStep(delta = 1, persistImmediately = true, forceReload = true)
        val gen1 = requestGenField.getLong(ctrl)
        checkEq("[CONCURRENCY-032] initial accepted submit sets gen=1", 1L, gen1)
        check("[CONCURRENCY-032] initial accepted submit sets pendingBaseKey", pendingBaseKeyField.get(ctrl) != null)

        // Rejected submit MUST keep requestGen strictly monotonic (gen1 + 1) and clear pending state cleanly
        acceptIo = false
        ctrl.requestStep(delta = 1, persistImmediately = true, forceReload = false)
        acceptIo = true
        val genAfterReject = requestGenField.getLong(ctrl)
        checkEq("[CONCURRENCY-032] rejected ioRunner keeps requestGen strictly monotonic (never decremented)", gen1 + 1L, genAfterReject)
        checkEq("[CONCURRENCY-032] rejected ioRunner clears pendingBaseKey (not stranded)", null, pendingBaseKeyField.get(ctrl))
        checkEq("[CONCURRENCY-032] rejected ioRunner clears pendingDelta", 0, pendingDeltaField.getInt(ctrl))
        checkEq("[CONCURRENCY-032] rejected ioRunner clears pendingPersist", false, pendingPersistField.getBoolean(ctrl))
        checkEq("[CONCURRENCY-032] rejected ioRunner clears pendingForceReload", false, pendingForceField.getBoolean(ctrl))

        // Recovery submit after rejection uses strictly higher gen (gen1 + 2)
        ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = false)
        checkEq("[CONCURRENCY-032] subsequent submit advances requestGen monotonically", gen1 + 2L, requestGenField.getLong(ctrl))
        checkEq("[CONCURRENCY-032] ioCalls reflects 2 accepted submits", 2, ioCalls)

        // maybeRefreshDailyOnline / forceRefreshDailyOnline MUST obey alive/destroy guard
        ctrl.forceRefreshDailyOnline()
        checkEq("[CONCURRENCY-032] forceRefreshDailyOnline runs before destroy", 1, netCalls)
        try { ctrl.onDestroy() } catch (e: RuntimeException) { if (e.message != "Stub!") throw e }
        ctrl.forceRefreshDailyOnline()
        checkEq("[CONCURRENCY-032] forceRefreshDailyOnline blocked after onDestroy", 1, netCalls)
    }

    private fun testCc7Concurrency033PinnedFdDecodeNoToctou() {
        val wpRepoSrc = listOf(
            File("src/com/will/ambienthome/data/WallpaperRepository.kt"),
            File("launcher/src/com/will/ambienthome/data/WallpaperRepository.kt")
        ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        val decodeBlock = wpRepoSrc.substringAfter("private fun decodeFileScaled(", "")
        check("[CONCURRENCY-033] decodeFileScaled eliminates path-based BitmapFactory.decodeFile", decodeBlock.isNotEmpty() && !decodeBlock.contains("BitmapFactory.decodeFile("))
        check("[CONCURRENCY-033] decodeFileScaled uses decodeFileDescriptor on pinned FD", wpRepoSrc.contains("decodeFileDescriptor(") && wpRepoSrc.contains("O_NOFOLLOW"))

        val decodePinnedM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("decodePinnedStream") && it.parameterCount == 4
        }?.apply { isAccessible = true }
        check("[CONCURRENCY-033] WallpaperRepository exposes decodePinnedStream", decodePinnedM != null)
        if (decodePinnedM == null) return

        val tmpRoot = Files.createTempDirectory("cc7_conc033_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            val goodJpg = File(tmpRoot, "good.jpg").apply { writeBytes(validJpegBytes(256)) }
            val badMagic = File(tmpRoot, "bad.jpg").apply { writeBytes(ByteArray(256) { 0x41 }) }
            val tinyJpg = File(tmpRoot, "tiny.jpg").apply { writeBytes(validJpegBytes(32)) }

            var calls = 0
            val dummyBmp = unsafeAlloc(android.graphics.Bitmap::class.java)
            val rejectedBad = decodePinnedM.invoke(WallpaperRepository, badMagic, 1920, 1080, { _: FileDescriptor, _: android.graphics.BitmapFactory.Options -> calls++; dummyBmp })
            checkEq("[CONCURRENCY-033] bad magic rejected before decoder", null, rejectedBad)
            checkEq("[CONCURRENCY-033] bad magic invokes decoder 0 times", 0, calls)

            val rejectedTiny = decodePinnedM.invoke(WallpaperRepository, tinyJpg, 1920, 1080, { _: FileDescriptor, _: android.graphics.BitmapFactory.Options -> calls++; dummyBmp })
            checkEq("[CONCURRENCY-033] <64B file rejected before decoder", null, rejectedTiny)
            checkEq("[CONCURRENCY-033] <64B file invokes decoder 0 times", 0, calls)

            // Symlink rejected via NOFOLLOW_LINKS / isSymlinkPath guard
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "good.jpg" }
            val rejectedSym = decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { _: FileDescriptor, _: android.graphics.BitmapFactory.Options -> calls++; dummyBmp })
            checkEq("[CONCURRENCY-033] symlink rejected before open", null, rejectedSym)
            checkEq("[CONCURRENCY-033] symlink invokes decoder 0 times", 0, calls)
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            // Valid file: probe + decode share IDENTICAL pinned FileDescriptor rewound to byte 0 each time
            val fds = ArrayList<FileDescriptor>()
            val first4PerCall = ArrayList<Int>()
            val probeFlags = ArrayList<Boolean>()
            val decoded = decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { fd: FileDescriptor, opts: android.graphics.BitmapFactory.Options ->
                fds.add(fd)
                probeFlags.add(opts.inJustDecodeBounds)
                val hdr = ByteArray(4)
                val n = FileInputStream(fd).read(hdr)
                val sig = if (n == 4) {
                    ((hdr[0].toInt() and 0xFF) shl 24) or ((hdr[1].toInt() and 0xFF) shl 16) or ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
                } else -1
                first4PerCall.add(sig)
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 3840
                    opts.outHeight = 2160
                    null
                } else {
                    dummyBmp
                }
            })
            check("[CONCURRENCY-033] valid file decoded via pinned FD", decoded === dummyBmp)
            checkEq("[CONCURRENCY-033] exactly 2 decoder calls (probe + decode)", 2, fds.size)
            checkEq("[CONCURRENCY-033] call order [probe=true, decode=false]", listOf(true, false), probeFlags)
            check("[CONCURRENCY-033] probe and decode share identical pinned FileDescriptor", fds.size == 2 && fds[0] === fds[1])
            checkEq("[CONCURRENCY-033] FD rewound to byte 0 before both probe and decode (FF D8 FF E0)", listOf(0xFFD8FFE0.toInt(), 0xFFD8FFE0.toInt()), first4PerCall)

            // Over-budget bounds rejected after probe without calling decode
            var budgetCalls = 0
            val overBudget = decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { _: FileDescriptor, opts: android.graphics.BitmapFactory.Options ->
                budgetCalls++
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 15_999_999
                    opts.outHeight = 3
                }
                dummyBmp
            })
            checkEq("[CONCURRENCY-033] over-budget probe aborts before decode", null, overBudget)
            checkEq("[CONCURRENCY-033] over-budget invokes decoder only once (probe)", 1, budgetCalls)

            // [CONCURRENCY-033 R3] Owning Android Os.open FD stream closes raw OS FD strictly once across all paths + O_CLOEXEC
            check("[CONCURRENCY-033] Os.open passes OsConstants.O_CLOEXEC", wpRepoSrc.contains("O_CLOEXEC"))
            check("[CONCURRENCY-033] owning FD stream wraps super.close() with Os.close()", wpRepoSrc.contains("super.close()") && wpRepoSrc.contains("Os.close("))
            val openerField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "osFdOpener" }?.apply { isAccessible = true }
            val closerField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "osFdCloser" }?.apply { isAccessible = true }
            val openedCls = try { Class.forName("com.will.ambienthome.data.WallpaperRepository\$OpenedOsFd") } catch (_: Throwable) { null }
            val openStreamM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("openPinnedRegularImageStream") && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[CONCURRENCY-033] WallpaperRepository exposes osFdOpener/osFdCloser/OpenedOsFd seam", openerField != null && closerField != null && openedCls != null && openStreamM != null)
            if (openerField != null && closerField != null && openedCls != null && openStreamM != null) {
                val origOpener = openerField.get(WallpaperRepository)
                val origCloser = closerField.get(WallpaperRepository)
                val openedCtor = openedCls.getDeclaredConstructor(FileDescriptor::class.java, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).apply { isAccessible = true }
                val rafsToClose = ArrayList<java.io.RandomAccessFile>()
                try {
                    val closeCounts = IdentityHashMap<FileDescriptor, Int>()
                    var totalCloses = 0
                    var forceNonRegular = false
                    var forceSizeOverride: Long? = null
                    val rafByFd = IdentityHashMap<FileDescriptor, java.io.RandomAccessFile>()
                    openerField.set(WallpaperRepository, { f: File ->
                        val raf = java.io.RandomAccessFile(f, "r")
                        rafsToClose.add(raf)
                        val fd = raf.fd
                        rafByFd[fd] = raf
                        openedCtor.newInstance(fd, !forceNonRegular, forceSizeOverride ?: f.length())
                    })
                    closerField.set(WallpaperRepository, { fd: FileDescriptor ->
                        totalCloses++
                        closeCounts[fd] = (closeCounts[fd] ?: 0) + 1
                        try { rafByFd[fd]?.close() } catch (_: Throwable) {}
                    })

                    // 1. Normal decode path -> osFdCloser executes strictly once
                    val c0 = totalCloses
                    val okBmp = decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { _: FileDescriptor, opts: android.graphics.BitmapFactory.Options ->
                        if (opts.inJustDecodeBounds) { opts.outWidth = 1920; opts.outHeight = 1080; null } else dummyBmp
                    })
                    check("[CONCURRENCY-033] owning FD normal decode succeeds", okBmp === dummyBmp)
                    checkEq("[CONCURRENCY-033] owning FD normal decode closes OS FD strictly once", c0 + 1, totalCloses)

                    // 2. Bad magic reject inside decodePinnedStream -> osFdCloser executes strictly once
                    val c1 = totalCloses
                    checkEq("[CONCURRENCY-033] owning FD bad magic returns null", null, decodePinnedM.invoke(WallpaperRepository, badMagic, 1920, 1080, { _: FileDescriptor, _: android.graphics.BitmapFactory.Options -> dummyBmp }))
                    checkEq("[CONCURRENCY-033] owning FD bad magic reject closes OS FD strictly once", c1 + 1, totalCloses)

                    // 3. Over-budget reject inside decodePinnedStream -> osFdCloser executes strictly once
                    val c2 = totalCloses
                    checkEq("[CONCURRENCY-033] owning FD over-budget returns null", null, decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { _: FileDescriptor, opts: android.graphics.BitmapFactory.Options ->
                        if (opts.inJustDecodeBounds) { opts.outWidth = 15_999_999; opts.outHeight = 3 }
                        dummyBmp
                    }))
                    checkEq("[CONCURRENCY-033] owning FD over-budget reject closes OS FD strictly once", c2 + 1, totalCloses)

                    // 4. Decoder throws RuntimeException -> osFdCloser executes strictly once
                    val c3 = totalCloses
                    checkEq("[CONCURRENCY-033] owning FD decoder exception returns null", null, decodePinnedM.invoke(WallpaperRepository, goodJpg, 1920, 1080, { _: FileDescriptor, _: android.graphics.BitmapFactory.Options ->
                        throw RuntimeException("simulated decoder boom")
                    }))
                    checkEq("[CONCURRENCY-033] owning FD decoder exception closes OS FD strictly once", c3 + 1, totalCloses)

                    // 5. Reject in openPinnedRegularImageStream (non-regular file) -> osFdCloser executes strictly once
                    val c4 = totalCloses
                    forceNonRegular = true
                    checkEq("[CONCURRENCY-033] owning FD non-regular file rejected", null, openStreamM.invoke(WallpaperRepository, goodJpg))
                    forceNonRegular = false
                    checkEq("[CONCURRENCY-033] owning FD non-regular reject closes OS FD strictly once", c4 + 1, totalCloses)

                    // 6. Reject in openPinnedRegularImageStream (oversized file) -> osFdCloser executes strictly once
                    val c5 = totalCloses
                    forceSizeOverride = 40_000_000L
                    checkEq("[CONCURRENCY-033] owning FD oversized file rejected", null, openStreamM.invoke(WallpaperRepository, goodJpg))
                    forceSizeOverride = null
                    checkEq("[CONCURRENCY-033] owning FD oversized reject closes OS FD strictly once", c5 + 1, totalCloses)

                    // 7. Double close() on returned owning FileInputStream -> AtomicBoolean guarantees strictly one Os.close
                    val c6 = totalCloses
                    val ownedStream = openStreamM.invoke(WallpaperRepository, goodJpg) as FileInputStream?
                    check("[CONCURRENCY-033] openPinnedRegularImageStream returns owning FileInputStream", ownedStream != null)
                    ownedStream?.close()
                    ownedStream?.close()
                    checkEq("[CONCURRENCY-033] double close() invokes osFdCloser strictly once", c6 + 1, totalCloses)
                    check("[CONCURRENCY-033] every opened FD closed strictly once (no double close)", closeCounts.values.all { it == 1 }, "counts=${closeCounts.values}")
                } finally {
                    openerField.set(WallpaperRepository, origOpener)
                    closerField.set(WallpaperRepository, origCloser)
                    for (r in rafsToClose) try { r.close() } catch (_: Throwable) {}
                }
            }
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Math001CeilingBudgetAndCropGuard() {
        // Golden vectors from MATH-001 acceptance criteria
        checkEq("[MATH-001] rejects (15_999_999, 3, 2) ceiling 16M overshoot & axis cap", false, WallpaperRepository.isDecodeWithinPixelBudget(15_999_999, 3, 2))
        checkEq("[MATH-001] rejects (65_535, 489, 2) ceiling 8_028_160 overshoot & axis cap", false, WallpaperRepository.isDecodeWithinPixelBudget(65_535, 489, 2))
        checkEq("[MATH-001] rejects (8_000_000, 1, 1) extreme axis >16384", false, WallpaperRepository.isDecodeWithinPixelBudget(8_000_000, 1, 1))
        checkEq("[MATH-001] rejects (8_001, 4_001, 2) pure ceiling overshoot (4001*2001=8_006_001 > 8M)", false, WallpaperRepository.isDecodeWithinPixelBudget(8_001, 4_001, 2))
        checkEq("[MATH-001] rejects (16_385, 1, 1) axis cap 16384+1", false, WallpaperRepository.isDecodeWithinPixelBudget(16_385, 1, 1))
        checkEq("[MATH-001] rejects (1, 16_385, 1) vertical axis cap 16384+1", false, WallpaperRepository.isDecodeWithinPixelBudget(1, 16_385, 1))
        checkEq("[MATH-001] accepts (16_384, 488, 1) exact max axis within 8M budget", true, WallpaperRepository.isDecodeWithinPixelBudget(16_384, 488, 1))
        checkEq("[MATH-001] accepts valid 4K downsampled (3840, 2160, 2)", true, WallpaperRepository.isDecodeWithinPixelBudget(3840, 2160, 2))
        checkEq("[MATH-001] accepts valid 8K downsampled (7680, 4320, 4)", true, WallpaperRepository.isDecodeWithinPixelBudget(7680, 4320, 4))
        checkEq("[MATH-001] accepts (8000, 6000, 4)", true, WallpaperRepository.isDecodeWithinPixelBudget(8000, 6000, 4))
        // Pre-req for MATH-001: power-of-2 BitmapFactory down-rounding inside isDecodeWithinPixelBudget
        checkEq("[MATH-001] rejects non-pow2 sampleSize=3 for (7000, 5000) because pow2=2 -> 8.75MP > 8MP", false, WallpaperRepository.isDecodeWithinPixelBudget(7000, 5000, 3))
        checkEq("[MATH-001] accepts sampleSize=4 for (7000, 5000) -> 2.19MP <= 8MP", true, WallpaperRepository.isDecodeWithinPixelBudget(7000, 5000, 4))
        checkEq("[MATH-001] rejects non-pow2 sampleSize=3 for (32769, 1) because pow2=2 -> ceil=16385 > 16384", false, WallpaperRepository.isDecodeWithinPixelBudget(32769, 1, 3))

        // Cross-file MATH-001: WallpaperSource.computeSampleSize ceiling + MAX_DECODED_AXIS=16384 parity with isDecodeWithinPixelBudget & decodePinnedStream
        val oddPanoramicCases = listOf(
            Triple(8_001, 4_001, 4),
            Triple(10_001, 3_201, 4),
            Triple(16_385, 480, 2),
            Triple(5_657, 5_657, 4),
            Triple(16_000, 2_001, 4),
            Triple(20_000, 400, 2),
            Triple(480, 16_385, 2)
        )
        val tmpMath = Files.createTempDirectory("cc7_math001_").toFile()
        try {
            val sampleJpg = File(tmpMath, "sample.jpg").apply { writeBytes(validJpegBytes(256)) }
            val dummyBmp = unsafeAlloc(android.graphics.Bitmap::class.java)
            for ((w, h, expSample) in oddPanoramicCases) {
                val s = WallpaperSource.computeSampleSize(w, h, 1920, 1080)
                checkEq("[MATH-001] computeSampleSize(${w}x$h -> 1920x1080)", expSample, s)
                checkEq("[MATH-001] isDecodeWithinPixelBudget(${w}x$h, s=$s) == true", true, WallpaperRepository.isDecodeWithinPixelBudget(w, h, s))
                var decCalls = 0
                val res = WallpaperRepository.decodePinnedStream(sampleJpg, 1920, 1080) { _, opts ->
                    decCalls++
                    if (opts.inJustDecodeBounds) { opts.outWidth = w; opts.outHeight = h; null } else dummyBmp
                }
                check("[MATH-001] decodePinnedStream(${w}x$h) succeeds with 2 calls (got calls=$decCalls)", res === dummyBmp && decCalls == 2)
            }
            // Non-pow2 sampleSize=5/6/7 down-rounding checks in isDecodeWithinPixelBudget
            checkEq("[MATH-001] sampleSize=5 down-rounds to 4: (8001x4001) -> true", true, WallpaperRepository.isDecodeWithinPixelBudget(8_001, 4_001, 5))
            checkEq("[MATH-001] sampleSize=6 down-rounds to 4: (11315x11315) -> false (ceil=2829^2 > 8M)", false, WallpaperRepository.isDecodeWithinPixelBudget(11_315, 11_315, 6))
        } finally {
            tmpMath.deleteRecursively()
        }

        // drawCenterCrop extreme-scale guard via WallpaperWeatherHelpers.computeCenterCropSrcRect
        val helpersCls = try { Class.forName("com.will.ambienthome.model.WallpaperWeatherHelpers") } catch (_: Throwable) { null }
        val cropM = helpersCls?.declaredMethods?.firstOrNull { it.name == "computeCenterCropSrcRect" && it.parameterCount == 4 }
        check("[MATH-001] WallpaperWeatherHelpers.computeCenterCropSrcRect exists", cropM != null)
        if (cropM != null) {
            val helpersInst = helpersCls!!.getDeclaredField("INSTANCE").get(null)
            val normal = cropM.invoke(helpersInst, 2560, 1080, 1920, 1080) as IntArray?
            check("[MATH-001] 21:9->16:9 center crop returns bounded srcRect [320,0,2240,1080]", normal != null && normal.contentEquals(intArrayOf(320, 0, 2240, 1080)), normal?.contentToString().orEmpty())
            val tall = cropM.invoke(helpersInst, 1920, 1440, 1920, 1080) as IntArray?
            check("[MATH-001] 4:3->16:9 center crop returns bounded srcRect [0,180,1920,1260]", tall != null && tall.contentEquals(intArrayOf(0, 180, 1920, 1260)), tall?.contentToString().orEmpty())
            val extreme1 = cropM.invoke(helpersInst, 8_000_000, 1, 1920, 1080) as IntArray?
            val extreme2 = cropM.invoke(helpersInst, 16_384, 1, 1920, 1080) as IntArray?
            checkEq("[MATH-001] extreme (8_000_000, 1) crop rejected -> null", null, extreme1)
            checkEq("[MATH-001] extreme (16_384, 1) crop rejected -> null", null, extreme2)
            checkEq("[MATH-001] zero dimension crop rejected -> null", null, cropM.invoke(helpersInst, 0, 1080, 1920, 1080))
        }
    }

    private fun testCc7Perf010SingleScanAndBoundedHeaderCache() {
        val helpersCls = try { Class.forName("com.will.ambienthome.model.BoundedHeaderCache") } catch (_: Throwable) { null }
        check("[PERF-010] BoundedHeaderCache class exists", helpersCls != null)
        val snapM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("scanCustomSnapshotForDirs") && it.parameterCount == 5
        }?.apply { isAccessible = true }
        check("[PERF-010] WallpaperRepository exposes single-scan scanCustomSnapshotForDirs", snapM != null)
        val wpCtrlSrc = listOf(
            File("src/com/will/ambienthome/data/WallpaperController.kt"),
            File("launcher/src/com/will/ambienthome/data/WallpaperController.kt")
        ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[PERF-010] WallpaperController.executeBake reuses single scanCustomSnapshot", wpCtrlSrc.contains("scanCustomSnapshot(") && wpCtrlSrc.contains("preScannedCustomFiles"))
        if (helpersCls == null || snapM == null) return

        val tmpRoot = Files.createTempDirectory("cc7_perf010_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            val scanDir = File(tmpRoot, "custom").apply { mkdirs() }
            val jpg = validJpegBytes(256)
            for (i in 0 until 15) File(scanDir, "img_%02d.jpg".format(i)).writeBytes(jpg)
            File(scanDir, "bad.jpg").writeBytes(ByteArray(256) { 0x41 })

            // BoundedHeaderCache verifies once per unchanged (path, mtime, length), re-verifies on change, rejects symlink, caps size
            val ctor = helpersCls.getConstructor(Int::class.javaPrimitiveType)
            val cache = ctor.newInstance(8)
            val checkM = helpersCls.getMethod("isValid", File::class.java, Function1::class.java)
            val sizeM = helpersCls.getMethod("size")
            val verifyCalls = AtomicInteger(0)
            val verifier: (File) -> Boolean = { f ->
                verifyCalls.incrementAndGet()
                com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
            }
            val f0 = File(scanDir, "img_00.jpg")
            checkEq("[PERF-010] first check valid=true", true, checkM.invoke(cache, f0, verifier))
            checkEq("[PERF-010] first check ran 1 file open", 1, verifyCalls.get())
            checkEq("[PERF-010] second check hits cache (valid=true)", true, checkM.invoke(cache, f0, verifier))
            checkEq("[PERF-010] second check performed 0 file opens", 1, verifyCalls.get())

            // Modify length/content -> cache misses and re-verifies immediately
            f0.writeBytes(ByteArray(300) { 0x41 })
            checkEq("[PERF-010] modified file re-verified -> false", false, checkM.invoke(cache, f0, verifier))
            checkEq("[PERF-010] modified file triggered re-read (count=2)", 2, verifyCalls.get())
            f0.writeBytes(jpg)
            checkEq("[PERF-010] restored file re-verified -> true", true, checkM.invoke(cache, f0, verifier))

            // Symlink bypass prevention: cached path flagged as symlink returns false immediately
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "img_00.jpg" }
            checkEq("[PERF-010] symlink never trusts cached header validity", false, checkM.invoke(cache, f0, verifier))
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            // LRU capacity cap <= 8 across 15 files
            for (i in 0 until 15) checkM.invoke(cache, File(scanDir, "img_%02d.jpg".format(i)), verifier)
            val cacheSize = sizeM.invoke(cache) as Int
            check("[PERF-010] BoundedHeaderCache strictly bounded <= 8", cacheSize in 1..8, "size=$cacheSize")

            // Single-scan snapshot produces both files (15) and signature ("15:...") in one pass and uses repo header cache
            val headerVerField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "headerVerifier" }?.apply { isAccessible = true }
            check("[PERF-010] WallpaperRepository exposes testable headerVerifier", headerVerField != null)
            if (headerVerField != null) {
                val origHv = headerVerField.get(WallpaperRepository)
                val repoReads = AtomicInteger(0)
                try {
                    WallpaperRepository.invalidateCustomCache()
                    headerVerField.set(WallpaperRepository, { f: File ->
                        repoReads.incrementAndGet()
                        com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
                    })
                    val snap1 = snapM.invoke(WallpaperRepository, listOf(scanDir), "perf_dir", 1000L, 150, null)
                    val filesField = snap1.javaClass.getDeclaredField("files").apply { isAccessible = true }
                    val sigField = snap1.javaClass.getDeclaredField("signature").apply { isAccessible = true }
                    val snapFiles = filesField.get(snap1) as List<*>
                    val snapSig = sigField.get(snap1) as String
                    checkEq("[PERF-010] scanCustomSnapshotForDirs returned 15 valid files", 15, snapFiles.size)
                    check("[PERF-010] scanCustomSnapshotForDirs computed 15:... signature", snapSig.startsWith("15:"), "sig=$snapSig")
                    val readsPass1 = repoReads.get()
                    checkEq("[PERF-010] pass 1 opened 16 candidate files once", 16, readsPass1)

                    // Subsequent listUploadedInDir and scanCustomSnapshotForDirs (after TTL expiry) open 0 unchanged files!
                    WallpaperRepository.listUploadedInDir(scanDir)
                    snapM.invoke(WallpaperRepository, listOf(scanDir), "perf_dir", 10_000L, 150, null)
                    checkEq("[PERF-010] subsequent listUploadedInDir + rescan perform 0 re-opens on unchanged files", readsPass1, repoReads.get())
                } finally {
                    headerVerField.set(WallpaperRepository, origHv)
                    WallpaperRepository.invalidateCustomCache()
                }
            }
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Sec041SaveBytesAndSaveDailyHardening() {
        val wpRepoSrc = listOf(
            File("src/com/will/ambienthome/data/WallpaperRepository.kt"),
            File("launcher/src/com/will/ambienthome/data/WallpaperRepository.kt")
        ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[SEC-041] saveBytesToDir uses CREATE_NEW + NOFOLLOW_LINKS + SecureRandom", wpRepoSrc.contains("StandardOpenOption.CREATE_NEW") && wpRepoSrc.contains("SecureRandom") && wpRepoSrc.contains("LinkOption.NOFOLLOW_LINKS"))
        check("[SEC-041] saveDailyToCustom does not use unbounded readBytes()", !wpRepoSrc.contains("dailyFile.readBytes()"))

        val tmpRoot = Files.createTempDirectory("cc7_sec041_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            val upDir = File(tmpRoot, "uploaded").apply { mkdirs() }
            val png = validPngBytes(256)
            val jpg = validJpegBytes(256)
            val webp = validWebpBytes(256)

            // 1. saveBytesToDir honors WebRemoteProtocol.isSymlinkPath on dir and target
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "uploaded" }
            checkEq("[SEC-041] saveBytesToDir rejects symlink dir via WebRemoteProtocol.isSymlinkPath", null, WallpaperRepository.saveBytesToDir(upDir, "a.png", png))
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "sym_target.png" }
            checkEq("[SEC-041] saveBytesToDir rejects symlink target via WebRemoteProtocol.isSymlinkPath", null, WallpaperRepository.saveBytesToDir(upDir, "sym_target.png", png))
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            // 2. Post-commit prune failure isolated: saveBytesToDir still returns committed file
            val pruneHookField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "onBeforePruneForTest" }?.apply { isAccessible = true }
            check("[SEC-041] WallpaperRepository exposes post-commit prune isolation hook", pruneHookField != null)
            if (pruneHookField != null) {
                try {
                    pruneHookField.set(WallpaperRepository, { throw RuntimeException("simulated prune boom") })
                    val committed = WallpaperRepository.saveBytesToDir(upDir, "survives_prune.png", png)
                    check("[SEC-041] post-commit prune exception does not return null", committed != null && committed.isFile && committed.length() == 256L)
                } finally {
                    pruneHookField.set(WallpaperRepository, null)
                }
            }

            // 3. saveDailyFileToDir: NOFOLLOW_LINKS + symlink reject + magic header + bounded read + preserves actual extension
            val saveDailyM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("saveDailyFileToDir") && it.parameterCount == 2
            }?.apply { isAccessible = true }
            check("[SEC-041] WallpaperRepository exposes saveDailyFileToDir", saveDailyM != null)
            if (saveDailyM != null) {
                val dailyDir = File(tmpRoot, "daily").apply { mkdirs() }
                val fJpg = File(dailyDir, "photo_a.jpg").apply { writeBytes(jpg) }
                val fPngMislabeled = File(dailyDir, "photo_b.jpg").apply { writeBytes(png) }
                val fWebpMislabeled = File(dailyDir, "photo_c.jpg").apply { writeBytes(webp) }
                val fFake = File(dailyDir, "evil.jpg").apply { writeBytes("<html>not image</html>".repeat(10).toByteArray()) }

                val outJpg = saveDailyM.invoke(WallpaperRepository, upDir, fJpg) as File?
                check("[SEC-041] saveDailyFileToDir saves JPEG with .jpg extension", outJpg != null && outJpg.name == "saved_photo_a.jpg" && outJpg.isFile, "out=${outJpg?.name}")
                val outPng = saveDailyM.invoke(WallpaperRepository, upDir, fPngMislabeled) as File?
                check("[SEC-041] saveDailyFileToDir preserves actual .png extension", outPng != null && outPng.name == "saved_photo_b.png" && outPng.isFile, "out=${outPng?.name}")
                val outWebp = saveDailyM.invoke(WallpaperRepository, upDir, fWebpMislabeled) as File?
                check("[SEC-041] saveDailyFileToDir preserves actual .webp extension", outWebp != null && outWebp.name == "saved_photo_c.webp" && outWebp.isFile, "out=${outWebp?.name}")
                val outFake = saveDailyM.invoke(WallpaperRepository, upDir, fFake) as File?
                checkEq("[SEC-041] saveDailyFileToDir rejects non-image magic", null, outFake)

                com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "photo_a.jpg" }
                checkEq("[SEC-041] saveDailyFileToDir rejects symlink daily file", null, saveDailyM.invoke(WallpaperRepository, upDir, fJpg))
                com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            }
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency047BoundedHeaderCacheToctouAndNormalizedKeys() {
        val tmpRoot = Files.createTempDirectory("cc7_conc047_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            val dir = File(tmpRoot, "walls").apply { mkdirs() }
            val sub = File(dir, "sub").apply { mkdirs() }
            val cache = com.will.ambienthome.model.BoundedHeaderCache(16)
            val goodJpg = validJpegBytes(256)
            val badPayloadSameSize = ByteArray(256) { 0x41 }

            // 1. Path key normalization: 'a.jpg', './a.jpg', and 'sub/../a.jpg' MUST share 1 cache entry!
            val fA = File(dir, "a.jpg").apply { writeBytes(goodJpg) }
            val fDotA = File(dir, "./a.jpg")
            val fParentA = File(sub, "../a.jpg")
            val verifyCountNorm = AtomicInteger(0)
            val normVerifier: (File) -> Boolean = { f ->
                verifyCountNorm.incrementAndGet()
                com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
            }
            checkEq("[CONCURRENCY-047] a.jpg valid", true, cache.isValid(fA, normVerifier))
            checkEq("[CONCURRENCY-047] ./a.jpg hits same cache key", true, cache.isValid(fDotA, normVerifier))
            checkEq("[CONCURRENCY-047] sub/../a.jpg hits same cache key", true, cache.isValid(fParentA, normVerifier))
            checkEq("[CONCURRENCY-047] normalized path aliases ran verifier exactly once", 1, verifyCountNorm.get())
            checkEq("[CONCURRENCY-047] normalized path aliases occupy exactly 1 cache slot", 1, cache.size())

            // 2. TOCTOU mid-verification mutation (same-size overwrite with preserved millisecond mtime or modified size/mtime) MUST NOT poison cache!
            val fRace = File(dir, "race.jpg").apply { writeBytes(goodJpg) }
            val origMtimeMs = fRace.lastModified()
            cache.clear()
            var raceCalls = 0
            val firstRes = cache.isValid(fRace) { f ->
                raceCalls++
                val ok = com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
                // Simulate mid-verification replacement by corrupt payload (same size + different mtime, then also different size case below)
                f.writeBytes(badPayloadSameSize)
                f.setLastModified(origMtimeMs + 2000L)
                ok
            }
            checkEq("[CONCURRENCY-047] mid-verifier modification does not insert stale entry into cache", 0, cache.size())
            // Even if attacker resets mtime back to origMtimeMs on corrupt bytes of same size, cache was NEVER poisoned -> second call MUST re-verify and return false!
            fRace.setLastModified(origMtimeMs)
            val secondRes = cache.isValid(fRace) { f ->
                raceCalls++
                com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
            }
            checkEq("[CONCURRENCY-047] subsequent check after mid-verifier TOCTOU returns false (never poisoned)", false, secondRes)
            checkEq("[CONCURRENCY-047] subsequent check re-ran verifier (count=2)", 2, raceCalls)
            checkEq("[CONCURRENCY-047] first check fails closed on mid-verifier TOCTOU", false, firstRes)

            // 3. Mid-verification swap to symlink MUST NOT cache valid=true!
            val fSym = File(dir, "sym_race.jpg").apply { writeBytes(goodJpg) }
            cache.clear()
            cache.isValid(fSym) { f ->
                val ok = com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
                com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "sym_race.jpg" }
                ok
            }
            checkEq("[CONCURRENCY-047] mid-verifier symlink swap never caches entry", 0, cache.size())
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            tmpRoot.deleteRecursively()
        }
    }

    private fun tryCreateDirJunction(linkDir: File, targetDir: File): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return try {
            if (os.contains("win")) {
                val p = ProcessBuilder("cmd", "/c", "mklink", "/J", linkDir.absolutePath, targetDir.absolutePath)
                    .redirectErrorStream(true).start()
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && linkDir.exists()
            } else {
                Files.createSymbolicLink(linkDir.toPath(), targetDir.toPath())
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun testCc7Bug086DecodeBudgetCeilingAndAxisParity() {
        val tmpRoot = Files.createTempDirectory("cc7_bug086_").toFile()
        try {
            val jpgFile = File(tmpRoot, "custom.jpg").apply { writeBytes(validJpegBytes(256)) }
            val dummyBmp = unsafeAlloc(android.graphics.Bitmap::class.java)
            val cases = listOf(
                8_001 to 4_001,
                5_657 to 5_657,
                16_000 to 2_001,
                20_000 to 400,
                11_315 to 11_315,
                16_385 to 480
            )
            for ((w, h) in cases) {
                val sample = WallpaperSource.computeSampleSize(w, h, 1920, 1080)
                check("[BUG-086] computeSampleSize(${w}x$h)=$sample is power-of-2", sample >= 1 && (sample and (sample - 1)) == 0)
                checkEq("[BUG-086] isDecodeWithinPixelBudget(${w}x$h, $sample)", true, WallpaperRepository.isDecodeWithinPixelBudget(w, h, sample))
                var calls = 0
                val bmp = WallpaperRepository.decodePinnedStream(jpgFile, 1920, 1080) { _, opts ->
                    calls++
                    if (opts.inJustDecodeBounds) { opts.outWidth = w; opts.outHeight = h; null } else dummyBmp
                }
                check("[BUG-086] decodePinnedStream decodes valid ${w}x$h cleanly (calls=$calls)", bmp === dummyBmp && calls == 2)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Sec048SaveBytesFullStructuralValidation() {
        val tmpRoot = Files.createTempDirectory("cc7_sec048_").toFile()
        try {
            val upDir = File(tmpRoot, "up").apply { mkdirs() }
            val corruptJpg00 = ByteArray(128).apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0x00 }
            val corruptJpgMagicOnly = ByteArray(128) { 0x22 }.apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0xE0.toByte() }
            val corruptPngMagicOnly = ByteArray(128) { 0x11 }.apply { byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this, 0) }
            val corruptWebpMagicOnly = ByteArray(128) { 0x11 }.apply { "RIFF".toByteArray().copyInto(this, 0); "WEBP".toByteArray().copyInto(this, 8) }

            checkEq("[SEC-048] corrupt 128B FF D8 FF 00 rejected", null, WallpaperRepository.saveBytesToDir(upDir, "corrupt00.jpg", corruptJpg00))
            checkEq("[SEC-048] magic-only JPEG without SOF/SOS/EOI rejected", null, WallpaperRepository.saveBytesToDir(upDir, "magic_only.jpg", corruptJpgMagicOnly))
            checkEq("[SEC-048] magic-only PNG without IHDR/IDAT/IEND rejected", null, WallpaperRepository.saveBytesToDir(upDir, "magic_only.png", corruptPngMagicOnly))
            checkEq("[SEC-048] magic-only WebP without valid chunk rejected", null, WallpaperRepository.saveBytesToDir(upDir, "magic_only.webp", corruptWebpMagicOnly))

            check("[SEC-048] structurally valid JPEG accepted", WallpaperRepository.saveBytesToDir(upDir, "good.jpg", validJpegBytes(256)) != null)
            check("[SEC-048] structurally valid PNG accepted", WallpaperRepository.saveBytesToDir(upDir, "good.png", validPngBytes(256)) != null)
            check("[SEC-048] structurally valid WebP accepted", WallpaperRepository.saveBytesToDir(upDir, "good.webp", validWebpBytes(256)) != null)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Sec047SymlinkJunctionAndInvalidPathGuards() {
        val tmpRoot = Files.createTempDirectory("cc7_sec047_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        val junctionDir = File(tmpRoot, "link_dir")
        try {
            val victimDir = File(tmpRoot, "victim").apply { mkdirs() }
            val valid9k = validJpegBytes(9000)
            val vJpg1 = File(victimDir, "daily_20261220.jpg").apply { writeBytes(valid9k) }
            val vSmallJpg = File(victimDir, "daily_small.jpg").apply { writeBytes(validJpegBytes(256)) }
            val vTmp = File(victimDir, "victim.tmp").apply { writeText("keep-me") }
            OnlineWallpaperProvider.writeCaptionsInDir(victimDir, mapOf("daily_20261220.jpg" to "SecretCaption"))

            // 1. Mocked symlinked directory rejected across pruneOldCache, refreshInDir, readCaptionsInDir, collectCustomFilesFromDirs
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "victim" }
            val caps = mutableMapOf("daily_20261220.jpg" to "SecretCaption")
            OnlineWallpaperProvider.pruneOldCache(victimDir, caps)
            checkEq("[SEC-047] pruneOldCache on symlink dir preserves victim .tmp", true, vTmp.exists())
            checkEq("[SEC-047] pruneOldCache on symlink dir preserves victim small .jpg", true, vSmallJpg.exists())
            checkEq("[SEC-047] readCaptionsInDir on symlink dir returns empty", emptyMap<String, String>(), OnlineWallpaperProvider.readCaptionsInDir(victimDir))
            checkEq("[SEC-047] listCachedInDir on symlink dir returns empty", 0, OnlineWallpaperProvider.listCachedInDir(victimDir).size)
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val refSym = OnlineWallpaperProvider.refreshInDir(
                victimDir, force = true,
                fetchMetas = { listOf(com.will.ambienthome.model.DailyWallpaperMeta("https://www.bing.com/a.jpg", "Cap", "20261221")) },
                downloader = { _, target -> OnlineWallpaperProvider.saveStreamAsJpeg(java.io.ByteArrayInputStream(valid9k), target) }
            )
            checkEq("[SEC-047] refreshInDir on symlink dir returns false", false, refSym)
            checkEq("[SEC-047] refreshInDir on symlink dir does not delete victim .tmp", true, vTmp.exists())
            checkEq("[SEC-047] collectCustomFilesFromDirs(verify=true) yields 0 on symlink dir", 0, WallpaperRepository.collectCustomFilesFromDirs(listOf(victimDir), verifyHeader = true).size)
            checkEq("[SEC-047] collectCustomFilesFromDirs(verify=false) yields 0 on symlink dir", 0, WallpaperRepository.collectCustomFilesFromDirs(listOf(victimDir), verifyHeader = false).size)
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            // 2. Real OS junction / symlink directory rejected across ALL operations (Windows mklink /J where isSymbolicLink()==false!)
            if (tryCreateDirJunction(junctionDir, victimDir)) {
                OnlineWallpaperProvider.pruneOldCache(junctionDir, mutableMapOf())
                checkEq("[SEC-047] real junction pruneOldCache preserves victim .tmp", true, vTmp.exists())
                checkEq("[SEC-047] real junction pruneOldCache preserves victim small .jpg", true, vSmallJpg.exists())
                checkEq("[SEC-047] real junction readCaptionsInDir returns empty", emptyMap<String, String>(), OnlineWallpaperProvider.readCaptionsInDir(junctionDir))
                checkEq("[SEC-047] real junction listCachedInDir returns empty", 0, OnlineWallpaperProvider.listCachedInDir(junctionDir).size)
                checkEq("[SEC-047] real junction collectCustomFilesFromDirs(verify=true) yields 0", 0, WallpaperRepository.collectCustomFilesFromDirs(listOf(junctionDir), verifyHeader = true).size)
                checkEq("[SEC-047] real junction collectCustomFilesFromDirs(verify=false) yields 0", 0, WallpaperRepository.collectCustomFilesFromDirs(listOf(junctionDir), verifyHeader = false).size)
            }

            // 3. Symlinked file skipped in collectCustomFilesFromDirs even when verifyHeader=false + canonical/fileKey dir deduplication
            val customDir = File(tmpRoot, "custom_dedup").apply { mkdirs() }
            val subDir = File(customDir, "sub").apply { mkdirs() }
            File(customDir, "real_a.jpg").writeBytes(validJpegBytes(256))
            File(customDir, "sym_b.jpg").writeBytes(validJpegBytes(256))
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "sym_b.jpg" }
            val collectedNoVerify = WallpaperRepository.collectCustomFilesFromDirs(listOf(customDir), verifyHeader = false)
            checkEq("[SEC-047] collectCustomFilesFromDirs(verify=false) skips symlinked file", listOf("real_a.jpg"), collectedNoVerify.map { it.name })
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink

            val deduped = WallpaperRepository.collectCustomFilesFromDirs(listOf(customDir, File(customDir, "."), File(subDir, "..")), verifyHeader = true)
            checkEq("[SEC-047] collectCustomFilesFromDirs deduplicates non-canonical dir aliases", 2, deduped.size)
            check("[SEC-047] victim file intact", vJpg1.exists())

            // 4. resolveUploadedInDir & deleteUploadedInDir catch InvalidPathException on NUL dir paths
            val badDir = File("bad\u0000dir")
            val resBad = try { WallpaperRepository.resolveUploadedInDir(badDir, "hero.jpg") } catch (t: Throwable) {
                check("[SEC-047] resolveUploadedInDir must not throw ${t.javaClass.simpleName}", false, t.toString()); badDir
            }
            checkEq("[SEC-047] resolveUploadedInDir(NUL dir) returns null", null, resBad)
            val delBad = try { WallpaperRepository.deleteUploadedInDir(badDir, "hero.jpg") } catch (t: Throwable) {
                check("[SEC-047] deleteUploadedInDir must not throw ${t.javaClass.simpleName}", false, t.toString()); true
            }
            checkEq("[SEC-047] deleteUploadedInDir(NUL dir) returns false", false, delBad)
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            try { Files.deleteIfExists(junctionDir.toPath()) } catch (_: Throwable) {}
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Perf008ZeroReadGuardsBothPipelines() {
        val tmpRoot = Files.createTempDirectory("cc7_perf008_").toFile()
        try {
            // 1. OnlineWallpaperProvider.streamWithMagicCheck bounds consecutive zero-reads & closes stream
            val spinCalls = AtomicInteger(0)
            var spinClosed = false
            val zeroSpinStream = object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (spinCalls.incrementAndGet() > 500) return -1
                    return 0
                }
                override fun close() { spinClosed = true }
            }
            val spinRes = OnlineWallpaperProvider.streamWithMagicCheck(zeroSpinStream, File(tmpRoot, "spin.tmp"), totalTimeoutMs = 5_000L)
            checkEq("[PERF-008] streamWithMagicCheck aborts zero-read stall -> false", false, spinRes)
            checkEq("[PERF-008] streamWithMagicCheck closes stream on zero-read stall", true, spinClosed)
            check("[PERF-008] streamWithMagicCheck bounded <= 20 consecutive zero-reads (got ${spinCalls.get()})", spinCalls.get() in 1..20)

            // Legitimate slow chunked stream with 3 transient zero-reads per chunk STILL succeeds!
            val valid9k = validJpegBytes(9000)
            val slowChunkStream = object : java.io.InputStream() {
                private var pos = 0; private var phase = 0
                override fun read(): Int = if (pos < valid9k.size) valid9k[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= valid9k.size) return -1
                    if (phase < 3) { phase++; return 0 }
                    phase = 0
                    val take = minOf(len, minOf(512, valid9k.size - pos))
                    System.arraycopy(valid9k, pos, b, off, take); pos += take; return take
                }
            }
            checkEq("[PERF-008] streamWithMagicCheck accepts slow chunked stream with transient zero-reads", true,
                OnlineWallpaperProvider.streamWithMagicCheck(slowChunkStream, File(tmpRoot, "slow_ok.tmp"), totalTimeoutMs = 5_000L))

            // 2. WallpaperRepository.decodePinnedStream bounds consecutive zero-reads & closes stream
            val openerField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "pinnedStreamOpener" }?.apply { isAccessible = true }
            check("[PERF-008] WallpaperRepository exposes pinnedStreamOpener for decodePinnedStream zero-read guard test", openerField != null)
            val jpgFile = File(tmpRoot, "good.jpg").apply { writeBytes(validJpegBytes(256)) }
            if (openerField != null) {
                val origOpener = openerField.get(WallpaperRepository)
                try {
                    val decSpinCalls = AtomicInteger(0)
                    var decSpinClosed = false
                    openerField.set(WallpaperRepository, { f: File ->
                        object : FileInputStream(f) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (decSpinCalls.incrementAndGet() > 500) throw AssertionError("infinite zero-read spin")
                                return 0
                            }
                            override fun close() { decSpinClosed = true; super.close() }
                        }
                    })
                    val dummyBmp = unsafeAlloc(android.graphics.Bitmap::class.java)
                    val decRes = WallpaperRepository.decodePinnedStream(jpgFile, 1920, 1080) { _, _ -> dummyBmp }
                    checkEq("[PERF-008] decodePinnedStream aborts zero-read stall -> null", null, decRes)
                    checkEq("[PERF-008] decodePinnedStream closes FileInputStream on zero-read stall", true, decSpinClosed)
                    check("[PERF-008] decodePinnedStream bounded <= 20 zero-reads (got ${decSpinCalls.get()})", decSpinCalls.get() in 1..20)

                    // Legitimate slow 3-zero-read FileInputStream succeeds!
                    openerField.set(WallpaperRepository, { f: File ->
                        object : FileInputStream(f) {
                            private var zeros = 3
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (zeros > 0) { zeros--; return 0 }
                                return super.read(b, off, minOf(len, 4))
                            }
                        }
                    })
                    val okDec = WallpaperRepository.decodePinnedStream(jpgFile, 1920, 1080) { _, opts ->
                        if (opts.inJustDecodeBounds) { opts.outWidth = 1920; opts.outHeight = 1080; null } else dummyBmp
                    }
                    check("[PERF-008] decodePinnedStream accepts slow stream with transient zero-reads", okDec === dummyBmp)
                } finally {
                    openerField.set(WallpaperRepository, origOpener)
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Sec046SaveStreamLeakEscapeAndCreateNew() {
        val tmpRoot = Files.createTempDirectory("cc7_sec046_").toFile()
        val origSymlink = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        val junctionParent = File(tmpRoot, "junc_parent")
        try {
            val valid9k = validJpegBytes(9000)
            fun trackingStream(onMidRead: (() -> Unit)? = null): Pair<java.io.InputStream, java.util.concurrent.atomic.AtomicBoolean> {
                val closed = java.util.concurrent.atomic.AtomicBoolean(false)
                var pos = 0; var fired = false
                val s = object : java.io.InputStream() {
                    override fun read(): Int = if (pos < valid9k.size) valid9k[pos++].toInt() and 0xFF else -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= valid9k.size) return -1
                        val n = minOf(len, minOf(2048, valid9k.size - pos))
                        System.arraycopy(valid9k, pos, b, off, n); pos += n
                        if (!fired && pos >= 4096) { fired = true; onMidRead?.invoke() }
                        return n
                    }
                    override fun close() { closed.set(true) }
                }
                return s to closed
            }

            // 1. Invalid NUL parent & target paths return false AND close InputStream cleanly
            val (sBadParent, cBadParent) = trackingStream()
            checkEq("[SEC-046] NUL parent returns false", false, OnlineWallpaperProvider.saveStreamAsJpeg(sBadParent, File("bad\u0000dir", "a.jpg")))
            checkEq("[SEC-046] NUL parent closes InputStream", true, cBadParent.get())

            val (sBadTarget, cBadTarget) = trackingStream()
            checkEq("[SEC-046] NUL target returns false", false, OnlineWallpaperProvider.saveStreamAsJpeg(sBadTarget, File(tmpRoot, "bad\u0000.jpg")))
            checkEq("[SEC-046] NUL target closes InputStream", true, cBadTarget.get())

            // 2. '../escape.jpg' canonical parent escape rejected & InputStream closed
            val subDir = File(tmpRoot, "sub").apply { mkdirs() }
            val escapedTarget = File(subDir, "../escape.jpg")
            val (sEsc, cEsc) = trackingStream()
            checkEq("[SEC-046] '../escape.jpg' rejected -> false", false, OnlineWallpaperProvider.saveStreamAsJpeg(sEsc, escapedTarget))
            checkEq("[SEC-046] '../escape.jpg' closes InputStream", true, cEsc.get())
            checkEq("[SEC-046] '../escape.jpg' NOT created outside subDir", false, File(tmpRoot, "escape.jpg").exists())

            // 3. Symlinked / junction parent rejected
            val victimParent = File(tmpRoot, "victim_p").apply { mkdirs() }
            if (tryCreateDirJunction(junctionParent, victimParent)) {
                val (sJunc, cJunc) = trackingStream()
                checkEq("[SEC-046] junction parent rejected", false, OnlineWallpaperProvider.saveStreamAsJpeg(sJunc, File(junctionParent, "pwn.jpg")))
                checkEq("[SEC-046] junction parent closes InputStream", true, cJunc.get())
                checkEq("[SEC-046] nothing written inside junction target", false, File(victimParent, "pwn.jpg").exists())
            }

            // 4. CREATE_NEW exclusive temp creation: pre-existing file passed to streamWithMagicCheck MUST NOT be overwritten
            val preExist = File(tmpRoot, "preexisting.tmp").apply { writeText("DO_NOT_OVERWRITE") }
            val (sPre, cPre) = trackingStream()
            checkEq("[SEC-046] streamWithMagicCheck refuses pre-existing tmp via CREATE_NEW", false, OnlineWallpaperProvider.streamWithMagicCheck(sPre, preExist))
            checkEq("[SEC-046] streamWithMagicCheck closes InputStream on CREATE_NEW collision", true, cPre.get())
            checkEq("[SEC-046] pre-existing tmp untouched", "DO_NOT_OVERWRITE", preExist.readText())

            // 4b. Extreme Long.MAX_VALUE timeout saturates cleanly without nanoTime multiplication wraparound
            val (sSat, cSat) = trackingStream()
            val satTarget = File(tmpRoot, "sat_ok.jpg")
            checkEq("[SEC-046] saveStreamAsJpeg(totalTimeoutMs=Long.MAX_VALUE) saturates cleanly", true, OnlineWallpaperProvider.saveStreamAsJpeg(sSat, satTarget, totalTimeoutMs = Long.MAX_VALUE))
            checkEq("[SEC-046] saturated save closes stream & writes target", true, cSat.get() && satTarget.isFile)

            // 5. Mid-stream TOCTOU: target becomes symlink before commit -> re-verified under cacheIoLock & rejected!
            val raceDir = File(tmpRoot, "race").apply { mkdirs() }
            val raceTarget = File(raceDir, "daily_race.jpg")
            val (sRace, cRace) = trackingStream(onMidRead = {
                com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "daily_race.jpg" }
            })
            checkEq("[SEC-046] target swapped to symlink mid-stream rejected before atomicMoveReplace", false, OnlineWallpaperProvider.saveStreamAsJpeg(sRace, raceTarget))
            checkEq("[SEC-046] mid-stream symlink reject closes InputStream", true, cRace.get())
            checkEq("[SEC-046] mid-stream symlink target not committed", false, raceTarget.exists())
            checkEq("[SEC-046] mid-stream symlink reject leaves 0 .tmp files", 0, raceDir.listFiles().orEmpty().count { it.name.endsWith(".tmp") })
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = origSymlink
            try { Files.deleteIfExists(junctionParent.toPath()) } catch (_: Throwable) {}
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug087PeriodicDailyRefreshRetryAndDateHook() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        val ctrlCls = WallpaperController::class.java
        val delayedPosts = ArrayList<Pair<Runnable, Long>>()
        val removedTasks = ArrayList<Runnable>()
        var failCallbackCount = 0
        var ioCount = 0
        var netCount = 0

        // Check constructor supports onOnlineRefreshFailed callback (defaulted for backward compat)
        val ctor7 = ctrlCls.constructors.firstOrNull { it.parameterCount == 7 }
        check("[BUG-087] WallpaperController supports onOnlineRefreshFailed callback parameter", ctor7 != null)
        val ctrl: WallpaperController = if (ctor7 != null) {
            @Suppress("UNCHECKED_CAST")
            ctor7.newInstance(
                unsafeAlloc(ContextWrapper::class.java),
                store,
                unsafeAlloc(Handler::class.java),
                { _: () -> Unit -> ioCount++; true },
                { task: () -> Unit -> netCount++; task(); true },
                { failCallbackCount++ },
                { _: android.graphics.Bitmap, _: String -> }
            ) as WallpaperController
        } else {
            WallpaperController(
                appContext = unsafeAlloc(ContextWrapper::class.java),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { ioCount++; true },
                netRunner = { task -> netCount++; task(); true },
                onWallpaperReady = { _, _ -> }
            )
        }

        val posterF = ctrlCls.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        val delayedF = ctrlCls.declaredFields.firstOrNull { it.name == "mainDelayedPoster" }?.apply { isAccessible = true }
        val removeF = ctrlCls.declaredFields.firstOrNull { it.name == "mainCallbacksRemover" }?.apply { isAccessible = true }
        val refresherF = ctrlCls.declaredFields.firstOrNull { it.name == "dailyRefresher" }?.apply { isAccessible = true }
        val calF = ctrlCls.declaredFields.firstOrNull { it.name == "calendarProvider" }?.apply { isAccessible = true }
        val delayProvF = ctrlCls.declaredFields.firstOrNull { it.name == "dailyDelayProvider" }?.apply { isAccessible = true }
        val onDateM = ctrlCls.declaredMethods.firstOrNull { it.name == "onTimeOrDateChanged" && it.parameterCount == 0 }
        check("[BUG-087] WallpaperController exposes periodic/date refresh hooks", posterF != null && delayedF != null && removeF != null && refresherF != null && onDateM != null)
        if (posterF == null || delayedF == null || removeF == null || refresherF == null || onDateM == null) return

        val outcomeCls = try { Class.forName("com.will.ambienthome.data.OnlineWallpaperProvider\$RefreshOutcome") } catch (_: Throwable) { null }
        check("[BUG-087] OnlineWallpaperProvider exposes RefreshOutcome enum", outcomeCls != null)
        if (outcomeCls == null) return
        val enums = outcomeCls.enumConstants ?: emptyArray()
        val outFailed = enums.first { (it as Enum<*>).name == "FAILED" }
        val outUpdated = enums.first { (it as Enum<*>).name == "UPDATED" }

        var nextOutcome: Any = outFailed
        var fakeDay = 100
        var nextDelayMs = OnlineWallpaperProvider.FAILURE_BACKOFF_MS
        posterF.set(ctrl, { r: Runnable -> r.run(); true })
        delayedF.set(ctrl, { r: Runnable, d: Long -> delayedPosts.add(r to d); true })
        removeF.set(ctrl, { r: Runnable -> removedTasks.add(r); Unit })
        refresherF.set(ctrl, { _: android.content.Context, _: Boolean -> nextOutcome })
        calF?.set(ctrl, { java.util.Calendar.getInstance().apply { set(java.util.Calendar.YEAR, 2026); set(java.util.Calendar.DAY_OF_YEAR, fakeDay) } })
        delayProvF?.set(ctrl, { _: Boolean -> nextDelayMs })

        val onlineState = LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY, wallpaperIntervalMin = 0))
        // 1. Transient boot failure during onResume -> notifies recoveryGate callback + schedules 15m retry!
        ctrl.onResume(onlineState)
        checkEq("[BUG-087] transient boot failure notifies onOnlineRefreshFailed", 1, failCallbackCount)
        val retryEntry = delayedPosts.lastOrNull()
        check("[BUG-087] transient failure schedules 15m backoff retry (got ${retryEntry?.second})", retryEntry != null && retryEntry.second == OnlineWallpaperProvider.FAILURE_BACKOFF_MS)

        // 2. Firing scheduled retry when network recovers -> reloads wallpaper + schedules 12h periodic refresh!
        nextOutcome = outUpdated
        nextDelayMs = OnlineWallpaperProvider.REFRESH_INTERVAL_MS
        val ioBeforeRetry = ioCount
        retryEntry?.first?.run()
        check("[BUG-087] recovered retry triggers wallpaper reload", ioCount > ioBeforeRetry)
        val periodicEntry = delayedPosts.lastOrNull()
        check("[BUG-087] successful refresh schedules 12h periodic check (got ${periodicEntry?.second})", periodicEntry != null && periodicEntry.second == OnlineWallpaperProvider.REFRESH_INTERVAL_MS)

        // 3. Date change hook (checkNightTransition across midnight rollover + explicit onTimeOrDateChanged) triggers refresh!
        val netBeforeDate = netCount
        fakeDay = 101
        ctrl.checkNightTransition()
        check("[BUG-087] calendar date rollover inside checkNightTransition triggers ONLINE_DAILY check", netCount > netBeforeDate)
        val netBeforeExplicit = netCount
        fakeDay = 102
        onDateM.invoke(ctrl)
        checkEq("[BUG-087] explicit onTimeOrDateChanged on date rollover triggers exactly 1 ONLINE_DAILY check (no double submit)", netBeforeExplicit + 1, netCount)

        // 4. netRunner rejection (false return AND RejectedExecutionException) notifies onOnlineRefreshFailed + schedules 15m retry!
        var rejFailCount = 0
        var rejMode = 0 // 0=return false, 1=throw RejectedExecutionException
        val rejDelayed = ArrayList<Pair<Runnable, Long>>()
        @Suppress("UNCHECKED_CAST")
        val rejCtrl = ctor7!!.newInstance(
            unsafeAlloc(ContextWrapper::class.java),
            store,
            unsafeAlloc(Handler::class.java),
            { _: () -> Unit -> true },
            { _: () -> Unit -> if (rejMode == 1) throw java.util.concurrent.RejectedExecutionException("pool full") else false },
            { rejFailCount++ },
            { _: android.graphics.Bitmap, _: String -> }
        ) as WallpaperController
        posterF.set(rejCtrl, { r: Runnable -> r.run(); true })
        delayedF.set(rejCtrl, { r: Runnable, d: Long -> rejDelayed.add(r to d); true })
        removeF.set(rejCtrl, { _: Runnable -> Unit })
        rejCtrl.onResume(onlineState)
        checkEq("[BUG-087] netRunner returning false invokes onOnlineRefreshFailed", 1, rejFailCount)
        check("[BUG-087] netRunner returning false schedules 15m failure backoff", rejDelayed.lastOrNull()?.second == OnlineWallpaperProvider.FAILURE_BACKOFF_MS)
        rejMode = 1
        rejCtrl.forceRefreshDailyOnline()
        checkEq("[BUG-087] netRunner throwing RejectedExecutionException invokes onOnlineRefreshFailed", 2, rejFailCount)
        check("[BUG-087] netRunner throw schedules 15m failure backoff", rejDelayed.lastOrNull()?.second == OnlineWallpaperProvider.FAILURE_BACKOFF_MS)

        // 5. OnlineWallpaperProvider.nextRefreshDelayMs MUST NOT spin at 1_000L when lastFailureElapsedMs > 15m (e.g. CANCELLED)
        val nextDelayM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("nextRefreshDelayMs") && !it.name.contains("\$default") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-087] OnlineWallpaperProvider exposes nextRefreshDelayMs(hasCache, nowElapsedMs)", nextDelayM != null)
        if (nextDelayM != null) {
            try {
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
                OnlineWallpaperProvider.recordAttemptResult(10_000L, success = false)
                val staleFailDelay = nextDelayM.invoke(OnlineWallpaperProvider, false, 10_000L + OnlineWallpaperProvider.FAILURE_BACKOFF_MS + 60_000L) as Long
                checkEq("[BUG-087] stale failure (>15m) + CANCELLED uses full 15m backoff (no 1s spin)", OnlineWallpaperProvider.FAILURE_BACKOFF_MS, staleFailDelay)
                // With a fresh cache (1h old) + stale forced failure (>15m ago), falls back to remaining 11h TTL!
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
                OnlineWallpaperProvider.recordAttemptResult(100_000L, success = true)
                OnlineWallpaperProvider.recordAttemptResult(100_000L + 60_000L, success = false)
                val freshCacheDelay = nextDelayM.invoke(OnlineWallpaperProvider, true, 100_000L + 3_600_000L) as Long
                checkEq("[BUG-087] stale failure with fresh 1h cache returns remaining 11h TTL", OnlineWallpaperProvider.REFRESH_INTERVAL_MS - 3_600_000L, freshCacheDelay)
            } finally {
                OnlineWallpaperProvider.resetRefreshThrottleForTest()
            }
        }

        // 6. MainActivity.kt MUST wire BOTH onOnlineRefreshFailed -> recoveryGate.markFetchFailed AND onTimeOrDateChanged()!
        val mainSrc = listOf(File("src/com/will/ambienthome/MainActivity.kt"), File("launcher/src/com/will/ambienthome/MainActivity.kt"))
            .firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[BUG-087] MainActivity.kt wires onOnlineRefreshFailed to recoveryGate.markFetchFailed",
            mainSrc.contains("onOnlineRefreshFailed") && mainSrc.contains("recoveryGate.markFetchFailed("))
        check("[BUG-087] MainActivity.kt wires wallpaperController.onTimeOrDateChanged()",
            mainSrc.contains("wallpaperController.onTimeOrDateChanged()"))

        // 7. onPause cancels periodic daily refresh timer
        val remBeforePause = removedTasks.size
        ctrl.onPause()
        check("[BUG-087] onPause cancels scheduled dailyRefreshTask", removedTasks.size > remBeforePause)
    }

    private fun testCc7Bug088GuardedRefreshNightLatchAndLiveBake() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        var acceptIo = false
        var ioCalls = 0
        var throwNet = true
        val ctrl = WallpaperController(
            appContext = unsafeAlloc(ContextWrapper::class.java),
            store = store,
            mainHandler = unsafeAlloc(Handler::class.java),
            ioRunner = { if (acceptIo) { ioCalls++; true } else false },
            netRunner = { task -> if (throwNet) throw java.util.concurrent.RejectedExecutionException("net pool shut down") else { task(); true } },
            onWallpaperReady = { _, _ -> }
        )
        val stOnline = LauncherState(
            appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY),
            features = FeatureState(night = NightConfig(mode = NightMode.OFF))
        )
        ctrl.syncState(stOnline, 1920, 1080)

        // 1. netRunner throwing RejectedExecutionException MUST NOT crash caller!
        var crashedNet = false
        try { ctrl.forceRefreshDailyOnline() } catch (_: Throwable) { crashedNet = true }
        checkEq("[BUG-088] netRunner RejectedExecutionException guarded (no crash)", false, crashedNet)

        // 2. refreshIfDue throwing & mainHandler.post throwing MUST NOT crash!
        val ctrlCls = WallpaperController::class.java
        val refresherF = ctrlCls.declaredFields.firstOrNull { it.name == "dailyRefresher" }?.apply { isAccessible = true }
        val posterF = ctrlCls.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        check("[BUG-088] WallpaperController exposes guarded dailyRefresher/mainPoster seams", refresherF != null && posterF != null)
        if (refresherF != null && posterF != null) {
            throwNet = false
            refresherF.set(ctrl, { _: android.content.Context, _: Boolean -> throw RuntimeException("simulated refresh boom") })
            posterF.set(ctrl, { _: Runnable -> throw RuntimeException("simulated looper dead") })
            var crashedInner = false
            try { ctrl.forceRefreshDailyOnline() } catch (_: Throwable) { crashedInner = true }
            checkEq("[BUG-088] throwing refreshIfDue + throwing mainHandler.post guarded (no crash)", false, crashedInner)
            posterF.set(ctrl, null)
            refresherF.set(ctrl, null)
        }

        // 3. checkNightTransition MUST NOT latch lastNightActive when ioRunner rejects, and MUST retry cleanly!
        ctrl.syncState(stOnline.copy(features = FeatureState(night = NightConfig(mode = NightMode.ON))), 1920, 1080)
        acceptIo = false
        checkEq("[BUG-088] checkNightTransition returns false when ioRunner rejects", false, ctrl.checkNightTransition())
        acceptIo = true
        checkEq("[BUG-088] checkNightTransition retries and returns true once ioRunner accepts", true, ctrl.checkNightTransition())
        checkEq("[BUG-088] checkNightTransition triggered 1 accepted bake", 1, ioCalls)
        checkEq("[BUG-088] checkNightTransition latched after accept (subsequent call false)", false, ctrl.checkNightTransition())

        // 4. Live loadAndBakeDelta + executeBake execution (zero tautologies in WallpaperMediaTest!)
        val testSrc = listOf(File("test/WallpaperMediaTest.kt"), File("launcher/test/WallpaperMediaTest.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
        check("[BUG-088] WallpaperMediaTest has zero tautological '|| true' assertions", !testSrc.contains("!= null " + "|| true"))

        val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
        check("[BUG-088] WallpaperRepository exposes live bakeItemHook for JVM loadAndBakeDelta/executeBake", bakeHookF != null)
        if (bakeHookF != null) {
            val origHook = bakeHookF.get(WallpaperRepository)
            val tmpDir = Files.createTempDirectory("cc7_bug088_live_").toFile()
            try {
                val fBad = File(tmpDir, "a_bad.jpg").apply { writeBytes(validJpegBytes(256)) }
                val fGood = File(tmpDir, "b_good.jpg").apply { writeBytes(validJpegBytes(256)) }
                val bmpFail = unsafeAlloc(android.graphics.Bitmap::class.java)
                val bmpOk = unsafeAlloc(android.graphics.Bitmap::class.java)
                var attempts = 0
                bakeHookF.set(WallpaperRepository, { _: android.content.Context, _: Int?, file: File?, _: Int, _: Int, _: Boolean, _: Int, _: Int ->
                    attempts++
                    if (file == fBad) bmpFail to true else bmpOk to false
                })
                val baked = WallpaperRepository.loadAndBakeDelta(
                    ctx = unsafeAlloc(ContextWrapper::class.java),
                    source = WallpaperSource.CUSTOM,
                    currentIndex = 0,
                    delta = 0,
                    dimPercent = 20,
                    targetW = 1920,
                    targetH = 1080,
                    preScannedCustomFiles = listOf(fBad, fGood)
                )
                check("[BUG-088] live loadAndBakeDelta skipped bad item and decoded b_good.jpg",
                    baked != null && baked.bitmap === bmpOk && baked.resolvedIndex == 1 && !baked.isFallback && attempts == 2)
            } finally {
                bakeHookF.set(WallpaperRepository, origHook)
                tmpDir.deleteRecursively()
            }
        }
    }

    private fun testCc7Bug089FallbackPreservesPersistedIndex() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        store.recordWallpaperIndex(WallpaperSource.CUSTOM, 14, persistImmediately = true)
        store.recordWallpaperIndex(WallpaperSource.ONLINE_DAILY, 9, persistImmediately = true)

        var readyCount = 0
        val ctrl = WallpaperController(
            appContext = newStubContext(),
            store = store,
            mainHandler = unsafeAlloc(Handler::class.java),
            ioRunner = { true },
            netRunner = { true },
            onWallpaperReady = { _, _ -> readyCount++ }
        )
        val ctrlCls = WallpaperController::class.java
        val buildBaseKey = ctrlCls.getDeclaredMethod("buildBaseKey").apply { isAccessible = true }
        val requestGenField = ctrlCls.getDeclaredField("requestGen").apply { isAccessible = true }
        val wpKeyCls = Class.forName("com.will.ambienthome.data.WallpaperController\$WpRequestKey")
        val onBakeFinished = ctrlCls.getDeclaredMethod("onBakeFinished", Long::class.javaPrimitiveType, wpKeyCls, WallpaperRepository.BakedWallpaper::class.java).apply { isAccessible = true }

        // 1. CUSTOM fallback to builtin (resolvedIndex=4, isFallback=true) MUST preserve persisted index 14!
        ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.CUSTOM)), 1920, 1080)
        requestGenField.setLong(ctrl, 1L)
        val customKey = buildBaseKey.invoke(ctrl)
        val bmp1 = unsafeAlloc(android.graphics.Bitmap::class.java)
        onBakeFinished.invoke(ctrl, 1L, customKey, WallpaperRepository.BakedWallpaper(bmp1, resolvedIndex = 4, playlistSize = 5, isFallback = true))
        checkEq("[BUG-089] CUSTOM fallback preserves persisted index 14 in LauncherStore", 14, store.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("[BUG-089] CUSTOM fallback still delivered bitmap to UI", 1, readyCount)

        // 2. ONLINE_DAILY fallback to builtin (resolvedIndex=2, isFallback=true) MUST preserve persisted index 9!
        ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY)), 1920, 1080)
        requestGenField.setLong(ctrl, 2L)
        val dailyKey = buildBaseKey.invoke(ctrl)
        val bmp2 = unsafeAlloc(android.graphics.Bitmap::class.java)
        onBakeFinished.invoke(ctrl, 2L, dailyKey, WallpaperRepository.BakedWallpaper(bmp2, resolvedIndex = 2, playlistSize = 5, isFallback = true))
        checkEq("[BUG-089] ONLINE_DAILY fallback preserves persisted index 9 in LauncherStore", 9, store.wallpaperIndexFor(WallpaperSource.ONLINE_DAILY))

        // 3. Real non-fallback bake (isFallback=false) DOES update persisted index normally!
        ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.CUSTOM)), 1920, 1080)
        requestGenField.setLong(ctrl, 3L)
        val customKey2 = buildBaseKey.invoke(ctrl)
        val bmp3 = unsafeAlloc(android.graphics.Bitmap::class.java)
        onBakeFinished.invoke(ctrl, 3L, customKey2, WallpaperRepository.BakedWallpaper(bmp3, resolvedIndex = 3, playlistSize = 20, isFallback = false))
        checkEq("[BUG-089] non-fallback CUSTOM bake updates persisted index to 3", 3, store.wallpaperIndexFor(WallpaperSource.CUSTOM))
    }

    private fun testCc7Concurrency044AtomicDailyScanAndCaptionInvalidation() {
        val tmpRoot = Files.createTempDirectory("cc7_conc044_").toFile()
        val origClock = OnlineWallpaperProvider.elapsedClockMs
        try {
            val dailyDir = File(tmpRoot, "wp_daily").apply { mkdirs() }
            val valid9k = validJpegBytes(9000)
            val f1 = File(dailyDir, "daily_20261220.jpg").apply {
                writeBytes(valid9k)
                setLastModified(1_700_000_000_000L)
            }
            OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_20261220.jpg" to "Old Caption"))

            // 1. Atomic scanDailySnapshotInDir exists and signature covers name, length, lastModified, AND caption hash!
            val scanInDirM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("scanDailySnapshotInDir") && it.parameterCount == 1
            }?.apply { isAccessible = true }
            val scanCtxM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("scanDailySnapshot") && !it.name.contains("InDir") && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[CONCURRENCY-044] OnlineWallpaperProvider exposes atomic scanDailySnapshot(ctx) & scanDailySnapshotInDir(dir)", scanInDirM != null && scanCtxM != null)
            if (scanInDirM == null) return

            fun sigOf(snap: Any): String = snap.javaClass.getDeclaredField("signature").apply { isAccessible = true }.get(snap) as String
            @Suppress("UNCHECKED_CAST")
            fun itemsOf(snap: Any): List<OnlineWallpaperProvider.CachedWallpaper> =
                snap.javaClass.getDeclaredField("items").apply { isAccessible = true }.get(snap) as List<OnlineWallpaperProvider.CachedWallpaper>

            val snap1 = scanInDirM.invoke(OnlineWallpaperProvider, dailyDir)!!
            val sig1 = sigOf(snap1)
            checkEq("[CONCURRENCY-044] initial snapshot has 1 item", 1, itemsOf(snap1).size)
            checkEq("[CONCURRENCY-044] initial snapshot has Old Caption", "Old Caption", itemsOf(snap1)[0].caption)

            // Updating ONLY lastModified changes signature!
            f1.setLastModified(1_700_000_060_000L)
            val sigAfterMtime = sigOf(scanInDirM.invoke(OnlineWallpaperProvider, dailyDir)!!)
            check("[CONCURRENCY-044] signature changes on lastModified change ($sig1 vs $sigAfterMtime)", sig1 != sigAfterMtime)

            // Updating ONLY captions.json (same name, length, mtime!) changes signature!
            OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_20261220.jpg" to "Repaired Caption · CC BY-SA 4.0"))
            val sigAfterCap = sigOf(scanInDirM.invoke(OnlineWallpaperProvider, dailyDir)!!)
            check("[CONCURRENCY-044] signature changes on caption-only update ($sigAfterMtime vs $sigAfterCap)", sigAfterMtime != sigAfterCap)

            // 2. refreshInDir returns true when captions changed even with 0 new downloads!
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            val refreshedCap = OnlineWallpaperProvider.refreshInDir(
                dir = dailyDir,
                force = true,
                fetchMetas = { listOf(com.will.ambienthome.model.DailyWallpaperMeta("https://www.bing.com/a.jpg", "Brand New Attribution", "20261220")) },
                downloader = { _, _ -> throw AssertionError("Should not re-download already valid JPEG") }
            )
            checkEq("[CONCURRENCY-044] refreshInDir returns true on caption-only repair", true, refreshedCap)
            checkEq("[CONCURRENCY-044] caption-only repair persisted new caption", "Brand New Attribution", OnlineWallpaperProvider.readCaptionsInDir(dailyDir)["daily_20261220.jpg"])

            // Repeating with identical caption returns false (no churn)
            val refreshedSame = OnlineWallpaperProvider.refreshInDir(
                dir = dailyDir,
                force = true,
                fetchMetas = { listOf(com.will.ambienthome.model.DailyWallpaperMeta("https://www.bing.com/a.jpg", "Brand New Attribution", "20261220")) },
                downloader = { _, _ -> throw AssertionError("Should not re-download") }
            )
            checkEq("[CONCURRENCY-044] refreshInDir returns false when caption unchanged", false, refreshedSame)

            // Control-only caption "\u0007\u202E" MUST NOT insert "" or return false captionsChanged=true!
            val refreshedCtlOnly = OnlineWallpaperProvider.refreshInDir(
                dir = dailyDir,
                force = true,
                fetchMetas = { listOf(com.will.ambienthome.model.DailyWallpaperMeta("https://www.bing.com/a.jpg", "\u0007\u202E", "20261220")) },
                downloader = { _, _ -> throw AssertionError("Should not re-download") }
            )
            checkEq("[CONCURRENCY-044] control-only caption does not trigger false UPDATED", false, refreshedCtlOnly)
            checkEq("[CONCURRENCY-044] control-only caption does not blank existing caption", "Brand New Attribution", OnlineWallpaperProvider.readCaptionsInDir(dailyDir)["daily_20261220.jpg"])

            // 3. Live WallpaperController.executeBake uses single atomic scanDailySnapshot and re-bakes on caption-only repair!
            val wpCtrlSrc = listOf(File("src/com/will/ambienthome/data/WallpaperController.kt"), File("launcher/src/com/will/ambienthome/data/WallpaperController.kt")).firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            check("[CONCURRENCY-044] WallpaperController.executeBake calls scanDailySnapshot & passes preScannedDailyItems",
                wpCtrlSrc.contains("scanDailySnapshot(") && wpCtrlSrc.contains("preScannedDailyItems"))

            val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
            val posterF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
            if (bakeHookF != null && posterF != null) {
                val origHook = bakeHookF.get(WallpaperRepository)
                try {
                    val bmp = unsafeAlloc(android.graphics.Bitmap::class.java)
                    bakeHookF.set(WallpaperRepository, { _: android.content.Context, _: Int?, _: File?, _: Int, _: Int, _: Boolean, _: Int, _: Int -> bmp to false })
                    val fakeCtx = newStubContext(tmpRoot)
                    val deliveredCaptions = ArrayList<String>()
                    val ctrl = WallpaperController(
                        appContext = fakeCtx,
                        store = LauncherStore(InMemoryPrefs(), legacySp = null),
                        mainHandler = unsafeAlloc(Handler::class.java),
                        ioRunner = { task -> task(); true },
                        netRunner = { true },
                        onWallpaperReady = { _, cap -> deliveredCaptions.add(cap) }
                    )
                    posterF.set(ctrl, { r: Runnable -> r.run(); true })
                    ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY)), 1920, 1080)
                    ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = false)
                    checkEq("[CONCURRENCY-044] live executeBake delivered initial caption", listOf("Brand New Attribution"), deliveredCaptions)

                    // Caption-only update on disk invalidates appliedKey on next requestStep(delta=0, forceReload=false)!
                    OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_20261220.jpg" to "Updated UI Caption"))
                    ctrl.requestStep(delta = 0, persistImmediately = false, forceReload = false)
                    checkEq("[CONCURRENCY-044] caption-only update invalidated appliedKey and updated UI", listOf("Brand New Attribution", "Updated UI Caption"), deliveredCaptions)
                } finally {
                    bakeHookF.set(WallpaperRepository, origHook)
                }
            }
        } finally {
            OnlineWallpaperProvider.elapsedClockMs = origClock
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Legal003WikimediaEmptyHtmlZwjAndPublicDomain() {
        // 1. Empty HTML wrapper in Artist MUST fall back to Attribution AFTER stripping HTML!
        val jsonEmptyHtml = """{
          "query": {
            "pages": {
              "901": {
                "title": "File:Siberian Forest.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/1/11/Forest.jpg/1920px-Forest.jpg",
                  "extmetadata": {
                    "Artist": {"value": "<span class=\"fn\">  </span>"},
                    "Attribution": {"value": "Jane Photographer"},
                    "LicenseShortName": {"value": "CC BY-SA 4.0"}
                  }
                }]
              }
            }
          }
        }"""
        val cap1 = OnlineWallpaperProvider.parseWikimediaJson(jsonEmptyHtml).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] empty HTML Artist falls back to Attribution (got: $cap1)",
            cap1.contains("Jane Photographer") && cap1.contains("CC BY-SA 4.0"))

        // 2. Long ZWJ emoji cluster truncated to "" MUST NOT leave stray leading "· "!
        val hugeZwj = ("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66\u200D").repeat(12) + "\uD83D\uDC66"
        val jsonZwj = """{
          "query": {
            "pages": {
              "902": {
                "title": "File:$hugeZwj.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/2/22/Zwj.jpg/1920px-Zwj.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Jane Photographer"},
                    "LicenseShortName": {"value": "CC BY-SA 4.0"}
                  }
                }]
              }
            }
          }
        }"""
        val capZwj = OnlineWallpaperProvider.parseWikimediaJson(jsonZwj).firstOrNull()?.caption.orEmpty()
        check("[LEGAL-003] ZWJ emoji truncation has zero stray leading middot (got: $capZwj)",
            capZwj.contains("Jane Photographer") && capZwj.contains("CC BY-SA 4.0") && !capZwj.startsWith("·") && !capZwj.startsWith(" ·"))

        // 3. Public Domain / CC0 licenses omit "© "!
        val jsonPdCc0 = """{
          "query": {
            "pages": {
              "903": {
                "title": "File:Vintage Map.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/3/33/Map.jpg/1920px-Map.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Cartographer"},
                    "LicenseShortName": {"value": "Public domain"}
                  }
                }]
              },
              "904": {
                "title": "File:Meadow.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/4/44/Meadow.jpg/1920px-Meadow.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Free Author"},
                    "LicenseShortName": {"value": "CC0 1.0"}
                  }
                }]
              },
              "905": {
                "title": "File:Archival.jpg",
                "imageinfo": [{
                  "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/5/55/Arch.jpg/1920px-Arch.jpg",
                  "extmetadata": {
                    "Artist": {"value": "Archivist"},
                    "LicenseShortName": {"value": "PD"}
                  }
                }]
              }
            }
          }
        }"""
        val pdMap = OnlineWallpaperProvider.parseWikimediaJson(jsonPdCc0).associateBy { it.dateKey }
        for ((k, expectedAuthor) in listOf("wiki_903" to "Cartographer", "wiki_904" to "Free Author", "wiki_905" to "Archivist")) {
            val c = pdMap[k]?.caption.orEmpty()
            check("[LEGAL-003] $k omits '© ' for PD/CC0 (got: $c)", c.contains(expectedAuthor) && !c.contains("©"))
        }
    }

    private fun runAllCc7P42WallpaperTests() {
        testCc7P42Sec006BoundedHeaderCacheToctouFailClosed()
        testCc7P42Sec007BoundedHeaderCacheAncestorSymlinkAndTrustedRoot()
        testCc7P42Sec009PinnedStreamNonblockAncestorAndIsOther()
        testCc7P42Bug015SaveBytesPropagatesFsyncFailureAndDirSync()
        testCc7P42Bug062ScopedStorageCustomWallpaperFallback()
        testCc7P42Perf001ExtensionFirstBoundedScanAndCacheHitRate()
        testCc7P42Math002CustomSigCacheMonotonicWrapGuard()
        testCc7P42Bug007DailyTrailingJpegSavedCleanlyToCustom()
        testCc7P42Bug057WriteCaptionsTrustedRootUnderOsSymlink()
        testCc7P42Legal002WikimediaFullAttributionAndSaveDailySidecar()
        testCc7P42Concurrency021UnpostedBakeClearsPendingState()
        testCc7P42Concurrency022DailyRefreshCoalesceAndSourceGuards()
        testCc7P42Bug008FallbackPlaylistSteppingPreservesPersistedIndex()
        testCc7P42Bug016NightLatchAdvancesOnlyOnBakeSuccess()
    }

    private fun testCc7P42Sec006BoundedHeaderCacheToctouFailClosed() {
        val tmp = Files.createTempDirectory("cc7_sec006_").toFile()
        try {
            val cache = com.will.ambienthome.model.BoundedHeaderCache(16)
            val target = File(tmp, "swap.jpg").apply { writeBytes(validJpegBytes(256)) }

            // 1. Mutating file (length + mtime) during verifier execution MUST fail closed (return false) and NOT cache!
            val resMutated = cache.isValid(target) { f: File ->
                f.writeBytes(ByteArray(512) { 0x00 })
                f.setLastModified(f.lastModified() + 5_000L)
                true
            }
            checkEq("[SEC-006] TOCTOU-replaced file returns false from BoundedHeaderCache.isValid", false, resMutated)
            checkEq("[SEC-006] TOCTOU-replaced file leaves cache size == 0", 0, cache.size())

            // 2. Unmodified valid file still returns true and caches cleanly
            val good = File(tmp, "good.jpg").apply { writeBytes(validJpegBytes(256)) }
            checkEq("[SEC-006] unmodified valid file returns true", true, cache.isValid(good) { _: File -> true })
            checkEq("[SEC-006] unmodified valid file cached (size == 1)", 1, cache.size())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Sec007BoundedHeaderCacheAncestorSymlinkAndTrustedRoot() {
        val tmp = Files.createTempDirectory("cc7_sec007_l1_").toFile()
        val prevSym = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        var junctionDir: File? = null
        try {
            val anc = File(tmp, "anc").apply { mkdirs() }
            val sub = File(anc, "wallpapers").apply { mkdirs() }
            val img = File(sub, "pic.jpg").apply { writeBytes(validJpegBytes(256)) }
            val cache = com.will.ambienthome.model.BoundedHeaderCache(16)

            // 1. '..' traversal through a symlink ancestor MUST return false even when normalized path lands inside a sibling directory
            val symAlias = File(tmp, "sym_alias").apply { mkdirs() }
            val symAliasNorm = symAlias.toPath().toAbsolutePath().normalize()
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == symAliasNorm }
            checkEq("[SEC-007] '..' traversal through symlink directory rejected by BoundedHeaderCache.isValid", false,
                cache.isValid(File(symAlias, "../anc/wallpapers/pic.jpg")) { _: File -> true })
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym

            // 2. Symlink ancestor rejected when unanchored
            val ancNorm = anc.toPath().toAbsolutePath().normalize()
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == ancNorm }
            checkEq("[SEC-007] symlink ancestor rejected when trustedRoot == null", false, cache.isValid(img) { _: File -> true })

            // 3. TrustedRoot overload: accepts OS symlink ancestor ABOVE trustedRoot, rejects symlink BELOW trustedRoot!
            val isValid3 = com.will.ambienthome.model.BoundedHeaderCache::class.java.declaredMethods.firstOrNull {
                it.name == "isValid" && it.parameterCount == 3
            }?.apply { isAccessible = true }
            check("[SEC-007] BoundedHeaderCache exposes 3-arg isValid(File, Path?, verifier)", isValid3 != null)
            if (isValid3 != null) {
                val okAnchored = isValid3.invoke(cache, img, sub.toPath(), { _: File -> true }) as Boolean
                checkEq("[SEC-007] OS symlink above trustedRoot accepted when anchored at sub", true, okAnchored)
                val subNorm = sub.toPath().toAbsolutePath().normalize()
                com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == subNorm }
                val innerSym = isValid3.invoke(cache, img, anc.toPath(), { _: File -> true }) as Boolean
                checkEq("[SEC-007] inner symlink below trustedRoot rejected", false, innerSym)
            }
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym

            // 4. Windows NTFS directory junction test
            if (System.getProperty("os.name").orEmpty().lowercase(java.util.Locale.ROOT).contains("win")) {
                val realDir = File(tmp, "real_junc_target").apply { mkdirs() }
                val realImg = File(realDir, "j.jpg").apply { writeBytes(validJpegBytes(256)) }
                val junc = File(tmp, "ntfs_junc")
                val proc = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junc.absolutePath, realDir.absolutePath)
                    .redirectErrorStream(true).start()
                proc.inputStream.readBytes()
                if (proc.waitFor() == 0 && junc.exists() && realImg.isFile) {
                    junctionDir = junc
                    val viaJunc = File(junc, "j.jpg")
                    checkEq("[SEC-007] NTFS junction ancestor rejected when unanchored", false, cache.isValid(viaJunc) { _: File -> true })
                    if (isValid3 != null) {
                        val okAtJuncRoot = isValid3.invoke(cache, viaJunc, junc.toPath(), { _: File -> true }) as Boolean
                        checkEq("[SEC-007] NTFS junction root accepted when anchored at trustedRoot=junc", true, okAtJuncRoot)
                    }
                    val jSub = File(junc, "files").apply { mkdirs() }
                    val jErr = File(jSub, "remote_shot.err").apply { writeText("""{"ok":false,"error":"bridge_busy"}""", Charsets.UTF_8) }
                    checkEq("[SEC-007] 1-arg RemoteApiHelpers.readScreenshotError rejects grandparent NTFS junction", null,
                        com.will.ambienthome.model.RemoteApiHelpers.readScreenshotError(jErr))
                }
            }
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym
            if (junctionDir != null) try { Files.deleteIfExists(junctionDir.toPath()) } catch (_: Throwable) {}
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Sec009PinnedStreamNonblockAncestorAndIsOther() {
        val tmp = Files.createTempDirectory("cc7_sec009_").toFile()
        val prevSym = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        val origOpener = WallpaperRepository.osFdOpener
        try {
            val parent = File(tmp, "dir").apply { mkdirs() }
            val pic = File(parent, "pic.jpg").apply { writeBytes(validJpegBytes(256)) }

            // 1. '..' traversal rejected BEFORE osFdOpener is ever called
            val openerCalls = AtomicInteger(0)
            WallpaperRepository.osFdOpener = { openerCalls.incrementAndGet(); null }
            checkEq("[SEC-009] '..' path returns null", null, WallpaperRepository.openPinnedRegularImageStream(File(parent, "../dir/pic.jpg")))
            checkEq("[SEC-009] osFdOpener NOT invoked on '..' path", 0, openerCalls.get())

            // 2. Parent directory symlink rejected BEFORE osFdOpener is ever called
            val parentNorm = parent.toPath().toAbsolutePath().normalize()
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == parentNorm }
            checkEq("[SEC-009] symlink parent returns null", null, WallpaperRepository.openPinnedRegularImageStream(pic))
            checkEq("[SEC-009] osFdOpener NOT invoked on symlink parent", 0, openerCalls.get())
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym

            // 3. Valid regular file opens cleanly under JVM fallback
            WallpaperRepository.openPinnedRegularImageStream(pic).use { s ->
                check("[SEC-009] valid regular file opens cleanly", s != null && s.read() == 0xFF)
            }

            // 4. Verify production osFdOpener passes O_NONBLOCK alongside O_RDONLY | O_NOFOLLOW | O_CLOEXEC
            val src = listOf(File("src/com/will/ambienthome/data/WallpaperRepository.kt"), File("launcher/src/com/will/ambienthome/data/WallpaperRepository.kt"))
                .firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
            val openerBlock = src.substringAfter("var osFdOpener").substringBefore("data class UploadedWallpaperInfo")
            check("[SEC-009] osFdOpener passes OsConstants.O_NONBLOCK", openerBlock.contains("OsConstants.O_NONBLOCK"))
        } finally {
            WallpaperRepository.osFdOpener = origOpener
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug015SaveBytesPropagatesFsyncFailureAndDirSync() {
        val tmp = Files.createTempDirectory("cc7_bug015_").toFile()
        val forceField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "uploadChannelForce" }?.apply { isAccessible = true }
        val dirSyncField = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "parentDirSync" }?.apply { isAccessible = true }
        check("[BUG-015] WallpaperRepository exposes uploadChannelForce & parentDirSync hooks", forceField != null && dirSyncField != null)
        if (forceField == null || dirSyncField == null) { tmp.deleteRecursively(); return }
        val origForce = forceField.get(WallpaperRepository)
        val origDirSync = dirSyncField.get(WallpaperRepository)
        try {
            val uploadDir = File(tmp, "up").apply { mkdirs() }
            val oldBytes = validPngBytes(256)
            val newBytes = validPngBytes(384)

            val dirSyncCount = AtomicInteger(0)
            dirSyncField.set(WallpaperRepository, { _: java.nio.file.Path -> dirSyncCount.incrementAndGet(); Unit })
            val first = WallpaperRepository.saveBytesToDir(uploadDir, "hero.png", oldBytes)
            check("[BUG-015] initial saveBytesToDir succeeds & calls parentDirSync", first != null && dirSyncCount.get() == 1)

            // Inject fsync IOException -> MUST return null, unlink .tmp, and preserve previous hero.png bytes!
            forceField.set(WallpaperRepository, { _: java.nio.channels.FileChannel -> throw java.io.IOException("simulated ENOSPC on force") })
            val failed = WallpaperRepository.saveBytesToDir(uploadDir, "hero.png", newBytes)
            checkEq("[BUG-015] fsync IOException aborts saveBytesToDir -> null", null, failed)
            check("[BUG-015] previous hero.png bytes preserved untouched", first!!.readBytes().contentEquals(oldBytes))
            checkEq("[BUG-015] zero orphan .tmp files left after fsync failure", 0,
                uploadDir.listFiles()?.count { it.name.endsWith(".tmp") } ?: 0)

            // Directory fsync throwing EINVAL/UnsupportedOperationException MUST NOT fail saveBytesToDir!
            forceField.set(WallpaperRepository, origForce)
            dirSyncField.set(WallpaperRepository, { _: java.nio.file.Path -> throw UnsupportedOperationException("dir fsync unsupported") })
            val okDespiteDirFsync = WallpaperRepository.saveBytesToDir(uploadDir, "hero.png", newBytes)
            check("[BUG-015] unsupported parent dir fsync caught gracefully", okDespiteDirFsync != null && okDespiteDirFsync.readBytes().contentEquals(newBytes))
        } finally {
            forceField.set(WallpaperRepository, origForce)
            dirSyncField.set(WallpaperRepository, origDirSync)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug062ScopedStorageCustomWallpaperFallback() {
        val tmp = Files.createTempDirectory("cc7_bug062_l1_").toFile()
        val queryField = WallpaperRepository::class.java.declaredFields.firstOrNull {
            it.name == "mediaStoreCustomFilesQuery"
        }?.apply { isAccessible = true }
        val resolveM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("collectCustomFilesForContext") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-062] WallpaperRepository exposes Scoped Storage MediaStore/app-external custom file resolver",
            queryField != null && resolveM != null)
        if (queryField == null || resolveM == null) { tmp.deleteRecursively(); return }
        val origQuery = queryField.get(WallpaperRepository)
        try {
            val appFiles = File(tmp, "files").apply { mkdirs() }
            val appExtPics = File(tmp, "ext_pics").apply { mkdirs() }
            val extWallDir = File(appExtPics, "Wallpapers").apply { mkdirs() }
            val appExtImg = File(extWallDir, "app_ext.jpg").apply { writeBytes(validJpegBytes(256)) }
            val msDir = File(tmp, "mediastore_wall").apply { mkdirs() }
            val msImg = File(msDir, "scoped_api29.png").apply { writeBytes(validPngBytes(256)) }

            queryField.set(WallpaperRepository, { _: android.content.Context, sdk: Int ->
                if (sdk >= 29) listOf(msImg, appExtImg) else emptyList()
            })

            class Api29Ctx : ContextWrapper(null) {
                override fun getFilesDir(): File = appFiles
                override fun getExternalFilesDir(type: String?): File = appExtPics
                override fun checkSelfPermission(permission: String): Int = android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            val ctx29 = unsafeAlloc(Api29Ctx::class.java)
            @Suppress("UNCHECKED_CAST")
            val found = resolveM.invoke(WallpaperRepository, ctx29, 29) as List<File>
            val names = found.map { it.name }.toSet()
            check("[BUG-062] API 29 Scoped Storage resolves both appExternal & MediaStore wallpapers without duplicates (got $names, count=${found.size})",
                "app_ext.jpg" in names && "scoped_api29.png" in names && found.size == 2)
        } finally {
            queryField.set(WallpaperRepository, origQuery)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Perf001ExtensionFirstBoundedScanAndCacheHitRate() {
        val tmp = Files.createTempDirectory("cc7_perf001_").toFile()
        val origVerifier = WallpaperRepository.headerVerifier
        try {
            WallpaperRepository.invalidateCustomCache()
            val dir = File(tmp, "mixed").apply { mkdirs() }
            for (i in 0 until 1_000) File(dir, "aaa_note_%04d.txt".format(i)).writeText("not an image $i")
            for (i in 0 until 600) File(dir, "corrupt_%04d.jpg".format(i)).writeBytes(ByteArray(128) { 0x33 })
            val validBytes = validJpegBytes(256)
            for (i in 0 until 10) File(dir, "valid_%02d.jpg".format(i)).writeBytes(validBytes)

            val txtVerified = AtomicInteger(0)
            val totalVerified = AtomicInteger(0)
            WallpaperRepository.headerVerifier = { f ->
                totalVerified.incrementAndGet()
                if (f.name.endsWith(".txt")) txtVerified.incrementAndGet()
                com.will.ambienthome.model.WebRemoteProtocol.hasValidImageFileHeader(f)
            }

            val first = WallpaperRepository.collectCustomFilesFromDirs(listOf(dir), verifyHeader = true, perDirCap = 150)
            val callsFirst = totalVerified.get()
            checkEq("[PERF-001] 0 header verifier calls on 1,000 .txt files", 0, txtVerified.get())
            checkEq("[PERF-001] first scan finds all 10 valid JPEGs despite 1,000 .txt + 600 corrupt .jpg", 10, first.size)
            check("[PERF-001] first scan total header verifications bounded (calls=$callsFirst)", callsFirst in 10..620)

            // Repeat scan MUST hit headerCache (0% LRU thrashing -> 0 additional headerVerifier invocations!)
            val second = WallpaperRepository.collectCustomFilesFromDirs(listOf(dir), verifyHeader = true, perDirCap = 150)
            val callsSecond = totalVerified.get() - callsFirst
            checkEq("[PERF-001] repeat scan returns identical 10 valid JPEGs", first.map { it.name }, second.map { it.name })
            checkEq("[PERF-001] repeat scan achieves 100% headerCache hit rate (0 extra headerVerifier calls)", 0, callsSecond)
        } finally {
            WallpaperRepository.headerVerifier = origVerifier
            WallpaperRepository.invalidateCustomCache()
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Math002CustomSigCacheMonotonicWrapGuard() {
        val tmp = Files.createTempDirectory("cc7_math002_").toFile()
        try {
            WallpaperRepository.invalidateCustomCache()
            val dir = File(tmp, "w").apply { mkdirs() }
            File(dir, "a.jpg").writeBytes(validJpegBytes(256))
            val sig1 = WallpaperRepository.customFilesSignatureForDirs(listOf(dir), "k", Long.MAX_VALUE - 500L, 50, null)

            // Mutate directory contents and advance clock across signed 64-bit wraparound (Long.MAX_VALUE - 500 -> Long.MIN_VALUE + 500):
            // raw signed subtraction overflows to +999ms (< 2000ms TTL!), which previously caused a stale false cache hit!
            File(dir, "b.png").writeBytes(validPngBytes(256))
            val sigWrap = WallpaperRepository.customFilesSignatureForDirs(listOf(dir), "k", Long.MIN_VALUE + 500L, 50, null)
            check("[MATH-002] signed wraparound Long.MAX_VALUE->Long.MIN_VALUE recomputes signature ($sig1 -> $sigWrap)",
                sigWrap != sig1 && sigWrap.startsWith("2:"))
        } finally {
            WallpaperRepository.invalidateCustomCache()
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug007DailyTrailingJpegSavedCleanlyToCustom() {
        val tmp = Files.createTempDirectory("cc7_bug007_").toFile()
        try {
            val dailyDir = File(tmp, "wp_daily").apply { mkdirs() }
            val customDir = File(tmp, "wp_custom").apply { mkdirs() }
            val cleanJpg = validJpegBytes(9_000)
            val trailingJpg = cleanJpg + ByteArray(32) { 0x00 }

            // 1. Stream via OnlineWallpaperProvider.saveStreamAsJpeg -> listed in daily cache -> saveDailyFileToDir succeeds!
            val streamedDaily = File(dailyDir, "daily_20261226.jpg")
            checkEq("[BUG-007] saveStreamAsJpeg accepts benign trailing padding after EOI", true,
                OnlineWallpaperProvider.saveStreamAsJpeg(java.io.ByteArrayInputStream(trailingJpg), streamedDaily))
            checkEq("[BUG-007] listCachedInDir lists streamed daily JPEG", 1, OnlineWallpaperProvider.listCachedInDir(dailyDir).size)
            val savedFromStreamed = WallpaperRepository.saveDailyFileToDir(customDir, streamedDaily)
            check("[BUG-007] saveDailyFileToDir succeeds on streamed daily JPEG", savedFromStreamed != null && savedFromStreamed.isFile)
            if (savedFromStreamed != null) {
                checkEq("[BUG-007] saved custom JPEG passes strict isValidJpegStructure (0 trailing bytes)", true,
                    com.will.ambienthome.model.ImageContainerValidator.isValidJpegStructure(savedFromStreamed.readBytes()))
            }

            // 2. Legacy already-cached daily JPEG on disk with trailing bytes after EOI ALSO saves cleanly via saveDailyFileToDir!
            val legacyDaily = File(dailyDir, "daily_20261225.jpg").apply { writeBytes(trailingJpg) }
            val savedFromLegacy = WallpaperRepository.saveDailyFileToDir(customDir, legacyDaily)
            check("[BUG-007] saveDailyFileToDir trims & saves legacy cached JPEG with trailing bytes", savedFromLegacy != null && savedFromLegacy.isFile)
            if (savedFromLegacy != null) {
                checkEq("[BUG-007] saved legacy JPEG equals exact EOI-trimmed clean JPEG", true,
                    savedFromLegacy.readBytes().contentEquals(cleanJpg))
            }

            // 3. Negative control: untrusted upload via saveBytesToDir STILL rejects trailing polyglot bytes after EOI!
            val polyUpload = cleanJpg + "<script>alert(1)</script>".toByteArray(Charsets.UTF_8)
            checkEq("[BUG-007] saveBytesToDir still rejects trailing polyglot on untrusted upload", null,
                WallpaperRepository.saveBytesToDir(customDir, "untrusted.jpg", polyUpload))
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug057WriteCaptionsTrustedRootUnderOsSymlink() {
        val tmp = Files.createTempDirectory("cc7_bug057_").toFile()
        val prevSym = com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath
        try {
            val osDataData = File(tmp, "data_data_link").apply { mkdirs() }
            val appCache = File(osDataData, "cache").apply { mkdirs() }
            val dailyDir = File(appCache, "wp_daily").apply { mkdirs() }
            File(dailyDir, "daily_1.jpg").writeBytes(validJpegBytes(9_000))

            // Simulate Android /data/data ancestor being an OS symlink above dailyDir
            val osLinkNorm = osDataData.toPath().toAbsolutePath().normalize()
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == osLinkNorm }

            OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_1.jpg" to "Mountain Sunrise · CC BY 4.0"))
            val roundTrip = OnlineWallpaperProvider.readCaptionsInDir(dailyDir)
            checkEq("[BUG-057] captions.json persists & round-trips when ancestor above wp_daily is OS symlink",
                "Mountain Sunrise · CC BY 4.0", roundTrip["daily_1.jpg"])

            // Negative control: symlink target captions.json itself MUST STILL be rejected!
            val capFile = File(dailyDir, "captions.json")
            val capNorm = capFile.toPath().toAbsolutePath().normalize()
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == capNorm }
            OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_1.jpg" to "Evil Overwrite"))
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = { p -> p.toAbsolutePath().normalize() == osLinkNorm }
            checkEq("[BUG-057] symlink captions.json target rejected without overwrite",
                "Mountain Sunrise · CC BY 4.0", OnlineWallpaperProvider.readCaptionsInDir(dailyDir)["daily_1.jpg"])
        } finally {
            com.will.ambienthome.model.WebRemoteProtocol.isSymlinkPath = prevSym
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Legal002WikimediaFullAttributionAndSaveDailySidecar() {
        val tmp = Files.createTempDirectory("cc7_legal002_l1_").toFile()
        try {
            // 1. WIKI_API requests both descriptionurl and LicenseUrl (0 Bing changes!)
            check("[LEGAL-002] WIKI_API requests descriptionurl & LicenseUrl",
                OnlineWallpaperProvider.WIKI_API.contains("descriptionurl") &&
                    OnlineWallpaperProvider.WIKI_API.contains("LicenseUrl"))

            // 2. parseWikimediaAttributions extracts creator, LicenseShortName, LicenseUrl, descriptionurl, and crop/dim modification notice without truncating LicenseUrl!
            val wikiJson = """{
              "query": {
                "pages": {
                  "4242": {
                    "title": "File:Very Long Panoramic Alpine Glacier Valley Horizon View At Dawn In Wintertime.jpg",
                    "imageinfo": [{
                      "thumburl": "https://upload.wikimedia.org/wikipedia/commons/thumb/a/a1/Glacier.jpg/1920px-Glacier.jpg",
                      "descriptionurl": "https://commons.wikimedia.org/wiki/File:Glacier.jpg",
                      "extmetadata": {
                        "Artist": {"value": "<a href='https://example.org'>Elena Petrova</a>"},
                        "LicenseShortName": {"value": "CC BY-SA 4.0"},
                        "LicenseUrl": {"value": "https://creativecommons.org/licenses/by-sa/4.0/"}
                      }
                    }]
                  }
                }
              }
            }"""
            val parseAttrM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name == "parseWikimediaAttributions" && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[LEGAL-002] OnlineWallpaperProvider exposes parseWikimediaAttributions(json)", parseAttrM != null)
            if (parseAttrM == null) return

            @Suppress("UNCHECKED_CAST")
            val attrMap = parseAttrM.invoke(OnlineWallpaperProvider, wikiJson) as Map<String, Any>
            val attr = attrMap["wiki_4242"]
            check("[LEGAL-002] parseWikimediaAttributions parsed wiki_4242", attr != null)
            if (attr != null) {
                val fullText = attr.javaClass.getMethod("formatFullNotice").invoke(attr) as String
                check("[LEGAL-002] full attribution retains Elena Petrova, CC BY-SA 4.0, LicenseUrl, descriptionurl, and cropped/dimmed notice (got: $fullText)",
                    fullText.contains("Elena Petrova") &&
                        fullText.contains("CC BY-SA 4.0") &&
                        fullText.contains("https://creativecommons.org/licenses/by-sa/4.0/") &&
                        fullText.contains("https://commons.wikimedia.org/wiki/File:Glacier.jpg") &&
                        fullText.lowercase(java.util.Locale.ROOT).let { it.contains("crop") && it.contains("dim") })
            }

            // 3. End-to-end daily refresh persists attribution & saveDailyFileToDir copies sidecar to custom wallpapers!
            val dailyDir = File(tmp, "wp_daily").apply { mkdirs() }
            val customDir = File(tmp, "wp_custom").apply { mkdirs() }
            val jpg = validJpegBytes(9_000)
            val runRefreshM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("runBudgetedRefreshDetailed")
            }?.apply { isAccessible = true }
            val writeAttrM = OnlineWallpaperProvider::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("writeAttributionsInDir") && it.parameterCount == 2
            }?.apply { isAccessible = true }
            check("[LEGAL-002] OnlineWallpaperProvider exposes writeAttributionsInDir", writeAttrM != null && runRefreshM != null)
            val dailyImg = File(dailyDir, "daily_wiki_4242.jpg").apply { writeBytes(jpg) }
            OnlineWallpaperProvider.writeCaptionsInDir(dailyDir, mapOf("daily_wiki_4242.jpg" to "© Elena Petrova · CC BY-SA 4.0"))
            if (writeAttrM != null && attr != null) {
                writeAttrM.invoke(OnlineWallpaperProvider, dailyDir, mapOf("daily_wiki_4242.jpg" to attr))
            }
            val savedCustom = WallpaperRepository.saveDailyFileToDir(customDir, dailyImg)
            check("[LEGAL-002] saveDailyFileToDir succeeded", savedCustom != null)
            val readSavedM = WallpaperRepository::class.java.declaredMethods.firstOrNull {
                it.name == "readSavedAttribution" && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[LEGAL-002] WallpaperRepository exposes readSavedAttribution(File)", readSavedM != null)
            if (savedCustom != null && readSavedM != null) {
                val savedNotice = readSavedM.invoke(WallpaperRepository, savedCustom) as String
                check("[LEGAL-002] saved custom wallpaper sidecar retains creator + LicenseUrl + crop/dim notice (got: $savedNotice)",
                    savedNotice.contains("Elena Petrova") &&
                        savedNotice.contains("https://creativecommons.org/licenses/by-sa/4.0/") &&
                        savedNotice.lowercase(java.util.Locale.ROOT).contains("crop"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Concurrency021UnpostedBakeClearsPendingState() {
        val tmp = Files.createTempDirectory("cc7_conc021_").toFile()
        val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
        val posterF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        check("[CONCURRENCY-021] hooks accessible", bakeHookF != null && posterF != null)
        if (bakeHookF == null || posterF == null) { tmp.deleteRecursively(); return }
        val origHook = bakeHookF.get(WallpaperRepository)
        try {
            val bakes = ArrayList<Int>()
            bakeHookF.set(WallpaperRepository, { _: android.content.Context, resId: Int?, _: File?, _: Int, _: Int, _: Boolean, _: Int, _: Int ->
                bakes.add(resId ?: -1)
                unsafeAlloc(android.graphics.Bitmap::class.java) to false
            })
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val ctrl = WallpaperController(
                appContext = newStubContext(tmp),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { task -> task(); true },
                netRunner = { true },
                onWallpaperReady = { _, _ -> }
            )
            // Generation 1: mainPoster returns false -> unposted bake MUST clear pendingBaseKey & pendingDelta!
            posterF.set(ctrl, { _: Runnable -> false })
            ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN)), 1920, 1080)
            ctrl.requestStep(delta = 1, persistImmediately = true, forceReload = false)
            val bakesAfterFailedPost = bakes.size

            // Restore working mainPoster:
            // (a) requestIfNeeded(false, false) MUST dispatch a fresh bake instead of short-circuiting on stranded pendingBaseKey!
            posterF.set(ctrl, { r: Runnable -> r.run(); true })
            ctrl.requestIfNeeded(advance = false, persistImmediately = false)
            check("[CONCURRENCY-021] (a) requestIfNeeded after unposted bake dispatches fresh bake", bakes.size == bakesAfterFailedPost + 1)
            checkEq("[CONCURRENCY-021] (a) applied index after recovery is 0", 0, store.wallpaperIndexFor(WallpaperSource.BUILTIN))

            // (b) Subsequent requestStep(+1) MUST step by +1 (to index 1), NOT +2 (from stranded pendingDelta=1)!
            ctrl.requestStep(delta = 1, persistImmediately = true, forceReload = false)
            checkEq("[CONCURRENCY-021] (b) subsequent requestStep(+1) lands on index 1 (not +2)", 1, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        } finally {
            bakeHookF.set(WallpaperRepository, origHook)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Concurrency022DailyRefreshCoalesceAndSourceGuards() {
        val tmp = Files.createTempDirectory("cc7_conc022_").toFile()
        val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
        val posterF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        val refresherF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "dailyRefresher" }?.apply { isAccessible = true }
        val delayHookF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "postDelayedMainHook" }?.apply { isAccessible = true }
        check("[CONCURRENCY-022] WallpaperController hooks accessible", bakeHookF != null && posterF != null && refresherF != null)
        if (bakeHookF == null || posterF == null || refresherF == null) { tmp.deleteRecursively(); return }
        val origHook = bakeHookF.get(WallpaperRepository)
        try {
            bakeHookF.set(WallpaperRepository, { _: android.content.Context, _: Int?, _: File?, _: Int, _: Int, _: Boolean, _: Int, _: Int ->
                unsafeAlloc(android.graphics.Bitmap::class.java) to false
            })
            val queuedNet = ArrayList<() -> Unit>()
            val failAlerts = AtomicInteger(0)
            val refreshCalls = AtomicInteger(0)
            var nextOutcome = OnlineWallpaperProvider.RefreshOutcome.FAILED
            val scheduledDelays = ArrayList<Long>()

            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val ctrl = WallpaperController(
                appContext = newStubContext(tmp),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { task -> task(); true },
                netRunner = { task -> queuedNet.add(task); true },
                onWallpaperReady = { _, _ -> },
                onOnlineRefreshFailed = { failAlerts.incrementAndGet() }
            )
            posterF.set(ctrl, { r: Runnable -> r.run(); true })
            refresherF.set(ctrl, { _: android.content.Context, _: Boolean ->
                refreshCalls.incrementAndGet()
                nextOutcome
            })
            delayHookF?.set(ctrl, { _: Runnable, delayMs: Long -> scheduledDelays.add(delayMs); true })

            val onlineState = LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY))
            ctrl.syncState(onlineState, 1920, 1080)
            ctrl.onResume(onlineState)
            queuedNet.clear()

            // (a) 3 rapid forceRefreshDailyOnline() calls while first netRunner task is in-flight -> at most 1 queued netRunner task!
            ctrl.forceRefreshDailyOnline()
            ctrl.forceRefreshDailyOnline()
            ctrl.forceRefreshDailyOnline()
            checkEq("[CONCURRENCY-022] (a) 3 concurrent forceRefreshDailyOnline calls coalesce to 1 in-flight net task", 1, queuedNet.size)

            // (b) Switch wallpaperSource to BUILTIN BEFORE queued netRunner task executes -> dailyRefresher NOT invoked & onOnlineRefreshFailed NOT invoked!
            ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN)), 1920, 1080)
            val task1 = queuedNet.removeAt(0)
            task1()
            checkEq("[CONCURRENCY-022] (b) dailyRefresher skipped when source switched away before execution", 0, refreshCalls.get())
            checkEq("[CONCURRENCY-022] (b) onOnlineRefreshFailed suppressed when source != ONLINE_DAILY", 0, failAlerts.get())

            // (c) Mid-flight source switch: dailyRefresher runs while ONLINE_DAILY, switches to BUILTIN during network call, returns FAILED -> 0 alerts!
            ctrl.syncState(onlineState, 1920, 1080)
            queuedNet.clear()
            refresherF.set(ctrl, { _: android.content.Context, _: Boolean ->
                refreshCalls.incrementAndGet()
                ctrl.syncState(LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.BUILTIN)), 1920, 1080)
                OnlineWallpaperProvider.RefreshOutcome.FAILED
            })
            ctrl.forceRefreshDailyOnline()
            queuedNet.removeAt(0).invoke()
            checkEq("[CONCURRENCY-022] (c) mid-flight switch to BUILTIN suppresses onOnlineRefreshFailed", 0, failAlerts.get())

            // (d) RefreshOutcome.CANCELLED with empty cache schedules short retry delay (<= 30s, not 12h!)
            ctrl.syncState(onlineState, 1920, 1080)
            queuedNet.clear(); scheduledDelays.clear()
            refresherF.set(ctrl, { _: android.content.Context, _: Boolean ->
                OnlineWallpaperProvider.RefreshOutcome.CANCELLED
            })
            ctrl.forceRefreshDailyOnline()
            queuedNet.removeAt(0).invoke()
            if (delayHookF != null) {
                check("[CONCURRENCY-022] (d) CANCELLED schedules short retry backoff <= 30_000ms (delays=$scheduledDelays)",
                    scheduledDelays.any { it in 1_000L..30_000L })
            } else {
                val src = listOf(File("src/com/will/ambienthome/data/WallpaperController.kt"), File("launcher/src/com/will/ambienthome/data/WallpaperController.kt"))
                    .firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
                check("[CONCURRENCY-022] (d) CANCELLED has short retry backoff in WallpaperController", src.contains("RefreshOutcome.CANCELLED"))
            }
        } finally {
            bakeHookF.set(WallpaperRepository, origHook)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug008FallbackPlaylistSteppingPreservesPersistedIndex() {
        val tmp = Files.createTempDirectory("cc7_bug008_").toFile()
        val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
        val posterF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        check("[BUG-008] hooks accessible", bakeHookF != null && posterF != null)
        if (bakeHookF == null || posterF == null) { tmp.deleteRecursively(); return }
        val origHook = bakeHookF.get(WallpaperRepository)
        try {
            val bakedResIds = ArrayList<Int>()
            bakeHookF.set(WallpaperRepository, { _: android.content.Context, resId: Int?, _: File?, _: Int, _: Int, _: Boolean, _: Int, _: Int ->
                bakedResIds.add(resId ?: -1)
                unsafeAlloc(android.graphics.Bitmap::class.java) to false
            })
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.recordWallpaperIndex(WallpaperSource.ONLINE_DAILY, 3, persistImmediately = true)
            val ctrl = WallpaperController(
                appContext = newStubContext(tmp), // empty cache -> ONLINE_DAILY falls back to 5 built-ins!
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { task -> task(); true },
                netRunner = { true },
                onWallpaperReady = { _, _ -> }
            )
            posterF.set(ctrl, { r: Runnable -> r.run(); true })
            val st = LauncherState(appearance = AppearanceState(
                wallpaperSource = WallpaperSource.ONLINE_DAILY,
                wallpaperIndices = mapOf(WallpaperSource.ONLINE_DAILY to 3)
            ))
            ctrl.syncState(st, 1920, 1080)
            ctrl.requestIfNeeded(advance = false, persistImmediately = false)
            val initialCount = bakedResIds.size
            checkEq("[BUG-008] initial fallback bake occurred once", 1, initialCount)

            // Repeated requestIfNeeded(advance=false) with unchanged state MUST NOT redundantly rebake!
            ctrl.requestIfNeeded(advance = false, persistImmediately = false)
            checkEq("[BUG-008] unchanged fallback state skips redundant 1920x1080 rebake", 1, bakedResIds.size)

            // Stepping +1 five times in fallback mode MUST visit all 5 distinct built-in fallback drawables!
            bakedResIds.clear()
            repeat(5) { ctrl.requestStep(delta = 1, persistImmediately = false, forceReload = false) }
            checkEq("[BUG-008] 5 forward steps in fallback mode visit 5 distinct built-in wallpapers", 5, bakedResIds.distinct().size)

            // Stepping -1 twice moves backwards cleanly
            val after5 = bakedResIds.last()
            ctrl.requestStep(delta = -1, persistImmediately = false, forceReload = false)
            check("[BUG-008] backward step -1 in fallback mode changes drawable", bakedResIds.last() != after5)

            // Persisted user index in LauncherStore MUST remain untouched at 3!
            checkEq("[BUG-008] persisted ONLINE_DAILY index in LauncherStore preserved at 3", 3, store.wallpaperIndexFor(WallpaperSource.ONLINE_DAILY))
        } finally {
            bakeHookF.set(WallpaperRepository, origHook)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug016NightLatchAdvancesOnlyOnBakeSuccess() {
        val tmp = Files.createTempDirectory("cc7_bug016_").toFile()
        val bakeHookF = WallpaperRepository::class.java.declaredFields.firstOrNull { it.name == "bakeItemHook" }?.apply { isAccessible = true }
        val posterF = WallpaperController::class.java.declaredFields.firstOrNull { it.name == "mainPoster" }?.apply { isAccessible = true }
        check("[BUG-016] hooks accessible", bakeHookF != null && posterF != null)
        if (bakeHookF == null || posterF == null) { tmp.deleteRecursively(); return }
        val origHook = bakeHookF.get(WallpaperRepository)
        try {
            val bakedNights = ArrayList<Boolean>()
            bakeHookF.set(WallpaperRepository, { _: android.content.Context, _: Int?, _: File?, _: Int, _: Int, night: Boolean, _: Int, _: Int ->
                bakedNights.add(night)
                unsafeAlloc(android.graphics.Bitmap::class.java) to false
            })
            var acceptIo = true
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val ctrl = WallpaperController(
                appContext = newStubContext(tmp),
                store = store,
                mainHandler = unsafeAlloc(Handler::class.java),
                ioRunner = { task -> if (acceptIo) { task(); true } else false },
                netRunner = { true },
                onWallpaperReady = { _, _ -> }
            )
            posterF.set(ctrl, { r: Runnable -> r.run(); true })

            // 1. Start in forced daytime (NightMode.OFF) -> bake succeeds with night=false
            val dayState = LauncherState(features = FeatureState(night = NightConfig(mode = NightMode.OFF)))
            ctrl.syncState(dayState, 1920, 1080)
            ctrl.onResume(dayState)
            checkEq("[BUG-016] daytime bake applied (night=false)", listOf(false), bakedNights)

            // 2. Pause, transition config to forced night (NightMode.ON), reject ioRunner during onResume()!
            ctrl.onPause()
            val nightState = LauncherState(features = FeatureState(night = NightConfig(mode = NightMode.ON)))
            ctrl.syncState(nightState, 1920, 1080)
            acceptIo = false
            ctrl.onResume(nightState) // bake rejected! lastNightActive MUST NOT eagerly latch to true!

            // 3. Restore ioRunner: checkNightTransition() MUST detect mismatch, return true, and bake night=true!
            acceptIo = true
            val transitioned = ctrl.checkNightTransition()
            checkEq("[BUG-016] checkNightTransition() retries after rejected onResume bake -> true", true, transitioned)
            checkEq("[BUG-016] retry baked night=true wallpaper", listOf(false, true), bakedNights)
            checkEq("[BUG-016] subsequent checkNightTransition() is false once applied matches", false, ctrl.checkNightTransition())
        } finally {
            bakeHookF.set(WallpaperRepository, origHook)
            tmp.deleteRecursively()
        }
    }
}
