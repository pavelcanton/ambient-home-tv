package com.will.ambienthome

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.LanWebRemoteRouter
import com.will.ambienthome.data.LanWebRemoteServer
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.RootBridgeClient
import com.will.ambienthome.data.SettingsBackupCodec
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.WallpaperController
import com.will.ambienthome.data.WallpaperRepository
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.RemoteEvent
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.util.Calendar
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Compiled JVM unit tests executing REAL LanWebRemoteBackend & LanWebRemoteService production methods
 * backed by a real LauncherStore (0 mocks for logic/router/store).
 * Covers TEST-003 & TEST-004.
 */
object LanWebRemoteBackendTest {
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
    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val alloc = unsafeCls.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, cls) as T
    }

    private class InMemoryPrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)
        var applyCount: Int = 0
            private set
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
                applyCount++
                if (clearAll) data.clear()
                for (r in removals) data.remove(r)
                for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
            }
            private fun put(k: String?, v: Any?) = apply { if (k != null) { removals.remove(k); updates[k] = v } }
        }
    }

    private class TestFilesContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var extDir: File? = null
        private var pkg: String = "com.will.ambienthome"
        fun init(filesDir: File, externalDir: File, pkgName: String = "com.will.ambienthome"): TestFilesContext {
            fDir = filesDir; extDir = externalDir; pkg = pkgName; return this
        }
        override fun getFilesDir(): File = fDir!!
        override fun getExternalFilesDir(type: String?): File = extDir!!
        override fun getPackageName(): String = pkg
        override fun getApplicationContext(): Context = this
    }

    private fun findLauncherDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val cands = listOf(cwd, File(cwd, "launcher"), cwd.parentFile ?: cwd, File(cwd.parentFile ?: cwd, "launcher"))
        return cands.first { File(it, "src/com/will/ambienthome/MainActivity.kt").isFile }
    }

    private fun readLauncherFile(relPath: String): String =
        File(findLauncherDir(), relPath).readText(Charsets.UTF_8)

    private fun makeValidPng(size: Int = 96): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (size < 67) return ByteArray(size).apply { sig.copyInto(this, 0, 0, minOf(size, sig.size)) }
        fun putBe32(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte() }
        val out = ByteArrayOutputStream(maxOf(size, 80))
        out.write(sig)
        fun chunk(t: String, d: ByteArray) {
            val tb = t.toByteArray(Charsets.US_ASCII); val l4 = ByteArray(4); putBe32(l4, 0, d.size)
            out.write(l4); out.write(tb); out.write(d)
            val c4 = ByteArray(4); putBe32(c4, 0, java.util.zip.CRC32().apply { update(tb); update(d) }.value.toInt()); out.write(c4)
        }
        val ihdr = ByteArray(13).apply { putBe32(this, 0, 1); putBe32(this, 4, 1); this[8] = 8; this[9] = 2 }
        val zOut = ByteArrayOutputStream(); val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
        try {
            def.setInput(byteArrayOf(0, 10, 20, 30)); def.finish(); val b = ByteArray(64)
            while (!def.finished()) { val n = def.deflate(b); if (n > 0) zOut.write(b, 0, n) else break }
        } finally { def.end() }
        val idat = zOut.toByteArray()
        chunk("IHDR", ihdr)
        val baseLen = 8 + (12 + 13) + (12 + idat.size) + 12
        if (size >= baseLen + 12) {
            val padLen = size - baseLen - 12
            val txt = ByteArray(padLen) { 'a'.code.toByte() }
            if (padLen >= 2) { txt[0] = 'k'.code.toByte(); txt[1] = 0 }
            chunk("tEXt", txt)
        }
        chunk("IDAT", idat)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun invokePolicyMethod(name: String, vararg args: Any?): Any? {
        val cls = Class.forName("com.will.ambienthome.AppLifecyclePolicyKt")
        val m = cls.declaredMethods.firstOrNull { it.name == name && it.parameterCount == args.size }
            ?: return null
        m.isAccessible = true
        return m.invoke(null, *args)
    }

    private fun hasPolicyMethod(name: String, paramCount: Int): Boolean {
        val cls = Class.forName("com.will.ambienthome.AppLifecyclePolicyKt")
        return cls.declaredMethods.any { it.name == name && it.parameterCount == paramCount }
    }

    private fun printTestFileSha256(fileName: String) {
        val propRoot = System.getProperty("ambient.repo.root")?.takeIf { it.isNotBlank() }?.let(::File)
        val f = listOfNotNull(
            propRoot?.let { File(it, "launcher/test/$fileName") },
            propRoot?.let { File(it, "test/$fileName") },
            File("test/$fileName"),
            File("launcher/test/$fileName"),
            try { File(findLauncherDir(), "test/$fileName") } catch (_: Throwable) { null }
        ).firstOrNull { it.isFile } ?: error("Cannot locate $fileName for TEST_FILE_SHA256")
        val dig = java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        println("TEST_FILE=$fileName TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    private fun setBackendField(backend: LanWebRemoteBackend, fieldName: String, value: Any?): Boolean {
        val f = LanWebRemoteBackend::class.java.declaredFields.firstOrNull { it.name == fieldName } ?: return false
        f.isAccessible = true
        f.set(backend, value)
        return true
    }

    private fun setAnyField(target: Any, fieldName: String, value: Any?): Boolean {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val f = cls.declaredFields.firstOrNull { it.name == fieldName }
            if (f != null) {
                f.isAccessible = true
                f.set(target, value)
                return true
            }
            cls = cls.superclass
        }
        return false
    }

    private fun getAnyField(target: Any, fieldName: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val f = cls.declaredFields.firstOrNull { it.name == fieldName }
            if (f != null) {
                f.isAccessible = true
                return f.get(target)
            }
            cls = cls.superclass
        }
        return null
    }

    private fun resetServiceCompanionStatus() {
        LanWebRemoteService.setStatusListener(null)
        LanWebRemoteService::class.java.declaredFields
            .firstOrNull { it.name == "activeInstance" }
            ?.apply { isAccessible = true }?.set(null, null)
        LanWebRemoteService.Companion::class.java.declaredMethods
            .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
            ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
    }

    private fun withTestFifoOps(ops: RootBridgeClient.FifoOps, block: () -> Unit) {
        val helper = RootBridgeClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("withFifoOpsForTest") && it.parameterCount == 2
        }
        if (helper != null) {
            helper.isAccessible = true
            try {
                helper.invoke(RootBridgeClient, ops, { block(); Unit })
                return
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException ?: e
            }
        }
        val f = RootBridgeClient::class.java.getDeclaredField("fifoOps").apply { isAccessible = true }
        val prev = f.get(RootBridgeClient)
        f.set(RootBridgeClient, ops)
        try {
            block()
        } finally {
            f.set(RootBridgeClient, prev)
        }
    }

    private class HookablePrefs(
        initial: Map<String, Any?> = emptyMap(),
        private val onGetInt: ((String, MutableMap<String, Any?>) -> Unit)? = null,
        private val onGetString: ((String) -> Unit)? = null,
        private val onBeforeApply: ((Map<String, Any?>, Map<String, Any?>) -> Unit)? = null,
        private val onPutInt: ((String, Int) -> Unit)? = null
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)
        @Volatile var applyCount: Int = 0
            private set
        @Synchronized fun putRaw(k: String, v: Any?) { data[k] = v }
        @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        @Synchronized override fun getString(key: String?, defValue: String?): String? {
            if (key != null) onGetString?.invoke(key)
            return data[key] as? String ?: defValue
        }
        @Suppress("UNCHECKED_CAST")
        @Synchronized override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.let { LinkedHashSet(it) } ?: defValues
        @Synchronized override fun getInt(key: String?, defValue: Int): Int {
            if (key != null) onGetInt?.invoke(key, data)
            return (data[key] as? Int) ?: defValue
        }
        @Synchronized override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        @Synchronized override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        @Synchronized override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        @Synchronized override fun contains(key: String?): Boolean = data.containsKey(key)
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
                synchronized(this@HookablePrefs) {
                    onBeforeApply?.invoke(LinkedHashMap(data), LinkedHashMap(updates))
                    applyCount++
                    if (clearAll) data.clear()
                    for (r in removals) data.remove(r)
                    for ((k, v) in updates) {
                        if (v == null) data.remove(k) else {
                            data[k] = v
                            if (v is Int) onPutInt?.invoke(k, v)
                        }
                    }
                }
            }
            private fun put(k: String?, v: Any?) = apply { if (k != null) { removals.remove(k); updates[k] = v } }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        printTestFileSha256("LanWebRemoteBackendTest.kt")
        val filter = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")?.trim()
        if (!filter.isNullOrEmpty()) {
            when (filter) {
                "BUG-057" -> testBug057StatusLiteIncludesUptimeSec()
                "PROTO-005" -> testProto005StatusLiteRebootUptimeDroppedContract()
                "BUG-058" -> testBug058SelectWallpaperAtomicNoPrematureMutation()
                "CONCURRENCY-022" -> testConcurrency022PasteAckBarrierOrdering()
                "CONCURRENCY-023" -> testConcurrency023ScreenshotFastFailAndStalePngGuard()
                "CONCURRENCY-024" -> testConcurrency024BackupLockAtomicityAndSingleParse()
                "LEGACY-CONCURRENCY-025" -> testConcurrency025RemoteConfigRevalidationAndAtomicWallpaperStep()
                "CONCURRENCY-025" -> {
                    testConcurrency025RemoteConfigRevalidationAndAtomicWallpaperStep()
                    testCc7P42Concurrency025UnifiedCompanionStatusLockAndSyncRunning()
                }
                "CONCURRENCY-026" -> testConcurrency026CommitClipboardCancelAndInterruptibleLock()
                "PERF-005" -> testPerf005FastPinLiteDiagAndDedupApps()
                "PROTO-018" -> testProto018FractionalAfrModesAndSnapping()
                "CONCURRENCY-021" -> testConcurrency021BackendShutdownGuardAndBoundedRetries()
                "QW-FT-02" -> testQwFt02IdempotentMediaPlayPauseAndAppLabel()
                "QW-FT-03" -> testQwFt03StatusTelemetryBridgeErrorBalAndNotifGranted()
                "BUG-080" -> testCc7Bug080StatusUndoTargetAndNoFlicker()
                "BUG-082" -> testCc7Bug082Http503OnSyncCommitFailure()
                "CONCURRENCY-042" -> testCc7Concurrency042WallpaperScanOutsideStoreLock()
                "CC7-CONCURRENCY-008" -> testCc7Concurrency008BackendHdmiWakeCancelsDelayedSleep()
                "CC7-BUG-009" -> testCc7Bug009BackendAppInfoRejectsInvalidOrMissingPackage()
                "CC7-BUG-013" -> testCc7Bug013BackendRoutesMediaViaSsotMediaSessionBridge()
                "CC7-ARCH-001" -> testCc7Arch001PinEncapsulationNoProGuardHackAndVersionSync()
                "CC7-ARCH-002" -> testCc7Arch002EncapsulateFifoOpsAndRemoveDuplicateBridgeSink()
                "CC7-PROTO-004" -> testCc7Proto004AfrRoutesThroughRootBridgeWithErrnoFidelity()
                "CC7-CONCURRENCY-018" -> testCc7Concurrency018PasteBackpressurePreventsPoolStarvation()
                "CC7-CONCURRENCY-022" -> testCc7Concurrency022ProductionPasteNonceAndAckFailurePropagation()
                "CC7-PROTO-005" -> testCc7Proto005TypedAwaitPasteAckHttpContractAndHtmlErrMap()
                "CC7-PROTO-017" -> testCc7Proto017ScreenshotErrVocabEndToEndAndShutdownGuards()
                "CC7-CONCURRENCY-023" -> testCc7Concurrency023SaveWallpaperValidationAtomicCommitAndZeroWrites()
                "CC7-CONCURRENCY-024" -> testCc7Concurrency024SupersededHomeRetryCallbacksNeverFire()
                "CC7-BUG-025" -> testCc7Bug025ReusePortForegroundAndLatestStartIdNoDuplicateStatus()
                "CC7-BUG-026" -> testCc7Bug026OnCreateForegroundAbortAndStaleOnDestroyOwnerGate()
                "CC7-CONCURRENCY-019" -> testCc7Concurrency019CrossInstanceTeardownStartupBarrierNoBindException()
                "CC7-CONCURRENCY-020" -> testCc7Concurrency020ExecutorRejectAndFactoryThrowStopForeground()
                "CC7-CONCURRENCY-021" -> testCc7Concurrency021StartupFatalStopBeforePublishNeverLeavesZombie()
                "SEC-010" -> testCc7P42Sec010FailClosedPasteAckGuard()
                "BUG-024" -> testCc7P42Bug024OnStartCommandStopsSelfWhenCreateAborted()
                "BUG-025" -> testCc7P42Bug025ScreenshotCleanupAndInodeFileKeyFreshness()
                "BUG-026" -> testCc7P42Bug026ReadLiteWifiRssiUnderActiveVpnAndInvalidRssiFallback()
                "BUG-063", "BUG-063_lane2" -> testCc7P42Bug063AfrApi33SdkGuard()
                "PROTO-015" -> testCc7P42Proto015ForegroundChannelImportanceLowAndLegacyCleanup()
                "FEAT-QW-03", "FEAT-QW-03_lane2" -> testCc7P42FeatQw03BackendVolumeSetPercentAndLevelCompat()
                "BUG-060", "CONCURRENCY-004" -> testCc7P42Bug060AndConcurrency004HdmiWakeAndMidFadeWake()
                "BUG-004" -> testCc7P42Bug004RemoteBackupImportRollbackStampsBootId()
                "UX-QW-03" -> testCc7P42UxQw03BackendDryRunAndUndoSummaryStatus()
                "UX-QW-04" -> testCc7P42UxQw04ServiceErrorRussianHintsAndContext()
                "FEAT-QW-02" -> testCc7P42FeatQw02AppearanceParityOledBlackoutAndPotdRefresh()
                "FEAT-QW-04" -> testCc7P42FeatQw04SolarNightScheduleStatusAndConfigZeroHttp()
                else -> { failed++; System.err.println("Unknown --only filter: $filter") }
            }
            println("LanWebRemoteBackendTest[$filter]: $passed passed, $failed failed")
            if (failed > 0 || passed == 0) System.exit(1)
            return
        }
        // 1. [TEST-003] LanWebRemoteService compiled runtime tests (PIN validation, ensurePinGenerated, notifyUiEvent, safeLogWarn)
        val pinValidator = LanWebRemoteService.Companion::class.java
            .getDeclaredMethod("isValidSixDigitPin", String::class.java).apply { isAccessible = true }
        for (good in listOf("000000", "654321", "999999")) {
            checkEq("[TEST-003] isValidSixDigitPin('$good')", true, pinValidator.invoke(LanWebRemoteService.Companion, good))
        }
        for (bad in listOf("", "12345", "1234567", "12345a", "123 45", "\u0661\u0662\u0663\u0664\u0665\u0666")) {
            checkEq("[TEST-003] isValidSixDigitPin rejects '$bad'", false, pinValidator.invoke(LanWebRemoteService.Companion, bad))
        }

        val pinStore = LauncherStore(InMemoryPrefs(), legacySp = null)
        val genPin = LanWebRemoteService.ensurePinGenerated(pinStore)
        check("[TEST-003] ensurePinGenerated generates 6 ASCII digits", genPin.length == 6 && genPin.all { it in '0'..'9' }, "pin=$genPin")
        checkEq("[TEST-003] ensurePinGenerated preserves existing valid PIN", genPin, LanWebRemoteService.ensurePinGenerated(pinStore))

        LanWebRemoteService.setUiEventListener(null)
        checkEq("[TEST-003][ARCH-009] notifyUiEvent returns false when no listener attached", false, LanWebRemoteService.notifyUiEvent(RemoteEvent.AMBIENT_NOW))
        val svcEvents = ArrayList<RemoteEvent>()
        LanWebRemoteService.setUiEventListener { ev -> svcEvents.add(ev) }
        try {
            checkEq("[TEST-003][ARCH-009] notifyUiEvent delivers typed RemoteEvent and returns true", true, LanWebRemoteService.notifyUiEvent(RemoteEvent.STATE_CHANGED))
            checkEq("[TEST-003][ARCH-009] notifyUiEvent payload matches", listOf(RemoteEvent.STATE_CHANGED), svcEvents)
            LanWebRemoteService.setUiEventListener { throw IllegalStateException("listener boom") }
            checkEq("[TEST-003][ARCH-009] notifyUiEvent isolates throwing listener cleanly", false, LanWebRemoteService.notifyUiEvent(RemoteEvent.AUDIO_BLACKOUT))
        } finally {
            LanWebRemoteService.setUiEventListener(null)
        }
        checkEq("[TEST-003] isServerRunning default false on JVM", false, LanWebRemoteService.isServerRunning)
        checkEq("[TEST-003] lastStartError default empty on JVM", "", LanWebRemoteService.lastStartError)
        var logCrashed = false
        try { LanWebRemoteService.safeLogWarn("jvm-test", RuntimeException("expected-stub")) } catch (_: Throwable) { logCrashed = true }
        checkEq("[TEST-003] safeLogWarn swallows Android Log Stub cleanly", false, logCrashed)

        // 2. [TEST-003][TEST-004] Instantiate REAL LanWebRemoteBackend with REAL LauncherStore
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
        val uiEvents = ArrayList<RemoteEvent>()
        var notifyAccepts = true
        val backend = LanWebRemoteBackend(
            appCtx = unsafeAlloc(ContextWrapper::class.java),
            store = store,
            mainHandler = unsafeAlloc(Handler::class.java),
            notifyUiEvent = { ev -> uiEvents.add(ev); notifyAccepts }
        )
        val router = LanWebRemoteRouter(backend)
        val auth = mapOf("X-Auth-Token" to "654321")

        val timeoutField = LanWebRemoteBackend::class.java.getDeclaredField("SCREENSHOT_TIMEOUT_MS").apply { isAccessible = true }
        checkEq("[TEST-003][TEST-004] compiled SCREENSHOT_TIMEOUT_MS == 8000L", 8_000L, timeoutField.getLong(null))
        checkEq("[TEST-003] real backend currentPin reads LauncherStore", "654321", backend.currentPin())
        checkEq("[TEST-003] real backend dispatchKeyOrText(null,null)", false to "empty_text", backend.dispatchKeyOrText(null, null))
        check("[TEST-003] real backend htmlShell fallback returns non-empty HTML", backend.htmlShell().toString(Charsets.UTF_8).contains("Ambient Home Remote"))

        // 3. [TEST-003][TEST-004] REAL night_off / night_toggle / night_on / night_auto through LanWebRemoteRouter(realBackend)
        uiEvents.clear()
        val rOff = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"night_off"}""".toByteArray()))
        checkEq("[TEST-004] real night_off HTTP 200", 200, rOff.status)
        check("[TEST-004] real night_off returns night_updated", rOff.body.toString(Charsets.UTF_8).contains("\"result\":\"night_updated\""))
        checkEq("[TEST-004] real night_off updates LauncherStore", NightMode.OFF, store.readState().features.night.mode)
        check("[TEST-004][ARCH-009] real night_off emits typed RemoteEvent.STATE_CHANGED", RemoteEvent.STATE_CHANGED in uiEvents)

        uiEvents.clear()
        val rToggleOn = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"night_toggle"}""".toByteArray()))
        val bodyToggleOn = rToggleOn.body.toString(Charsets.UTF_8)
        checkEq("[TEST-004] real night_toggle OFF->ON HTTP 200", 200, rToggleOn.status)
        check("[TEST-004] real night_toggle OFF->ON response matches night_updated + state slice", bodyToggleOn.contains("\"result\":\"night_updated\"") && bodyToggleOn.contains("\"nightMode\":\"ON\"") && bodyToggleOn.contains("\"nightActive\":true"), bodyToggleOn)
        checkEq("[TEST-004] real night_toggle OFF->ON persisted in store", NightMode.ON, store.readState().features.night.mode)

        val rToggleOff = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"night_toggle"}""".toByteArray()))
        val bodyToggleOff = rToggleOff.body.toString(Charsets.UTF_8)
        checkEq("[TEST-004] real night_toggle ON->OFF HTTP 200", 200, rToggleOff.status)
        check("[TEST-004] real night_toggle ON->OFF state slice", bodyToggleOff.contains("\"nightMode\":\"OFF\"") && bodyToggleOff.contains("\"nightActive\":false"), bodyToggleOff)
        checkEq("[TEST-004] real night_toggle ON->OFF persisted in store", NightMode.OFF, store.readState().features.night.mode)

        // Deterministic AUTO-active -> OFF and AUTO-inactive -> ON using wall-clock relative hours
        val nowHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        store.updateFeatures { f -> f.copy(night = f.night.copy(mode = NightMode.AUTO, startHour = nowHour, endHour = (nowHour + 2) % 24)) }
        checkEq("[TEST-004] real night_toggle AUTO(active)->OFF returns night_updated", true to "night_updated", backend.dispatchAction("night_toggle", emptyMap()))
        checkEq("[TEST-004] real night_toggle AUTO(active)->OFF store mode", NightMode.OFF, store.readState().features.night.mode)

        val inactiveEnd = if ((nowHour + 4) % 24 == 21) (nowHour + 3) % 24 else (nowHour + 4) % 24
        store.updateFeatures { f -> f.copy(night = f.night.copy(mode = NightMode.AUTO, startHour = (nowHour + 2) % 24, endHour = inactiveEnd)) }
        checkEq("[TEST-004] real night_toggle AUTO(inactive)->ON returns night_updated", true to "night_updated", backend.dispatchAction("night_toggle", emptyMap()))
        checkEq("[TEST-004] real night_toggle AUTO(inactive)->ON store mode", NightMode.ON, store.readState().features.night.mode)

        // 4. [TEST-003] REAL dispatchAction validation, error codes & AFR dimension filtering (BUG-038)
        checkEq("[TEST-003] unknown action rejected", false to "unknown_action", backend.dispatchAction("no_such_action", emptyMap()))
        checkEq("[TEST-003] reboot requires REBOOT confirm", false to "confirm_required", backend.dispatchAction("reboot", emptyMap()))
        checkEq("[TEST-003] sleep_timer rejects out-of-range minutes", false to "invalid_minutes", backend.dispatchAction("sleep_timer", mapOf("minutes" to 999)))
        checkEq("[TEST-003] usb_eject rejects missing volume", false to "invalid_volume", backend.dispatchAction("usb_eject", emptyMap()))
        checkEq("[TEST-003] usb_eject rejects control char in volume", false to "invalid_volume", backend.dispatchAction("usb_eject", mapOf("volume" to "usb\n1")))
        checkEq("[TEST-003] volume_set rejects non-int level", false to "invalid_action", backend.dispatchAction("volume_set", mapOf("level" to "loud")))
        checkEq("[TEST-003] volume_step rejects delta=0", false to "invalid_action", backend.dispatchAction("volume_step", mapOf("delta" to 0)))
        checkEq("[TEST-003] volume_step rejects delta=6", false to "invalid_action", backend.dispatchAction("volume_step", mapOf("delta" to 6)))
        checkEq("[TEST-003] afr rejects invalid fps", false to "invalid_afr_mode", backend.dispatchAction("afr", mapOf("fps" to 99)))
        checkEq("[TEST-003] afr rejects out-of-range explicit w/h", false to "invalid_afr_mode", backend.dispatchAction("afr", mapOf("fps" to 24, "w" to 100, "h" to 100)))

        val resolveAfr = LanWebRemoteBackend::class.java
            .getDeclaredMethod("resolveAfrDimensions", Map::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        checkEq("[TEST-003] resolveAfrDimensions 1920x1080", 1920 to 1080, resolveAfr.invoke(backend, mapOf("w" to 1920, "h" to 1080), 24))
        checkEq("[TEST-003] resolveAfrDimensions lower bound 640x480", 640 to 480, resolveAfr.invoke(backend, mapOf("w" to 640, "h" to 480), 60))
        checkEq("[TEST-003] resolveAfrDimensions upper bound 4096x2160", 4096 to 2160, resolveAfr.invoke(backend, mapOf("w" to 4096, "h" to 2160), 24))
        checkEq("[TEST-003] resolveAfrDimensions rejects w=639", null, resolveAfr.invoke(backend, mapOf("w" to 639, "h" to 480), 24))
        checkEq("[TEST-003] resolveAfrDimensions rejects w=4097", null, resolveAfr.invoke(backend, mapOf("w" to 4097, "h" to 2160), 24))
        checkEq("[TEST-003] resolveAfrDimensions rejects h=479", null, resolveAfr.invoke(backend, mapOf("w" to 1920, "h" to 479), 24))
        checkEq("[TEST-003] resolveAfrDimensions rejects h=2161", null, resolveAfr.invoke(backend, mapOf("w" to 1920, "h" to 2161), 24))
        checkEq("[TEST-003] resolveAfrDimensions rejects w without h", null, resolveAfr.invoke(backend, mapOf("w" to 1920), 24))
        checkEq("[TEST-003] resolveAfrDimensions fallback without w/h -> 1920x1080", 1920 to 1080, resolveAfr.invoke(backend, emptyMap<String, Any?>(), 24))

        // 5. [TEST-003] REAL wallpaper stepping (foreground notify vs background store wrap), ambient_now, config, dock, backup
        notifyAccepts = true
        uiEvents.clear()
        checkEq("[TEST-003] next_wallpaper forwards to active UI listener", true to "next_wallpaper", backend.dispatchAction("next_wallpaper", emptyMap()))
        checkEq("[TEST-003] ambient_now forwards to active UI listener", true to "ambient_now", backend.dispatchAction("ambient_now", emptyMap()))
        checkEq("[TEST-003][ARCH-009] ui events emitted in order", listOf(RemoteEvent.NEXT_WALLPAPER, RemoteEvent.AMBIENT_NOW), uiEvents)

        notifyAccepts = false
        store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.BUILTIN) }
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 0, persistImmediately = true)
        checkEq("[TEST-003] background next_wallpaper returns ok", true to "next_wallpaper", backend.dispatchAction("next_wallpaper", emptyMap()))
        checkEq("[TEST-003] background next_wallpaper advances BUILTIN 0->1", 1, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("[TEST-003] background prev_wallpaper returns ok", true to "prev_wallpaper", backend.dispatchAction("prev_wallpaper", emptyMap()))
        checkEq("[TEST-003] background prev_wallpaper steps BUILTIN 1->0", 0, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("[TEST-003] background prev_wallpaper wraps BUILTIN 0->4", true to "prev_wallpaper", backend.dispatchAction("prev_wallpaper", emptyMap()))
        checkEq("[TEST-003] BUILTIN wrap index == 4", 4, store.wallpaperIndexFor(WallpaperSource.BUILTIN))

        store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.GRADIENT) }
        store.recordWallpaperIndex(WallpaperSource.GRADIENT, 2, persistImmediately = true)
        checkEq("[TEST-003] background next_wallpaper wraps GRADIENT 2->0", true to "next_wallpaper", backend.dispatchAction("next_wallpaper", emptyMap()))
        checkEq("[TEST-003] GRADIENT wrap index == 0", 0, store.wallpaperIndexFor(WallpaperSource.GRADIENT))

        notifyAccepts = true
        checkEq("[TEST-003] real config patch saves cleanly", true to "config_saved", backend.dispatchAction("config", mapOf("homeMode" to "GRID", "wallpaperLocked" to true, "nightStartHour" to 21)))
        checkEq("[TEST-003] config patch persisted homeMode=GRID", HomeMode.GRID, store.readState().appearance.homeMode)
        checkEq("[TEST-003] config patch persisted wallpaperLocked=true", true, store.readState().appearance.wallpaperLocked)
        checkEq("[TEST-003] config patch persisted nightStartHour=21", 21, store.readState().features.night.startHour)
        checkEq("[TEST-003] config patch rejects bad nightStartHour", false, backend.dispatchAction("config", mapOf("nightStartHour" to 99)).first)

        checkEq("[TEST-003] real dispatchDock rejects invalid package", false to "invalid_package", backend.dispatchDock("pin", "../bad", "", false))
        checkEq("[TEST-003] real dispatchDock pins valid package", true to "dock_updated", backend.dispatchDock("pin", "com.example.video", "", false))
        check("[TEST-003] pinned package persisted in store", "com.example.video" in store.readState().layout.pinnedPackages)
        checkEq("[TEST-003] repeated pin returns dock_unchanged", true to "dock_unchanged", backend.dispatchDock("pin", "com.example.video", "", false))
        checkEq("[TEST-003] unpin removes package", true to "dock_updated", backend.dispatchDock("unpin", "com.example.video", "", false))
        check("[TEST-003] unpinned package removed from store", "com.example.video" !in store.readState().layout.pinnedPackages)

        val exportedJson = backend.exportBackupJson()
        val decodedExport = SettingsBackupCodec.decode(exportedJson, fallback = store.readState())
        check("[TEST-003] real exportBackupJson decodes back cleanly", decodedExport != null && decodedExport.appearance.homeMode == HomeMode.GRID)
        checkEq("[TEST-003] real importBackupJson rejects corrupt JSON", false to "invalid_backup", backend.importBackupJson("{not-valid"))

        // 6. [TEST-003] REAL statusJson, statusLiteJson, bridgeToPair & Router HTTP error-code propagation (BUG-033)
        val fullStatus = backend.statusJson()
        checkEq("[TEST-003] real statusJson ok", true, fullStatus["ok"])
        checkEq("[TEST-003] real statusJson version", APP_VERSION, fullStatus["version"])
        checkEq("[TEST-003] real statusJson homeMode", "GRID", fullStatus["homeMode"])
        val liteStatus = backend.statusLiteJson()
        checkEq("[TEST-003] real statusLiteJson ok", true, liteStatus["ok"])
        val httpStatus = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = auth))
        checkEq("[TEST-003] GET /api/status through realBackend HTTP 200", 200, httpStatus.status)
        check("[TEST-003] GET /api/status body contains version", httpStatus.body.toString(Charsets.UTF_8).contains(APP_VERSION))

        val bridgeToPair = LanWebRemoteBackend::class.java
            .getDeclaredMethod("bridgeToPair", RootBridgeClient.BridgeResult::class.java, String::class.java).apply { isAccessible = true }
        checkEq("[TEST-003] bridgeToPair propagates ok message", true to "key_sent", bridgeToPair.invoke(backend, RootBridgeClient.BridgeResult(true, ""), "key_sent"))
        checkEq("[TEST-003] bridgeToPair propagates bridge_fifo_missing", false to "bridge_fifo_missing", bridgeToPair.invoke(backend, RootBridgeClient.BridgeResult(false, "bridge_fifo_missing"), "key_sent"))
        checkEq("[TEST-003] bridgeToPair propagates bridge_not_running", false to "bridge_not_running", bridgeToPair.invoke(backend, RootBridgeClient.BridgeResult(false, "bridge_not_running"), "sleep_sent"))

        // Verify Router HTTP error-code mapping on real backend rejection codes + bridge/screenshot error propagation
        val rConfirm = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"reboot"}""".toByteArray()))
        check("[TEST-003] Router propagates confirm_required as HTTP 400", rConfirm.status == 400 && rConfirm.body.toString(Charsets.UTF_8).contains("confirm_required"))
        val rAfrBad = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":24,"w":100,"h":100}""".toByteArray()))
        check("[TEST-003] Router propagates invalid_afr_mode as HTTP 400", rAfrBad.status == 400 && rAfrBad.body.toString(Charsets.UTF_8).contains("invalid_afr_mode"))

        val errRouter = LanWebRemoteRouter(object : LanWebRemoteRouter.Backend by backend {
            override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> =
                if (action == "hdmi_sleep") false to "bridge_fifo_missing" else backend.dispatchAction(action, params)
            override fun captureScreenshotPng(): Pair<ByteArray?, String> = null to "screenshot_rate_limited"
        })
        val rBridge503 = errRouter.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"hdmi_sleep"}""".toByteArray()))
        check("[TEST-003] Router propagates bridge_fifo_missing as HTTP 503", rBridge503.status == 503 && rBridge503.body.toString(Charsets.UTF_8).contains("bridge_fifo_missing"))
        val rShot429 = errRouter.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = auth))
        check("[TEST-003] Router propagates screenshot_rate_limited as HTTP 429 + Retry-After", rShot429.status == 429 && rShot429.extraHeaders["Retry-After"] == "2")

        checkEq("[TEST-003] URL scheme rejects javascript:", null, WebRemoteProtocol.validateOpenUrl("javascript:alert(1)").first)
        checkEq("[TEST-003] URL scheme accepts https:", "https://example.com/watch?v=1", WebRemoteProtocol.validateOpenUrl("https://example.com/watch?v=1").first)

        testWave42B1BackendAndFeatures()
        testWave42B1LifecyclePoliciesAndWiring()
        testWave42B1DataContractsAndTestHygiene()
        testWave5R1Remediation()
        testBug057StatusLiteIncludesUptimeSec()
        testProto005StatusLiteRebootUptimeDroppedContract()
        testBug058SelectWallpaperAtomicNoPrematureMutation()
        testConcurrency022PasteAckBarrierOrdering()
        testConcurrency023ScreenshotFastFailAndStalePngGuard()
        testConcurrency024BackupLockAtomicityAndSingleParse()
        testConcurrency025RemoteConfigRevalidationAndAtomicWallpaperStep()
        testConcurrency026CommitClipboardCancelAndInterruptibleLock()
        testPerf005FastPinLiteDiagAndDedupApps()
        testProto018FractionalAfrModesAndSnapping()
        testConcurrency021BackendShutdownGuardAndBoundedRetries()
        testQwFt02IdempotentMediaPlayPauseAndAppLabel()
        testQwFt03StatusTelemetryBridgeErrorBalAndNotifGranted()
        testCc7Bug080StatusUndoTargetAndNoFlicker()
        testCc7Bug082Http503OnSyncCommitFailure()
        testCc7Concurrency042WallpaperScanOutsideStoreLock()
        testCc7Concurrency008BackendHdmiWakeCancelsDelayedSleep()
        testCc7Bug009BackendAppInfoRejectsInvalidOrMissingPackage()
        testCc7Bug013BackendRoutesMediaViaSsotMediaSessionBridge()
        testCc7Arch001PinEncapsulationNoProGuardHackAndVersionSync()
        testCc7Arch002EncapsulateFifoOpsAndRemoveDuplicateBridgeSink()
        testCc7Proto004AfrRoutesThroughRootBridgeWithErrnoFidelity()
        testCc7Concurrency018PasteBackpressurePreventsPoolStarvation()
        testCc7Concurrency022ProductionPasteNonceAndAckFailurePropagation()
        testCc7Proto005TypedAwaitPasteAckHttpContractAndHtmlErrMap()
        testCc7Proto017ScreenshotErrVocabEndToEndAndShutdownGuards()
        testCc7Concurrency023SaveWallpaperValidationAtomicCommitAndZeroWrites()
        testCc7Concurrency024SupersededHomeRetryCallbacksNeverFire()
        testCc7Bug025ReusePortForegroundAndLatestStartIdNoDuplicateStatus()
        testCc7Bug026OnCreateForegroundAbortAndStaleOnDestroyOwnerGate()
        testCc7Concurrency019CrossInstanceTeardownStartupBarrierNoBindException()
        testCc7Concurrency020ExecutorRejectAndFactoryThrowStopForeground()
        testCc7Concurrency021StartupFatalStopBeforePublishNeverLeavesZombie()
        testCc7P42Sec010FailClosedPasteAckGuard()
        testCc7P42Concurrency025UnifiedCompanionStatusLockAndSyncRunning()
        testCc7P42Bug024OnStartCommandStopsSelfWhenCreateAborted()
        testCc7P42Bug025ScreenshotCleanupAndInodeFileKeyFreshness()
        testCc7P42Bug026ReadLiteWifiRssiUnderActiveVpnAndInvalidRssiFallback()
        testCc7P42Bug063AfrApi33SdkGuard()
        testCc7P42Proto015ForegroundChannelImportanceLowAndLegacyCleanup()
        testCc7P42FeatQw03BackendVolumeSetPercentAndLevelCompat()
        testCc7P42Bug060AndConcurrency004HdmiWakeAndMidFadeWake()
        testCc7P42Bug004RemoteBackupImportRollbackStampsBootId()
        testCc7P42UxQw03BackendDryRunAndUndoSummaryStatus()
        testCc7P42UxQw04ServiceErrorRussianHintsAndContext()
        testCc7P42FeatQw02AppearanceParityOledBlackoutAndPotdRefresh()
        testCc7P42FeatQw04SolarNightScheduleStatusAndConfigZeroHttp()

        println("LanWebRemoteBackendTest: $passed passed, $failed failed")
        if (failed > 0) System.exit(1)
    }

    private fun testWave42B1BackendAndFeatures() {
        val tmpRoot = Files.createTempDirectory("ambient_b1_backend_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val events = ArrayList<RemoteEvent>()
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { ev -> events.add(ev); true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // [FEAT-002] Backup rollback + backupUndoAvailable in statusJson + TV Settings rollback wiring
            checkEq("[FEAT-002] statusJson reports backupUndoAvailable=false initially", false, backend.statusJson()["backupUndoAvailable"])
            val rbEmpty = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup/rollback", headers = auth))
            check("[FEAT-002] POST /api/backup/rollback returns 400 undo_unavailable when no undo", rbEmpty.status == 400 && rbEmpty.body.toString(Charsets.UTF_8).contains("undo_unavailable"), rbEmpty.body.toString(Charsets.UTF_8))

            store.updateAppearance { it.copy(homeMode = HomeMode.DOCK, dimPercent = 15) }
            val importedJson = SettingsBackupCodec.encode(store.readState().copy(appearance = store.readState().appearance.copy(homeMode = HomeMode.GRID, dimPercent = 50)))
            val impResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = importedJson.toByteArray(Charsets.UTF_8)))
            checkEq("[FEAT-002] POST /api/backup HTTP 200", 200, impResp.status)
            checkEq("[FEAT-002] store updated to GRID/50 after import", HomeMode.GRID, store.readState().appearance.homeMode)
            checkEq("[FEAT-002] statusJson reports backupUndoAvailable=true after import", true, backend.statusJson()["backupUndoAvailable"])
            val rbOk = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup/rollback", headers = auth))
            check("[FEAT-002] POST /api/backup/rollback HTTP 200 backup_rolled_back", rbOk.status == 200 && rbOk.body.toString(Charsets.UTF_8).contains("backup_rolled_back"), rbOk.body.toString(Charsets.UTF_8))
            checkEq("[FEAT-002] rollback restores pre-import homeMode=DOCK", HomeMode.DOCK, store.readState().appearance.homeMode)
            checkEq("[FEAT-002] rollback restores pre-import dimPercent=15", 15, store.readState().appearance.dimPercent)
            val extraSrc = readLauncherFile("src/com/will/ambienthome/SettingsExtraHelper.kt")
            check("[FEAT-002] SettingsExtraHelper wires 1-click Pre-Import Backup Rollback", extraSrc.contains("rowBackupRollback") && extraSrc.contains("restorePreImportUndo") && extraSrc.contains("hasPreImportUndo"))

            // [FEAT-003] Uploaded Wallpaper Manager endpoints (list / select / delete + path traversal guard)
            val png1 = makeValidPng(128)
            val png2 = makeValidPng(160)
            val up1 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "scene_a.png"), body = png1))
            val up2 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "scene_b.png"), body = png2))
            checkEq("[FEAT-003] upload scene_a.png HTTP 200", 200, up1.status)
            checkEq("[FEAT-003] upload scene_b.png HTTP 200", 200, up2.status)
            val listResp = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/wallpapers", headers = auth))
            val listBody = listResp.body.toString(Charsets.UTF_8)
            check("[FEAT-003] GET /api/wallpapers lists both uploaded files", listResp.status == 200 && listBody.contains("scene_a.png") && listBody.contains("scene_b.png"), listBody)
            events.clear()
            val selResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper/select", headers = auth, body = """{"name":"scene_a.png"}""".toByteArray()))
            check("[FEAT-003][ARCH-009] POST /api/wallpaper/select HTTP 200", selResp.status == 200 && RemoteEvent.WALLPAPER_UPLOADED in events, selResp.body.toString(Charsets.UTF_8))
            val travResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper/delete", headers = auth, body = """{"name":"../evil.png"}""".toByteArray()))
            checkEq("[FEAT-003] POST /api/wallpaper/delete rejects path traversal -> 400", 400, travResp.status)
            val delResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper/delete", headers = auth, body = """{"name":"scene_a.png"}""".toByteArray()))
            checkEq("[FEAT-003] POST /api/wallpaper/delete HTTP 200", 200, delResp.status)
            val listAfter = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/wallpapers", headers = auth)).body.toString(Charsets.UTF_8)
            check("[FEAT-003] deleted wallpaper removed from GET /api/wallpapers", !listAfter.contains("scene_a.png") && listAfter.contains("scene_b.png"), listAfter)
            val delAgain = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper/delete", headers = auth, body = """{"name":"scene_a.png"}""".toByteArray()))
            checkEq("[FEAT-003] deleting missing wallpaper returns 400", 400, delAgain.status)

            // [BUG-079][BUG-082] <64B valid-magic upload rejected as 400 invalid_image_magic before storage
            val tinyPng = makeValidPng(16)
            val tinyResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "tiny.png"), body = tinyPng))
            check("[BUG-079][BUG-082] 16B valid-magic PNG returns 400 invalid_image_magic", tinyResp.status == 400 && tinyResp.body.toString(Charsets.UTF_8).contains("invalid_image_magic"), tinyResp.body.toString(Charsets.UTF_8))
            val directTiny = backend.saveWallpaper("tiny.png", tinyPng)
            checkEq("[BUG-079][BUG-082] direct backend.saveWallpaper(16B) returns invalid_image_magic", false to "invalid_image_magic", directTiny)

            // [BUG-057][BUG-083] Redundant RootBridgeClient.isAvailable() prechecks removed -> exact error propagation
            val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
            val fifoFile = File(filesDir, "remote.fifo").apply { writeText("not-a-fifo") }
            try {
                for ((errKind, expectedCode) in listOf(
                    RootBridgeClient.FifoError.EACCES to "bridge_permission_denied",
                    RootBridgeClient.FifoError.EAGAIN to "bridge_busy",
                    RootBridgeClient.FifoError.ENXIO to "bridge_not_running"
                )) {
                    withTestFifoOps(object : RootBridgeClient.FifoOps {
                        override fun precheck(fifo: File): String? = null
                        override fun lstatIsFifo(path: String): Boolean = true
                        override fun openWriteNonBlockNoFollow(path: String): Any = throw RootBridgeClient.FifoErrnoException(errKind, 1)
                        override fun fstatIsFifo(handle: Any): Boolean = true
                        override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                        override fun close(handle: Any) {}
                        override fun probeWriteNonBlockNoFollow(path: String): Boolean = false
                    }) {
                        val shotRes = backend.captureScreenshotPng()
                        checkEq("[BUG-057][BUG-083] captureScreenshotPng propagates $expectedCode unmasked", expectedCode, shotRes.second)
                    }
                }
                withTestFifoOps(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = "bridge_not_fifo"
                    override fun lstatIsFifo(path: String): Boolean = false
                    override fun openWriteNonBlockNoFollow(path: String): Any = error("unused")
                    override fun fstatIsFifo(handle: Any): Boolean = false
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = 0
                    override fun close(handle: Any) {}
                    override fun probeWriteNonBlockNoFollow(path: String): Boolean = false
                }) {
                    checkEq("[BUG-057][BUG-083] captureScreenshotPng propagates bridge_not_fifo unmasked", "bridge_not_fifo", backend.captureScreenshotPng().second)
                }
            } finally {
                fifoFile.delete()
            }
            check("[BUG-057] dispatchKeyOrText has no redundant isAvailable() precheck", !backendSrc.contains("if (!RootBridgeClient.isAvailable(appCtx)) return true to \"copied_only\""))
            check("[BUG-083] captureScreenshotPng has no redundant isAvailable() precheck", !backendSrc.contains("if (!RootBridgeClient.isAvailable(appCtx)) return null to \"bridge_fifo_missing\""))

            // [PROTO-026] LanWebRemoteBackend.openUrl normalizes scheme
            check("[PROTO-026] LanWebRemoteBackend.openUrl uses normalizeScheme()", backendSrc.contains("normalizeScheme()"))

            // [BUG-084] LanWebRemoteBackend.selectBestAfrDimensions filters out >4K/ultrawide/<480p modes
            val selectAfr = LanWebRemoteBackend::class.java.declaredMethods.firstOrNull { it.name == "selectBestAfrDimensions" && it.parameterCount == 4 }
            check("[BUG-084] LanWebRemoteBackend.selectBestAfrDimensions exists", selectAfr != null)
            if (selectAfr != null) {
                selectAfr.isAccessible = true
                val modes = listOf(Triple(7680, 4320, 24), Triple(5120, 2160, 24), Triple(320, 240, 24), Triple(3840, 2160, 24), Triple(1920, 1080, 24))
                checkEq("[BUG-084] skips 8K/ultrawide/tiny and selects 3840x2160", 3840 to 2160, selectAfr.invoke(backend, modes, 7680, 4320, 24))
                val onlyInvalid = listOf(Triple(7680, 4320, 24), Triple(5120, 2160, 24))
                checkEq("[BUG-084] falls back to 1920x1080 when all modes out-of-range", 1920 to 1080, selectAfr.invoke(backend, onlyInvalid, 7680, 4320, 24))
            }

            // [BUG-081][BUG-085] LanWebRemoteBackend.shutdown cancels pending openHomeAndNotify callbacks + LanWebRemoteService stopSelfResult(startId)
            val shutdownM = LanWebRemoteBackend::class.java.declaredMethods.firstOrNull { it.name == "shutdown" && it.parameterCount == 0 }
            val trackM = LanWebRemoteBackend::class.java.declaredMethods.firstOrNull { it.name == "trackPendingHomeTaskForTest" && it.parameterCount == 1 }
            val countM = LanWebRemoteBackend::class.java.declaredMethods.firstOrNull { it.name == "pendingHomeTaskCount" && it.parameterCount == 0 }
            check("[BUG-081][BUG-085] LanWebRemoteBackend exposes shutdown() & pending task tracking", shutdownM != null && trackM != null && countM != null)
            if (shutdownM != null && trackM != null && countM != null) {
                shutdownM.isAccessible = true; trackM.isAccessible = true; countM.isAccessible = true
                trackM.invoke(backend, Runnable {})
                trackM.invoke(backend, Runnable {})
                checkEq("[BUG-081][BUG-085] tracks pending home notify callbacks", 2, countM.invoke(backend))
                shutdownM.invoke(backend)
                checkEq("[BUG-081][BUG-085] shutdown() clears all pending home notify callbacks", 0, countM.invoke(backend))
            }
            val svcSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteService.kt")
            check("[BUG-081][BUG-085] LanWebRemoteService uses stopSelfResult(startId) and backend.shutdown()", svcSrc.contains("stopSelfResult(") && !svcSrc.contains("safeStopForeground(); stopSelf()") && svcSrc.contains("backend.shutdown()"))

            // [BUG-078] LanWebRemoteBackend honors Boolean return of openBluetoothSettings / openWifiSettings / openAndroidSettings
            check("[BUG-078] LanWebRemoteBackend checks Boolean return for settings actions",
                !backendSrc.contains("{ AudioDeviceObserver.openBluetoothSettings(appCtx); true to") &&
                !backendSrc.contains("{ AppRepository.openWifiSettings(appCtx); true to") &&
                !backendSrc.contains("{ AppRepository.openAndroidSettings(appCtx); true to"))

            // [PROTO-027] BAL eligibility check & root-bridge fallback (LanWebRemoteBackend + SleepTimerController)
            val balEval = LanWebRemoteBackend.Companion::class.java.declaredMethods.firstOrNull { it.name == "evaluateBalEligibility" && it.parameterCount == 3 }
            check("[PROTO-027] LanWebRemoteBackend.evaluateBalEligibility exists", balEval != null)
            if (balEval != null) {
                balEval.isAccessible = true
                checkEq("[PROTO-027] BAL false when all 3 flags false", false, balEval.invoke(LanWebRemoteBackend.Companion, false, false, false))
                checkEq("[PROTO-027] BAL true when visible activity", true, balEval.invoke(LanWebRemoteBackend.Companion, true, false, false))
                checkEq("[PROTO-027] BAL true when default ROLE_HOME", true, balEval.invoke(LanWebRemoteBackend.Companion, false, true, false))
                checkEq("[PROTO-027] BAL true when overlay granted", true, balEval.invoke(LanWebRemoteBackend.Companion, false, false, true))
            }
            val ctor6 = LanWebRemoteBackend::class.java.declaredConstructors.firstOrNull { it.parameterCount == 6 && it.parameterTypes[5] == Function0::class.java }
            check("[PROTO-027] LanWebRemoteBackend supports injectable balEligibleCheck", ctor6 != null)
            if (ctor6 != null) {
                val blockedBackend = ctor6.newInstance(ctx, store, unsafeAlloc(Handler::class.java), { _: RemoteEvent -> false }, { _: Boolean -> }, { false }) as LanWebRemoteBackend
                checkEq("[PROTO-027] dispatchApp returns bal_blocked_not_default_home when BAL blocked", false to "bal_blocked_not_default_home", blockedBackend.dispatchApp("launch", "com.example.tv"))
                checkEq("[PROTO-027] openUrl returns bal_blocked_not_default_home when BAL blocked", false to "bal_blocked_not_default_home", blockedBackend.openUrl("https://example.com", null))
                checkEq("[PROTO-027] open_wifi_settings returns bal_blocked_not_default_home when BAL blocked", false to "bal_blocked_not_default_home", blockedBackend.dispatchAction("open_wifi_settings", emptyMap()))
                checkEq("[PROTO-027] ambient_now returns bal_blocked_not_default_home when BAL blocked & no bridge", false to "bal_blocked_not_default_home", blockedBackend.dispatchAction("ambient_now", emptyMap()))
                val allowBackend = ctor6.newInstance(ctx, store, unsafeAlloc(Handler::class.java), { _: RemoteEvent -> false }, { _: Boolean -> }, { true }) as LanWebRemoteBackend
                checkEq("[BUG-078] open_wifi_settings returns false when AppRepository.openWifiSettings fails", false, allowBackend.dispatchAction("open_wifi_settings", emptyMap()).first)
            }
            val backendCodeNoComments = backendSrc
                .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
                .replace(Regex("//.*"), "")
            check("[PROTO-027] LanWebRemoteBackend has zero code reference to LanWebRemoteService (0-cycle DAG)", !backendCodeNoComments.contains("LanWebRemoteService"))
            val checkBal2 = LanWebRemoteBackend.Companion::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("checkBalEligible") && !it.name.endsWith("\$default") &&
                    it.parameterCount == 2 && it.parameterTypes[0] == Context::class.java && it.parameterTypes[1] == Function0::class.java
            }
            check("[PROTO-027] LanWebRemoteBackend.checkBalEligible accepts injectable hasUiListener", checkBal2 != null)
            val hasUiM = LanWebRemoteService.Companion::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("hasUiEventListener") && it.parameterCount == 0
            }
            if (checkBal2 != null && hasUiM != null) {
                checkBal2.isAccessible = true
                hasUiM.isAccessible = true
                LanWebRemoteService.setUiEventListener(null)
                try {
                    checkEq("[PROTO-027] checkBalEligible true when injected hasUiListener returns true", true, checkBal2.invoke(LanWebRemoteBackend.Companion, ctx, { true }))
                    checkEq("[PROTO-027] checkBalEligible false when injected hasUiListener returns false", false, checkBal2.invoke(LanWebRemoteBackend.Companion, ctx, { false }))
                    LanWebRemoteService.setUiEventListener { }
                    checkEq("[PROTO-027] checkBalEligible ignores global LanWebRemoteService when injected lambda returns false", false, checkBal2.invoke(LanWebRemoteBackend.Companion, ctx, { false }))
                    checkEq("[PROTO-027] checkBalEligible true via injected LanWebRemoteService::hasUiEventListener when listener attached", true, checkBal2.invoke(LanWebRemoteBackend.Companion, ctx, { hasUiM.invoke(LanWebRemoteService.Companion) as Boolean }))
                    checkEq("[PROTO-027] default backend does not secretly query LanWebRemoteService", false to "bal_blocked_not_default_home", backend.openUrl("https://example.com", null))
                } finally {
                    LanWebRemoteService.setUiEventListener(null)
                }
                checkEq("[PROTO-027] checkBalEligible false via injected LanWebRemoteService::hasUiEventListener when listener detached", false, checkBal2.invoke(LanWebRemoteBackend.Companion, ctx, { hasUiM.invoke(LanWebRemoteService.Companion) as Boolean }))
            }
            check("[PROTO-027] LanWebRemoteService injects ::hasUiEventListener into LanWebRemoteBackend.checkBalEligible",
                svcSrc.contains("balEligibleCheck = { LanWebRemoteBackend.checkBalEligible(applicationContext, ::hasUiEventListener) }"))
            val sleepBal = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("evaluateBlackoutBalFallback") && it.parameterCount == 3 }
            check("[PROTO-027] SleepTimerController.evaluateBlackoutBalFallback exists", sleepBal != null)
            if (sleepBal != null) {
                sleepBal.isAccessible = true
                checkEq("[PROTO-027] SleepTimer BAL eligible -> started", "started", sleepBal.invoke(SleepTimerController, true, { false }, { true }))
                checkEq("[PROTO-027] SleepTimer BAL blocked + bridge HOME -> bridge_home", "bridge_home", sleepBal.invoke(SleepTimerController, false, { true }, { true }))
                checkEq("[PROTO-027] SleepTimer BAL blocked + no bridge -> bal_blocked", "bal_blocked", sleepBal.invoke(SleepTimerController, false, { false }, { true }))
            }

            // [BUG-094] LanWebRemoteBackend.dispatchDock enforces 512 limit with dock_limit_exceeded -> HTTP 400
            val full512 = (1..512).map { "com.cap.app$it" }
            store.updateAppsLayout { AppsLayoutState(pinnedPackages = full512) }
            val capPin = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/dock", headers = auth, body = """{"op":"pin","package":"com.cap.extra"}""".toByteArray()))
            check("[BUG-094] POST /api/dock pin at 512 returns 400 dock_limit_exceeded", capPin.status == 400 && capPin.body.toString(Charsets.UTF_8).contains("dock_limit_exceeded"), capPin.body.toString(Charsets.UTF_8))
            store.updateAppsLayout { AppsLayoutState(hiddenPackages = full512.toSet()) }
            val capHide = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/dock", headers = auth, body = """{"op":"hide","package":"com.cap.extra"}""".toByteArray()))
            check("[BUG-094] POST /api/dock hide at 512 returns 400 dock_limit_exceeded", capHide.status == 400 && capHide.body.toString(Charsets.UTF_8).contains("dock_limit_exceeded"), capHide.body.toString(Charsets.UTF_8))

            // [BUG-055][BUG-059][BUG-093] WpRequestKey index + WallpaperRepository.playlistSize SSOT + TV==Web pin order
            val wpKeyCls = WallpaperController::class.java.declaredClasses.firstOrNull { it.simpleName == "WpRequestKey" }
            check("[BUG-055][BUG-059] WallpaperController.WpRequestKey includes index field", wpKeyCls?.declaredFields?.any { it.name == "index" } == true)
            val plSizeM = WallpaperRepository::class.java.declaredMethods.firstOrNull { it.name == "playlistSize" && it.parameterCount == 2 }
            check("[BUG-093] WallpaperRepository.playlistSize(ctx, source) SSOT exists", plSizeM != null)
            if (plSizeM != null) {
                checkEq("[BUG-093] playlistSize(BUILTIN) == 5", 5, plSizeM.invoke(WallpaperRepository, ctx, WallpaperSource.BUILTIN))
                checkEq("[BUG-093] playlistSize(GRADIENT) == 3", 3, plSizeM.invoke(WallpaperRepository, ctx, WallpaperSource.GRADIENT))
            }
            check("[BUG-093] LanWebRemoteBackend.stepWallpaper delegates to WallpaperRepository.playlistSize", backendSrc.contains("WallpaperRepository.playlistSize("))
            checkEq("[BUG-093] TV togglePinnedPackage appends matching Web applyDockOp", listOf("com.a.one", "com.b.two", "com.c.three"), togglePinnedPackage(listOf("com.a.one", "com.b.two"), "com.c.three"))

            // [PROTO-029] Unified package-name validator + AppRepository.launch SSOT
            checkEq("[PROTO-029] RootBridgeClient rejects 123.456", false, RootBridgeClient.isAllowedForceStopPackage("123.456"))
            val rbSrc = readLauncherFile("src/com/will/ambienthome/data/RootBridgeClient.kt")
            check("[PROTO-029] RootBridgeClient delegates package validation to WebRemoteProtocol.isValidPackageName", rbSrc.contains("WebRemoteProtocol.isValidPackageName("))
            val mainSrc = readLauncherFile("src/com/will/ambienthome/MainActivity.kt")
            check("[PROTO-029] LanWebRemoteBackend & MainActivity delegate app launch to AppRepository", backendSrc.contains("AppRepository.launchByPackage(") && mainSrc.contains("AppRepository.launchByPackage("))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testWave42B1LifecyclePoliciesAndWiring() {
        val mainSrc = readLauncherFile("src/com/will/ambienthome/MainActivity.kt")
        val featSrc = readLauncherFile("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        val setSrc = readLauncherFile("src/com/will/ambienthome/SettingsActivity.kt")
        val extraSrc = readLauncherFile("src/com/will/ambienthome/SettingsExtraHelper.kt")
        val svcSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteService.kt")

        // [BUG-060][BUG-067][BUG-073][BUG-074] SafeDialogSlot rejects unshown ghost Dialog (isShownCheck / null)
        val slotCtor4 = SafeDialogSlot::class.java.declaredConstructors.firstOrNull { it.parameterCount == 4 && it.parameterTypes[3] == Function1::class.java }
        check("[BUG-060][BUG-067][BUG-073][BUG-074] SafeDialogSlot exposes isShownCheck constructor", slotCtor4 != null)
        if (slotCtor4 != null) {
            var idleResets = 0
            @Suppress("UNCHECKED_CAST")
            val slot = slotCtor4.newInstance({ _: String -> }, { _: Throwable -> }, { idleResets++ }, { _: String -> false }) as SafeDialogSlot<String>
            val res = slot.show({ true }) { "unshown-ghost" }
            checkEq("[BUG-060][BUG-067] failed safeShow returns null", null, res)
            checkEq("[BUG-060][BUG-073] SafeDialogSlot.isShowing remains false after failed show", false, slot.isShowing)
            checkEq("[BUG-060][BUG-074] SafeDialogSlot.active cleared & onIdleReset invoked", true, slot.active == null && idleResets == 1)
        }
        check("[BUG-060][BUG-067] MainActivity & SettingsActivity wire isShownCheck with isShowing", mainSrc.contains("isShownCheck") && mainSrc.contains(".isShowing") && setSrc.contains("isShownCheck") && setSrc.contains(".isShowing"))

        // [BUG-061] MainActivity.refreshAppsAsync preserves allApps & lastPkgSeq when queryComplete==false
        val commit5 = AppRefreshTracker::class.java.declaredMethods.firstOrNull { it.name == "commitLoaded" && it.parameterCount == 5 }
        check("[BUG-061] AppRefreshTracker.commitLoaded accepts queryComplete parameter", commit5 != null)
        if (commit5 != null) {
            val tr = AppRefreshTracker()
            val t1 = tr.beginRefresh(false, WolTarget(), hasApps = false)
            checkEq("[BUG-061] commitLoaded(queryComplete=true) advances lastPkgSeq", true, commit5.invoke(tr, t1.gen, 7, WolTarget(), AppsLayoutState(), true))
            checkEq("[BUG-061] lastPkgSeq == 7 after complete load", 7, tr.lastPkgSeq)
            val t2 = tr.beginRefresh(false, WolTarget(), hasApps = true)
            checkEq("[BUG-061] commitLoaded(queryComplete=false) refuses commit", false, commit5.invoke(tr, t2.gen, 9, WolTarget(), AppsLayoutState(), false))
            checkEq("[BUG-061] lastPkgSeq preserved at 7 on incomplete load", 7, tr.lastPkgSeq)
        }
        val loadStatusM = AppRepository::class.java.declaredMethods.firstOrNull { it.name.startsWith("loadAllWithStatus") && it.parameterCount == 2 }
        check("[BUG-061] AppRepository.loadAllWithStatus exists & wired in MainActivity", loadStatusM != null && mainSrc.contains("loadAllWithStatus("))

        // [BUG-062][BUG-070] Synchronous pre_import_undo before store mutation + unified dialog generation
        check("[BUG-062][BUG-070] executeBackupImportOrdered helper exists", hasPolicyMethod("executeBackupImportOrdered", 2))
        if (hasPolicyMethod("executeBackupImportOrdered", 2)) {
            val trace = ArrayList<String>()
            val okPair = invokePolicyMethod("executeBackupImportOrdered", { trace.add("undo"); true }, { trace.add("apply"); "applied" }) as Pair<*, *>
            checkEq("[BUG-062][BUG-070] undo executes strictly before apply", listOf("undo", "apply"), trace)
            checkEq("[BUG-062][BUG-070] ordered import returns ok", true to "applied", okPair)
            val failTrace = ArrayList<String>()
            val failPair = invokePolicyMethod("executeBackupImportOrdered", { failTrace.add("undo_fail"); false }, { failTrace.add("apply_must_not_run"); "bad" }) as Pair<*, *>
            checkEq("[BUG-062][BUG-070] failed undo aborts applyImport", listOf("undo_fail"), failTrace)
            checkEq("[BUG-062][BUG-070] failed undo returns false", false to null, failPair)
        }
        check("[BUG-062][BUG-070] SettingsExtraHelper uses executeBackupImportOrdered & unified host.nextDialogGen()",
            extraSrc.contains("executeBackupImportOrdered(") && !extraSrc.contains("private val backupGen") && !extraSrc.contains("ioRunner { SettingsBackupCodec.savePreImportUndo(appCtx, preImport) }"))

        // [BUG-063] ConnectivityRecoveryTracker handles cold-boot offline-to-online race for Weather AND ONLINE_DAILY without 45-min gap
        val connCls = try { Class.forName("com.will.ambienthome.ConnectivityRecoveryTracker") } catch (_: Throwable) { null }
        check("[BUG-063] ConnectivityRecoveryTracker exists", connCls != null)
        if (connCls != null) {
            val tracker = connCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val markM = connCls.getDeclaredMethod("markOnlineDataNeeded").apply { isAccessible = true }
            val statusM = connCls.getDeclaredMethod("onStatusRead", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            markM.invoke(tracker)
            checkEq("[BUG-063] cold-boot pending online triggers immediate recovery on first online=true", true, statusM.invoke(tracker, true))
            checkEq("[BUG-063] steady online->online does not spuriously re-trigger", false, statusM.invoke(tracker, true))
            checkEq("[BUG-063] transition to offline returns false", false, statusM.invoke(tracker, false))
            checkEq("[BUG-063] offline->online recovery returns true", true, statusM.invoke(tracker, true))
        }
        check("[BUG-063] isOnlineDataMissing policy covers Weather AND ONLINE_DAILY", hasPolicyMethod("isOnlineDataMissing", 3))
        if (hasPolicyMethod("isOnlineDataMissing", 3)) {
            val defState = LauncherState()
            val dailyNoWeather = defState.copy(appearance = defState.appearance.copy(wallpaperSource = WallpaperSource.ONLINE_DAILY))
            val weatherOnly = defState.copy(features = defState.features.copy(weather = WeatherConfig("Москва", 55.75, 37.62)))
            val bothState = dailyNoWeather.copy(features = weatherOnly.features)
            checkEq("[BUG-063] BUILTIN + no weather -> false", false, invokePolicyMethod("isOnlineDataMissing", defState, false, false))
            checkEq("[BUG-063] ONLINE_DAILY + weather disabled + no daily file -> true", true, invokePolicyMethod("isOnlineDataMissing", dailyNoWeather, false, false))
            checkEq("[BUG-063] ONLINE_DAILY + weather disabled + cached daily file -> false", false, invokePolicyMethod("isOnlineDataMissing", dailyNoWeather, false, true))
            checkEq("[BUG-063] BUILTIN + weather configured + no snapshot -> true", true, invokePolicyMethod("isOnlineDataMissing", weatherOnly, false, false))
            checkEq("[BUG-063] BUILTIN + weather configured + has snapshot -> false", false, invokePolicyMethod("isOnlineDataMissing", weatherOnly, true, false))
            checkEq("[BUG-063] ONLINE_DAILY + weather loaded + daily missing -> true", true, invokePolicyMethod("isOnlineDataMissing", bothState, true, false))
            if (connCls != null) {
                val dailyTracker = connCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                val markM = connCls.getDeclaredMethod("markOnlineDataNeeded").apply { isAccessible = true }
                val statusM = connCls.getDeclaredMethod("onStatusRead", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                if (invokePolicyMethod("isOnlineDataMissing", dailyNoWeather, false, false) == true) markM.invoke(dailyTracker)
                checkEq("[BUG-063] ONLINE_DAILY cold-boot offline->online (weather off) triggers recovery", true, statusM.invoke(dailyTracker, true))
                checkEq("[BUG-063] ONLINE_DAILY second steady online poll does not re-trigger", false, statusM.invoke(dailyTracker, true))
            }
        }
        check("[BUG-063] MainActivity uses ConnectivityRecoveryTracker & marks ONLINE_DAILY via isOnlineDataMissing",
            mainSrc.contains("ConnectivityRecoveryTracker") && !mainSrc.contains("private var wasOffline") &&
            mainSrc.contains("isOnlineDataMissing(state, features.weatherSnapshot != null, wallpaperController.currentDailyFile != null)"))

        // [BUG-064] MainActivity.onResume() detects paused homeMode change
        check("[BUG-064] shouldForceHomeModeOnResume exists", hasPolicyMethod("shouldForceHomeModeOnResume", 4))
        if (hasPolicyMethod("shouldForceHomeModeOnResume", 4)) {
            val dock = LauncherState(appearance = LauncherState().appearance.copy(homeMode = HomeMode.DOCK))
            val grid = LauncherState(appearance = LauncherState().appearance.copy(homeMode = HomeMode.GRID))
            checkEq("[BUG-064] paused homeMode mutation forces mode even with null settingsPlan", true, invokePolicyMethod("shouldForceHomeModeOnResume", false, dock, grid, null))
            checkEq("[BUG-064] unchanged homeMode does not force", false, invokePolicyMethod("shouldForceHomeModeOnResume", false, dock, dock, null))
            checkEq("[BUG-064] first resume does not force without settingsPlan", false, invokePolicyMethod("shouldForceHomeModeOnResume", true, dock, grid, null))
        }
        check("[BUG-064] MainActivity captures prevState before store.readState() in onResume()", mainSrc.contains("val prevState = state") && mainSrc.contains("shouldForceHomeModeOnResume("))

        // [BUG-065] Weather 45-min refresh cadence never skips odd ticks
        check("[BUG-065] computeNextWeatherRefreshDelayMs exists", hasPolicyMethod("computeNextWeatherRefreshDelayMs", 4))
        if (hasPolicyMethod("computeNextWeatherRefreshDelayMs", 4)) {
            val ttl = 45L * 60_000L
            var simNow = 10_000L
            var allRefreshed = true
            for (tick in 0 until 5) {
                val fetchedAt = simNow + 2_500L // 2.5s network latency
                val delay = invokePolicyMethod("computeNextWeatherRefreshDelayMs", ttl, fetchedAt, fetchedAt, 1_500L) as Long
                val nextTickAt = fetchedAt + delay
                if (nextTickAt - fetchedAt < ttl) allRefreshed = false
                simNow = nextTickAt
            }
            check("[BUG-065] 5 consecutive 45m ticks with 2.5s latency all satisfy age >= TTL", allRefreshed)
        }
        check("[BUG-065] MainFeatureCoordinator schedules via computeNextWeatherRefreshDelayMs", featSrc.contains("computeNextWeatherRefreshDelayMs("))

        // [BUG-066][ARCH-009] planRemoteEvent(RemoteEvent.WALLPAPER_UPLOADED) preserves concurrent LauncherStore state diffs
        val s0 = LauncherState()
        val s1 = s0.copy(
            appearance = s0.appearance.copy(homeMode = HomeMode.GRID, ambientTimeoutMin = 10, clockStyle = AmbientClockStyle.ANALOG),
            layout = s0.layout.copy(pinnedPackages = listOf("com.x.app")),
            features = s0.features.copy(weather = WeatherConfig("Москва", 55.75, 37.62), night = s0.features.night.copy(mode = NightMode.ON))
        )
        val wpPlan = planRemoteEvent(RemoteEvent.WALLPAPER_UPLOADED, s0, s1, resumed = true, inAmbientMode = true)
        checkEq("[BUG-066] wallpaper_uploaded keeps wallpaperUploaded=true", true, wpPlan.wallpaperUploaded)
        checkEq("[BUG-066] wallpaper_uploaded preserves forceMode", true, wpPlan.forceMode)
        checkEq("[BUG-066] wallpaper_uploaded preserves forceWeatherRefresh", true, wpPlan.forceWeatherRefresh)
        checkEq("[BUG-066] wallpaper_uploaded preserves resetAmbientTimer", true, wpPlan.resetAmbientTimer)
        checkEq("[BUG-066] wallpaper_uploaded preserves needsLayoutReapplyOnly", true, wpPlan.needsLayoutReapplyOnly)
        checkEq("[BUG-066] wallpaper_uploaded preserves resyncAmbientClock", true, wpPlan.resyncAmbientClock)

        // [BUG-068][BUG-071][BUG-072][BUG-090] Sleep warning exits Ambient/Blackout synchronously; onUserActivity preserves HomeCanvasView wake guards & defers desync exit
        val sm = SleepBlackoutMachine()
        sm.onAudioBlackout(resumed = true)
        val warnM = SleepBlackoutMachine::class.java.declaredMethods.firstOrNull { it.name == "onSleepWarningActive" && it.parameterCount == 1 }
        val exitField = BlackoutDecision::class.java.declaredFields.firstOrNull { it.name == "exitAmbient" }?.apply { isAccessible = true }
        val deferExitField = BlackoutDecision::class.java.declaredFields.firstOrNull { it.name == "deferExitAmbient" }?.apply { isAccessible = true }
        check("[BUG-068][BUG-071][BUG-072] SleepBlackoutMachine.onSleepWarningActive exists", warnM != null)
        if (warnM != null) {
            val decWarn = warnM.invoke(sm, true) as BlackoutDecision
            check("[BUG-068][BUG-071][BUG-072] warningActive exits Ambient/Blackout synchronously", decWarn.handled && exitField?.getBoolean(decWarn) == true && !sm.inAmbientMode && !sm.ambientBlackout && !sm.audioBlackout)
        }
        sm.onAudioBlackout(resumed = true)
        val userDec = sm.onUserActivity()
        check("[BUG-068][BUG-090] onUserActivity clears blackout/inAmbientMode without synchronous exitAmbient", !sm.inAmbientMode && !sm.ambientBlackout && !sm.audioBlackout && exitField?.getBoolean(userDec) == false)
        check("[BUG-068][BUG-090] onUserActivity sets deferExitAmbient=true when waking from Ambient/Blackout", deferExitField != null && deferExitField.getBoolean(userDec))
        val nonAmbDec = sm.onUserActivity()
        check("[BUG-068][BUG-090] onUserActivity sets deferExitAmbient=false when already active", deferExitField != null && !deferExitField.getBoolean(nonAmbDec))
        // Simulate exact HomeCanvasView.onKeyDown / onTouchEvent wake order: USER_ACTIVITY runs BEFORE L275/L332 nav.ambientActive check
        val wakeSm = SleepBlackoutMachine()
        wakeSm.onRemoteAmbientNow(resumed = true)
        var simNavAmbient = true
        var deferredPosted = false
        val decCenter = wakeSm.onUserActivity()
        if (exitField?.getBoolean(decCenter) == true) simNavAmbient = false
        if (deferExitField?.getBoolean(decCenter) == true) deferredPosted = true
        val centerConsumedByWakeGuard = simNavAmbient
        if (simNavAmbient) simNavAmbient = false
        checkEq("[BUG-068][BUG-090] DPAD_CENTER wake keeps nav.ambientActive=true until L275 guard (no app launch)", true, centerConsumedByWakeGuard)
        checkEq("[BUG-068][BUG-090] DPAD_CENTER wake schedules deferred desync fallback", true, deferredPosted)
        // Simulate countdownBanner intercepting wake key in Audio Blackout (L269 returns before L275): deferred exit recovers cleanly
        wakeSm.onAudioBlackout(resumed = true)
        var bannerNavAmbient = true
        val decBannerWake = wakeSm.onUserActivity()
        if (exitField?.getBoolean(decBannerWake) == true) bannerNavAmbient = false
        val needsDeferred = deferExitField?.getBoolean(decBannerWake) == true
        // L269 countdownBanner branch returns early without calling setAmbientMode(false)
        if (needsDeferred && !wakeSm.inAmbientMode) bannerNavAmbient = false
        checkEq("[BUG-068][BUG-090] deferred exit recovers HomeCanvasView ambient desync after countdownBanner key", false, bannerNavAmbient)
        check("[BUG-068][BUG-072][BUG-090] MainActivity wires dec.exitAmbient, dec.deferExitAmbient, syncAmbientExitTask & onSleepWarningActive",
            mainSrc.contains("dec.exitAmbient") && mainSrc.contains("dec.deferExitAmbient") &&
            mainSrc.contains("syncAmbientExitTask") && mainSrc.contains("onSleepWarningActive("))

        // [BUG-069] SettingsActivity rowReconnectWifi captures diagGen at submission, not completion
        check("[BUG-069] shouldApplyWifiReconnectDiagnostics helper exists", hasPolicyMethod("shouldApplyWifiReconnectDiagnostics", 2))
        if (hasPolicyMethod("shouldApplyWifiReconnectDiagnostics", 2)) {
            val dg = GenerationGate()
            val submitGen = dg.next()
            val newerDiagGen = dg.next()
            checkEq("[BUG-069] stale reconnect does not overwrite newer diagnostics", false, invokePolicyMethod("shouldApplyWifiReconnectDiagnostics", dg, submitGen))
            checkEq("[BUG-069] newer loadDiagnosticsAsync token remains valid", true, dg.isCurrent(newerDiagGen))
        }
        val setSrcNorm = setSrc.replace("\r\n", "\n")
        check("[BUG-069] SettingsActivity rowReconnectWifi does not invalidate diagGen in completion callback",
            !setSrcNorm.contains("diagGen.invalidate()\n                    wifiActionNote") &&
            setSrcNorm.contains("shouldApplyWifiReconnectDiagnostics("))

        // [BUG-086] MainActivity.refreshAppsAsync short-circuits superseded localIo + debounces ACTION_PACKAGE_*
        check("[BUG-086] refreshAppsAsync checks appRefresh.isCurrent(ticket.gen) before heavy PM work", mainSrc.contains("if (!appRefresh.isCurrent(ticket.gen)) return@runLocalIo"))
        check("[BUG-086] MainActivity debounces rapid ACTION_PACKAGE_* bursts", mainSrc.contains("packageRefreshTask") && mainSrc.contains("schedulePackageRefresh("))

        // [BUG-088] Async Web Remote bind status callback (no premature 'Web-пульт включён' toast; onDestroy preserves lastStartError)
        val statusCls = LanWebRemoteService::class.java.declaredClasses.firstOrNull { it.simpleName == "ServerStatus" }
        val setStatusM = LanWebRemoteService.Companion::class.java.declaredMethods.firstOrNull { it.name == "setStatusListener" && it.parameterCount == 1 }
        val reportM = LanWebRemoteService.Companion::class.java.declaredMethods.firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
        check("[BUG-088] LanWebRemoteService exposes typed ServerStatus + setStatusListener", statusCls != null && setStatusM != null && reportM != null)
        if (statusCls != null && setStatusM != null && reportM != null) {
            val eventsLog = ArrayList<Any>()
            try {
                setStatusM.invoke(LanWebRemoteService.Companion, { s: Any -> eventsLog.add(s) })
                reportM.invoke(LanWebRemoteService.Companion, false, 8765, "Порт :8765 занят")
                val stObj = eventsLog.lastOrNull()
                val errF = statusCls.getDeclaredField("error").apply { isAccessible = true }
                val runF = statusCls.getDeclaredField("running").apply { isAccessible = true }
                check("[BUG-088] status listener receives bind failure asynchronously", stObj != null && runF.getBoolean(stObj) == false && errF.get(stObj) == "Порт :8765 занят")
                // Invoke REAL LanWebRemoteService.onDestroy() right after bind failure — MUST preserve lastStartError & NOT emit empty-error wipe
                val svcInst = unsafeAlloc(LanWebRemoteService::class.java)
                try { svcInst.onDestroy() } catch (_: Throwable) {}
                checkEq("[BUG-088] onDestroy preserves lastStartError after bind/fatal failure", "Порт :8765 занят", LanWebRemoteService.lastStartError)
                checkEq("[BUG-088] onDestroy emits zero spurious wipe events when already stopped", 1, eventsLog.size)
                // When OS stops an active running service directly, onDestroy clears isServerRunning and notifies listener
                reportM.invoke(LanWebRemoteService.Companion, true, 8765, "")
                eventsLog.clear()
                try { svcInst.onDestroy() } catch (_: Throwable) {}
                checkEq("[BUG-088] onDestroy stops active running status cleanly", false, LanWebRemoteService.isServerRunning)
                checkEq("[BUG-088] onDestroy emits stopped status when previously running", 1, eventsLog.size)
            } finally {
                setStatusM.invoke(LanWebRemoteService.Companion, null)
                reportM.invoke(LanWebRemoteService.Companion, false, 0, "")
            }
        }
        check("[BUG-088] UI does not prematurely toast 'Web-пульт включён' before async bind resolves",
            !featSrc.contains("toast(if (next.features.webRemote.enabled) \"Web-пульт включён\"") &&
            !extraSrc.contains("toast(if (next.features.webRemote.enabled) \"Web-пульт включён\"") &&
            svcSrc.contains("reportServerStatus("))

        // [BUG-089][BUG-092] WeatherSyncGuard compares lat/lon on same-name cities + planSettingsReturn.forceWeatherRefresh
        val wg = WeatherSyncGuard()
        val evict5 = WeatherSyncGuard::class.java.declaredMethods.firstOrNull { it.name == "shouldEvictCachedOnSwitch" && it.parameterCount == 5 }
        check("[BUG-089] WeatherSyncGuard.shouldEvictCachedOnSwitch supports lat/lon comparison", evict5 != null)
        if (evict5 != null) {
            val springMO = WeatherConfig("Springfield", 37.21, -93.29)
            checkEq("[BUG-089] same-name city with different lat/lon evicted", true, evict5.invoke(wg, "Springfield", springMO, false, 39.78, -89.65))
            checkEq("[BUG-089] same-name city with matching lat/lon kept", false, evict5.invoke(wg, "Springfield", springMO, false, 37.21, -93.29))
        }
        val weatherChangedState = s0.copy(features = s0.features.copy(weather = WeatherConfig("Казань", 55.79, 49.12)))
        val retPlan = planSettingsReturn(s0, weatherChangedState, rotateExtra = false, skipRefreshExtra = true, hasLoadedApps = true)
        val fwField = SettingsReturnPlan::class.java.declaredFields.firstOrNull { it.name == "forceWeatherRefresh" }?.apply { isAccessible = true }
        check("[BUG-089][BUG-092] SettingsReturnPlan.forceWeatherRefresh == true on weather city change", fwField != null && fwField.getBoolean(retPlan))
        val retSame = planSettingsReturn(s0, s0, rotateExtra = false, skipRefreshExtra = true, hasLoadedApps = true)
        check("[BUG-089][BUG-092] SettingsReturnPlan.forceWeatherRefresh == false when unchanged", fwField != null && !fwField.getBoolean(retSame))
        check("[BUG-089][BUG-092] MainActivity honors forceWeatherRefresh on resume", mainSrc.contains("forceWeatherRefresh"))

        // [BUG-091] ColdBootLaunchTracker handles pre-resume arrival & transient pause
        val bootCls = try { Class.forName("com.will.ambienthome.ColdBootLaunchTracker") } catch (_: Throwable) { null }
        check("[BUG-091] ColdBootLaunchTracker exists", bootCls != null)
        if (bootCls != null) {
            val bt = bootCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val shouldM = bootCls.getDeclaredMethod("shouldCheck", Boolean::class.javaPrimitiveType, String::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            val markM = bootCls.getDeclaredMethod("markChecking").apply { isAccessible = true }
            val abortM = bootCls.getDeclaredMethod("onCheckAborted").apply { isAccessible = true }
            val cancelM = bootCls.getDeclaredMethod("onUserCancelled").apply { isAccessible = true }
            checkEq("[BUG-091] pre-resume arrival defers check (resumed=false)", false, shouldM.invoke(bt, true, "com.tv.app", true, false))
            checkEq("[BUG-091] onResume with apps loaded triggers check", true, shouldM.invoke(bt, true, "com.tv.app", true, true))
            markM.invoke(bt)
            checkEq("[BUG-091] in-flight suppresses duplicate check", false, shouldM.invoke(bt, true, "com.tv.app", true, true))
            abortM.invoke(bt)
            checkEq("[BUG-091] transient pause abort allows retry on next resume", true, shouldM.invoke(bt, true, "com.tv.app", true, true))
            cancelM.invoke(bt)
            checkEq("[BUG-091] user cancel settles tracker permanently", false, shouldM.invoke(bt, true, "com.tv.app", true, true))
        }
        check("[BUG-091] MainFeatureCoordinator & MainActivity wire ColdBootLaunchTracker on resume", featSrc.contains("ColdBootLaunchTracker") && mainSrc.contains("checkColdBootAutoLaunch"))

        // [PROTO-030] No unnecessary READ_MEDIA_IMAGES prompt + Environment.getExternalStoragePublicDirectory
        check("[PROTO-030] shouldPromptMediaPermission policy exists", hasPolicyMethod("shouldPromptMediaPermission", 4))
        if (hasPolicyMethod("shouldPromptMediaPermission", 4)) {
            checkEq("[PROTO-030] skips prompt when uploaded_wallpapers non-empty", false, invokePolicyMethod("shouldPromptMediaPermission", WallpaperSource.CUSTOM, false, 2, true))
            checkEq("[PROTO-030] skips prompt when not explicitly opted in", false, invokePolicyMethod("shouldPromptMediaPermission", WallpaperSource.ALL, false, 0, false))
            checkEq("[PROTO-030] prompts only on explicit opt-in with 0 uploads and no perm", true, invokePolicyMethod("shouldPromptMediaPermission", WallpaperSource.CUSTOM, false, 0, true))
        }
        val wpRepoSrc = readLauncherFile("src/com/will/ambienthome/data/WallpaperRepository.kt")
        check("[PROTO-030] SettingsActivity uses shouldPromptMediaPermission", setSrc.contains("shouldPromptMediaPermission("))
        check("[PROTO-030] WallpaperRepository uses Environment.getExternalStoragePublicDirectory", wpRepoSrc.contains("getExternalStoragePublicDirectory(") && !wpRepoSrc.contains("\"/sdcard/Pictures/Wallpapers\""))
    }

    private fun testWave42B1DataContractsAndTestHygiene() {
        val svcSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteService.kt")
        val setSrc = readLauncherFile("src/com/will/ambienthome/SettingsActivity.kt")
        val sleepSrc = readLauncherFile("src/com/will/ambienthome/data/SleepTimerController.kt")
        val backupSrc = readLauncherFile("src/com/will/ambienthome/data/SettingsBackupCodec.kt")
        val extraSrc = readLauncherFile("src/com/will/ambienthome/SettingsExtraHelper.kt")

        // [BUG-053][BUG-054][BUG-080][BUG-087] SleepTimerController blank-bootId preservation + atomic snooze + restoreIfNeeded in Service & Settings
        val rehydM = SleepTimerController::class.java.declaredMethods.firstOrNull { it.name.startsWith("rehydrateFromPrefs") && it.parameterCount == 4 }
        check("[BUG-053][BUG-054] SleepTimerController.rehydrateFromPrefs exists", rehydM != null)
        if (rehydM != null) {
            rehydM.isAccessible = true
            val sp = InMemoryPrefs()
            SleepTimerController.persistDeadline(sp, 500_000L, "boot-abc", 3L)
            rehydM.invoke(SleepTimerController, sp, "", 100_000L, false)
            checkEq("[BUG-053][BUG-054] blank bootId preserves persisted deadline without wiping", 500_000L, sp.getLong("deadline_ms", 0L))
            rehydM.invoke(SleepTimerController, sp, "boot-other", 100_000L, true)
            checkEq("[BUG-053][BUG-054] alreadyArmed re-entry preserves persisted deadline without wiping", 500_000L, sp.getLong("deadline_ms", 0L))
            val resOk = rehydM.invoke(SleepTimerController, sp, "boot-abc", 100_000L, false) as Pair<*, *>?
            checkEq("[BUG-053][BUG-054] matching bootId restores persisted deadline", 500_000L to 3L, resOk)
        }
        checkEq("[BUG-053][BUG-054] snooze overflow clamped safely via Long math", 240, SleepTimerController.computeSnoozeTargetMinutes(true, Int.MAX_VALUE, Int.MAX_VALUE))
        check("[BUG-053][BUG-054] SleepTimerController.snooze runs under stateLock with rehydration", sleepSrc.contains("fun snooze(") && sleepSrc.contains("synchronized(stateLock)") && !sleepSrc.contains("fun snooze(ctx: Context, addMinutes: Int = 15): Int = currentState().let"))
        check("[BUG-053][BUG-054][BUG-080] LanWebRemoteService.onCreate calls SleepTimerController.restoreIfNeeded", svcSrc.contains("SleepTimerController.restoreIfNeeded("))
        check("[BUG-053][BUG-054][BUG-087] SettingsActivity calls SleepTimerController.restoreIfNeeded", setSrc.contains("SleepTimerController.restoreIfNeeded("))

        // [BUG-056][BUG-058] LanWebRemoteServer fatal acceptLoop shuts down pools & invokes onFatalStop callback
        val srvCtor8 = LanWebRemoteServer::class.java.declaredConstructors.firstOrNull { it.parameterCount == 8 }
        check("[BUG-056][BUG-058] LanWebRemoteServer exposes onFatalStop callback constructor", srvCtor8 != null)
        if (srvCtor8 != null) {
            val fatalLatch = CountDownLatch(1)
            val fatalReason = AtomicReference<String>("")
            val stubBackend = object : LanWebRemoteRouter.Backend {
                override fun currentPin() = "654321"
                override fun htmlShell() = ByteArray(0)
                override fun statusJson() = mapOf("ok" to true)
                override fun dispatchKeyOrText(keyCode: Int?, text: String?) = true to "ok"
                override fun dispatchApp(action: String, pkg: String) = true to "ok"
                override fun dispatchAction(action: String, params: Map<String, Any?>) = true to "ok"
                override fun saveWallpaper(safeFileName: String, bytes: ByteArray) = true to "ok"
            }
            val srv = srvCtor8.newInstance(0, LanWebRemoteRouter(stubBackend), 1000, 1000L, 1000L, 2, 4, { err: String -> fatalReason.set(err); fatalLatch.countDown() }) as LanWebRemoteServer
            try {
                checkEq("[BUG-056][BUG-058] fatal-stop test server started", true, srv.start())
                val ssField = LanWebRemoteServer::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
                val wpField = LanWebRemoteServer::class.java.getDeclaredField("workerPool").apply { isAccessible = true }
                val rpField = LanWebRemoteServer::class.java.getDeclaredField("rejectPool").apply { isAccessible = true }
                val ss = ssField.get(srv) as? ServerSocket
                ss?.close()
                check("[BUG-056][BUG-058] onFatalStop callback invoked on unexpected ServerSocket close", fatalLatch.await(3, TimeUnit.SECONDS))
                checkEq("[BUG-056][BUG-058] server.isRunning() reset to false", false, srv.isRunning())
                checkEq("[BUG-056][BUG-058] workerPool shut down on fatal acceptLoop exit", true, (wpField.get(srv) as ThreadPoolExecutor).isShutdown)
                checkEq("[BUG-056][BUG-058] rejectPool shut down on fatal acceptLoop exit", true, (rpField.get(srv) as ThreadPoolExecutor).isShutdown)
            } finally {
                srv.stop()
            }
        }
        check("[BUG-056][BUG-058] LanWebRemoteService wires onFatalStop -> stopSelfResult", svcSrc.contains("onFatalStop") && svcSrc.contains("handleFatalServerStop"))
        // [BUG-056][BUG-058] LanWebRemoteService tracks latestStartId across repeated onStartCommand calls (no stale-startId zombie FGS)
        val latestIdField = LanWebRemoteService::class.java.declaredFields.firstOrNull { it.name == "latestStartId" }?.apply { isAccessible = true }
        val fatalStop2 = LanWebRemoteService::class.java.declaredMethods.firstOrNull { it.name == "handleFatalServerStop" && it.parameterCount == 2 }?.apply { isAccessible = true }
        check("[BUG-056][BUG-058] LanWebRemoteService tracks latestStartId field & 2-arg handleFatalServerStop", latestIdField != null && fatalStop2 != null)
        if (latestIdField != null && fatalStop2 != null) {
            val svcStore = LauncherStore(InMemoryPrefs(), legacySp = null)
            val svcStubBackend = object : LanWebRemoteRouter.Backend {
                override fun currentPin() = "654321"
                override fun htmlShell() = ByteArray(0)
                override fun statusJson() = mapOf("ok" to true)
                override fun dispatchKeyOrText(keyCode: Int?, text: String?) = true to "ok"
                override fun dispatchApp(action: String, pkg: String) = true to "ok"
                override fun dispatchAction(action: String, params: Map<String, Any?>) = true to "ok"
                override fun saveWallpaper(safeFileName: String, bytes: ByteArray) = true to "ok"
            }
            val liveSrv = LanWebRemoteServer(0, LanWebRemoteRouter(svcStubBackend))
            try {
                checkEq("[BUG-056][BUG-058] liveSrv started for latestStartId test", true, liveSrv.start())
                svcStore.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = liveSrv.boundPort())) }
                val svc = unsafeAlloc(LanWebRemoteService::class.java)
                val storeF = LanWebRemoteService::class.java.getDeclaredField("store").apply { isAccessible = true }
                val srvF = LanWebRemoteService::class.java.getDeclaredField("server").apply { isAccessible = true }
                storeF.set(svc, svcStore)
                srvF.set(svc, liveSrv)
                setAnyField(svc, "foregroundStarter", { _: Int, _: Int -> true })
                svc.onStartCommand(null, 0, 1)
                checkEq("[BUG-056][BUG-058] onStartCommand(startId=1) records latestStartId=1", 1, latestIdField.getInt(svc))
                svc.onStartCommand(null, 0, 2)
                checkEq("[BUG-056][BUG-058] second onStartCommand(startId=2) updates latestStartId=2", 2, latestIdField.getInt(svc))
                val otherSrv = LanWebRemoteServer(0, LanWebRemoteRouter(svcStubBackend))
                fatalStop2.invoke(svc, otherSrv, "stale_srv")
                check("[BUG-056][BUG-058] stale handleFatalServerStop ignores non-active server", srvF.get(svc) === liveSrv && LanWebRemoteService.isServerRunning)
                try { fatalStop2.invoke(svc, liveSrv, "Socket closed") } catch (_: Throwable) {}
                checkEq("[BUG-056][BUG-058] handleFatalServerStop clears server ref & records error", true, srvF.get(svc) == null && !LanWebRemoteService.isServerRunning && LanWebRemoteService.lastStartError == "Socket closed")
                try { svc.onDestroy() } catch (_: Throwable) {}
                checkEq("[BUG-056][BUG-058][BUG-088] onDestroy after fatal stop preserves Socket closed error", "Socket closed", LanWebRemoteService.lastStartError)
            } finally {
                liveSrv.stop()
                LanWebRemoteService.Companion::class.java.declaredMethods
                    .firstOrNull { it.name == "setStatusListener" && it.parameterCount == 1 }
                    ?.invoke(LanWebRemoteService.Companion, null)
                LanWebRemoteService.Companion::class.java.declaredMethods
                    .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
                    ?.invoke(LanWebRemoteService.Companion, false, 0, "")
            }
        }
        check("[BUG-056][BUG-058] handleFatalServerStop uses latestStartId (never stale captured startId)", svcSrc.contains("latestStartId = startId") && svcSrc.contains("val sid = latestStartId"))

        // [PROTO-028] SettingsBackupCodec MediaStore.Downloads (API 29+) + stream helpers + SAF import
        val expStreamM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name == "exportToOutputStream" && it.parameterCount == 2 }
        val impStreamM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name == "importFromInputStream" && it.parameterCount == 3 }
        val msFlagM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("shouldUseMediaStoreDownloads") && it.parameterCount == 1 }
        check("[PROTO-028] SettingsBackupCodec exposes stream + MediaStore policy helpers", expStreamM != null && impStreamM != null && msFlagM != null)
        if (expStreamM != null && impStreamM != null && msFlagM != null) {
            msFlagM.isAccessible = true
            checkEq("[PROTO-028] API 28 uses legacy Downloads dir", false, msFlagM.invoke(SettingsBackupCodec, 28))
            checkEq("[PROTO-028] API 29 uses MediaStore.Downloads", true, msFlagM.invoke(SettingsBackupCodec, 29))
            checkEq("[PROTO-028] API 33 uses MediaStore.Downloads", true, msFlagM.invoke(SettingsBackupCodec, 33))
            val out = ByteArrayOutputStream()
            val sample = LauncherState(appearance = LauncherState().appearance.copy(homeMode = HomeMode.GRID, dimPercent = 35))
            checkEq("[PROTO-028] exportToOutputStream returns true", true, expStreamM.invoke(SettingsBackupCodec, out, sample))
            val impRes = impStreamM.invoke(SettingsBackupCodec, ByteArrayInputStream(out.toByteArray()), LauncherState(), "MediaStore") as SettingsBackupCodec.BackupResult
            check("[PROTO-028] importFromInputStream round-trips exported state", impRes.success && impRes.state?.appearance?.homeMode == HomeMode.GRID && impRes.state.appearance.dimPercent == 35)
            val overRes = impStreamM.invoke(SettingsBackupCodec, ByteArrayInputStream(ByteArray(SettingsBackupCodec.MAX_BACKUP_BYTES + 1) { ' '.code.toByte() }), LauncherState(), "SAF") as SettingsBackupCodec.BackupResult
            checkEq("[PROTO-028] importFromInputStream rejects >256KiB stream", false, overRes.success)
        }
        check("[PROTO-028] SettingsBackupCodec uses MediaStore.Downloads on API 29+", backupSrc.contains("MediaStore.Downloads"))
        check("[PROTO-028] SettingsExtraHelper supports SAF ACTION_OPEN_DOCUMENT / importFromInputStream", extraSrc.contains("ACTION_OPEN_DOCUMENT") && extraSrc.contains("importFromInputStream"))

        // [TEST-008] DataServicesHardTest WeatherClient 302/500/EOF test verifies redirectHits>0, 200 OK control, worker errors & socket cleanup
        val dshSrc = readLauncherFile("test/DataServicesHardTest.kt")
        val weatherFn = dshSrc.substringAfter("private fun testWeatherRedirectHardeningExtremeDoublesAndConcurrency()").substringBefore("private fun ")
        check("[TEST-008] DataServicesHardTest asserts redirectHits > 0 & 200 OK control", weatherFn.contains("redirectHits") && weatherFn.contains("200 OK"))
        check("[TEST-008] DataServicesHardTest captures worker exceptions & closes accepted sockets via .use", weatherFn.contains("AtomicReference<Throwable?>") && weatherFn.contains(".accept().use") && weatherFn.contains("!redirThread.isAlive"))

        // [TEST-009][TEST-013] Zero bare discarded CountDownLatch.await(...) statements across all 6 concurrency suites
        val sixSuites = listOf(
            "test/AmbientFeaturesTest.kt",
            "test/AppLifecycleHardTest.kt",
            "test/DataAndRemoteTest.kt",
            "test/DataServicesHardTest.kt",
            "test/LanWebRemoteTest.kt",
            "test/LauncherStoreTest.kt"
        )
        val bareAwaitRegex = Regex("""^\s*[a-zA-Z_][a-zA-Z0-9_]*\.await\([^)]*\)\s*$""")
        val bareAwaitHits = ArrayList<String>()
        for (rel in sixSuites) {
            readLauncherFile(rel).lines().forEachIndexed { idx, line ->
                val clean = line.substringBefore("//").trim()
                for (stmt in clean.split(';')) {
                    if (bareAwaitRegex.matches(stmt.trim())) bareAwaitHits.add("$rel:${idx + 1}:$stmt")
                }
            }
        }
        check("[TEST-009][TEST-013] zero bare discarded CountDownLatch.await() across 6 suites", bareAwaitHits.isEmpty(), bareAwaitHits.take(6).joinToString(" | "))

        // [TEST-010] LauncherStoreTest exercises SleepTimerController persistence + LauncherStore.replaceState + M2 policies
        val lsSrc = readLauncherFile("test/LauncherStoreTest.kt")
        check("[TEST-010] LauncherStoreTest exercises SleepTimerController.persistDeadline/readPersistedDeadline/clearPersisted & replaceState",
            lsSrc.contains("SleepTimerController.persistDeadline(") &&
            lsSrc.contains("SleepTimerController.readPersistedDeadline(") &&
            lsSrc.contains("SleepTimerController.clearPersisted(") &&
            lsSrc.contains("[TEST-010]"))

        // [TEST-011] LauncherStoreTest concurrent readerThread is daemon, deadline-bounded, captures Throwables & checks !isAlive
        val readerBlock = lsSrc.substringAfter("val readerThread = Thread").substringBefore("val raceLeftovers")
        check("[TEST-011] LauncherStoreTest readerThread daemonized, bounded, error-checked & !isAlive verified",
            readerBlock.contains("isDaemon = true") &&
            readerBlock.contains("deadlineNs") &&
            readerBlock.contains("readerErr") &&
            readerBlock.contains("!readerThread.isAlive"))

        // [TEST-012] Temp dirs / ServerSocket / LanWebRemoteServer / global singleton hooks wrapped in try/finally
        val darSrc = readLauncherFile("test/DataAndRemoteTest.kt")
        val lwrSrc = readLauncherFile("test/LanWebRemoteTest.kt")
        val dshSysFn = dshSrc.replace("\r\n", "\n").substringAfter("private fun testSystemStatusTurkishLocaleSysfsBoundsAndWifiFormat()").substringBefore("private fun ")
        check("[TEST-012] DataServicesHardTest tmpRoot wrapped in outer try/finally", dshSysFn.indexOf("val tmpRoot =") < dshSysFn.indexOf("try {") && !dshSysFn.contains("Locale.setDefault(prevLocale)\n        }\n\n        try {") && dshSysFn.substringAfter("Locale.setDefault(prevLocale)").contains("tmpRoot.deleteRecursively()"))
        val dshSleepBlock = dshSrc.substringAfter("armPendingBlackoutForTest()").substringBefore("private fun ")
        check("[TEST-012] DataServicesHardTest SleepTimerController blackout token cleaned in finally", dshSleepBlock.contains("finally") && dshSleepBlock.contains("consumePendingBlackout()"))
        val dshTorrBlock = dshSrc.substringAfter("probeTorrServeUpCached(ctx = null, force = false)").substringBefore("// Wave 5")
        check("[TEST-012] DataServicesHardTest TorrServe cache reset in finally", dshTorrBlock.contains("finally") && dshTorrBlock.contains("clearTorrServeCacheForTest()"))
        val darOnlineBlock = darSrc.substringAfter("OnlineWallpaperProvider.resetRefreshThrottleForTest()").substringBefore("val tmpRoot = Files.createTempDirectory(\"ambient_wp_hard_test\")")
        check("[TEST-012] DataAndRemoteTest OnlineWallpaperProvider throttle reset in finally", darOnlineBlock.contains("finally") && darOnlineBlock.contains("resetRefreshThrottleForTest()"))
        val lwrFailBlock = lwrSrc.substringAfter("val failSrv = LanWebRemoteServer").substringBefore("val okSrv =")
        check("[TEST-012] LanWebRemoteTest failSrv wrapped in try/finally stop()", lwrFailBlock.contains("finally") && lwrFailBlock.contains("failSrv.stop()"))
        val lwrIdleBlock = lwrSrc.substringAfter("val idleClient = Socket").substringBefore("restart same server succeeds")
        check("[TEST-012] LanWebRemoteTest idleClient wrapped in try/finally close()", lwrIdleBlock.contains("try {") && lwrIdleBlock.contains("finally") && lwrIdleBlock.contains("idleClient.close()"))
    }

    private fun testWave5R1Remediation() {
        // [R1-07] 24-hour wall-clock collision sweep (especially hour == 17 vs nightStartHour == 21)
        for (h in 0..23) {
            val activeEnd = (h + 2) % 24
            val inactiveStart = (h + 2) % 24
            val inactiveEnd = if ((h + 4) % 24 == 21) (h + 3) % 24 else (h + 4) % 24
            check("[R1-07] h=$h inactiveStart!=inactiveEnd & inactiveEnd!=21", inactiveStart != inactiveEnd && inactiveEnd != 21, "s=$inactiveStart e=$inactiveEnd")
            checkEq("[R1-07] h=$h AUTO active at h:30", true, NightSchedule.isNightActive(h, 30, NightConfig(NightMode.AUTO, h, activeEnd)))
            checkEq("[R1-07] h=$h AUTO inactive at h:30", false, NightSchedule.isNightActive(h, 30, NightConfig(NightMode.AUTO, inactiveStart, inactiveEnd)))
            val st = LauncherState(features = FeatureState(night = NightConfig(NightMode.AUTO, inactiveStart, inactiveEnd)))
            val patch = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(st, mapOf("homeMode" to "GRID", "nightStartHour" to 21)) { null to "" }
            check("[R1-07] h=$h config patch nightStartHour=21 never collides with inactiveEnd=$inactiveEnd", patch.first != null && patch.first?.features?.night?.startHour == 21, "err=${patch.second}")
        }

        // [R1-01] Idempotent backup re-import must NOT clobber pre_import_undo.json, must return backup_unchanged / changed=false, and rollback must restore S0
        val tmp1 = Files.createTempDirectory("ambient_r101_backend_").toFile()
        try {
            val filesDir = File(tmp1, "files").apply { mkdirs() }
            val extDir = File(tmp1, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val prefs = InMemoryPrefs()
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 45, clockStyle = AmbientClockStyle.ANALOG) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "739104")) }
            val s0 = store.readState()
            val events = ArrayList<RemoteEvent>()
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { ev -> events.add(ev); true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "739104")
            val b1Json = """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":18,"clockStyle":"CINEMA"}}"""

            val r1 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = b1Json.toByteArray(Charsets.UTF_8)))
            val body1 = r1.body.toString(Charsets.UTF_8)
            checkEq("[R1-01] first import HTTP 200", 200, r1.status)
            check("[R1-01] first import reports backup_restored & changed=true", body1.contains("\"result\":\"backup_restored\"") && body1.contains("\"changed\":true"), body1)
            val undoFile = File(filesDir, "pre_import_undo.json")
            val undoAfter1 = undoFile.readText(Charsets.UTF_8)
            check("[R1-01] undo snapshot after import 1 stays in private filesDir (never extDir)", !File(extDir, "pre_import_undo.json").exists())
            check("[R1-01] undo snapshot after import 1 contains S0 GRID/ANALOG/45", undoAfter1.contains("\"GRID\"") && undoAfter1.contains("\"ANALOG\"") && undoAfter1.contains("45"), undoAfter1)

            val appliesBefore2 = prefs.applyCount
            events.clear()
            val r2 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = b1Json.toByteArray(Charsets.UTF_8)))
            val body2 = r2.body.toString(Charsets.UTF_8)
            checkEq("[R1-01] idempotent re-import HTTP 200", 200, r2.status)
            check("[R1-01] idempotent re-import reports backup_unchanged & changed=false", body2.contains("\"result\":\"backup_unchanged\"") && body2.contains("\"changed\":false"), body2)
            checkEq("[R1-01] idempotent re-import performs 0 LauncherStore writes", appliesBefore2, prefs.applyCount)
            checkEq("[R1-01] idempotent re-import preserves exact pre_import_undo.json", undoAfter1, undoFile.readText(Charsets.UTF_8))

            val rb = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup/rollback", headers = auth))
            checkEq("[R1-01] rollback after idempotent re-import HTTP 200", 200, rb.status)
            checkEq("[R1-01] rollback after idempotent re-import restores exact S0", s0, store.readState())
        } finally {
            tmp1.deleteRecursively()
        }

        // [R1-02] Fail-closed when savePreImportUndo fails (locked/unwritable pre_import_undo.json) -> storage_write_failed / HTTP 503 & 0 store mutation
        val tmp2 = Files.createTempDirectory("ambient_r102_backend_").toFile()
        try {
            val filesDir = File(tmp2, "files").apply { mkdirs() }
            val extDir = File(tmp2, "ext").apply { mkdirs() }
            val undoDirBlock = File(filesDir, "pre_import_undo.json").apply { mkdirs() }
            File(undoDirBlock, "locked_entry").writeText("locked")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val prefs = InMemoryPrefs()
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 45, clockStyle = AmbientClockStyle.ANALOG) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "739104")) }
            val s0 = store.readState()
            val appliesBefore = prefs.applyCount
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "739104")
            val b1Json = """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":12,"clockStyle":"CINEMA"}}"""

            checkEq("[R1-02] importBackupJson fails closed with storage_write_failed when undo cannot be written", false to "storage_write_failed", backend.importBackupJson(b1Json))
            checkEq("[R1-02] LauncherStore unmutated after failed undo write", s0, store.readState())
            checkEq("[R1-02] 0 SharedPreferences apply() calls when undo write fails", appliesBefore, prefs.applyCount)

            val r503 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = b1Json.toByteArray(Charsets.UTF_8)))
            val body503 = r503.body.toString(Charsets.UTF_8)
            checkEq("[R1-02] POST /api/backup returns HTTP 503 on undo write failure", 503, r503.status)
            check("[R1-02] POST /api/backup HTTP 503 body contains storage_write_failed", body503.contains("storage_write_failed"), body503)
            checkEq("[R1-02] LauncherStore still exact S0 after HTTP 503", s0, store.readState())
        } finally {
            tmp2.deleteRecursively()
        }
    }

    private fun testBug057StatusLiteIncludesUptimeSec() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
        val backend = LanWebRemoteBackend(unsafeAlloc(ContextWrapper::class.java), store, unsafeAlloc(Handler::class.java), { true })
        val router = LanWebRemoteRouter(backend)
        val auth = mapOf("X-Auth-Token" to "654321")

        val lite = backend.statusLiteJson()
        check("[BUG-057] statusLiteJson contains uptimeSec key", lite.containsKey("uptimeSec"), "keys=${lite.keys}")
        val upVal = lite["uptimeSec"]
        check("[BUG-057] statusLiteJson uptimeSec is non-negative integer", upVal is Number && upVal.toLong() >= 0L && upVal.toDouble() % 1.0 == 0.0, "val=$upVal")

        val resp = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", query = mapOf("scope" to "lite"), headers = auth))
        checkEq("[BUG-057] GET /api/status?scope=lite HTTP 200", 200, resp.status)
        val parsed = MiniJson.parseObject(resp.body.toString(Charsets.UTF_8))
        check("[BUG-057] HTTP /api/status?scope=lite JSON contains uptimeSec", parsed != null && parsed.containsKey("uptimeSec"), resp.body.toString(Charsets.UTF_8))
        check("[BUG-057] HTTP /api/status?scope=lite preserves nightLabel & ram", parsed != null && parsed.containsKey("nightLabel") && parsed.containsKey("ram"), resp.body.toString(Charsets.UTF_8))
    }

    private fun testProto005StatusLiteRebootUptimeDroppedContract() {
        val tmpRoot = Files.createTempDirectory("cc7_proto005_").toFile()
        try {
            val procDir = File(tmpRoot, "proc").apply { mkdirs() }
            val uptimeFile = File(procDir, "uptime")
            uptimeFile.writeText("86400.75 43200.12\n", Charsets.UTF_8)

            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(unsafeAlloc(ContextWrapper::class.java), store, unsafeAlloc(Handler::class.java), { true })
            val hasProcRoot = setBackendField(backend, "procRoot", tmpRoot)
            check("[PROTO-005] LanWebRemoteBackend supports lightweight procRoot for /proc/uptime", hasProcRoot)

            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")
            val rBefore = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", query = mapOf("scope" to "lite"), headers = auth))
            val jBefore = MiniJson.parseObject(rBefore.body.toString(Charsets.UTF_8))
            val upBefore = (jBefore?.get("uptimeSec") as? Number)?.toLong()
            checkEq("[PROTO-005] pre-reboot scope=lite uptimeSec == 86400", 86400L, upBefore)

            // Simulate fast TV reboot completing before poll #1
            uptimeFile.writeText("14.92 10.11\n", Charsets.UTF_8)
            val rAfter = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", query = mapOf("scope" to "lite"), headers = auth))
            val jAfter = MiniJson.parseObject(rAfter.body.toString(Charsets.UTF_8))
            val upAfter = (jAfter?.get("uptimeSec") as? Number)?.toLong()
            checkEq("[PROTO-005] post-reboot scope=lite uptimeSec == 14", 14L, upAfter)
            val uptimeDropped = upBefore != null && upAfter != null && upAfter < upBefore
            check("[PROTO-005] reboot poll #1 detects uptimeDropped immediately", uptimeDropped, "before=$upBefore after=$upAfter")

            // Corrupt/negative /proc/uptime fails safe to 0L
            uptimeFile.writeText("-42.5 0.0\n", Charsets.UTF_8)
            val jNeg = MiniJson.parseObject(router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", query = mapOf("scope" to "lite"), headers = auth)).body.toString(Charsets.UTF_8))
            checkEq("[PROTO-005] negative /proc/uptime clamped to 0L", 0L, (jNeg?.get("uptimeSec") as? Number)?.toLong())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private class RacingFilesContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var extDir: File? = null
        private var deleteTarget: File? = null
        private var deleteOnCall: Int = 0
        private var calls: AtomicInteger? = null
        fun init(filesDir: File, externalDir: File, target: File, onCall: Int): RacingFilesContext {
            fDir = filesDir; extDir = externalDir; deleteTarget = target; deleteOnCall = onCall; calls = AtomicInteger(0); return this
        }
        override fun getFilesDir(): File {
            if (calls?.incrementAndGet() == deleteOnCall) deleteTarget?.delete()
            return fDir!!
        }
        override fun getExternalFilesDir(type: String?): File = extDir!!
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getApplicationContext(): Context = this
    }

    private fun testBug058SelectWallpaperAtomicNoPrematureMutation() {
        val tmpRoot = Files.createTempDirectory("cc7_bug058_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val upDir = File(filesDir, "uploaded_wallpapers").apply { mkdirs() }
            val ephemeral = File(upDir, "ephemeral.png").apply { writeBytes(makeValidPng(128)) }

            // Deterministic TOCTOU context: call #1 to getFilesDir() (resolveUploadedWallpaper) sees ephemeral.png;
            // call #2 (indexOfCustomFile) deletes ephemeral.png right before playlist scan!
            val racingCtx = unsafeAlloc(RacingFilesContext::class.java).init(filesDir, extDir, ephemeral, 2)
            val prefs = HookablePrefs()
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.BUILTIN).withWallpaperIndex(WallpaperSource.BUILTIN, 2) }
            val appliesBeforeFail = prefs.applyCount

            val backend = LanWebRemoteBackend(racingCtx, store, unsafeAlloc(Handler::class.java), { true })
            val resFail = backend.selectWallpaper("ephemeral.png")
            checkEq("[BUG-058] concurrently deleted wallpaper returns wallpaper_not_found", false to "wallpaper_not_found", resFail)
            checkEq("[BUG-058] wallpaperSource remains BUILTIN (not prematurely mutated to ALL)", WallpaperSource.BUILTIN, store.readState().appearance.wallpaperSource)
            checkEq("[BUG-058] BUILTIN wallpaper index preserved at 2", 2, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
            checkEq("[BUG-058] zero LauncherStore writes on failed selectWallpaper", appliesBeforeFail, prefs.applyCount)

            // Positive atomic commit: selecting valid wallpaper from BUILTIN updates source + index in ONE transaction
            val keepFile = File(upDir, "scene_keep.png").apply { writeBytes(makeValidPng(144)) }
            val okCtx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val okBackend = LanWebRemoteBackend(okCtx, store, unsafeAlloc(Handler::class.java), { true })
            val expectedIdx = WallpaperRepository.indexOfCustomFile(okCtx, WallpaperSource.ALL, keepFile)
            check("[BUG-058] expected custom index >= 0", expectedIdx >= 0, "idx=$expectedIdx")
            val appliesBeforeOk = prefs.applyCount
            val resOk = okBackend.selectWallpaper("scene_keep.png")
            checkEq("[BUG-058] valid selectWallpaper returns ok", true to "wallpaper_selected:scene_keep.png", resOk)
            checkEq("[BUG-058] wallpaperSource updated to ALL", WallpaperSource.ALL, store.readState().appearance.wallpaperSource)
            checkEq("[BUG-058] wallpaperIndexFor(ALL) matches resolved index", expectedIdx, store.wallpaperIndexFor(WallpaperSource.ALL))
            checkEq("[BUG-058] wallpaperSource and wallpaperIndex persisted atomically in 1 apply()", appliesBeforeOk + 1, prefs.applyCount)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency022PasteAckBarrierOrdering() {
        val tmpRoot = Files.createTempDirectory("cc7_conc022_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val fifoFile = File(filesDir, "remote.fifo").apply { writeText("fifo") }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "pasteLockTimeoutMs", 2_000L)

            val clipboard = AtomicReference<String>("")
            val hasClipboardHook = setBackendField(backend, "clipboardWriter", { text: String -> clipboard.set(text); true })
            val hasPostHook = setBackendField(backend, "postOnMain", { r: Runnable ->
                val t = Thread(r, "cc7-fake-main").apply { isDaemon = true; start() }
                t.join(2000L)
                true
            })
            check("[CONCURRENCY-022] LanWebRemoteBackend supports clipboard/main dispatch", hasClipboardHook && hasPostHook)

            // 1. Single-threaded FIFO consumer with 500ms slow SCREENSHOT ahead of two PASTE calls
            val fifoQueue = ArrayBlockingQueue<String>(16)
            fifoQueue.put("SLOW_SCREENSHOT")
            val pastedOrder = CopyOnWriteArrayList<String>()
            val seq = AtomicInteger(0)
            val consumerErr = AtomicReference<Throwable?>(null)
            val consumerStop = AtomicBoolean(false)
            val consumer = Thread({
                try {
                    while (!consumerStop.get()) {
                        val cmd = fifoQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                        when {
                            cmd == "SLOW_SCREENSHOT" -> Thread.sleep(500L)
                            cmd.startsWith("PASTE") -> {
                                val text = clipboard.get()
                                pastedOrder.add(text)
                                val ackNonce = if (cmd.startsWith("PASTE ack=")) cmd.substringAfter("PASTE ack=").trim() else ""
                                val s = seq.incrementAndGet()
                                val ackTmp = File(filesDir, ".bridge_paste.ack.tmp")
                                val ackDst = File(filesDir, "bridge_paste.ack")
                                ackTmp.writeText("""{"ok":true,"rc":0,"seq":$s,"ack":"$ackNonce","ts":"2026-12-14T00:00:00Z"}""", Charsets.UTF_8)
                                Files.move(ackTmp.toPath(), ackDst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    consumerErr.set(t)
                }
            }, "cc7-fifo-bridge").apply { isDaemon = true; start() }

            try {
                withTestFifoOps(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                        val line = String(bytes, offset, length, Charsets.UTF_8).trim()
                        fifoQueue.put(line)
                        return length
                    }
                    override fun close(handle: Any) {}
                    override fun probeWriteNonBlockNoFollow(path: String): Boolean = true
                }) {
                    val resA = AtomicReference<Pair<Boolean, String>?>(null)
                    val resB = AtomicReference<Pair<Boolean, String>?>(null)
                    val errA = AtomicReference<Throwable?>(null)
                    val errB = AtomicReference<Throwable?>(null)
                    val aSent = CountDownLatch(1)
                    val tA = Thread({
                        try {
                            aSent.countDown()
                            resA.set(backend.dispatchKeyOrText(null, "TEXT_A"))
                        } catch (t: Throwable) { errA.set(t) }
                    }, "cc7-paste-A").apply { isDaemon = true; start() }
                    check("[CONCURRENCY-022] thread A started", aSent.await(3, TimeUnit.SECONDS))
                    Thread.sleep(40L)
                    val tB = Thread({
                        try {
                            resB.set(backend.dispatchKeyOrText(null, "TEXT_B"))
                        } catch (t: Throwable) { errB.set(t) }
                    }, "cc7-paste-B").apply { isDaemon = true; start() }

                    tA.join(6000L); tB.join(6000L)
                    check("[CONCURRENCY-022] paste threads exited cleanly", !tA.isAlive && !tB.isAlive)
                    checkEq("[CONCURRENCY-022] thread A zero throwables", null, errA.get())
                    checkEq("[CONCURRENCY-022] thread B zero throwables", null, errB.get())
                    checkEq("[CONCURRENCY-022] thread A returns pasted", true to "pasted", resA.get())
                    checkEq("[CONCURRENCY-022] thread B returns pasted", true to "pasted", resB.get())
                    checkEq("[CONCURRENCY-022] exact paste order preserved behind slow FIFO command", listOf("TEXT_A", "TEXT_B"), pastedOrder.toList())
                    checkEq("[CONCURRENCY-022] bridge consumer zero errors", null, consumerErr.get())

                    // 2. Nonce-tagged PASTE ack ignores stale mismatched nonce until matching nonce arrives
                    val ackFile = File(filesDir, "bridge_paste.ack")
                    val nonceCaptured = AtomicReference<String>("")
                    val nonceWorker = AtomicReference<Thread?>(null)
                    val hasSendPasteHook = setBackendField(backend, "sendPasteCommand", { _: Context, nonce: String ->
                        nonceCaptured.set(nonce)
                        val w = Thread({
                            Thread.sleep(30L)
                            ackFile.writeText("""{"ok":true,"rc":0,"seq":99,"ack":"deadbeef","ts":"2026-12-14T00:00:00Z"}""", Charsets.UTF_8)
                            Thread.sleep(140L)
                            ackFile.writeText("""{"ok":true,"rc":0,"seq":100,"ack":"$nonce","ts":"2026-12-14T00:00:01Z"}""", Charsets.UTF_8)
                        }, "cc7-nonce-ack").apply { isDaemon = true; start() }
                        nonceWorker.set(w)
                        RootBridgeClient.BridgeResult(true) to true
                    })
                    check("[CONCURRENCY-022] sendPasteCommand hook available", hasSendPasteHook)
                    val t0 = System.nanoTime()
                    val resNonce = try { backend.dispatchKeyOrText(null, "TEXT_NONCE") } catch (_: Throwable) { false to "err" }
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                    nonceWorker.get()?.join(2000L)
                    checkEq("[CONCURRENCY-022] nonce paste returns pasted", true to "pasted", resNonce)
                    check("[CONCURRENCY-022] waited past stale deadbeef ack for matching nonce (${elapsedMs}ms)", elapsedMs >= 120L, "elapsedMs=$elapsedMs nonce=${nonceCaptured.get()}")

                    // 3. Graceful bounded fallback when older bridge never writes bridge_paste.ack
                    ackFile.delete()
                    setBackendField(backend, "pasteAckTimeoutMs", 160L)
                    setBackendField(backend, "sendPasteCommand", { _: Context, _: String -> RootBridgeClient.BridgeResult(true) to false })
                    val fbT0 = System.nanoTime()
                    val resFb = try { backend.dispatchKeyOrText(null, "TEXT_OLD_BRIDGE") } catch (_: Throwable) { false to "err" }
                    val fbMs = (System.nanoTime() - fbT0) / 1_000_000L
                    checkEq("[CONCURRENCY-022] older bridge without ack falls back gracefully to pasted", true to "pasted", resFb)
                    check("[CONCURRENCY-022] older bridge fallback bounded (<1200ms)", fbMs in 120L..1200L, "fbMs=$fbMs")
                }
            } finally {
                consumerStop.set(true)
                consumer.join(2000L)
            }
            fifoFile.delete()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency023ScreenshotFastFailAndStalePngGuard() {
        val tmpRoot = Files.createTempDirectory("cc7_conc023_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val auth = mapOf("X-Auth-Token" to "654321")

            fun makeFifoOps(onScreenshot: () -> Unit): RootBridgeClient.FifoOps = object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    if (String(bytes, offset, length, Charsets.UTF_8).trim() == "SCREENSHOT") onScreenshot()
                    return length
                }
                override fun close(handle: Any) {}
                override fun probeWriteNonBlockNoFollow(path: String): Boolean = true
            }

            // 1. Fast bridge failure writes remote_shot.err -> fails fast (<1500ms) with HTTP 503 (never 8s hang / 504)
            val errFile = File(filesDir, "remote_shot.err")
            val shotFile = File(filesDir, "remote_shot.png")
            var worker1: Thread? = null
            withTestFifoOps(makeFifoOps {
                worker1 = Thread({
                    Thread.sleep(40L)
                    errFile.writeText("""{"ok":false,"error":"screencap_failed","rc":1}""", Charsets.UTF_8)
                }, "cc7-shot-err").apply { isDaemon = true; start() }
            }) {
                val router1 = LanWebRemoteRouter(LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
                val t0 = System.nanoTime()
                val rFail = router1.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = auth))
                val failMs = (System.nanoTime() - t0) / 1_000_000L
                worker1?.join(2000L)
                checkEq("[CONCURRENCY-023] fast remote_shot.err returns HTTP 503", 503, rFail.status)
                check("[CONCURRENCY-023] fast remote_shot.err fails in <1500ms (actual=${failMs}ms)", failMs < 1500L, "failMs=$failMs status=${rFail.status}")
            }

            // 2. Stale remote_shot.err cleared before new request -> valid fresh PNG succeeds HTTP 200
            errFile.writeText("""{"ok":false,"error":"stale_err","rc":1}""", Charsets.UTF_8)
            val freshPng = makeValidPng(128)
            var worker2: Thread? = null
            withTestFifoOps(makeFifoOps {
                worker2 = Thread({
                    Thread.sleep(40L)
                    shotFile.writeBytes(freshPng)
                }, "cc7-shot-ok").apply { isDaemon = true; start() }
            }) {
                val router2 = LanWebRemoteRouter(LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
                val rOk = router2.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = auth))
                worker2?.join(2000L)
                checkEq("[CONCURRENCY-023] stale remote_shot.err cleared before valid PNG -> HTTP 200", 200, rOk.status)
                check("[CONCURRENCY-023] fresh PNG bytes returned intact", rOk.body.contentEquals(freshPng))
            }

            // 3. Stale remote_shot.png pre-existing + bridge debounced error -> MUST fail fast 429 (never serve stale PNG)
            shotFile.writeBytes(makeValidPng(160))
            var worker3: Thread? = null
            withTestFifoOps(makeFifoOps {
                worker3 = Thread({
                    Thread.sleep(40L)
                    errFile.writeText("""{"ok":false,"error":"debounced","rc":1}""", Charsets.UTF_8)
                }, "cc7-shot-deb").apply { isDaemon = true; start() }
            }) {
                val router3 = LanWebRemoteRouter(LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
                val t3 = System.nanoTime()
                val rDeb = router3.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = auth))
                val debMs = (System.nanoTime() - t3) / 1_000_000L
                worker3?.join(2000L)
                checkEq("[CONCURRENCY-023] debounced failure with stale PNG returns HTTP 429 (never stale PNG)", 429, rDeb.status)
                check("[CONCURRENCY-023] debounced failure completes in <1500ms", debMs < 1500L, "debMs=$debMs")
            }

            // 4. Bridge screenshot_timeout in remote_shot.err -> fast HTTP 504 (<1500ms)
            var worker4: Thread? = null
            withTestFifoOps(makeFifoOps {
                worker4 = Thread({
                    Thread.sleep(40L)
                    errFile.writeText("""{"ok":false,"error":"screenshot_timeout","rc":124}""", Charsets.UTF_8)
                }, "cc7-shot-to").apply { isDaemon = true; start() }
            }) {
                val router4 = LanWebRemoteRouter(LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
                val t4 = System.nanoTime()
                val rTo = router4.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = auth))
                val toMs = (System.nanoTime() - t4) / 1_000_000L
                worker4?.join(2000L)
                checkEq("[CONCURRENCY-023] bridge screenshot_timeout marker returns HTTP 504", 504, rTo.status)
                check("[CONCURRENCY-023] bridge screenshot_timeout fails fast (<1500ms)", toMs < 1500L, "toMs=$toMs")
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency024BackupLockAtomicityAndSingleParse() {
        val tmpRoot = Files.createTempDirectory("cc7_conc024_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)

            // 1. Atomic pre-commit undo capture against concurrent dimPercent mutation between read and commit
            val dimArmed = AtomicBoolean(false)
            val dimReads = AtomicInteger(0)
            var dimBeforeCommitApply = -1
            val prefs1 = HookablePrefs(
                onGetInt = { k, data ->
                    if (dimArmed.get() && k == "dim" && dimReads.incrementAndGet() == 2) data["dim"] = 33
                },
                onBeforeApply = { cur, upd ->
                    if (upd["dim"] == 40) dimBeforeCommitApply = (cur["dim"] as? Int) ?: -1
                }
            )
            val store1 = LauncherStore(prefs1, legacySp = null)
            store1.updateAppearance { it.copy(homeMode = HomeMode.DOCK, dimPercent = 15) }
            store1.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "654321")) }
            dimReads.set(0); dimArmed.set(true)
            val backend1 = LanWebRemoteBackend(ctx, store1, unsafeAlloc(Handler::class.java), { true })
            val b1Json = """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":40}}"""
            checkEq("[CONCURRENCY-024] importBackupJson succeeds", true to "backup_restored", backend1.importBackupJson(b1Json))
            dimArmed.set(false)
            checkEq("[CONCURRENCY-024] rollbackBackup succeeds", true to "backup_rolled_back", backend1.rollbackBackup())
            checkEq("[CONCURRENCY-024] rollback restores EXACT pre-commit dimPercent (no lost concurrent mutation)", dimBeforeCommitApply, store1.readState().appearance.dimPercent)

            // 2. Unnormalized no-op never clobbers pre_import_undo.json
            val filesDir2 = File(tmpRoot, "files2").apply { mkdirs() }
            val ctx2 = unsafeAlloc(TestFilesContext::class.java).init(filesDir2, extDir)
            val prefs2 = HookablePrefs()
            val store2 = LauncherStore(prefs2, legacySp = null)
            store2.updateAppearance { it.copy(dimPercent = 15) }
            store2.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "654321")) }
            val backend2 = LanWebRemoteBackend(ctx2, store2, unsafeAlloc(Handler::class.java), { true })
            val router2 = LanWebRemoteRouter(backend2)
            val auth = mapOf("X-Auth-Token" to "654321")
            checkEq("[CONCURRENCY-024] setup import to dimPercent=70 HTTP 200", 200,
                router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = """{"schemaVersion":3,"appearance":{"dimPercent":70}}""".toByteArray())).status)
            val undoFile2 = File(filesDir2, "pre_import_undo.json")
            val undoS0 = undoFile2.readText(Charsets.UTF_8)
            val appliesBeforeNoop = prefs2.applyCount
            val rNoop = router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = """{"schemaVersion":3,"appearance":{"dimPercent":999}}""".toByteArray()))
            val noopBody = rNoop.body.toString(Charsets.UTF_8)
            check("[CONCURRENCY-024] unnormalized clamped no-op returns 200 backup_unchanged changed=false",
                rNoop.status == 200 && noopBody.contains("backup_unchanged") && noopBody.contains("\"changed\":false"), noopBody)
            checkEq("[CONCURRENCY-024] unnormalized no-op performs 0 store writes", appliesBeforeNoop, prefs2.applyCount)
            checkEq("[CONCURRENCY-024] unnormalized no-op preserves pre_import_undo.json", undoS0, undoFile2.readText(Charsets.UTF_8))

            // 3. rollbackBackup computes webRemote port delta against ACTUAL pre-commit state (not stale pre-lock read)
            val filesDir3 = File(tmpRoot, "files3").apply { mkdirs() }
            val ctx3 = unsafeAlloc(TestFilesContext::class.java).init(filesDir3, extDir)
            val portArmed = AtomicBoolean(false)
            val portReads = AtomicInteger(0)
            val prefs3 = HookablePrefs(
                onGetInt = { k, data ->
                    if (portArmed.get() && k == "web_remote_port" && portReads.incrementAndGet() == 2) data["web_remote_port"] = 9001
                }
            )
            val store3 = LauncherStore(prefs3, legacySp = null)
            store3.updateAppearance { it.copy(dimPercent = 15) }
            store3.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
            val configSyncPosted = AtomicInteger(0)
            val backend3 = LanWebRemoteBackend(ctx3, store3, unsafeAlloc(Handler::class.java), { true })
            val hasPostDelayed = setBackendField(backend3, "postDelayedOnMain", { _: Runnable, _: Long -> configSyncPosted.incrementAndGet(); true })
            setBackendField(backend3, "removeMainCallbacks", { _: Runnable -> })
            checkEq("[CONCURRENCY-024] import B3 ok", true to "backup_restored",
                backend3.importBackupJson("""{"schemaVersion":3,"appearance":{"dimPercent":35},"webRemote":{"enabled":true,"port":8765}}"""))
            configSyncPosted.set(0)
            portReads.set(0); portArmed.set(true)
            checkEq("[CONCURRENCY-024] rollback B3 ok", true to "backup_rolled_back", backend3.rollbackBackup())
            portArmed.set(false)
            if (portReads.get() >= 2) {
                // Concurrent port mutation observed between read #1 and replaceState -> MUST schedule configSync!
                check("[CONCURRENCY-024] rollback detects concurrent webRemote port change and schedules config sync", hasPostDelayed && configSyncPosted.get() == 1, "posted=${configSyncPosted.get()}")
            } else {
                // Single read inside replaceState -> port never diverged, re-import then verify real port change triggers configSync
                checkEq("[CONCURRENCY-024] re-import B3 for port delta sync check", true to "backup_restored",
                    backend3.importBackupJson("""{"schemaVersion":3,"appearance":{"dimPercent":35},"webRemote":{"enabled":true,"port":8765}}"""))
                store3.updateFeatures { it.copy(webRemote = it.webRemote.copy(port = 9001)) }
                configSyncPosted.set(0)
                checkEq("[CONCURRENCY-024] rollback from port 9001 -> 8765 ok", true to "backup_rolled_back", backend3.rollbackBackup())
                check("[CONCURRENCY-024] rollback from 9001 -> 8765 schedules configSync", hasPostDelayed && configSyncPosted.get() == 1, "posted=${configSyncPosted.get()}")
            }

            // 4. POST /api/backup warnings + single-parse architecture check
            val warnResp = router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth,
                body = """{"schemaVersion":3,"appearance":{"homeMode":"GRID","clockStyle":"BOGUS"}}""".toByteArray()))
            val warnBody = warnResp.body.toString(Charsets.UTF_8)
            check("[CONCURRENCY-024] POST /api/backup returns warnings on bad enum", warnResp.status == 200 && warnBody.contains("appearance.clockStyle"), warnBody)
            val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
            check("[CONCURRENCY-024] LanWebRemoteBackend delegates import to applyImportedJsonWithContext (parse-once under BACKUP_IO_LOCK)",
                backendSrc.contains("SettingsBackupCodec.applyImportedJsonWithContext(") && !backendSrc.contains("SettingsBackupCodec.decode(rawJson, fallback = cur)"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency025RemoteConfigRevalidationAndAtomicWallpaperStep() {
        val tmpRoot = Files.createTempDirectory("cc7_conc025_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)

            // 1. Concurrent nightEnd mutation between preview and replaceState -> MUST fail HTTP 400 with 0 STATE_CHANGED
            val endArmed = AtomicBoolean(false)
            val endReads = AtomicInteger(0)
            val prefs1 = HookablePrefs(
                onGetInt = { k, data ->
                    if (endArmed.get() && k == "night_end_hour" && endReads.incrementAndGet() == 2) data["night_end_hour"] = 6
                }
            )
            val store1 = LauncherStore(prefs1, legacySp = null)
            store1.updateFeatures { f -> f.copy(night = NightConfig(NightMode.AUTO, 22, 7, 55), webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val events1 = CopyOnWriteArrayList<RemoteEvent>()
            val backend1 = LanWebRemoteBackend(ctx, store1, unsafeAlloc(Handler::class.java), { ev -> events1.add(ev); true })
            val router1 = LanWebRemoteRouter(backend1)

            endReads.set(0); endArmed.set(true)
            events1.clear()
            val appliesBefore = prefs1.applyCount
            val cfgResp = router1.routePreAuthenticated(LanWebRemoteRouter.HttpRequest("POST", "/api/config", body = """{"nightStart":6}""".toByteArray()))
            endArmed.set(false)
            val cfgBody = cfgResp.body.toString(Charsets.UTF_8)
            checkEq("[CONCURRENCY-025] concurrent re-validation failure returns HTTP 400 (never 200)", 400, cfgResp.status)
            check("[CONCURRENCY-025] concurrent re-validation failure reports invalid_night_hours", cfgBody.contains("invalid_night_hours"), cfgBody)
            checkEq("[CONCURRENCY-025] concurrent re-validation failure emits 0 STATE_CHANGED events", 0, events1.size)
            checkEq("[CONCURRENCY-025] concurrent re-validation failure performs 0 store writes", appliesBefore, prefs1.applyCount)
            checkEq("[CONCURRENCY-025] nightStart remains 22 after rejected config", 22, store1.readState().features.night.startHour)

            // 2. Concurrent stepWallpaper on 8 threads x 49 steps = 392 increments on BUILTIN (5 items -> 392 % 5 == 2)
            val writtenIndices = CopyOnWriteArrayList<Int>()
            val prefs2 = HookablePrefs(onPutInt = { k, v -> if (k == "wp_index_0") writtenIndices.add(v) })
            val store2 = LauncherStore(prefs2, legacySp = null)
            store2.updateAppearance { it.copy(wallpaperSource = WallpaperSource.BUILTIN).withWallpaperIndex(WallpaperSource.BUILTIN, 0) }
            writtenIndices.clear()
            val backend2 = LanWebRemoteBackend(ctx, store2, unsafeAlloc(Handler::class.java), { false })

            val threads = 8
            val stepsPerThread = 49
            val totalSteps = threads * stepsPerThread
            val ready = CountDownLatch(threads)
            val go = CountDownLatch(1)
            val errs = CopyOnWriteArrayList<Throwable>()
            val workers = (0 until threads).map { tid ->
                Thread({
                    try {
                        ready.countDown()
                        if (!go.await(5, TimeUnit.SECONDS)) { errs.add(IllegalStateException("go timeout")); return@Thread }
                        repeat(stepsPerThread) { backend2.dispatchAction("next_wallpaper", emptyMap()) }
                    } catch (t: Throwable) { errs.add(t) }
                }, "cc7-step-wp-$tid").apply { isDaemon = true; start() }
            }
            check("[CONCURRENCY-025] wallpaper step workers ready", ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            workers.forEach { it.join(8000L) }
            check("[CONCURRENCY-025] wallpaper step workers exited cleanly", workers.none { it.isAlive } && errs.isEmpty(), "errs=$errs")
            checkEq("[CONCURRENCY-025] zero lost wallpaper increments (all $totalSteps persisted)", totalSteps, writtenIndices.size)
            var monotonicMod5 = writtenIndices.isNotEmpty() && writtenIndices[0] == 1
            for (i in 1 until writtenIndices.size) {
                if (writtenIndices[i] != (writtenIndices[i - 1] + 1) % 5) { monotonicMod5 = false; break }
            }
            check("[CONCURRENCY-025] every concurrent wallpaper increment transitions strictly +1 mod 5", monotonicMod5, "size=${writtenIndices.size}")
            checkEq("[CONCURRENCY-025] final BUILTIN index == ${totalSteps % 5}", totalSteps % 5, store2.wallpaperIndexFor(WallpaperSource.BUILTIN))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency026CommitClipboardCancelAndInterruptibleLock() {
        val tmpRoot = Files.createTempDirectory("cc7_conc026_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            // 1. pasteLock MUST be a ReentrantLock (interruptible)
            val lockField = LanWebRemoteBackend::class.java.declaredFields.firstOrNull { it.name == "pasteLock" }?.apply { isAccessible = true }
            check("[CONCURRENCY-026] pasteLock is ReentrantLock", lockField?.get(backend) is ReentrantLock, "actual=${lockField?.get(backend)?.javaClass?.name}")

            val clipboardWrites = CopyOnWriteArrayList<String>()
            val postedTasks = CopyOnWriteArrayList<Runnable>()
            val removedTasks = CopyOnWriteArrayList<Runnable>()
            val hasHooks = setBackendField(backend, "clipboardWriter", { s: String -> clipboardWrites.add(s); true }) &&
                setBackendField(backend, "postOnMain", { r: Runnable -> postedTasks.add(r); true }) &&
                setBackendField(backend, "removeMainCallbacks", { r: Runnable -> removedTasks.add(r) }) &&
                setBackendField(backend, "clipboardSyncTimeoutMs", 120L)
            check("[CONCURRENCY-026] backend exposes interruptible main-thread clipboard cancellation seams", hasHooks)

            // 2. Timeout cancels posted Runnable via removeCallbacks AND disarms late execution
            val resTimeout = try { backend.dispatchKeyOrText(null, "STALE_TIMEOUT_TEXT") } catch (_: Throwable) { false to "stub_crash" }
            checkEq("[CONCURRENCY-026] timed-out clipboard returns clipboard_failed", false to "clipboard_failed", resTimeout)
            check("[CONCURRENCY-026] timed-out clipboard calls removeCallbacks on posted task",
                postedTasks.size == 1 && removedTasks.contains(postedTasks[0]), "posted=${postedTasks.size} removed=${removedTasks.size}")
            // Adversarially run the orphaned task AFTER timeout (simulating racing main Looper)
            postedTasks.forEach { it.run() }
            checkEq("[CONCURRENCY-026] disarmed timed-out task NEVER writes clipboard when run late", emptyList<String>(), clipboardWrites.toList())

            // 3. Interrupt during wait aborts promptly, calls removeCallbacks, preserves interrupt flag, and disarms task
            postedTasks.clear(); removedTasks.clear(); clipboardWrites.clear()
            setBackendField(backend, "clipboardSyncTimeoutMs", 5_000L)
            val postedLatch = CountDownLatch(1)
            setBackendField(backend, "postOnMain", { r: Runnable -> postedTasks.add(r); postedLatch.countDown(); true })
            val intResult = AtomicReference<Pair<Boolean, String>?>(null)
            val intFlagPreserved = AtomicBoolean(false)
            val wInt = Thread({
                try {
                    intResult.set(backend.dispatchKeyOrText(null, "INTERRUPTED_TEXT"))
                    intFlagPreserved.set(Thread.currentThread().isInterrupted)
                } catch (_: Throwable) {}
            }, "cc7-clip-int").apply { isDaemon = true; start() }
            check("[CONCURRENCY-026] interrupt worker posted task", postedLatch.await(2, TimeUnit.SECONDS))
            wInt.interrupt()
            wInt.join(2000L)
            check("[CONCURRENCY-026] interrupted worker exited promptly", !wInt.isAlive)
            checkEq("[CONCURRENCY-026] interrupted worker returns clipboard_failed", false to "clipboard_failed", intResult.get())
            checkEq("[CONCURRENCY-026] interrupted worker preserves interrupt flag", true, intFlagPreserved.get())
            check("[CONCURRENCY-026] interrupted worker calls removeCallbacks", postedTasks.size == 1 && removedTasks.contains(postedTasks[0]))
            postedTasks.forEach { it.run() }
            checkEq("[CONCURRENCY-026] disarmed interrupted task NEVER writes clipboard", emptyList<String>(), clipboardWrites.toList())

            // 4. Pre-interrupted thread aborts immediately with 0 posts
            postedTasks.clear()
            val preIntPosted = AtomicInteger(0)
            val preIntRes = AtomicReference<Pair<Boolean, String>?>(null)
            val wPre = Thread({
                Thread.currentThread().interrupt()
                try { preIntRes.set(backend.dispatchKeyOrText(null, "PRE_INT")) } catch (_: Throwable) {}
                preIntPosted.set(postedTasks.size)
            }, "cc7-pre-int").apply { isDaemon = true; start() }
            wPre.join(2000L)
            checkEq("[CONCURRENCY-026] pre-interrupted thread returns clipboard_failed", false to "clipboard_failed", preIntRes.get())
            checkEq("[CONCURRENCY-026] pre-interrupted thread performs 0 mainHandler posts", 0, preIntPosted.get())

            // 5. Thread blocked waiting on pasteLock aborts immediately on interrupt (ReentrantLock.lockInterruptibly)
            val holderEntered = CountDownLatch(1)
            val releaseHolder = CountDownLatch(1)
            setBackendField(backend, "postOnMain", { r: Runnable ->
                holderEntered.countDown()
                if (releaseHolder.await(3, TimeUnit.SECONDS)) r.run()
                true
            })
            val holder = Thread({
                try { backend.dispatchKeyOrText(null, "HOLDER") } catch (_: Throwable) {}
            }, "cc7-lock-holder").apply { isDaemon = true; start() }
            check("[CONCURRENCY-026] holder acquired pasteLock", holderEntered.await(2, TimeUnit.SECONDS))
            val waiterRes = AtomicReference<Pair<Boolean, String>?>(null)
            val waiter = Thread({
                try { waiterRes.set(backend.dispatchKeyOrText(null, "WAITER")) } catch (_: Throwable) {}
            }, "cc7-lock-waiter").apply { isDaemon = true; start() }
            Thread.sleep(60L)
            val wt0 = System.nanoTime()
            waiter.interrupt()
            waiter.join(1000L)
            val waitAbortMs = (System.nanoTime() - wt0) / 1_000_000L
            releaseHolder.countDown()
            holder.join(2000L)
            check("[CONCURRENCY-026] interrupted pasteLock waiter aborted promptly (${waitAbortMs}ms)", !waiter.isAlive && waitAbortMs < 800L, "alive=${waiter.isAlive} ms=$waitAbortMs")
            checkEq("[CONCURRENCY-026] interrupted pasteLock waiter returns clipboard_failed", false to "clipboard_failed", waiterRes.get())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testPerf005FastPinLiteDiagAndDedupApps() {
        val tmpRoot = Files.createTempDirectory("cc7_perf005_").toFile()
        try {
            // 1. O(1) currentPin() does NOT call store.readState() or parse 1536 package names
            val keyReads = ConcurrentHashMap<String, AtomicInteger>()
            val prefs = HookablePrefs(onGetString = { k -> keyReads.computeIfAbsent(k) { AtomicInteger(0) }.incrementAndGet() })
            val store = LauncherStore(prefs, legacySp = null)
            val pinned512 = (1..512).map { "com.perf.pin$it" }
            val dock512 = (1..512).map { "com.perf.dock$it" }
            val hidden512 = (1..512).map { "com.perf.hid$it" }
            store.updateAppsLayout { AppsLayoutState(dockOrder = dock512, pinnedPackages = pinned512, hiddenPackages = hidden512.toSet()) }
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "739104")) }

            val backend = LanWebRemoteBackend(unsafeAlloc(ContextWrapper::class.java), store, unsafeAlloc(Handler::class.java), { true })
            keyReads.clear()
            repeat(100) {
                val p = backend.currentPin()
                if (p != "739104") checkEq("[PERF-005] currentPin iteration $it", "739104", p)
            }
            checkEq("[PERF-005] 100x currentPin() reads 0 dock_order keys (no full store.readState)", 0, keyReads["dock_order"]?.get() ?: 0)
            checkEq("[PERF-005] 100x currentPin() reads 0 pinned_order keys", 0, keyReads["pinned_order"]?.get() ?: 0)
            checkEq("[PERF-005] 100x currentPin() reads 0 hidden_pkgs keys", 0, keyReads["hidden_pkgs"]?.get() ?: 0)

            // Live PIN update & sanitization parity
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = "246810")) }
            checkEq("[PERF-005] currentPin() reflects live store PIN update immediately", "246810", backend.currentPin())
            prefs.putRaw("web_remote_pin", "bad-pin!")
            checkEq("[PERF-005] currentPin() sanitizes corrupt PIN identically to LauncherStore", "", backend.currentPin())

            // 2. statusLiteJson() reads lightweight /proc/uptime, /proc/meminfo, /sys/class/thermal without SystemStatusHelper.readDiagnostics
            val procDir = File(tmpRoot, "proc").apply { mkdirs() }
            val thermalZone = File(tmpRoot, "sys/class/thermal/thermal_zone0").apply { mkdirs() }
            File(procDir, "uptime").writeText("4200.55 1234.00\n", Charsets.UTF_8)
            File(procDir, "meminfo").writeText("MemTotal:        2048000 kB\nMemFree:          100000 kB\nMemAvailable:    1024000 kB\n", Charsets.UTF_8)
            File(thermalZone, "type").writeText("soc-thermal\n", Charsets.UTF_8)
            File(thermalZone, "temp").writeText("52500\n", Charsets.UTF_8)
            setBackendField(backend, "procRoot", tmpRoot)

            val lite = backend.statusLiteJson()
            checkEq("[PERF-005] lite status uptimeSec from lightweight /proc/uptime", 4200L, lite["uptimeSec"])
            @Suppress("UNCHECKED_CAST")
            val ram = lite["ram"] as? Map<String, Any?>
            checkEq("[PERF-005] lite status ram availMb from /proc/meminfo", 1000L, ram?.get("availMb"))
            checkEq("[PERF-005] lite status ram totalMb from /proc/meminfo", 2000L, ram?.get("totalMb"))
            checkEq("[PERF-005] lite status socTempC from /sys/class/thermal", 52.5f, lite["socTempC"])

            val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
            val liteBody = backendSrc.substringAfter("override fun statusLiteJson()").substringBefore("private fun appEntryMap(")
            check("[PERF-005] statusLiteJson skips heavy SystemStatusHelper.readDiagnostics", !liteBody.contains("SystemStatusHelper.readDiagnostics("), liteBody)
            check("[PERF-005] currentPin does not call store.readState() unconditionally", !backendSrc.contains("override fun currentPin(): String = store.readState().features.webRemote.pin"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testProto018FractionalAfrModesAndSnapping() {
        val tmpRoot = Files.createTempDirectory("cc7_proto018_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }

            val writtenLines = CopyOnWriteArrayList<String>()
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writtenLines.add(String(bytes, offset, length, Charsets.UTF_8).trim())
                    return length
                }
                override fun close(handle: Any) {}
                override fun probeWriteNonBlockNoFollow(path: String): Boolean = true
            }) {
                val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                val ntscModes = listOf(
                    Triple(3840, 2160, 23.976f),
                    Triple(3840, 2160, 29.97f),
                    Triple(3840, 2160, 59.94f),
                    Triple(1920, 1080, 59.94f)
                )
                val hasModesHook = setBackendField(backend, "displayModesProvider", { ntscModes })
                check("[PROTO-018] LanWebRemoteBackend exposes exact float displayModesProvider", hasModesHook)
                val router = LanWebRemoteRouter(backend)
                val auth = mapOf("X-Auth-Token" to "654321")

                // 1. /api/status displayModes preserves exact float refreshRate & refreshRateStr
                @Suppress("UNCHECKED_CAST")
                val modesOut = backend.statusJson()["displayModes"] as? List<Map<String, Any?>>
                check("[PROTO-018] statusJson displayModes preserves 23.976 refreshRateStr",
                    modesOut?.any { it["refreshRateStr"] == "23.976" && it["fps"] == 24 } == true, "modes=$modesOut")
                check("[PROTO-018] statusJson displayModes preserves 59.94 refreshRateStr",
                    modesOut?.any { it["refreshRateStr"] == "59.94" && it["fps"] == 60 } == true, "modes=$modesOut")

                // 2. Direct fractional request 23.976 succeeds HTTP 200 and sends exact float to root bridge
                writtenLines.clear()
                val rFrac = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth,
                    body = """{"action":"afr","fps":23.976}""".toByteArray()))
                checkEq("[PROTO-018] POST /api/action afr fps=23.976 -> HTTP 200", 200, rFrac.status)
                checkEq("[PROTO-018] bridge receives exact AFR 3840 2160 23.976", listOf("AFR 3840 2160 23.976"), writtenLines.toList())

                // 3. Integer requests 24 / 30 / 60 snap to closest fractional HDMI mode when only fractional modes exist
                writtenLines.clear()
                checkEq("[PROTO-018] integer fps=24 snaps to 23.976 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":24}""".toByteArray())).status)
                checkEq("[PROTO-018] integer fps=30 snaps to 29.97 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":30}""".toByteArray())).status)
                checkEq("[PROTO-018] integer fps=60 snaps to 59.94 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":60}""".toByteArray())).status)
                checkEq("[PROTO-018] snapped bridge commands preserve exact floats",
                    listOf("AFR 3840 2160 23.976", "AFR 3840 2160 29.97", "AFR 3840 2160 59.94"), writtenLines.toList())

                // 4. When BOTH 23.976 and 24.0 are supported, exact match wins (24 -> 24, 23.976 -> 23.976)
                setBackendField(backend, "displayModesProvider", { listOf(Triple(3840, 2160, 23.976f), Triple(3840, 2160, 24.0f)) })
                writtenLines.clear()
                checkEq("[PROTO-018] dual-mode fps=24 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":24}""".toByteArray())).status)
                checkEq("[PROTO-018] dual-mode fps=23.976 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":23.976}""".toByteArray())).status)
                checkEq("[PROTO-018] dual-mode exact matches preserved", listOf("AFR 3840 2160 24", "AFR 3840 2160 23.976"), writtenLines.toList())

                // 5. AFR 0 still resets, and invalid rates (99, -1, string) still rejected -> HTTP 400
                writtenLines.clear()
                checkEq("[PROTO-018] fps=0 -> HTTP 200", 200,
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":0}""".toByteArray())).status)
                checkEq("[PROTO-018] fps=0 sends AFR 0", listOf("AFR 0"), writtenLines.toList())
                for (badBody in listOf("""{"action":"afr","fps":99}""", """{"action":"afr","fps":-1}""", """{"action":"afr","fps":"23.976"}""", """{"action":"afr","fps":120.5}""")) {
                    checkEq("[PROTO-018] invalid $badBody -> HTTP 400", 400,
                        router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = badBody.toByteArray())).status)
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency021BackendShutdownGuardAndBoundedRetries() {
        val tmpRoot = Files.createTempDirectory("cc7_conc021_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
                override fun probeWriteNonBlockNoFollow(path: String): Boolean = true
            }) {
                // 1. Failed postDelayed == false MUST NOT leak entries in pendingHomeTasks
                val store1 = LauncherStore(InMemoryPrefs(), legacySp = null)
                val backend1 = LanWebRemoteBackend(ctx, store1, unsafeAlloc(Handler::class.java), { false }, {}, { false })
                setBackendField(backend1, "postDelayedOnMain", { _: Runnable, _: Long -> false })
                setBackendField(backend1, "removeMainCallbacks", { _: Runnable -> })
                backend1.dispatchAction("ambient_now", emptyMap())
                checkEq("[CONCURRENCY-021] failed postDelayed leaves 0 entries in pendingHomeTasks", 0, backend1.pendingHomeTaskCount())

                // 2. Repeated scheduleHomeRetryCallbacks deduplicates/caps <= 3 and removes superseded callbacks
                val posted = CopyOnWriteArrayList<Runnable>()
                val removed = CopyOnWriteArrayList<Runnable>()
                val uiEvents = CopyOnWriteArrayList<RemoteEvent>()
                val configSynced = AtomicInteger(0)
                val store2 = LauncherStore(InMemoryPrefs(), legacySp = null)
                store2.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
                val backend2 = LanWebRemoteBackend(
                    ctx, store2, unsafeAlloc(Handler::class.java),
                    notifyUiEvent = { ev -> uiEvents.add(ev); false },
                    onWebRemoteConfigChanged = { configSynced.incrementAndGet() },
                    balEligibleCheck = { false }
                )
                val hasHooks = setBackendField(backend2, "postDelayedOnMain", { r: Runnable, _: Long -> posted.add(r); true }) &&
                    setBackendField(backend2, "removeMainCallbacks", { r: Runnable -> removed.add(r) })
                check("[CONCURRENCY-021] backend exposes postDelayedOnMain/removeMainCallbacks hooks", hasHooks)
                repeat(10) { backend2.dispatchAction("ambient_now", emptyMap()) }
                check("[CONCURRENCY-021] 10x ambient_now caps pendingHomeTaskCount <= 3 (actual=${backend2.pendingHomeTaskCount()})",
                    backend2.pendingHomeTaskCount() in 1..3, "count=${backend2.pendingHomeTaskCount()}")
                check("[CONCURRENCY-021] superseded home retry tasks removed via removeCallbacks", removed.size >= 27, "removed=${removed.size}")

                // 3. shutdown() atomically blocks ALL subsequent posts AND disarms already-queued Runnables
                val capturedBeforeShutdown = ArrayList(posted)
                backend2.importBackupJson("""{"schemaVersion":3,"webRemote":{"enabled":true,"port":8888}}""")
                val capturedWithSync = ArrayList(posted)
                posted.clear(); uiEvents.clear(); configSynced.set(0)

                backend2.shutdown()
                checkEq("[CONCURRENCY-021] shutdown clears pendingHomeTaskCount to 0", 0, backend2.pendingHomeTaskCount())

                // Post-shutdown ambient_now & backup port change MUST NOT post or retain callbacks
                backend2.dispatchAction("ambient_now", emptyMap())
                backend2.importBackupJson("""{"schemaVersion":3,"webRemote":{"enabled":true,"port":8999}}""")
                checkEq("[CONCURRENCY-021] zero callbacks posted after shutdown()", 0, posted.size)
                checkEq("[CONCURRENCY-021] pendingHomeTaskCount stays 0 after post-shutdown actions", 0, backend2.pendingHomeTaskCount())

                // Even if racing main Looper invokes already-dequeued pre-shutdown Runnables, they are disarmed!
                uiEvents.clear(); configSynced.set(0)
                capturedBeforeShutdown.forEach { it.run() }
                capturedWithSync.forEach { it.run() }
                checkEq("[CONCURRENCY-021] pre-shutdown home tasks disarmed after shutdown()", 0, uiEvents.size)
                checkEq("[CONCURRENCY-021] pre-shutdown pendingConfigSyncTask disarmed after shutdown()", 0, configSynced.get())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testQwFt02IdempotentMediaPlayPauseAndAppLabel() {
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
        val backend = LanWebRemoteBackend(unsafeAlloc(ContextWrapper::class.java), store, unsafeAlloc(Handler::class.java), { true })
        val router = LanWebRemoteRouter(backend)
        val auth = mapOf("X-Auth-Token" to "654321")

        // 1. Wire NowPlayingState + simulated MediaController transport & AudioManager fallback
        val playingState = AtomicBoolean(true)
        val controllerCalls = CopyOnWriteArrayList<String>()
        val fallbackKeyCodes = CopyOnWriteArrayList<Int>()
        var controllerPresent = true

        val hasNpHook = setBackendField(backend, "nowPlayingReader", {
            NowPlayingState("com.teamsmart.videomanager.tv", "SmartTube", "Lo-Fi Radio", "ChilledCow", playingState.get())
        })
        val hasSessionHook = setBackendField(backend, "mediaSessionDispatcher", { action: String ->
            if (!controllerPresent) null else {
                when (action) {
                    "media_pause" -> {
                        if (playingState.get()) { playingState.set(false); controllerCalls.add("pause") }
                        true
                    }
                    "media_play" -> {
                        if (!playingState.get()) { playingState.set(true); controllerCalls.add("play") }
                        true
                    }
                    "media_play_pause" -> {
                        if (playingState.get()) { playingState.set(false); controllerCalls.add("pause") }
                        else { playingState.set(true); controllerCalls.add("play") }
                        true
                    }
                    else -> { controllerCalls.add(action); true }
                }
            }
        })
        val hasAudioHook = setBackendField(backend, "audioMediaKeyDispatcher", { code: Int, okCode: String ->
            fallbackKeyCodes.add(code); true to okCode
        })
        check("[QW-FT-02] LanWebRemoteBackend exposes media transport & nowPlaying seams", hasNpHook && hasSessionHook && hasAudioHook)

        // 2. statusJson & statusLiteJson emit additive appLabel in nowPlaying
        @Suppress("UNCHECKED_CAST")
        val npFull = backend.statusJson()["nowPlaying"] as? Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val npLite = backend.statusLiteJson()["nowPlaying"] as? Map<String, Any?>
        checkEq("[QW-FT-02] statusJson nowPlaying includes appLabel", "SmartTube", npFull?.get("appLabel"))
        checkEq("[QW-FT-02] statusLiteJson nowPlaying includes appLabel", "SmartTube", npLite?.get("appLabel"))

        // 3. POST /api/action media_pause (playing->paused, then idempotent no-op) & media_play (paused->playing, then idempotent no-op)
        val rPause1 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_pause"}""".toByteArray()))
        val bodyPause1 = rPause1.body.toString(Charsets.UTF_8)
        checkEq("[QW-FT-02] media_pause HTTP 200", 200, rPause1.status)
        check("[QW-FT-02] media_pause returns state.nowPlaying with appLabel", bodyPause1.contains("\"nowPlaying\"") && bodyPause1.contains("\"appLabel\":\"SmartTube\"") && bodyPause1.contains("\"playing\":false"), bodyPause1)

        val rPause2 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_pause"}""".toByteArray()))
        checkEq("[QW-FT-02] repeated media_pause HTTP 200 (idempotent)", 200, rPause2.status)
        checkEq("[QW-FT-02] repeated media_pause stays paused", false, playingState.get())

        val rPlay1 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_play"}""".toByteArray()))
        val bodyPlay1 = rPlay1.body.toString(Charsets.UTF_8)
        checkEq("[QW-FT-02] media_play HTTP 200", 200, rPlay1.status)
        check("[QW-FT-02] media_play returns state.nowPlaying playing=true", bodyPlay1.contains("\"playing\":true"), bodyPlay1)

        val rPlay2 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_play"}""".toByteArray()))
        checkEq("[QW-FT-02] repeated media_play HTTP 200 (idempotent)", 200, rPlay2.status)
        checkEq("[QW-FT-02] repeated media_play stays playing", true, playingState.get())
        checkEq("[QW-FT-02] MediaController called only on state transitions", listOf("pause", "play"), controllerCalls.toList())

        // 4. AudioManager fallback uses dedicated KEYCODE_MEDIA_PAUSE (127) and KEYCODE_MEDIA_PLAY (126), plus unchanged media_play_pause (85)
        controllerPresent = false
        fallbackKeyCodes.clear()
        val rFbPause = try { router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_pause"}""".toByteArray())).status } catch (_: Throwable) { -1 }
        val rFbPlay = try { router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_play"}""".toByteArray())).status } catch (_: Throwable) { -1 }
        val rFbToggle = try { router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"media_play_pause"}""".toByteArray())).status } catch (_: Throwable) { -1 }
        checkEq("[QW-FT-02] fallback media_pause HTTP 200", 200, rFbPause)
        checkEq("[QW-FT-02] fallback media_play HTTP 200", 200, rFbPlay)
        checkEq("[QW-FT-02] fallback media_play_pause HTTP 200", 200, rFbToggle)
        checkEq("[QW-FT-02] fallback keycodes are 127 (PAUSE), 126 (PLAY), 85 (PLAY_PAUSE)", listOf(127, 126, 85), fallbackKeyCodes.toList())
    }

    private fun testQwFt03StatusTelemetryBridgeErrorBalAndNotifGranted() {
        val tmpRoot = Files.createTempDirectory("cc7_qwft03_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            var balFlag = false
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }, {}, { balFlag })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // 1. Missing FIFO -> bridgeAvailable=false, bridgeError="bridge_fifo_missing", balEligible=false, notifListenerGranted present
            val sMissing = backend.statusJson()
            check("[QW-FT-03] statusJson contains bridgeError key", sMissing.containsKey("bridgeError"), "keys=${sMissing.keys}")
            checkEq("[QW-FT-03] missing FIFO bridgeAvailable=false", false, sMissing["bridgeAvailable"])
            checkEq("[QW-FT-03] missing FIFO bridgeError=bridge_fifo_missing", "bridge_fifo_missing", sMissing["bridgeError"])
            checkEq("[QW-FT-03] balEligible reflects false", false, sMissing["balEligible"])
            check("[QW-FT-03] notifListenerGranted is Boolean", sMissing["notifListenerGranted"] is Boolean, "val=${sMissing["notifListenerGranted"]}")

            // 2. Live FIFO + balEligible=true -> bridgeAvailable=true, bridgeError=null, balEligible=true
            File(filesDir, "remote.fifo").writeText("fifo")
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
                override fun probeWriteNonBlockNoFollow(path: String): Boolean = true
            }) {
                balFlag = true
                val sLive = backend.statusJson()
                checkEq("[QW-FT-03] live FIFO bridgeAvailable=true", true, sLive["bridgeAvailable"])
                checkEq("[QW-FT-03] live FIFO bridgeError=null", null, sLive["bridgeError"])
                checkEq("[QW-FT-03] balEligible reflects true", true, sLive["balEligible"])
            }

            // 3. EACCES -> bridge_permission_denied propagated in HTTP GET /api/status
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any =
                    throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EACCES, 13)
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = 0
                override fun close(handle: Any) {}
                override fun probeWriteNonBlockNoFollow(path: String): Boolean = false
            }) {
                val rStatus = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = auth))
                val jStatus = MiniJson.parseObject(rStatus.body.toString(Charsets.UTF_8))
                checkEq("[QW-FT-03] GET /api/status HTTP 200", 200, rStatus.status)
                checkEq("[QW-FT-03] GET /api/status bridgeError=bridge_permission_denied", "bridge_permission_denied", jStatus?.get("bridgeError"))
                checkEq("[QW-FT-03] GET /api/status balEligible=true", true, jStatus?.get("balEligible"))
                check("[QW-FT-03] GET /api/status includes notifListenerGranted", jStatus?.containsKey("notifListenerGranted") == true)

                // 4. GET /api/status?scope=lite includes integer uptimeSec
                val rLite = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", query = mapOf("scope" to "lite"), headers = auth))
                val jLite = MiniJson.parseObject(rLite.body.toString(Charsets.UTF_8))
                check("[QW-FT-03] GET /api/status?scope=lite includes uptimeSec", jLite != null && jLite.containsKey("uptimeSec"))
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug080StatusUndoTargetAndNoFlicker() {
        val tmpRoot = Files.createTempDirectory("cc7_bug080_backend_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateAppearance { it.copy(dimPercent = 18) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = false, port = 9095, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // Import enabled=true, port=8765 -> pre_import_undo.json captures disabled/9095
            val imp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth,
                body = """{"schemaVersion":3,"appearance":{"dimPercent":44},"webRemote":{"enabled":true,"port":8765}}""".toByteArray()))
            checkEq("[BUG-080] import HTTP 200", 200, imp.status)

            val stBefore = backend.statusJson()
            checkEq("[BUG-080] /api/status backupUndoAvailable=true", true, stBefore["backupUndoAvailable"])
            checkEq("[BUG-080] /api/status exposes backupUndoDisablesWebRemote=true", true, stBefore["backupUndoDisablesWebRemote"])
            checkEq("[BUG-080] /api/status exposes backupUndoWebRemotePort=9095", 9095, stBefore["backupUndoWebRemotePort"])
            val stBodyStr = MiniJson.stringify(stBefore)
            check("[BUG-080] /api/status never leaks PIN in undo metadata", !stBodyStr.contains("654321"), stBodyStr)

            // Rollback -> consumes undo -> next /api/status MUST report backupUndoAvailable=false & hasBackupUndo=false!
            val rb = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup/rollback", headers = auth))
            checkEq("[BUG-080] POST /api/backup/rollback HTTP 200", 200, rb.status)
            val stAfter = backend.statusJson()
            checkEq("[BUG-080] /api/status after rollback has backupUndoAvailable=false (0 flicker)", false, stAfter["backupUndoAvailable"])
            checkEq("[BUG-080] /api/status after rollback has hasBackupUndo=false", false, stAfter["hasBackupUndo"])
            checkEq("[BUG-080] /api/status after rollback clears backupUndoDisablesWebRemote", false, stAfter["backupUndoDisablesWebRemote"])
            checkEq("[BUG-080] /api/status after rollback clears backupUndoWebRemotePort", null, stAfter["backupUndoWebRemotePort"])
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug082Http503OnSyncCommitFailure() {
        val tmpRoot = Files.createTempDirectory("cc7_bug082_backend_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            var failCommit = false
            val commitCalls = AtomicInteger(0)
            val applyCalls = AtomicInteger(0)
            val base = LinkedHashMap<String, Any?>()
            val prefs = object : SharedPreferences {
                @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(base)
                @Synchronized override fun getString(k: String?, d: String?): String? = base[k] as? String ?: d
                @Suppress("UNCHECKED_CAST")
                @Synchronized override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = (base[k] as? Set<String>)?.toMutableSet() ?: d
                @Synchronized override fun getInt(k: String?, d: Int): Int = base[k] as? Int ?: d
                @Synchronized override fun getLong(k: String?, d: Long): Long = base[k] as? Long ?: d
                @Synchronized override fun getFloat(k: String?, d: Float): Float = base[k] as? Float ?: d
                @Synchronized override fun getBoolean(k: String?, d: Boolean): Boolean = base[k] as? Boolean ?: d
                @Synchronized override fun contains(k: String?): Boolean = base.containsKey(k)
                override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
                override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
                override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                    private val upd = LinkedHashMap<String, Any?>()
                    private val rem = HashSet<String>()
                    private var clr = false
                    private fun put(k: String?, v: Any?) = apply { if (k != null) { rem.remove(k); upd[k] = v } }
                    override fun putString(k: String?, v: String?) = put(k, v)
                    override fun putStringSet(k: String?, v: MutableSet<String>?) = put(k, v?.let { LinkedHashSet(it) })
                    override fun putInt(k: String?, v: Int) = put(k, v)
                    override fun putLong(k: String?, v: Long) = put(k, v)
                    override fun putFloat(k: String?, v: Float) = put(k, v)
                    override fun putBoolean(k: String?, v: Boolean) = put(k, v)
                    override fun remove(k: String?) = apply { if (k != null) { upd.remove(k); rem.add(k) } }
                    override fun clear() = apply { clr = true; upd.clear(); rem.clear() }
                    private fun flush() = synchronized(base) {
                        if (clr) base.clear()
                        for (r in rem) base.remove(r)
                        for ((k, v) in upd) if (v == null) base.remove(k) else base[k] = v
                    }
                    override fun commit(): Boolean { commitCalls.incrementAndGet(); if (failCommit) return false; flush(); return true }
                    override fun apply() { applyCalls.incrementAndGet(); flush() }
                }
            }
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(dimPercent = 15) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // 1. commit() returns false on POST /api/backup -> HTTP 503 storage_write_failed (NEVER 200!)
            failCommit = true
            val rImpFail = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth,
                body = """{"schemaVersion":3,"appearance":{"dimPercent":52}}""".toByteArray()))
            failCommit = false
            checkEq("[BUG-082] POST /api/backup returns HTTP 503 when commit() fails", 503, rImpFail.status)
            check("[BUG-082] POST /api/backup error is storage_write_failed", rImpFail.body.toString(Charsets.UTF_8).contains("storage_write_failed"))
            checkEq("[BUG-082] store unmutated after failed commit()", 15, store.readState().appearance.dimPercent)

            // 2. Healthy POST /api/backup uses commit()
            val cBefore = commitCalls.get(); val aBefore = applyCalls.get()
            val rImpOk = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth,
                body = """{"schemaVersion":3,"appearance":{"dimPercent":52}}""".toByteArray()))
            checkEq("[BUG-082] POST /api/backup HTTP 200 on commit()=true", 200, rImpOk.status)
            check("[BUG-082] POST /api/backup called commit() synchronously", commitCalls.get() == cBefore + 1 && applyCalls.get() == aBefore)

            // 3. commit() returns false on POST /api/backup/rollback -> HTTP 503 storage_write_failed & undo preserved!
            failCommit = true
            val rRbFail = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup/rollback", headers = auth))
            failCommit = false
            checkEq("[BUG-082] POST /api/backup/rollback returns HTTP 503 when commit() fails", 503, rRbFail.status)
            check("[BUG-082] POST /api/backup/rollback error is storage_write_failed", rRbFail.body.toString(Charsets.UTF_8).contains("storage_write_failed"))
            checkEq("[BUG-082] pre_import_undo.json preserved when rollback commit() fails", true, SettingsBackupCodec.hasPreImportUndo(ctx))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency042WallpaperScanOutsideStoreLock() {
        val tmpRoot = Files.createTempDirectory("cc7_conc042_wp_").toFile()
        val origVerifier = WallpaperRepository.headerVerifier
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val upDir = File(filesDir, "uploaded_wallpapers").apply { mkdirs() }
            val wpFile = File(upDir, "hero.png").apply { writeBytes(makeValidPng(64)) }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.ALL) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { false })

            // Verify selectWallpaper & stepWallpaper never invoke WallpaperRepository directory scans while holding STORE_LOCK!
            val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
            val selectBody = backendSrc.substringAfter("override fun selectWallpaper(", "").substringBefore("override fun deleteWallpaper(")
            val stepBody = backendSrc.substringAfter("private fun stepWallpaper(", "").substringBefore("private fun openHomeAndNotify(")
            val selectLockLambda = selectBody.substringAfter("resolveCandidate = {", "").substringBefore("beforeCommit =")
            val stepLockLambda = stepBody.substringAfter("store.updateAppearance {", "").substringBefore("return true")
            check("[CONCURRENCY-042] selectWallpaper has 0 WallpaperRepository/file.isFile I/O inside STORE_LOCK",
                !selectLockLambda.contains("WallpaperRepository.") && !selectLockLambda.contains("file.isFile"), selectLockLambda)
            check("[CONCURRENCY-042] stepWallpaper has 0 WallpaperRepository I/O inside STORE_LOCK",
                !stepLockLambda.contains("WallpaperRepository."), stepLockLambda)

            // Runtime proof: while stepWallpaper runs slow wallpaper scan, main-thread store.readState() finishes in < 120ms!
            val inScan = CountDownLatch(1)
            val releaseScan = CountDownLatch(1)
            var callCount = 0
            WallpaperRepository.invalidateCustomCache()
            WallpaperRepository.headerVerifier = { f ->
                val ok = origVerifier(f)
                if (++callCount == 1) {
                    inScan.countDown()
                    releaseScan.await(2, TimeUnit.SECONDS)
                }
                ok
            }
            val stepRes = AtomicReference<Pair<Boolean, String>?>(null)
            val bg = Thread {
                stepRes.set(backend.dispatchAction("next_wallpaper", emptyMap()))
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-042] stepWallpaper entered wallpaper header scan", inScan.await(3, TimeUnit.SECONDS))
            val readDone = CountDownLatch(1)
            val readMs = AtomicReference(Long.MAX_VALUE)
            val reader = Thread {
                val t0 = System.nanoTime()
                store.readState()
                readMs.set((System.nanoTime() - t0) / 1_000_000L)
                readDone.countDown()
            }.apply { isDaemon = true; start() }
            val fast = readDone.await(120, TimeUnit.MILLISECONDS)
            releaseScan.countDown()
            reader.join(3_000L)
            bg.join(3_000L)
            check("[CONCURRENCY-042] readState() non-blocking during wallpaper scan (${readMs.get()}ms)", fast && readMs.get() < 120L, "fast=$fast ms=${readMs.get()}")
            checkEq("[CONCURRENCY-042] stepWallpaper succeeded", true, stepRes.get()?.first)

            // Verify selectWallpaper still succeeds end-to-end
            WallpaperRepository.headerVerifier = origVerifier
            WallpaperRepository.invalidateCustomCache()
            checkEq("[CONCURRENCY-042] selectWallpaper succeeds for uploaded hero.png", true to "wallpaper_selected:hero.png", backend.selectWallpaper(wpFile.name))
        } finally {
            WallpaperRepository.headerVerifier = origVerifier
            WallpaperRepository.invalidateCustomCache()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency008BackendHdmiWakeCancelsDelayedSleep() {
        val tmpRoot = Files.createTempDirectory("cc7_be_conc008_").toFile()
        val origClock = SleepTimerController.elapsedClockMs
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        val sleepHookNames = listOf(
            "audioVolGetter", "audioVolSetter", "audioFocusAbandoner",
            "postDelayedHook", "removeCallbackHook", "postHook", "ioDispatcher",
            "alarmSchedulerHook", "alarmCancellerHook", "prefsHook", "bootIdHook",
            "restoreDelayMs", "broadcastAnrGuardMs", "bridgeHomeDispatcher"
        )
        val savedSleep = LinkedHashMap<String, Any?>()
        for (n in sleepHookNames) {
            SleepTimerController::class.java.declaredFields.firstOrNull { it.name == n }?.apply { isAccessible = true }
                ?.let { savedSleep[n] = it.get(SleepTimerController) }
        }
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("")
            val writtenCmds = CopyOnWriteArrayList<String>()
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = "fd"
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writtenCmds.add(String(bytes, offset, length, Charsets.UTF_8).trim()); return length
                }
                override fun close(handle: Any) {}
            }) {
                val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
                val store = LauncherStore(InMemoryPrefs(), legacySp = null)
                val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }, balEligibleCheck = { true })

                fun setSleep(name: String, v: Any?) {
                    SleepTimerController::class.java.declaredFields.firstOrNull { it.name == name }?.apply { isAccessible = true }?.set(SleepTimerController, v)
                }
                var nowMs = 100_000L
                val hdmiCalls = AtomicInteger(0)
                val volumes = CopyOnWriteArrayList<Int>()
                val focusAbandoned = AtomicInteger(0)
                val queued = CopyOnWriteArrayList<Runnable>()
                SleepTimerController.elapsedClockMs = { nowMs }
                SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
                setSleep("ioDispatcher", { r: () -> Unit -> r() })
                setSleep("prefsHook", { _: Context -> InMemoryPrefs() })
                setSleep("bootIdHook", { "boot-be008" })
                setSleep("postHook", { r: Runnable -> r.run(); true })
                setSleep("removeCallbackHook", { _: Runnable -> Unit })
                setSleep("audioVolGetter", { _: Context -> 11 })
                setSleep("audioVolSetter", { _: Context, v: Int -> volumes.add(v); Unit })
                setSleep("audioFocusAbandoner", { _: Context -> focusAbandoned.incrementAndGet(); Unit })
                SleepTimerController.cancel(ctx)
                volumes.clear()
                focusAbandoned.set(0)
                setSleep("restoreDelayMs", 800L)
                setSleep("postDelayedHook", { r: Runnable, d: Long ->
                    when (d) {
                        800L -> { queued.add(r); true }
                        900L -> { r.run(); true }
                        else -> true
                    }
                })

                SleepTimerController.attachListeners(onState = {}, onBlackout = {})
                SleepTimerController.armFromRemote(ctx, 1) // 160_000L
                nowMs = 160_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                checkEq("[CONCURRENCY-008] backend test queued 800ms post-sleep task", 1, queued.size)

                // User sends hdmi_wake via Web Remote within 800ms window!
                val wakeRes = backend.dispatchAction("hdmi_wake", emptyMap())
                checkEq("[CONCURRENCY-008] backend hdmi_wake dispatches WAKE cleanly", true to "wake_sent", wakeRes)
                check("[CONCURRENCY-008] bridge received WAKE", writtenCmds.contains("WAKE"))
                checkEq("[CONCURRENCY-008] backend hdmi_wake immediately restored volume 11", 11, volumes.lastOrNull())
                check("[CONCURRENCY-008] backend hdmi_wake immediately abandoned AudioFocus", focusAbandoned.get() >= 1)

                // Running queued 800ms task MUST NOT dispatch delayed HDMI SLEEP!
                queued[0].run()
                Thread.sleep(60L)
                checkEq("[CONCURRENCY-008] backend hdmi_wake prevented delayed HDMI SLEEP", 0, hdmiCalls.get())
            }
        } finally {
            SleepTimerController.detachListeners()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            for ((k, v) in savedSleep) {
                SleepTimerController::class.java.declaredFields.firstOrNull { it.name == k }?.apply { isAccessible = true }?.set(SleepTimerController, v)
            }
            tmpRoot.deleteRecursively()
        }
    }

    private class FakeNoPmAppInfoCtx : ContextWrapper(null) {
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getPackageManager(): android.content.pm.PackageManager = throw RuntimeException("no PM")
        override fun startActivity(intent: android.content.Intent?) {
            throw AssertionError("startActivity MUST NOT be called for invalid or missing package!")
        }
    }

    private fun testCc7Bug009BackendAppInfoRejectsInvalidOrMissingPackage() {
        val ctx = unsafeAlloc(FakeNoPmAppInfoCtx::class.java)
        val store = LauncherStore(InMemoryPrefs(), legacySp = null)
        val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }, balEligibleCheck = { true })

        checkEq("[BUG-009] backend app_info malformed pkg -> app_not_found", false to "app_not_found",
            backend.dispatchAction("app_info", mapOf("package" to "bad..pkg")))
        checkEq("[BUG-009] backend app_info nonexistent pkg -> app_not_found", false to "app_not_found",
            backend.dispatchAction("app_info", mapOf("package" to "com.does.not.exist.tv")))
    }

    private fun testCc7Bug013BackendRoutesMediaViaSsotMediaSessionBridge() {
        val f = listOf(
            File("src/com/will/ambienthome/LanWebRemoteBackend.kt"),
            File("launcher/src/com/will/ambienthome/LanWebRemoteBackend.kt")
        ).firstOrNull { it.isFile } ?: error("LanWebRemoteBackend.kt not found")
        val src = f.readText(Charsets.UTF_8)
        check("[BUG-013] LanWebRemoteBackend delegates media transport to SSOT MediaSessionBridge.dispatchMediaAction",
            src.contains("MediaSessionBridge.dispatchMediaAction("))
        check("[BUG-013] LanWebRemoteBackend eliminated duplicate dispatchViaMediaController",
            !src.contains("private fun dispatchViaMediaController("))
    }

    // =========================================================================
    // CC7 Lane 4_2D_KT_REMOTE_BACKEND_SERVICE (14 defects, Law 3 Red->Green)
    // =========================================================================

    private fun testCc7Arch001PinEncapsulationNoProGuardHackAndVersionSync() {
        // 1. LanWebRemoteBackend has ZERO SharedPreferences reflection (no directPinPrefs / resolveDirectPinPrefs)
        val hasDirectPinField = LanWebRemoteBackend::class.java.declaredFields.any { it.name == "directPinPrefs" }
        checkEq("[ARCH-001] LanWebRemoteBackend removed directPinPrefs reflection field", false, hasDirectPinField)
        val hasResolveHelper = LanWebRemoteBackend.Companion::class.java.declaredMethods.any { it.name.contains("resolveDirectPinPrefs") }
        checkEq("[ARCH-001] LanWebRemoteBackend removed resolveDirectPinPrefs helper", false, hasResolveHelper)
        val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
        check("[ARCH-001] LanWebRemoteBackend calls store.readWebRemotePin() directly without declaredFields",
            backendSrc.contains("store.readWebRemotePin()") && !backendSrc.contains("declaredFields"))

        // 2. Runtime behavior: currentPin() reads via LauncherStore.readWebRemotePin() under STORE_LOCK with 0 dock/layout reads
        val keyReads = ConcurrentHashMap<String, AtomicInteger>()
        val prefs = HookablePrefs(onGetString = { k -> keyReads.computeIfAbsent(k) { AtomicInteger(0) }.incrementAndGet() })
        val store = LauncherStore(prefs, legacySp = null)
        store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "482910")) }
        val backend = LanWebRemoteBackend(unsafeAlloc(ContextWrapper::class.java), store, unsafeAlloc(Handler::class.java), { true })
        keyReads.clear()
        checkEq("[ARCH-001] currentPin() returns live store PIN", "482910", backend.currentPin())
        checkEq("[ARCH-001] currentPin() reads web_remote_pin directly (0 dock_order reads)", 0, keyReads["dock_order"]?.get() ?: 0)
        // Prove currentPin() respects LauncherStore STORE_LOCK (blocks while STORE_LOCK is held by another thread)
        val storeLockFld = LauncherStore::class.java.declaredFields.firstOrNull { it.name == "STORE_LOCK" }?.apply { isAccessible = true }
        val storeLock = storeLockFld?.get(null)
        check("[ARCH-001] LauncherStore.STORE_LOCK located", storeLock != null)
        if (storeLock != null) {
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val holder = Thread({
                synchronized(storeLock) {
                    lockHeld.countDown()
                    val released = releaseLock.await(3, TimeUnit.SECONDS)
                    if (!released) System.err.println("STORE_LOCK holder timed out")
                }
            }, "cc7-arch001-lock").apply { isDaemon = true; start() }
            check("[ARCH-001] holder acquired STORE_LOCK", lockHeld.await(2, TimeUnit.SECONDS))
            val pinDone = CountDownLatch(1)
            val pinOut = AtomicReference("")
            val reader = Thread({
                pinOut.set(backend.currentPin())
                pinDone.countDown()
            }, "cc7-arch001-reader").apply { isDaemon = true; start() }
            try {
                // While STORE_LOCK is held, currentPin() MUST wait for STORE_LOCK (never bypass via raw sp!)
                val bypassed = pinDone.await(100, TimeUnit.MILLISECONDS)
                checkEq("[ARCH-001] currentPin() respects STORE_LOCK (no lock-bypassing reflection)", false, bypassed)
            } finally {
                releaseLock.countDown()
                holder.join(2000L)
                reader.join(2000L)
            }
            checkEq("[ARCH-001] currentPin() completes cleanly after STORE_LOCK release", "482910", pinOut.get())
        }

        // 3. proguard-rules.pro removed LauncherStore SharedPreferences keep hack while keeping all 5 manifest rules + Intrinsics
        val pgSrc = readLauncherFile("proguard-rules.pro")
        check("[ARCH-001] proguard-rules.pro removed LauncherStore SharedPreferences field-keep hack",
            !pgSrc.contains("LauncherStore") && !pgSrc.contains("SharedPreferences"))
        for (reqKeep in listOf("MainActivity", "SettingsActivity", "LanWebRemoteService", "AmbientNotificationListener", "SleepTimerReceiver", "kotlin.jvm.internal.Intrinsics")) {
            check("[ARCH-001] proguard-rules.pro preserves $reqKeep", pgSrc.contains(reqKeep))
        }

        // 4. Stale 3.0.0 / 3.0.2 / 3.2.0 KDocs/test strings in owned files synced to 3.2.2
        for (rel in listOf(
            "src/com/will/ambienthome/data/LauncherStore.kt",
            "src/com/will/ambienthome/model/AmbientModels.kt",
            "src/com/will/ambienthome/model/BootAutoLaunch.kt",
            "src/com/will/ambienthome/model/CustomShortcuts.kt",
            "src/com/will/ambienthome/model/HomeNavigation.kt",
            "src/com/will/ambienthome/model/NightSchedule.kt",
            "src/com/will/ambienthome/ui/HomeCanvasView.kt"
        )) {
            val txt = readLauncherFile(rel)
            check("[ARCH-001] $rel has zero stale 3.0.0/3.0.2/3.2.0 version strings",
                !txt.contains("3.0.0") && !txt.contains("3.0.2") && !txt.contains("3.2.0"), rel)
        }
    }

    private fun testCc7Arch002EncapsulateFifoOpsAndRemoveDuplicateBridgeSink() {
        // 1. RootBridgeClient.fifoOps is private @Volatile (no public/internal field-leak) + withFifoOpsForTest exists
        val fifoField = RootBridgeClient::class.java.getDeclaredField("fifoOps")
        checkEq("[ARCH-002] RootBridgeClient.fifoOps is private", true, java.lang.reflect.Modifier.isPrivate(fifoField.modifiers))
        checkEq("[ARCH-002] RootBridgeClient.fifoOps is @Volatile", true, java.lang.reflect.Modifier.isVolatile(fifoField.modifiers))
        val hasGetter = RootBridgeClient::class.java.declaredMethods.any { it.name.startsWith("getFifoOps") }
        val hasSetter = RootBridgeClient::class.java.declaredMethods.any { it.name.startsWith("setFifoOps") && !it.name.contains("ForTest") }
        checkEq("[ARCH-002] RootBridgeClient has no public/internal fifoOps getter/setter", false, hasGetter || hasSetter)
        val hasScopedTestHelper = RootBridgeClient::class.java.declaredMethods.any { it.name.startsWith("withFifoOpsForTest") && it.parameterCount == 2 }
        checkEq("[ARCH-002] RootBridgeClient exposes withFifoOpsForTest", true, hasScopedTestHelper)

        // 2. LanWebRemoteBackend removed duplicate writeBridgeLineRaw / retryFifoEintr / FIFO_ERR_CODES
        val backendMethods = LanWebRemoteBackend::class.java.declaredMethods.map { it.name }
        checkEq("[ARCH-002] writeBridgeLineRaw removed from LanWebRemoteBackend", false, backendMethods.any { it.contains("writeBridgeLineRaw") })
        checkEq("[ARCH-002] retryFifoEintr removed from LanWebRemoteBackend", false, backendMethods.any { it.contains("retryFifoEintr") })
        val backendFields = LanWebRemoteBackend::class.java.declaredFields.map { it.name } +
            LanWebRemoteBackend.Companion::class.java.declaredFields.map { it.name }
        checkEq("[ARCH-002] FIFO_ERR_CODES removed from LanWebRemoteBackend", false, backendFields.any { it == "FIFO_ERR_CODES" })
        val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
        check("[ARCH-002] LanWebRemoteBackend has zero direct fifoOps access", !backendSrc.contains("fifoOps"))
    }

    private fun testCc7Proto004AfrRoutesThroughRootBridgeWithErrnoFidelity() {
        val tmpRoot = Files.createTempDirectory("cc7_proto004_").toFile()
        val origSymlinkHook = WebRemoteProtocol.isSymlinkPath
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "displayModesProvider", {
                listOf(Triple(3840, 2160, 23.976f), Triple(3840, 2160, 24.0f), Triple(3840, 2160, 59.94f), Triple(3840, 2160, 120.0f))
            })

            // 1. Both integer (24) and fractional (23.976 / 59.94 / 120) AFR propagate bridge_errno_<N> identically on OTHER(5) and EINTR(4)x3!
            for ((label, errKind, rawErrno, expectedCode) in listOf(
                arrayOf<Any>("OTHER(5)", RootBridgeClient.FifoError.OTHER, 5, "bridge_errno_5"),
                arrayOf<Any>("EINTR(4)x3", RootBridgeClient.FifoError.EINTR, 4, "bridge_errno_4")
            )) {
                withTestFifoOps(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any =
                        throw RootBridgeClient.FifoErrnoException(errKind as RootBridgeClient.FifoError, rawErrno as Int)
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun close(handle: Any) {}
                }) {
                    for (fps in listOf<Any>(24, 23.976, 59.94, 120)) {
                        val res = backend.dispatchAction("afr", mapOf("fps" to fps))
                        checkEq("[PROTO-004] AFR $fps on $label returns $expectedCode", false to (expectedCode as String), res)
                    }
                }
            }

            // 2. Wire format + RootBridgeClient path validation (symlink dir fails closed with bridge_fifo_missing)
            val sent = CopyOnWriteArrayList<String>()
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    sent.add(String(bytes, offset, length, Charsets.UTF_8).trim()); return length
                }
                override fun close(handle: Any) {}
            }) {
                checkEq("[PROTO-004] fractional 23.976 succeeds", true to "afr_23.976", backend.dispatchAction("afr", mapOf("fps" to 23.976)))
                checkEq("[PROTO-004] integer 24 succeeds", true to "afr_24", backend.dispatchAction("afr", mapOf("fps" to 24)))
                checkEq("[PROTO-004] 120Hz succeeds", true to "afr_120", backend.dispatchAction("afr", mapOf("fps" to 120)))
                checkEq("[PROTO-004] wire commands match", listOf("AFR 3840 2160 23.976", "AFR 3840 2160 24", "AFR 3840 2160 120"), sent.toList())
                sent.clear()
                WebRemoteProtocol.isSymlinkPath = { p -> p == filesDir.toPath() }
                checkEq("[PROTO-004] fractional 23.976 symlink filesDir fails closed", false to "bridge_fifo_missing", backend.dispatchAction("afr", mapOf("fps" to 23.976)))
                checkEq("[PROTO-004] 0 FIFO writes on symlink dir", 0, sent.size)
            }
        } finally {
            WebRemoteProtocol.isSymlinkPath = origSymlinkHook
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency018PasteBackpressurePreventsPoolStarvation() {
        val tmpRoot = Files.createTempDirectory("cc7_conc018_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val holderInPaste = CountDownLatch(1)
            val releaseHolder = CountDownLatch(1)
            val holderInPaste2 = CountDownLatch(1)
            val releaseHolder2 = CountDownLatch(1)
            val pasteCalls = AtomicInteger(0)
            setBackendField(backend, "clipboardWriter", { _: String -> true })
            setBackendField(backend, "postOnMain", { r: Runnable -> r.run(); true })
            setBackendField(backend, "sendPasteCommand", { _: Context, nonce: String ->
                if (pasteCalls.incrementAndGet() == 1) {
                    holderInPaste.countDown()
                    val released = releaseHolder.await(4, TimeUnit.SECONDS)
                    if (!released) System.err.println("CONCURRENCY-018 holder wait timed out")
                }
                File(filesDir, "bridge_paste.ack").writeText("""{"ok":true,"rc":0,"seq":1,"ack":"$nonce"}""", Charsets.UTF_8)
                RootBridgeClient.BridgeResult(true) to true
            })

            val router = LanWebRemoteRouter(backend)
            val server = LanWebRemoteServer(0, router, socketTimeoutMs = 3000, headerDeadlineMs = 3000L, bodyDeadlineMs = 3000L)
            checkEq("[CONCURRENCY-018] live server started", true, server.start())
            val port = server.boundPort()
            val burstThreads = ArrayList<Thread>()
            try {
                fun sendRawHttp(raw: String): String = Socket("127.0.0.1", port).use { s ->
                    s.soTimeout = 3000
                    s.getOutputStream().write(raw.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                    String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
                }

                // 1. Direct Router contention from 4 distinct LAN IPs (proves backend paste backpressure itself returns 503 + Retry-After: 1)
                val routerResps = CopyOnWriteArrayList<LanWebRemoteRouter.HttpResponse>()
                val directHolder = Thread({
                    router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = mapOf("X-Auth-Token" to "654321"), body = """{"text":"DIRECT_H"}""".toByteArray(), remoteIp = "192.168.50.10"))
                }, "cc7-c18-dir-h").apply { isDaemon = true; start() }
                burstThreads.add(directHolder)
                check("[CONCURRENCY-018] direct holder entered blocking paste I/O", holderInPaste.await(3, TimeUnit.SECONDS))
                val dirT0 = System.nanoTime()
                val dirContenders = (11..14).map { ipLast ->
                    Thread({
                        routerResps.add(router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = mapOf("X-Auth-Token" to "654321"), body = """{"text":"DIR_$ipLast"}""".toByteArray(), remoteIp = "192.168.50.$ipLast")))
                    }, "cc7-c18-dir-$ipLast").apply { isDaemon = true; start() }
                }
                burstThreads.addAll(dirContenders)
                dirContenders.forEach { it.join(1200L) }
                val dirMs = (System.nanoTime() - dirT0) / 1_000_000L
                val dir503 = routerResps.count { it.status == 503 && it.extraHeaders["Retry-After"] == "1" && it.body.toString(Charsets.UTF_8).contains("service_unavailable") }
                check("[CONCURRENCY-018] 4 contending multi-IP POST /api/text returned fast 503+Retry-After (${dirMs}ms)",
                    dirContenders.none { it.isAlive } && dirMs < 1000L && dir503 == 4, "alive=${dirContenders.any { it.isAlive }} ms=$dirMs dir503=$dir503")
                releaseHolder.countDown()
                directHolder.join(2000L)

                // 2. Live TCP server burst (default maxWorkers=6 -> maxPerIp=4):
                // 1 slow holder + 2 concurrent POST /api/text + 1 simultaneous GET /api/ping = 4 <= maxPerIp(4),
                // so per-IP cap NEVER fires and every 503 comes strictly from backend pasteLock backpressure!
                val calls2 = AtomicInteger(0)
                setBackendField(backend, "sendPasteCommand", { _: Context, nonce: String ->
                    if (calls2.incrementAndGet() == 1) {
                        holderInPaste2.countDown()
                        val rel = releaseHolder2.await(4, TimeUnit.SECONDS)
                        if (!rel) System.err.println("CONCURRENCY-018 holder2 wait timed out")
                    }
                    File(filesDir, "bridge_paste.ack").writeText("""{"ok":true,"rc":0,"seq":2,"ack":"$nonce"}""", Charsets.UTF_8)
                    RootBridgeClient.BridgeResult(true) to true
                })
                val holderResp = AtomicReference("")
                val holderReq = "POST /api/text HTTP/1.1\r\nHost: localhost:$port\r\nX-Auth-Token: 654321\r\nContent-Length: 17\r\n\r\n{\"text\":\"HOLDER\"}"
                val holderThread = Thread({
                    try { holderResp.set(sendRawHttp(holderReq)) } catch (t: Throwable) { holderResp.set("ERR:$t") }
                }, "cc7-c18-holder").apply { isDaemon = true; start() }
                burstThreads.add(holderThread)
                check("[CONCURRENCY-018] live TCP holder entered blocking paste I/O", holderInPaste2.await(3, TimeUnit.SECONDS))

                val goLatch = CountDownLatch(1)
                val burstResps = CopyOnWriteArrayList<String>()
                val pingRespRef = AtomicReference("")
                val pingMsRef = AtomicLong(-1L)
                val burstWorkers = (1..2).map { i ->
                    Thread({
                        goLatch.await(3, TimeUnit.SECONDS)
                        val body = """{"text":"BURST_$i"}"""
                        val req = "POST /api/text HTTP/1.1\r\nHost: localhost:$port\r\nX-Auth-Token: 654321\r\nContent-Length: ${body.length}\r\n\r\n$body"
                        try { burstResps.add(sendRawHttp(req)) } catch (t: Throwable) { burstResps.add("ERR:$t") }
                    }, "cc7-c18-burst-$i").apply { isDaemon = true; start() }
                }
                val pingThread = Thread({
                    goLatch.await(3, TimeUnit.SECONDS)
                    val t0 = System.nanoTime()
                    try {
                        pingRespRef.set(sendRawHttp("GET /api/ping HTTP/1.1\r\nHost: localhost:$port\r\n\r\n"))
                    } catch (t: Throwable) {
                        pingRespRef.set("ERR:$t")
                    } finally {
                        pingMsRef.set((System.nanoTime() - t0) / 1_000_000L)
                    }
                }, "cc7-c18-ping").apply { isDaemon = true; start() }
                burstThreads.addAll(burstWorkers)
                burstThreads.add(pingThread)

                val burstStart = System.nanoTime()
                goLatch.countDown()
                burstWorkers.forEach { it.join(1200L) }
                val burstMs = (System.nanoTime() - burstStart) / 1_000_000L
                val allBurstDone = burstWorkers.none { it.isAlive }
                pingThread.join(1200L)
                val pingResp = pingRespRef.get()
                val pingMs = pingMsRef.get()

                releaseHolder2.countDown()
                holderThread.join(3000L)

                check("[CONCURRENCY-018] GET /api/ping stayed HTTP 200 fast while slow paste & burst active (${pingMs}ms)",
                    pingResp.startsWith("HTTP/1.1 200 OK\r\n") && pingMs in 0L until 600L, "pingMs=$pingMs resp=${pingResp.take(80)}")
                check("[CONCURRENCY-018] live TCP burst returned fast without waiting for holder (${burstMs}ms)",
                    allBurstDone && burstMs < 1000L, "done=$allBurstDone burstMs=$burstMs")
                val busy503Count = burstResps.count {
                    it.startsWith("HTTP/1.1 503 ") && it.contains("Retry-After: 1") && it.contains("service_unavailable")
                }
                checkEq("[CONCURRENCY-018] both live TCP contending POST /api/text received HTTP 503 service_unavailable + Retry-After: 1",
                    2, busy503Count)
                check("[CONCURRENCY-018] holder completed HTTP 200 after release",
                    holderResp.get().startsWith("HTTP/1.1 200 OK\r\n"), holderResp.get().take(120))
            } finally {
                releaseHolder.countDown()
                releaseHolder2.countDown()
                server.stop()
                burstThreads.forEach { it.join(1500L) }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency022ProductionPasteNonceAndAckFailurePropagation() {
        val tmpRoot = Files.createTempDirectory("cc7_conc022_prod_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            // Use PRODUCTION default sendPasteCommand (DO NOT override sendPasteCommand!)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "clipboardWriter", { _: String -> true })
            setBackendField(backend, "postOnMain", { r: Runnable -> r.run(); true })
            setBackendField(backend, "pasteAckTimeoutMs", 300L)

            val ackFile = File(filesDir, "bridge_paste.ack")
            val writtenCmds = CopyOnWriteArrayList<String>()
            var mode = "OK_AFTER_STALE"
            val spawned = CopyOnWriteArrayList<Thread>()

            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    val line = String(bytes, offset, length, Charsets.UTF_8).trim()
                    writtenCmds.add(line)
                    val nonce = if (line.startsWith("PASTE ack=")) line.substringAfter("PASTE ack=").trim() else ""
                    val m = mode
                    val t = Thread({
                        when (m) {
                            "OK_AFTER_STALE" -> {
                                Thread.sleep(25L)
                                ackFile.writeText("""{"ok":false,"rc":1,"seq":5,"ack":"00000000"}""", Charsets.UTF_8)
                                Thread.sleep(60L)
                                ackFile.writeText("""{"ok":true,"rc":0,"seq":6,"ack":"$nonce"}""", Charsets.UTF_8)
                            }
                            "FAIL_ACK" -> {
                                Thread.sleep(25L)
                                ackFile.writeText("""{"ok":false,"rc":1,"seq":7,"ack":"$nonce"}""", Charsets.UTF_8)
                            }
                            "TIMEOUT_ONLY_WRONG_NONCE" -> {
                                Thread.sleep(25L)
                                ackFile.writeText("""{"ok":true,"rc":0,"seq":8,"ack":"ffffffff"}""", Charsets.UTF_8)
                            }
                        }
                    }, "cc7-c22-sim").apply { isDaemon = true; start() }
                    spawned.add(t)
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                try {
                    // 1. Production PASTE sends `PASTE ack=<8-hex>`, ignores stale wrong-nonce ok:false, succeeds on matching ok:true
                    mode = "OK_AFTER_STALE"
                    val rOk = backend.dispatchKeyOrText(null, "hello")
                    val cmd1 = writtenCmds.lastOrNull().orEmpty()
                    check("[CONCURRENCY-022] production default sends 'PASTE ack=<8-hex>' (got='$cmd1')",
                        Regex("^PASTE ack=[0-9a-fA-F]{8,32}$").matches(cmd1), cmd1)
                    checkEq("[CONCURRENCY-022] matching ok:true ack returns (true, pasted)", true to "pasted", rOk)

                    // 2. Matching ok:false ack MUST NOT return (true, pasted)!
                    mode = "FAIL_ACK"
                    val rFail = backend.dispatchKeyOrText(null, "will fail")
                    checkEq("[CONCURRENCY-022] matching ok:false ack returns (false, paste_failed)", false to "paste_failed", rFail)

                    // 3. Wrong-nonce / timeout MUST NOT return (true, pasted)!
                    mode = "TIMEOUT_ONLY_WRONG_NONCE"
                    val rTo = backend.dispatchKeyOrText(null, "will timeout")
                    checkEq("[CONCURRENCY-022] timeout/wrong-nonce returns (false, paste_timeout)", false to "paste_timeout", rTo)

                    // 4. Interrupt during awaitPasteAck aborts promptly and returns (false, paste_failed), NOT (true, pasted)
                    mode = "NO_ACK"
                    setBackendField(backend, "pasteAckTimeoutMs", 4_000L)
                    val intRes = AtomicReference<Pair<Boolean, String>?>(null)
                    val intWorker = Thread({
                        intRes.set(backend.dispatchKeyOrText(null, "interrupted"))
                    }, "cc7-c22-int").apply { isDaemon = true; start() }
                    Thread.sleep(60L)
                    intWorker.interrupt()
                    intWorker.join(1500L)
                    check("[CONCURRENCY-022] interrupted paste worker exited promptly", !intWorker.isAlive)
                    checkEq("[CONCURRENCY-022] interrupted awaitPasteAck returns (false, paste_failed)", false to "paste_failed", intRes.get())
                } finally {
                    spawned.forEach { it.join(1500L) }
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Proto005TypedAwaitPasteAckHttpContractAndHtmlErrMap() {
        val tmpRoot = Files.createTempDirectory("cc7_proto005_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ackFile = File(filesDir, "bridge_paste.ack")
            val prep = RemoteApiHelpers.PasteAckPrep(ackFile, -1L, true, -1L)

            // 1. Typed awaitPasteAck outcomes: ACK_OK / ACK_FAILED / TIMEOUT / SHUTDOWN
            ackFile.writeText("""{"ok":true,"rc":0,"seq":1,"ack":"a1b2c3d4"}""", Charsets.UTF_8)
            val resOk: Any? = RemoteApiHelpers.awaitPasteAck(prep, "a1b2c3d4", 200L, 10L, AtomicBoolean(false), { 0L }, { true })
            check("[PROTO-005] awaitPasteAck returns typed Enum ACK_OK (got=$resOk)", resOk is Enum<*> && resOk.name == "ACK_OK", "actual=$resOk")

            ackFile.writeText("""{"ok":false,"rc":1,"seq":2,"ack":"a1b2c3d4"}""", Charsets.UTF_8)
            val resFail: Any? = RemoteApiHelpers.awaitPasteAck(prep, "a1b2c3d4", 200L, 10L, AtomicBoolean(false), { 0L }, { true })
            check("[PROTO-005] awaitPasteAck returns typed Enum ACK_FAILED (got=$resFail)", resFail is Enum<*> && resFail.name == "ACK_FAILED", "actual=$resFail")

            ackFile.writeText("""{"ok":true,"rc":0,"seq":3,"ack":"deadbeef"}""", Charsets.UTF_8)
            val clk = AtomicLong(0L)
            val resTo: Any? = RemoteApiHelpers.awaitPasteAck(prep, "a1b2c3d4", 50L, 10L, AtomicBoolean(false), { clk.get() }, { ms -> clk.addAndGet(ms); true })
            check("[PROTO-005] awaitPasteAck returns typed Enum TIMEOUT on wrong nonce (got=$resTo)", resTo is Enum<*> && resTo.name == "TIMEOUT", "actual=$resTo")

            val resShut: Any? = RemoteApiHelpers.awaitPasteAck(prep, "a1b2c3d4", 500L, 10L, AtomicBoolean(true), { 0L }, { true })
            check("[PROTO-005] awaitPasteAck returns typed Enum SHUTDOWN when shut down (got=$resShut)", resShut is Enum<*> && resShut.name == "SHUTDOWN", "actual=$resShut")

            // 2. End-to-end Router HTTP contract: 503 paste_failed, 504 paste_timeout, 200 copied_only (unrooted)
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "clipboardWriter", { _: String -> true })
            setBackendField(backend, "postOnMain", { r: Runnable -> r.run(); true })
            setBackendField(backend, "pasteAckTimeoutMs", 250L)
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // Unrooted (no remote.fifo) -> HTTP 200 copied_only
            val rUnrooted = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"unrooted"}""".toByteArray()))
            check("[PROTO-005] unrooted POST /api/text -> HTTP 200 copied_only",
                rUnrooted.status == 200 && rUnrooted.body.toString(Charsets.UTF_8).contains("copied_only"), rUnrooted.body.toString(Charsets.UTF_8))

            // Rooted with ok:false -> HTTP 503 paste_failed; timeout -> HTTP 504 paste_timeout
            File(filesDir, "remote.fifo").writeText("fifo")
            var emitFail = true
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    val line = String(bytes, offset, length, Charsets.UTF_8).trim()
                    val nonce = line.substringAfter("PASTE ack=", "")
                    if (emitFail) ackFile.writeText("""{"ok":false,"rc":1,"seq":10,"ack":"$nonce"}""", Charsets.UTF_8)
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                emitFail = true
                val r503 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"fail"}""".toByteArray()))
                check("[PROTO-005] bridge ok:false -> HTTP 503 paste_failed",
                    r503.status == 503 && r503.body.toString(Charsets.UTF_8).contains("paste_failed"), "st=${r503.status} body=${r503.body.toString(Charsets.UTF_8)}")

                emitFail = false
                val r504 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"timeout"}""".toByteArray()))
                check("[PROTO-005] bridge timeout -> HTTP 504 paste_timeout",
                    r504.status == 504 && r504.body.toString(Charsets.UTF_8).contains("paste_timeout"), "st=${r504.status} body=${r504.body.toString(Charsets.UTF_8)}")

                // Tampered/unpreparable bridge_paste.ack directory fails closed (HTTP 503 paste_failed, never 200 pasted)
                ackFile.delete()
                ackFile.mkdir()
                try {
                    val rTamper = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"tamper"}""".toByteArray()))
                    check("[PROTO-005] unpreparable ack dir fails closed -> HTTP 503 paste_failed",
                        rTamper.status == 503 && rTamper.body.toString(Charsets.UTF_8).contains("paste_failed"), "st=${rTamper.status} body=${rTamper.body.toString(Charsets.UTF_8)}")
                } finally {
                    ackFile.delete()
                }
            }

            // 3. web_remote.html ERR_MAP localizes paste_failed & paste_timeout cleanly
            val html = readLauncherFile("res/raw/web_remote.html")
            check("[PROTO-005] web_remote.html ERR_MAP defines paste_failed", Regex("""\bpaste_failed\s*:\s*'[^']+'""").containsMatchIn(html))
            check("[PROTO-005] web_remote.html ERR_MAP defines paste_timeout", Regex("""\bpaste_timeout\s*:\s*'[^']+'""").containsMatchIn(html))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Proto017ScreenshotErrVocabEndToEndAndShutdownGuards() {
        val tmpRoot = Files.createTempDirectory("cc7_proto017_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val errFile = File(filesDir, "remote_shot.err")

            // 1. All 12 bridge error codes align end-to-end + backward compat screencap_timeout/debounced + zero shell stderr leakage
            val expectedMap = mapOf(
                "screencap_timeout" to ("screenshot_timeout" to 504),
                "screenshot_timeout" to ("screenshot_timeout" to 504),
                "debounced" to ("screenshot_rate_limited" to 429),
                "screenshot_rate_limited" to ("screenshot_rate_limited" to 429),
                "bridge_unsafe_dest" to ("bridge_unsafe_dest" to 503),
                "bridge_unsafe_stage" to ("bridge_unsafe_stage" to 503),
                "bridge_stage_busy" to ("bridge_stage_busy" to 503),
                "bridge_perm_failed" to ("bridge_perm_failed" to 503),
                "bridge_screencap_failed" to ("bridge_screencap_failed" to 503),
                "bridge_empty_output" to ("bridge_empty_output" to 503),
                "bridge_invalid_png" to ("bridge_invalid_png" to 503),
                "bridge_stat_failed" to ("bridge_stat_failed" to 503),
                "bridge_move_failed" to ("bridge_move_failed" to 503),
                "bridge_inode_mismatch" to ("bridge_inode_mismatch" to 503)
            )
            for ((raw, exp) in expectedMap) {
                errFile.writeText("""{"ok":false,"error":"$raw","rc":1}""", Charsets.UTF_8)
                checkEq("[PROTO-017] readScreenshotError('$raw')", exp.first, RemoteApiHelpers.readScreenshotError(errFile))
            }
            // Raw stderr/paths MUST collapse to screenshot_failed (zero leak)
            for (bad in listOf("bridge_err /data/local/tmp/leak", "screencap: /dev/graphics/fb0 denied", "bridge_" + "a".repeat(45), "bridge_BAD")) {
                errFile.writeText("""{"ok":false,"error":"$bad","rc":1}""", Charsets.UTF_8)
                checkEq("[PROTO-017] raw error '$bad' sanitized to screenshot_failed", "screenshot_failed", RemoteApiHelpers.readScreenshotError(errFile))
            }

            // 1b. End-to-end Router HTTP contract for screencap_timeout (504), debounced (429 + Retry-After: 2), bridge_invalid_png (503)
            val httpStore = LauncherStore(InMemoryPrefs(), legacySp = null)
            httpStore.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val authHdr = mapOf("X-Auth-Token" to "654321")
            for ((rawErr, expStatus, expCode, expRetry) in listOf(
                arrayOf<Any>("screencap_timeout", 504, "screenshot_timeout", ""),
                arrayOf<Any>("debounced", 429, "screenshot_rate_limited", "2"),
                arrayOf<Any>("bridge_invalid_png", 503, "bridge_invalid_png", "")
            )) {
                val httpCtx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
                val httpBackend = LanWebRemoteBackend(httpCtx, httpStore, unsafeAlloc(Handler::class.java), { true })
                val httpRouter = LanWebRemoteRouter(httpBackend)
                withTestFifoOps(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                        errFile.writeText("""{"ok":false,"error":"$rawErr","rc":1}""", Charsets.UTF_8)
                        return length
                    }
                    override fun close(handle: Any) {}
                }) {
                    val resp = httpRouter.route(LanWebRemoteRouter.HttpRequest("GET", "/api/screenshot", headers = authHdr))
                    val bodyStr = resp.body.toString(Charsets.UTF_8)
                    val retryOk = (expRetry as String).isEmpty() || resp.extraHeaders["Retry-After"] == expRetry
                    check("[PROTO-017] Router GET /api/screenshot on '$rawErr' -> HTTP $expStatus $expCode",
                        resp.status == expStatus && bodyStr.contains(expCode as String) && retryOk,
                        "st=${resp.status} hdrs=${resp.extraHeaders} body=$bodyStr")
                }
            }

            // 2. captureScreenshotPng() isShutDown guard BEFORE dispatch (0 FIFO writes!)
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val fifoWrites = AtomicInteger(0)
            val pollStarted = CountDownLatch(1)
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    fifoWrites.incrementAndGet()
                    pollStarted.countDown()
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                val shutBackend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                shutBackend.shutdown()
                val rPre = shutBackend.captureScreenshotPng()
                checkEq("[PROTO-017] post-shutdown captureScreenshotPng returns screenshot_failed", null to "screenshot_failed", rPre)
                checkEq("[PROTO-017] post-shutdown captureScreenshotPng performs 0 FIFO writes", 0, fifoWrites.get())

                // 3. captureScreenshotPng() isShutDown guard INSIDE 8s poll loop -> aborts fast (<500ms) with screenshot_failed
                val liveBackend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                val midRes = AtomicReference<Pair<ByteArray?, String>?>(null)
                val t0 = System.nanoTime()
                val worker = Thread({
                    midRes.set(liveBackend.captureScreenshotPng())
                }, "cc7-proto017-poll").apply { isDaemon = true; start() }
                check("[PROTO-017] captureScreenshotPng entered 8s poll", pollStarted.await(2, TimeUnit.SECONDS))
                Thread.sleep(30L)
                liveBackend.shutdown()
                worker.join(1500L)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                check("[PROTO-017] shutdown() aborts 8s screenshot poll promptly (${elapsedMs}ms)", !worker.isAlive && elapsedMs < 800L, "alive=${worker.isAlive} ms=$elapsedMs")
                checkEq("[PROTO-017] shutdown-aborted screenshot returns screenshot_failed (not timeout)", null to "screenshot_failed", midRes.get())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency023SaveWallpaperValidationAtomicCommitAndZeroWrites() {
        val tmpRoot = Files.createTempDirectory("cc7_conc023_savewp_").toFile()
        val origVerifier = WallpaperRepository.headerVerifier
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val prefs = HookablePrefs()
            val store = LauncherStore(prefs, legacySp = null)
            store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.BUILTIN).withWallpaperIndex(WallpaperSource.BUILTIN, 1) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val validPng = makeValidPng(144)

            // 1. Upfront filename & MAX_UPLOAD_BYTES validation (0 prefs writes, 0 disk writes)
            val applies0 = prefs.applyCount
            checkEq("[CONCURRENCY-023] direct traversal filename -> invalid_filename", false to "invalid_filename", backend.saveWallpaper("../evil.png", validPng))
            checkEq("[CONCURRENCY-023] direct bad ext -> invalid_filename", false to "invalid_filename", backend.saveWallpaper("bad.txt", validPng))
            checkEq("[CONCURRENCY-023] direct oversized bytes -> payload_too_large", false to "payload_too_large",
                backend.saveWallpaper("huge.png", ByteArray(WebRemoteProtocol.MAX_UPLOAD_BYTES + 1)))
            checkEq("[CONCURRENCY-023] invalid saveWallpaper calls perform 0 prefs writes", applies0, prefs.applyCount)

            // 2. BUILTIN -> ALL upload commits wallpaperSource + index ATOMICALLY in 1 apply() (not 2!)
            val appliesBefore1 = prefs.applyCount
            val r1 = backend.saveWallpaper("atomic_a.png", validPng)
            checkEq("[CONCURRENCY-023] BUILTIN->ALL upload returns saved_switched_all", true to "saved_switched_all:atomic_a.png", r1)
            checkEq("[CONCURRENCY-023] wallpaperSource switched to ALL", WallpaperSource.ALL, store.readState().appearance.wallpaperSource)
            val expectedIdx = WallpaperRepository.indexOfCustomFile(ctx, WallpaperSource.ALL, File(filesDir, "uploaded_wallpapers/atomic_a.png"))
            check("[CONCURRENCY-023] resolved index >= 0", expectedIdx >= 0, "idx=$expectedIdx")
            checkEq("[CONCURRENCY-023] ALL index matches uploaded file", expectedIdx, store.wallpaperIndexFor(WallpaperSource.ALL))
            checkEq("[CONCURRENCY-023] source + index committed atomically in 1 apply() (not 2)", appliesBefore1 + 1, prefs.applyCount)

            // 3. Re-uploading same wallpaper when already ALL at same index -> 0 prefs writes!
            val appliesBeforeNoop = prefs.applyCount
            val rNoop = backend.saveWallpaper("atomic_a.png", validPng)
            checkEq("[CONCURRENCY-023] re-upload at same ALL index returns saved", true to "saved:atomic_a.png", rNoop)
            checkEq("[CONCURRENCY-023] unchanged ALL+index performs 0 prefs writes", appliesBeforeNoop, prefs.applyCount)

            // 4. Concurrent file vanishing between saveUploadedWallpaper and indexOfCustomFile -> 0 writes, BUILTIN preserved!
            store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.BUILTIN).withWallpaperIndex(WallpaperSource.BUILTIN, 3) }
            val vanishes = File(filesDir, "uploaded_wallpapers/vanish.png")
            val racingCtx = unsafeAlloc(RacingFilesContext::class.java).init(filesDir, extDir, vanishes, 2)
            val racingBackend = LanWebRemoteBackend(racingCtx, store, unsafeAlloc(Handler::class.java), { true })
            val appliesBeforeVanish = prefs.applyCount
            val rVanish = racingBackend.saveWallpaper("vanish.png", validPng)
            checkEq("[CONCURRENCY-023] vanished file returns wallpaper_not_found", false to "wallpaper_not_found", rVanish)
            checkEq("[CONCURRENCY-023] vanished file leaves BUILTIN unmutated", WallpaperSource.BUILTIN, store.readState().appearance.wallpaperSource)
            checkEq("[CONCURRENCY-023] vanished file performs 0 prefs writes", appliesBeforeVanish, prefs.applyCount)

            // 5. Directory scan inside saveWallpaper executes OUTSIDE STORE_LOCK
            val inScan = CountDownLatch(1)
            val releaseScan = CountDownLatch(1)
            var scanHits = 0
            WallpaperRepository.invalidateCustomCache()
            WallpaperRepository.headerVerifier = { f ->
                val ok = origVerifier(f)
                if (++scanHits == 1) {
                    inScan.countDown()
                    val rel = releaseScan.await(2, TimeUnit.SECONDS)
                    if (!rel) System.err.println("CONCURRENCY-023 scan latch timeout")
                }
                ok
            }
            val saveWorkerRes = AtomicReference<Pair<Boolean, String>?>(null)
            val saveWorker = Thread({
                saveWorkerRes.set(backend.saveWallpaper("scan_outside_lock.png", validPng))
            }, "cc7-c23-save").apply { isDaemon = true; start() }
            check("[CONCURRENCY-023] saveWallpaper entered wallpaper scan", inScan.await(3, TimeUnit.SECONDS))
            val readDone = CountDownLatch(1)
            val readMs = AtomicLong(Long.MAX_VALUE)
            val reader = Thread({
                val t0 = System.nanoTime()
                store.readState()
                readMs.set((System.nanoTime() - t0) / 1_000_000L)
                readDone.countDown()
            }, "cc7-c23-read").apply { isDaemon = true; start() }
            val fast = readDone.await(150, TimeUnit.MILLISECONDS)
            releaseScan.countDown()
            reader.join(2000L)
            saveWorker.join(2000L)
            check("[CONCURRENCY-023] readState() non-blocking during saveWallpaper scan (${readMs.get()}ms)", fast && readMs.get() < 150L, "fast=$fast ms=${readMs.get()}")
            checkEq("[CONCURRENCY-023] saveWallpaper completed cleanly", true, saveWorkerRes.get()?.first)
        } finally {
            WallpaperRepository.headerVerifier = origVerifier
            WallpaperRepository.invalidateCustomCache()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency024SupersededHomeRetryCallbacksNeverFire() {
        val tmpRoot = Files.createTempDirectory("cc7_conc024_home_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val deliveredEvents = CopyOnWriteArrayList<RemoteEvent>()
            var acceptUi = false
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { ev ->
                if (acceptUi) { deliveredEvents.add(ev); true } else false
            }, balEligibleCheck = { false })

            val postedBatch = CopyOnWriteArrayList<Runnable>()
            val removedBatch = CopyOnWriteArrayList<Runnable>()
            setBackendField(backend, "postDelayedOnMain", { r: Runnable, _: Long -> postedBatch.add(r); true })
            setBackendField(backend, "removeMainCallbacks", { r: Runnable -> removedBatch.add(r); Unit })

            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                // 1. Slow-path supersession: schedule AMBIENT_NOW retries -> supersede with AUDIO_BLACKOUT retries
                checkEq("[CONCURRENCY-024] ambient_now dispatched", true to "ambient_now", backend.dispatchAction("ambient_now", emptyMap()))
                val staleAmbientTasks = ArrayList(postedBatch)
                check("[CONCURRENCY-024] captured 3 ambient retry tasks", staleAmbientTasks.size == 3)
                postedBatch.clear()

                checkEq("[CONCURRENCY-024] audio_blackout dispatched", true to "audio_blackout", backend.dispatchAction("audio_blackout", emptyMap()))
                val liveBlackoutTasks = ArrayList(postedBatch)
                check("[CONCURRENCY-024] captured 3 blackout retry tasks", liveBlackoutTasks.size == 3)

                // Now UI becomes active, and already-dequeued stale AMBIENT_NOW tasks execute -> MUST NOT deliver AMBIENT_NOW!
                acceptUi = true
                staleAmbientTasks.forEach { it.run() }
                checkEq("[CONCURRENCY-024] superseded AMBIENT_NOW callbacks deliver 0 stale events", emptyList<RemoteEvent>(), deliveredEvents.toList())

                // Current AUDIO_BLACKOUT task still delivers exactly once
                liveBlackoutTasks.forEach { it.run() }
                checkEq("[CONCURRENCY-024] live AUDIO_BLACKOUT callback delivers exactly once", listOf(RemoteEvent.AUDIO_BLACKOUT), deliveredEvents.toList())

                // 2. Fast-path supersession: ambient_now schedules retries while UI detached -> UI attaches ->
                // audio_blackout takes direct notifyUiEvent() fast path -> MUST cancel & disarm all pending AMBIENT_NOW retries!
                acceptUi = false
                postedBatch.clear()
                removedBatch.clear()
                deliveredEvents.clear()
                checkEq("[CONCURRENCY-024] fast-path setup: ambient_now dispatched while UI detached",
                    true to "ambient_now", backend.dispatchAction("ambient_now", emptyMap()))
                val fastPathStaleAmbient = ArrayList(postedBatch)
                checkEq("[CONCURRENCY-024] fast-path setup: 3 ambient retry tasks queued", 3, fastPathStaleAmbient.size)
                checkEq("[CONCURRENCY-024] fast-path setup: pendingHomeTaskCount == 3", 3, backend.pendingHomeTaskCount())

                acceptUi = true
                checkEq("[CONCURRENCY-024] fast-path audio_blackout returns (true, audio_blackout)",
                    true to "audio_blackout", backend.dispatchAction("audio_blackout", emptyMap()))
                checkEq("[CONCURRENCY-024] fast-path audio_blackout clears pendingHomeTaskCount to 0", 0, backend.pendingHomeTaskCount())
                check("[CONCURRENCY-024] fast-path audio_blackout removes all 3 prior AMBIENT_NOW callbacks",
                    fastPathStaleAmbient.all { it in removedBatch }, "removed=${removedBatch.size}")

                // Even if previously-captured AMBIENT_NOW retry runnables run on Main Looper -> 0 stale AMBIENT_NOW events delivered!
                fastPathStaleAmbient.forEach { it.run() }
                checkEq("[CONCURRENCY-024] fast-path superseded AMBIENT_NOW tasks deliver 0 stale events (only AUDIO_BLACKOUT)",
                    listOf(RemoteEvent.AUDIO_BLACKOUT), deliveredEvents.toList())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug025ReusePortForegroundAndLatestStartIdNoDuplicateStatus() {
        val tmpRoot = Files.createTempDirectory("cc7_bug025_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val fixedPort = ServerSocket(0).use { it.reuseAddress = true; it.localPort }
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = fixedPort, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val fgCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            val mainQueue = CopyOnWriteArrayList<Runnable>()
            val postQueued = CountDownLatch(1)
            val stops = CopyOnWriteArrayList<Int>()
            val createdSrvs = CopyOnWriteArrayList<LanWebRemoteServer>()

            val svc = unsafeAlloc(LanWebRemoteService::class.java)
            setAnyField(svc, "store", store)
            setAnyField(svc, "backend", backend)
            setAnyField(svc, "foregroundStarter", { port: Int, sid: Int -> fgCalls.add(port to sid); true })
            setAnyField(svc, "mainPoster", { r: Runnable -> mainQueue.add(r); postQueued.countDown(); true })
            setAnyField(svc, "mainCallbacksCleaner", { Unit })
            setAnyField(svc, "selfStopper", { sid: Int -> stops.add(sid); Unit })
            setAnyField(svc, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                LanWebRemoteServer(port, router, onFatalStop = onFatal).also { createdSrvs.add(it) }
            })
            LanWebRemoteService.setStatusListener { statusEvents.add(it) }
            try {
                // 1. startId=1 binds on fixedPort asynchronously & queues postToMain (not yet run)
                svc.onStartCommand(null, 0, 1)
                check("[BUG-025] start #1 bound & queued postToMain", postQueued.await(3, TimeUnit.SECONDS))

                // 2. startId=2 hits sync reusePort fast-path -> MUST call foregroundStarter(fixedPort, 2) and emit status ONCE!
                val rc2 = svc.onStartCommand(null, 0, 2)
                checkEq("[BUG-025] sync reusePort returns START_STICKY", android.app.Service.START_STICKY, rc2)
                checkEq("[BUG-025] sync reusePort refreshed foreground with (fixedPort, startId=2)", listOf(fixedPort to 2), fgCalls.toList())
                checkEq("[BUG-025] sync reusePort emitted 1 running status", 1, statusEvents.count { it.running })

                // 3. Draining stale postToMain from startId=1 MUST NOT duplicate status or call foregroundStarter with stale startId=1!
                while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
                checkEq("[BUG-025] draining queued postToMain emits 0 duplicate running statuses", 1, statusEvents.count { it.running })
                checkEq("[BUG-025] foregroundStarter never called with stale startId=1", listOf(fixedPort to 2), fgCalls.toList())

                // 4. Async postToMain failure path uses latestStartId (not stale captured startId)
                val svcFail = unsafeAlloc(LanWebRemoteService::class.java)
                val busySock = ServerSocket(0)
                val busyPort = busySock.localPort
                val storeFail = LauncherStore(InMemoryPrefs(), legacySp = null)
                storeFail.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = busyPort, pin = "654321")) }
                val failQueue = CopyOnWriteArrayList<Runnable>()
                val failQueued = CountDownLatch(1)
                val failStops = CopyOnWriteArrayList<Int>()
                setAnyField(svcFail, "store", storeFail)
                setAnyField(svcFail, "backend", backend)
                setAnyField(svcFail, "foregroundStarter", { _: Int, _: Int -> true })
                setAnyField(svcFail, "mainPoster", { r: Runnable -> failQueue.add(r); failQueued.countDown(); true })
                setAnyField(svcFail, "mainCallbacksCleaner", { Unit })
                setAnyField(svcFail, "selfStopper", { sid: Int -> failStops.add(sid); Unit })
                try {
                    svcFail.onStartCommand(null, 0, 10)
                    check("[BUG-025] bind-fail queued postToMain", failQueued.await(3, TimeUnit.SECONDS))
                    // Simulate latestStartId advancing to 15 before postToMain executes
                    setAnyField(svcFail, "latestStartId", 15)
                    while (failQueue.isNotEmpty()) failQueue.removeAt(0).run()
                    checkEq("[BUG-025] async postToMain stopSelfWithForeground uses latestStartId=15 (not stale 10)", listOf(15), failStops.toList())
                } finally {
                    busySock.close()
                    try { svcFail.onDestroy() } catch (_: Throwable) {}
                }
            } finally {
                try { svc.onDestroy() } catch (_: Throwable) {}
                createdSrvs.forEach { it.stop() }
                (getAnyField(svc, "serverIo") as? ExecutorService)?.shutdownNow()
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug026OnCreateForegroundAbortAndStaleOnDestroyOwnerGate() {
        val tmpRoot = Files.createTempDirectory("cc7_bug026_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            LanWebRemoteService.setStatusListener { statusEvents.add(it) }
            try {
                // 1. onCreate() foreground failure aborts instance -> onStartCommand returns START_NOT_STICKY with 0 binds & 0 duplicate errors
                val svcAbort = unsafeAlloc(LanWebRemoteService::class.java)
                val factoryCalls = AtomicInteger(0)
                val stops = CopyOnWriteArrayList<Int>()
                setAnyField(svcAbort, "store", store)
                setAnyField(svcAbort, "backend", backend)
                setAnyField(svcAbort, "serverIoRunner", { task: () -> Unit -> task() })
                setAnyField(svcAbort, "mainPoster", { r: Runnable -> r.run(); true })
                setAnyField(svcAbort, "mainCallbacksCleaner", { Unit })
                setAnyField(svcAbort, "selfStopper", { sid: Int -> stops.add(sid); Unit })
                setAnyField(svcAbort, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    factoryCalls.incrementAndGet()
                    LanWebRemoteServer(port, router, onFatalStop = onFatal)
                })
                val createFgInit = LanWebRemoteService::class.java.declaredMethods.firstOrNull {
                    it.name.startsWith("runCreateForegroundInit") && it.parameterCount == 1
                }
                check("[BUG-026] LanWebRemoteService exposes runCreateForegroundInit wired from onCreate()", createFgInit != null)
                val svcSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteService.kt")
                check("[BUG-026] onCreate() calls runCreateForegroundInit", svcSrc.contains("runCreateForegroundInit("))
                if (createFgInit != null) {
                    createFgInit.isAccessible = true
                    // No foregroundStarter hook -> real startSilentForeground catches Stub! Throwable, emits 1 error, returns false!
                    val fgOk = createFgInit.invoke(svcAbort, 8765) as Boolean
                    checkEq("[BUG-026] real startSilentForeground failure in create returns false", false, fgOk)
                    val errorsAfterCreate = statusEvents.size
                    checkEq("[BUG-026] create foreground failure emitted exactly 1 error status", 1, errorsAfterCreate)
                    val startRc = svcAbort.onStartCommand(null, 0, 1)
                    checkEq("[BUG-026] onStartCommand after create abort returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, startRc)
                    checkEq("[BUG-026] onStartCommand after create abort never calls serverFactory", 0, factoryCalls.get())
                    checkEq("[BUG-026] onStartCommand after create abort emits 0 duplicate errors", errorsAfterCreate, statusEvents.size)
                } else {
                    // Base code probe: calling startSilentForeground directly does NOT abort onStartCommand -> proves BUG-026!
                    val sfM = LanWebRemoteService::class.java.declaredMethods.firstOrNull { it.name == "startSilentForeground" && it.parameterCount == 2 }
                    sfM?.isAccessible = true
                    try { sfM?.invoke(svcAbort, 8765, -1) } catch (_: Throwable) {}
                    setAnyField(svcAbort, "foregroundStarter", { _: Int, _: Int -> true })
                    val startRc = svcAbort.onStartCommand(null, 0, 1)
                    checkEq("[BUG-026] onStartCommand after failed create foreground returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, startRc)
                    checkEq("[BUG-026] onStartCommand after failed create foreground binds 0 servers", 0, factoryCalls.get())
                    try { svcAbort.onDestroy() } catch (_: Throwable) {}
                }

                // 2. Stale instance svc1.onDestroy() MUST NOT clobber newer live instance svc2's running=true companion status!
                statusEvents.clear()
                val created = CopyOnWriteArrayList<LanWebRemoteServer>()
                fun makeLiveSvc(): LanWebRemoteService = unsafeAlloc(LanWebRemoteService::class.java).also { s ->
                    setAnyField(s, "store", store)
                    setAnyField(s, "backend", LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
                    setAnyField(s, "foregroundStarter", { _: Int, _: Int -> true })
                    setAnyField(s, "serverIoRunner", { task: () -> Unit -> task() })
                    setAnyField(s, "mainPoster", { r: Runnable -> r.run(); true })
                    setAnyField(s, "mainCallbacksCleaner", { Unit })
                    setAnyField(s, "selfStopper", { _: Int -> Unit })
                    setAnyField(s, "serverFactory", { _: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                        LanWebRemoteServer(0, router, onFatalStop = onFatal).also { created.add(it) }
                    })
                }
                val svc1 = makeLiveSvc()
                val svc2 = makeLiveSvc()
                try {
                    svc1.onStartCommand(null, 0, 1)
                    checkEq("[BUG-026] svc1 started running=true", true, LanWebRemoteService.isServerRunning)
                    svc2.onStartCommand(null, 0, 1)
                    checkEq("[BUG-026] svc2 started running=true", true, LanWebRemoteService.isServerRunning)
                    statusEvents.clear()

                    // Stale svc1 destroys late -> MUST NOT clobber svc2's running=true status!
                    try { svc1.onDestroy() } catch (_: Throwable) {}
                    checkEq("[BUG-026] stale svc1.onDestroy() preserves svc2 isServerRunning=true", true, LanWebRemoteService.isServerRunning)
                    checkEq("[BUG-026] stale svc1.onDestroy() emits 0 false stopped status events", 0, statusEvents.size)

                    // Active owner svc2 destroys -> cleanly transitions isServerRunning to false & emits 1 stop status
                    try { svc2.onDestroy() } catch (_: Throwable) {}
                    checkEq("[BUG-026] active svc2.onDestroy() clears isServerRunning=false", false, LanWebRemoteService.isServerRunning)
                    checkEq("[BUG-026] active svc2.onDestroy() emits 1 stopped status", 1, statusEvents.size)
                } finally {
                    created.forEach { it.stop() }
                }
            } finally {
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency019CrossInstanceTeardownStartupBarrierNoBindException() {
        val tmpRoot = Files.createTempDirectory("cc7_conc019_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val fixedPort = ServerSocket(0).use { it.reuseAddress = true; it.localPort }
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = fixedPort, pin = "654321")) }

            val created = CopyOnWriteArrayList<LanWebRemoteServer>()
            val svc1 = unsafeAlloc(LanWebRemoteService::class.java)
            val svc2 = unsafeAlloc(LanWebRemoteService::class.java)
            val srv1StoppedAtNs = AtomicLong(0L)
            val srv2BindStartedAtNs = AtomicLong(0L)
            val svc2Done = CountDownLatch(1)
            val slowTeardownThreads = CopyOnWriteArrayList<Thread>()

            setAnyField(svc1, "store", store)
            setAnyField(svc1, "backend", LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
            setAnyField(svc1, "foregroundStarter", { _: Int, _: Int -> true })
            setAnyField(svc1, "mainPoster", { r: Runnable -> r.run(); true })
            setAnyField(svc1, "mainCallbacksCleaner", { Unit })
            setAnyField(svc1, "selfStopper", { _: Int -> Unit })
            var svc1DestroyMode = false
            setAnyField(svc1, "serverIoRunner", { task: () -> Unit ->
                if (!svc1DestroyMode) {
                    task()
                } else {
                    // Simulate slow async onDestroy teardown (200ms before ServerSocket.close())
                    val t = Thread({
                        Thread.sleep(200L)
                        task()
                        srv1StoppedAtNs.set(System.nanoTime())
                    }, "cc7-c19-slow-teardown").apply { isDaemon = true; start() }
                    slowTeardownThreads.add(t)
                }
            })
            setAnyField(svc1, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                LanWebRemoteServer(port, router, onFatalStop = onFatal).also { created.add(it) }
            })

            setAnyField(svc2, "store", store)
            setAnyField(svc2, "backend", LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
            setAnyField(svc2, "foregroundStarter", { _: Int, _: Int -> true })
            setAnyField(svc2, "mainPoster", { r: Runnable -> r.run(); svc2Done.countDown(); true })
            setAnyField(svc2, "mainCallbacksCleaner", { Unit })
            setAnyField(svc2, "selfStopper", { _: Int -> Unit })
            setAnyField(svc2, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                srv2BindStartedAtNs.set(System.nanoTime())
                LanWebRemoteServer(port, router, onFatalStop = onFatal).also { created.add(it) }
            })

            try {
                // 1. svc1 binds fixedPort synchronously
                svc1.onStartCommand(null, 0, 1)
                checkEq("[CONCURRENCY-019] svc1 bound fixedPort", true, created.firstOrNull()?.isRunning() == true)

                // 2. Rapid OFF->ON: svc1.onDestroy() starts slow async teardown; svc2.onStartCommand() fires IMMEDIATELY!
                svc1DestroyMode = true
                try { svc1.onDestroy() } catch (_: Throwable) {}
                svc2.onStartCommand(null, 0, 1)

                check("[CONCURRENCY-019] svc2 completed async start", svc2Done.await(5, TimeUnit.SECONDS))
                slowTeardownThreads.forEach { it.join(3000L) }
                val srv2 = created.lastOrNull()
                checkEq("[CONCURRENCY-019] svc2 bound fixedPort without BindException", true, srv2 != null && srv2 !== created.firstOrNull() && srv2.isRunning())
                checkEq("[CONCURRENCY-019] zero BindException lastStartError", "", LanWebRemoteService.lastStartError)
                checkEq("[CONCURRENCY-019] LanWebRemoteService.isServerRunning is true", true, LanWebRemoteService.isServerRunning)
                check("[CONCURRENCY-019] srv1 stopped before svc2 attempted bind",
                    created.firstOrNull()?.isRunning() == false && srv2BindStartedAtNs.get() > 0L)
            } finally {
                try { svc2.onDestroy() } catch (_: Throwable) {}
                slowTeardownThreads.forEach { it.join(2000L) }
                created.forEach { it.stop() }
                (getAnyField(svc2, "serverIo") as? ExecutorService)?.shutdownNow()
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency020ExecutorRejectAndFactoryThrowStopForeground() {
        val tmpRoot = Files.createTempDirectory("cc7_conc020_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            LanWebRemoteService.setStatusListener { statusEvents.add(it) }
            try {
                // 1. Executor rejection (dispatchServerIo returns false) -> reportServerStatus(false), stopSelfWithForeground(startId), START_NOT_STICKY
                val svcRej = unsafeAlloc(LanWebRemoteService::class.java)
                val rejStops = CopyOnWriteArrayList<Int>()
                setAnyField(svcRej, "store", store)
                setAnyField(svcRej, "backend", backend)
                setAnyField(svcRej, "foregroundStarter", { _: Int, _: Int -> true })
                setAnyField(svcRej, "mainPoster", { r: Runnable -> r.run(); true })
                setAnyField(svcRej, "mainCallbacksCleaner", { Unit })
                setAnyField(svcRej, "selfStopper", { sid: Int -> rejStops.add(sid); Unit })
                setAnyField(svcRej, "serverIoRunner", { _: () -> Unit -> throw RejectedExecutionException("pool full") })

                val rcRej = try { svcRej.onStartCommand(null, 0, 7) } catch (_: Throwable) { -99 }
                checkEq("[CONCURRENCY-020] executor reject returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, rcRej)
                checkEq("[CONCURRENCY-020] executor reject stops foreground service with startId=7", listOf(7), rejStops.toList())
                check("[CONCURRENCY-020] executor reject reports error status (running=false)",
                    statusEvents.any { !it.running && it.error.isNotBlank() } && !LanWebRemoteService.isServerRunning, "events=$statusEvents")

                // 2. Unexpected Throwable from serverFactory (async on ambient-web-io) -> catches, reports error, stops foreground service (no zombie!)
                statusEvents.clear()
                val svcBoom = unsafeAlloc(LanWebRemoteService::class.java)
                val boomStops = CopyOnWriteArrayList<Int>()
                val boomStopLatch = CountDownLatch(1)
                setAnyField(svcBoom, "store", store)
                setAnyField(svcBoom, "backend", backend)
                setAnyField(svcBoom, "foregroundStarter", { _: Int, _: Int -> true })
                setAnyField(svcBoom, "mainPoster", { r: Runnable -> r.run(); true })
                setAnyField(svcBoom, "mainCallbacksCleaner", { Unit })
                setAnyField(svcBoom, "selfStopper", { sid: Int -> boomStops.add(sid); boomStopLatch.countDown(); Unit })
                setAnyField(svcBoom, "serverFactory", { _: Int, _: LanWebRemoteRouter, _: (String) -> Unit ->
                    throw IllegalStateException("simulated factory boom")
                })
                try {
                    svcBoom.onStartCommand(null, 0, 11)
                    check("[CONCURRENCY-020] async factory throw invokes stopSelfWithForeground", boomStopLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-020] async factory throw stopped with startId=11", listOf(11), boomStops.toList())
                    check("[CONCURRENCY-020] async factory throw reported non-blank error & running=false",
                        statusEvents.any { !it.running && it.error.isNotBlank() } && !LanWebRemoteService.isServerRunning, "events=$statusEvents")
                } finally {
                    try { svcBoom.onDestroy() } catch (_: Throwable) {}
                    (getAnyField(svcBoom, "serverIo") as? ExecutorService)?.shutdownNow()
                }

                // 3. Synchronous factory throw via serverIoRunner -> also returns START_NOT_STICKY!
                statusEvents.clear()
                val svcSyncBoom = unsafeAlloc(LanWebRemoteService::class.java)
                val syncStops = CopyOnWriteArrayList<Int>()
                setAnyField(svcSyncBoom, "store", store)
                setAnyField(svcSyncBoom, "backend", backend)
                setAnyField(svcSyncBoom, "foregroundStarter", { _: Int, _: Int -> true })
                setAnyField(svcSyncBoom, "serverIoRunner", { task: () -> Unit -> task() })
                setAnyField(svcSyncBoom, "mainPoster", { r: Runnable -> r.run(); true })
                setAnyField(svcSyncBoom, "mainCallbacksCleaner", { Unit })
                setAnyField(svcSyncBoom, "selfStopper", { sid: Int -> syncStops.add(sid); Unit })
                setAnyField(svcSyncBoom, "serverFactory", { _: Int, _: LanWebRemoteRouter, _: (String) -> Unit ->
                    throw RuntimeException("sync boom")
                })
                val rcSync = try { svcSyncBoom.onStartCommand(null, 0, 12) } catch (_: Throwable) { -99 }
                checkEq("[CONCURRENCY-020] sync factory throw returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, rcSync)
                checkEq("[CONCURRENCY-020] sync factory throw stops foreground service with startId=12", listOf(12), syncStops.toList())
            } finally {
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency021StartupFatalStopBeforePublishNeverLeavesZombie() {
        val tmpRoot = Files.createTempDirectory("cc7_conc021_fatal_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestFilesContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            val stops = CopyOnWriteArrayList<Int>()
            val stopCalledLatch = CountDownLatch(1)
            val createdSrv = AtomicReference<LanWebRemoteServer?>(null)

            val svc = unsafeAlloc(LanWebRemoteService::class.java)
            setAnyField(svc, "store", store)
            setAnyField(svc, "backend", backend)
            setAnyField(svc, "foregroundStarter", { _: Int, _: Int -> true })
            setAnyField(svc, "mainPoster", { r: Runnable -> r.run(); true })
            setAnyField(svc, "mainCallbacksCleaner", { Unit })
            setAnyField(svc, "selfStopper", { sid: Int -> stops.add(sid); stopCalledLatch.countDown(); Unit })
            setAnyField(svc, "serverFactory", { _: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                LanWebRemoteServer(0, router, onFatalStop = onFatal).also { srv ->
                    createdSrv.set(srv)
                    val injectedOnce = AtomicBoolean(false)
                    setAnyField(srv, "serverSocketFactory", {
                        object : ServerSocket() {
                            override fun getLocalPort(): Int {
                                val p = super.getLocalPort()
                                // Deterministic pre-publish fatal stop: fires strictly BEFORE srv.start() returns true & BEFORE stateLock publish!
                                if (injectedOnce.compareAndSet(false, true)) {
                                    setAnyField(srv, "running", false)
                                    try { super.close() } catch (_: Throwable) {}
                                    onFatal("Injected pre-publish fatal socket error")
                                }
                                return p
                            }
                        }
                    })
                }
            })

            LanWebRemoteService.setStatusListener { statusEvents.add(it) }
            try {
                svc.onStartCommand(null, 0, 21)
                val drain = CountDownLatch(1)
                (getAnyField(svc, "serverIo") as? ExecutorService)?.execute { drain.countDown() }
                check("[CONCURRENCY-021] serverIo drained cleanly", drain.await(3, TimeUnit.SECONDS))
                val stopped = stopCalledLatch.await(300, TimeUnit.MILLISECONDS)

                check("[CONCURRENCY-021] pre-publish fatal stop invoked stopSelfWithForeground (no zombie FGS)", stopped && stops.contains(21), "stops=$stops")
                checkEq("[CONCURRENCY-021] pre-publish fatal stop never leaves isServerRunning=true", false, LanWebRemoteService.isServerRunning)
                check("[CONCURRENCY-021] pre-publish fatal stop records non-blank lastStartError", LanWebRemoteService.lastStartError.isNotBlank(), "err=${LanWebRemoteService.lastStartError}")
                checkEq("[CONCURRENCY-021] dead server never published to server field", null, getAnyField(svc, "server"))
                checkEq("[CONCURRENCY-021] dead server never published to ioActiveServer field", null, getAnyField(svc, "ioActiveServer"))
                check("[CONCURRENCY-021] statusListener never received false running=true", statusEvents.none { it.running }, "events=$statusEvents")
            } finally {
                try { svc.onDestroy() } catch (_: Throwable) {}
                createdSrv.get()?.stop()
                (getAnyField(svc, "serverIo") as? ExecutorService)?.shutdownNow()
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // =========================================================================
    // Phase 4.2 Wave B Stage 2A — 8 Dedicated Spec IDs + 7 Cross-Cutting Hooks
    // =========================================================================

    private class TestSystemContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var extDir: File? = null
        private var pkg: String = "com.will.ambienthome"
        var onStartFgs: ((android.content.Intent?) -> android.content.ComponentName?)? = null
        var onStopSvc: ((android.content.Intent?) -> Boolean)? = null
        val startedIntents = CopyOnWriteArrayList<android.content.Intent>()

        fun init(filesDir: File, externalDir: File, pkgName: String = "com.will.ambienthome"): TestSystemContext {
            fDir = filesDir; extDir = externalDir; pkg = pkgName; return this
        }
        override fun getFilesDir(): File = fDir!!
        override fun getExternalFilesDir(type: String?): File = extDir!!
        override fun getPackageName(): String = pkg
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
        override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? =
            onStartFgs?.invoke(service)
        override fun stopService(name: android.content.Intent?): Boolean =
            onStopSvc?.invoke(name) ?: true
        override fun startActivity(intent: android.content.Intent?) {
            if (intent != null) startedIntents.add(intent)
        }
    }

    private fun testCc7P42Sec010FailClosedPasteAckGuard() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_sec010_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }

            // 1. Instrumented sendPasteCommand + clipboardWriter when bridge_paste.ack is a directory (prep == null):
            //    MUST fail closed with (false, "paste_failed") with 0 clipboard mutations and 0 sendPasteCommand calls!
            val ackPath = File(filesDir, "bridge_paste.ack")
            ackPath.mkdir()
            val clipWrites1 = AtomicInteger(0)
            val pasteCmdCalls1 = AtomicInteger(0)
            val backend1 = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend1, "clipboardWriter", { _: String -> clipWrites1.incrementAndGet(); true })
            setBackendField(backend1, "postOnMain", { r: Runnable -> r.run(); true })
            setBackendField(backend1, "sendPasteCommand", { _: Context, _: String ->
                pasteCmdCalls1.incrementAndGet()
                RootBridgeClient.BridgeResult(true) to true
            })
            val res1 = backend1.dispatchKeyOrText(null, "secret-otp-123456")
            checkEq("[SEC-010] directory at bridge_paste.ack fails closed with paste_failed", false to "paste_failed", res1)
            checkEq("[SEC-010] directory at bridge_paste.ack performs 0 sendPasteCommand FIFO dispatches", 0, pasteCmdCalls1.get())
            checkEq("[SEC-010] directory at bridge_paste.ack performs 0 clipboard mutations", 0, clipWrites1.get())

            // 2. End-to-end Router POST /api/text with production sendPasteCommand + live FifoOps + tampered ack dir/symlink:
            //    MUST return HTTP 503 paste_failed with fifoWrites == 0 and clipboardWrites == 0!
            val clipWrites2 = AtomicInteger(0)
            val fifoWrites2 = AtomicInteger(0)
            val backend2 = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend2, "clipboardWriter", { _: String -> clipWrites2.incrementAndGet(); true })
            setBackendField(backend2, "postOnMain", { r: Runnable -> r.run(); true })
            val router2 = LanWebRemoteRouter(backend2)
            val auth = mapOf("X-Auth-Token" to "654321")
            File(filesDir, "remote.fifo").writeText("fifo")

            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    fifoWrites2.incrementAndGet()
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                val rDir = router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"hello"}""".toByteArray()))
                checkEq("[SEC-010] POST /api/text with directory bridge_paste.ack -> HTTP 503", 503, rDir.status)
                check("[SEC-010] POST /api/text response contains paste_failed", rDir.body.toString(Charsets.UTF_8).contains("paste_failed"))
                checkEq("[SEC-010] POST /api/text with directory bridge_paste.ack -> fifoWrites == 0", 0, fifoWrites2.get())
                checkEq("[SEC-010] POST /api/text with directory bridge_paste.ack -> clipboardWrites == 0", 0, clipWrites2.get())

                // Simulated symlink at bridge_paste.ack via WebRemoteProtocol.isSymlinkPath hook
                ackPath.delete()
                ackPath.writeText("""{"ok":true,"rc":0,"seq":1,"ack":"00000000"}""", Charsets.UTF_8)
                val prevSym = WebRemoteProtocol.isSymlinkPath
                WebRemoteProtocol.isSymlinkPath = { p -> p.fileName?.toString() == "bridge_paste.ack" }
                try {
                    val rSym = router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"symlink"}""".toByteArray()))
                    checkEq("[SEC-010] POST /api/text with symlink bridge_paste.ack -> HTTP 503", 503, rSym.status)
                    checkEq("[SEC-010] POST /api/text with symlink bridge_paste.ack -> fifoWrites == 0", 0, fifoWrites2.get())
                    checkEq("[SEC-010] POST /api/text with symlink bridge_paste.ack -> clipboardWrites == 0", 0, clipWrites2.get())
                } finally {
                    WebRemoteProtocol.isSymlinkPath = prevSym
                    ackPath.delete()
                }
            }

            // 3. Negative criterion: when root bridge FIFO is genuinely absent/not running and filesDir is clean,
            //    copied_only fallback works cleanly (commits clipboard once, returns HTTP 200 copied_only)!
            File(filesDir, "remote.fifo").delete()
            ackPath.delete()
            clipWrites2.set(0)
            val rCopied = router2.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = """{"text":"unrooted text"}""".toByteArray()))
            checkEq("[SEC-010] unrooted clean filesDir POST /api/text -> HTTP 200", 200, rCopied.status)
            check("[SEC-010] unrooted clean filesDir POST /api/text -> copied_only", rCopied.body.toString(Charsets.UTF_8).contains("copied_only"))
            checkEq("[SEC-010] unrooted clean filesDir commits clipboard once", 1, clipWrites2.get())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Concurrency025UnifiedCompanionStatusLockAndSyncRunning() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_conc025_").toFile()
        try {
            resetServiceCompanionStatus()
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }

            val created = CopyOnWriteArrayList<LanWebRemoteServer>()
            val svcLive = unsafeAlloc(LanWebRemoteService::class.java)
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            setAnyField(svcLive, "store", store)
            setAnyField(svcLive, "backend", LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true }))
            setAnyField(svcLive, "foregroundStarter", { _: Int, _: Int -> true })
            setAnyField(svcLive, "serverIoRunner", { task: () -> Unit -> task() })
            setAnyField(svcLive, "mainPoster", { r: Runnable -> r.run(); true })
            setAnyField(svcLive, "mainCallbacksCleaner", { Unit })
            setAnyField(svcLive, "selfStopper", { _: Int -> Unit })
            setAnyField(svcLive, "serverFactory", { _: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                LanWebRemoteServer(0, router, onFatalStop = onFatal).also { created.add(it) }
            })

            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            val lockHeldDuringCallback = AtomicBoolean(false)
            val companionLockObj = LanWebRemoteService::class.java.getDeclaredField("companionLock").apply { isAccessible = true }.get(null)!!

            try {
                // 0. Direct companionLock exclusion proof: reportServerStatus MUST NOT mutate isServerRunning/lastStartError
                //    while another thread holds companionLock (proves unified lock eliminating split-lock TOCTOU)!
                val lockHeld = CountDownLatch(1)
                val releaseLock = CountDownLatch(1)
                val locker = Thread({
                    synchronized(companionLockObj) {
                        lockHeld.countDown()
                        releaseLock.await(3, TimeUnit.SECONDS)
                    }
                }, "cc7-c25-holder").apply { isDaemon = true; start() }
                check("[CONCURRENCY-025] companionLock holder acquired lock", lockHeld.await(2, TimeUnit.SECONDS))
                val mutatedWhileLocked = AtomicBoolean(false)
                val writerDone = CountDownLatch(1)
                val writer = Thread({
                    LanWebRemoteService.reportServerStatus(true, 8765, "race-probe")
                    writerDone.countDown()
                }, "cc7-c25-writer").apply { isDaemon = true; start() }
                val bypassedLock = writerDone.await(120, TimeUnit.MILLISECONDS)
                if (bypassedLock || LanWebRemoteService.lastStartError == "race-probe") {
                    mutatedWhileLocked.set(true)
                }
                releaseLock.countDown()
                locker.join(2000L)
                writer.join(2000L)
                checkEq("[CONCURRENCY-025] companion status never mutates outside companionLock", false, mutatedWhileLocked.get())
                resetServiceCompanionStatus()

                // Start live active instance -> activeInstance == svcLive, isServerRunning == true
                svcLive.onStartCommand(null, 0, 1)
                checkEq("[CONCURRENCY-025] svcLive started with isServerRunning=true", true, LanWebRemoteService.isServerRunning)

                LanWebRemoteService.setStatusListener { st ->
                    // Verify external callback is NEVER invoked while holding companionLock!
                    val probeLatch = CountDownLatch(1)
                    val acquired = AtomicBoolean(false)
                    Thread({
                        synchronized(companionLockObj) { acquired.set(true) }
                        probeLatch.countDown()
                    }, "cc7-c25-lockprobe").apply { isDaemon = true; start() }
                    if (!probeLatch.await(300, TimeUnit.MILLISECONDS) || !acquired.get()) {
                        lockHeldDuringCallback.set(true)
                    }
                    statusEvents.add(st)
                }

                var startOp: (Context) -> Unit = { c -> c.startForegroundService(null) }
                var stopOp: (Context) -> Unit = { c -> c.stopService(null) }
                val ctrlField = LanWebRemoteService::class.java.declaredFields
                    .firstOrNull { it.name == "serviceControlOps" }?.apply { isAccessible = true }
                ctrlField?.set(null, ({ c: Context -> startOp(c) }) to ({ c: Context -> stopOp(c) }))
                check("[CONCURRENCY-025] LanWebRemoteService exposes JVM-safe serviceControlOps / Intent try-guard", ctrlField != null)

                fun safeSync(c: Context, en: Boolean): Boolean = try {
                    LanWebRemoteService.syncRunning(c, en); true
                } catch (_: Throwable) {
                    false
                }

                // 1. syncRunning(ctx, false) when ctx.stopService throws MUST NOT flip isServerRunning=false or notify statusListener!
                statusEvents.clear()
                ctx.onStopSvc = { throw SecurityException("stopService denied") }
                checkEq("[CONCURRENCY-025] syncRunning(false) catches stopService failure cleanly", true, safeSync(ctx, false))
                checkEq("[CONCURRENCY-025] throwing stopService preserves isServerRunning=true", true, LanWebRemoteService.isServerRunning)
                checkEq("[CONCURRENCY-025] throwing stopService emits 0 premature stopped notifications", 0, statusEvents.size)

                // 2. syncRunning(ctx, true) while activeInstance != null && isServerRunning == true when startForegroundService throws
                //    MUST NOT falsely transition isServerRunning to false while existing server remains active!
                statusEvents.clear()
                ctx.onStartFgs = { throw IllegalStateException("background FGS start blocked") }
                checkEq("[CONCURRENCY-025] syncRunning(true) catches startForegroundService failure cleanly", true, safeSync(ctx, true))
                checkEq("[CONCURRENCY-025] throwing startForegroundService with live activeInstance preserves isServerRunning=true",
                    true, LanWebRemoteService.isServerRunning)
                checkEq("[CONCURRENCY-025] throwing startForegroundService with live activeInstance emits 0 false stopped events",
                    0, statusEvents.size)

                // 3. When stopService succeeds, syncRunning(ctx, false) transitions to stopped cleanly AFTER stopService returns,
                //    and callback runs WITHOUT holding companionLock!
                val wasRunningDuringStopCall = AtomicBoolean(false)
                ctx.onStopSvc = {
                    wasRunningDuringStopCall.set(LanWebRemoteService.isServerRunning)
                    true
                }
                checkEq("[CONCURRENCY-025] syncRunning(false) completes cleanly", true, safeSync(ctx, false))
                checkEq("[CONCURRENCY-025] isServerRunning remained true DURING ctx.stopService() execution", true, wasRunningDuringStopCall.get())
                checkEq("[CONCURRENCY-025] isServerRunning became false AFTER ctx.stopService() succeeded", false, LanWebRemoteService.isServerRunning)
                checkEq("[CONCURRENCY-025] statusListener received 1 stopped event after stopService", 1, statusEvents.size)
                checkEq("[CONCURRENCY-025] statusListener never invoked while holding companionLock", false, lockHeldDuringCallback.get())

                // 4. When activeInstance is NOT running, throwing startForegroundService DOES report error status
                LanWebRemoteService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, null)
                statusEvents.clear()
                ctx.onStartFgs = { throw SecurityException("fgs denied when stopped") }
                checkEq("[CONCURRENCY-025] syncRunning(true) when stopped catches throw cleanly", true, safeSync(ctx, true))
                checkEq("[CONCURRENCY-025] throwing startForegroundService when stopped keeps isServerRunning=false", false, LanWebRemoteService.isServerRunning)
                check("[CONCURRENCY-025] throwing startForegroundService when stopped records non-blank lastStartError",
                    LanWebRemoteService.lastStartError.isNotBlank() && statusEvents.size == 1, "err=${LanWebRemoteService.lastStartError}")
                checkEq("[CONCURRENCY-025] error callback never invoked while holding companionLock", false, lockHeldDuringCallback.get())
            } finally {
                LanWebRemoteService::class.java.declaredFields
                    .firstOrNull { it.name == "serviceControlOps" }?.apply { isAccessible = true }?.set(null, null)
                try { svcLive.onDestroy() } catch (_: Throwable) {}
                created.forEach { it.stop() }
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug024OnStartCommandStopsSelfWhenCreateAborted() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_bug024_").toFile()
        try {
            resetServiceCompanionStatus()
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })

            val statusEvents = CopyOnWriteArrayList<LanWebRemoteService.ServerStatus>()
            LanWebRemoteService.setStatusListener { statusEvents.add(it) }
            try {
                val svc = unsafeAlloc(LanWebRemoteService::class.java)
                val stops = CopyOnWriteArrayList<Int>()
                val factoryCalls = AtomicInteger(0)
                setAnyField(svc, "store", store)
                setAnyField(svc, "backend", backend)
                setAnyField(svc, "foregroundStarter", { _: Int, _: Int -> false })
                setAnyField(svc, "serverIoRunner", { task: () -> Unit -> task() })
                setAnyField(svc, "mainPoster", { r: Runnable -> r.run(); true })
                setAnyField(svc, "mainCallbacksCleaner", { Unit })
                setAnyField(svc, "selfStopper", { sid: Int -> stops.add(sid); Unit })
                setAnyField(svc, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    factoryCalls.incrementAndGet()
                    LanWebRemoteServer(port, router, onFatalStop = onFatal)
                })

                val initOk = svc.runCreateForegroundInit(8765)
                checkEq("[BUG-024] runCreateForegroundInit failure returns false", false, initOk)
                val errsBeforeStart = statusEvents.size

                val rc7 = svc.onStartCommand(null, 0, 7)
                val rc2 = svc.onStartCommand(null, 0, 2)
                checkEq("[BUG-024] onStartCommand(startId=7) returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, rc7)
                checkEq("[BUG-024] onStartCommand(startId=2) returns START_NOT_STICKY", android.app.Service.START_NOT_STICKY, rc2)
                checkEq("[BUG-024] stopSelfWithForeground invoked for both startId=7 and startId=2", listOf(7, 2), stops.toList())
                checkEq("[BUG-024] serverFactory never invoked when createAborted==true", 0, factoryCalls.get())
                checkEq("[BUG-024] 0 duplicate status errors emitted on createAborted onStartCommand", errsBeforeStart, statusEvents.size)
            } finally {
                resetServiceCompanionStatus()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug025ScreenshotCleanupAndInodeFileKeyFreshness() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_bug025_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }

            val shotFile = File(filesDir, "remote_shot.png")
            val errFile = File(filesDir, "remote_shot.err")
            val png1 = makeValidPng(128)
            val png2 = makeValidPng(128) // identical size!

            // 1. After successful captureScreenshotPng(), remote_shot.png and remote_shot.err MUST be deleted from filesDir!
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    if (String(bytes, offset, length, Charsets.UTF_8).trim() == "SCREENSHOT") {
                        shotFile.writeBytes(png1)
                    }
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                val backend1 = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                val (bytes, err) = backend1.captureScreenshotPng()
                check("[BUG-025] captureScreenshotPng returns valid PNG bytes", bytes != null && bytes.contentEquals(png1) && err.isEmpty())
                checkEq("[BUG-025] sensitive remote_shot.png deleted from filesDir after read", false, shotFile.exists())
                checkEq("[BUG-025] remote_shot.err absent/deleted from filesDir after read", false, errFile.exists())
            }

            // 2. After error capture (remote_shot.err written), remote_shot.err is also cleaned up in finally!
            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    if (String(bytes, offset, length, Charsets.UTF_8).trim() == "SCREENSHOT") {
                        errFile.writeText("""{"ok":false,"error":"bridge_screencap_failed","rc":1}""", Charsets.UTF_8)
                    }
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                val backendErr = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                val (bytes, err) = backendErr.captureScreenshotPng()
                checkEq("[BUG-025] error capture returns null bytes & bridge_screencap_failed", null to "bridge_screencap_failed", bytes to err)
                checkEq("[BUG-025] remote_shot.err deleted in finally after error read", false, errFile.exists())
            }

            // 3. Same-second inode replacement when delShot == false and mtime + size are IDENTICAL:
            //    Hold open FileInputStream on Windows during prepareScreenshotFiles so deleteIfExists yields delShot == false,
            //    then swap inode ("ino-old" -> "ino-new") with identical mtime & size when SCREENSHOT fires!
            val fixedMtime = 1_700_000_000_000L
            shotFile.writeBytes(png1)
            shotFile.setLastModified(fixedMtime)
            val heldStream = AtomicReference(java.io.FileInputStream(shotFile))
            val curInode = AtomicReference<Any>("ino-old")
            val backendInode = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val hasFileKeyHook = setBackendField(backendInode, "fileKeyReader", { p: java.nio.file.Path, _: java.nio.file.attribute.BasicFileAttributes ->
                if (p.fileName?.toString() == "remote_shot.png") curInode.get() else null
            })
            check("[BUG-025] LanWebRemoteBackend exposes fileKeyReader for inode freshness detection", hasFileKeyHook)

            try {
                withTestFifoOps(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                        if (String(bytes, offset, length, Charsets.UTF_8).trim() == "SCREENSHOT") {
                            heldStream.getAndSet(null)?.close()
                            shotFile.writeBytes(png2)
                            shotFile.setLastModified(fixedMtime)
                            curInode.set("ino-new")
                        }
                        return length
                    }
                    override fun close(handle: Any) {}
                }) {
                    val resRef = AtomicReference<Pair<ByteArray?, String>?>(null)
                    val worker = Thread({
                        resRef.set(backendInode.captureScreenshotPng())
                    }, "cc7-b25-inode").apply { isDaemon = true; start() }
                    worker.join(800L)
                    if (worker.isAlive) {
                        worker.interrupt()
                        worker.join(1000L)
                    }
                    val res = resRef.get()
                    check("[BUG-025] same-mtime delShot=false inode replacement detected via fileKey() without timeout",
                        res != null && res.first != null && res.first!!.contentEquals(png2), "res=${res?.second}")
                    checkEq("[BUG-025] replaced remote_shot.png deleted after capture", false, shotFile.exists())
                }
            } finally {
                try { heldStream.getAndSet(null)?.close() } catch (_: Throwable) {}
            }

            // 4. shutdown() cleans up leftover remote_shot.png / remote_shot.err and readScreenshotError receives p.trustedRoot
            shotFile.writeBytes(png1)
            errFile.writeText("""{"ok":false,"error":"stale"}""", Charsets.UTF_8)
            val backendShut = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            backendShut.shutdown()
            checkEq("[BUG-025] shutdown() deletes leftover remote_shot.png", false, shotFile.exists())
            checkEq("[BUG-025] shutdown() deletes leftover remote_shot.err", false, errFile.exists())
            val backendSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteBackend.kt")
            check("[BUG-025] captureScreenshotPng passes p.trustedRoot to RemoteApiHelpers.readScreenshotError",
                backendSrc.contains("RemoteApiHelpers.readScreenshotError(p.errFile, p.trustedRoot)"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug026ReadLiteWifiRssiUnderActiveVpnAndInvalidRssiFallback() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_bug026_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "procRoot", tmpRoot)

            val snapCls = Class.forName("com.will.ambienthome.LanWebRemoteBackend")
                .declaredClasses.firstOrNull { it.simpleName == "LiteNetSnap" }
            check("[BUG-026] LanWebRemoteBackend defines LiteNetSnap for VPN/allNetworks Wi-Fi resolution", snapCls != null)
            if (snapCls != null) {
                val ctor = snapCls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
                fun snap(active: Boolean, wifi: Boolean, eth: Boolean, vpn: Boolean, notVpn: Boolean, rssi: Int?): Any =
                    ctor.newInstance(active, wifi, eth, vpn, notVpn, rssi)

                // (a) activeNetwork is TRANSPORT_VPN and allNetworks contains underlying TRANSPORT_WIFI with RSSI -55 -> expect -55 (not -127)
                var fallbackCalls = 0
                val hookedA = setBackendField(backend, "wifiNetworksReader", {
                    listOf(
                        snap(active = true, wifi = false, eth = false, vpn = true, notVpn = false, rssi = null),
                        snap(active = false, wifi = true, eth = false, vpn = false, notVpn = true, rssi = -55)
                    ) to { fallbackCalls++; -72 }
                })
                check("[BUG-026] wifiNetworksReader hook wired", hookedA)
                checkEq("[BUG-026] active VPN + underlying Wi-Fi (-55) reports -55 in statusLiteJson", -55, backend.statusLiteJson()["wifiRssi"])
                checkEq("[BUG-026] valid transportInfo.rssi (-55) skips WifiManager fallback", 0, fallbackCalls)

                // (b) transportInfo.rssi == -127 (WifiInfo.INVALID_RSSI) and WifiManager.connectionInfo.rssi == -60 -> expect -60
                setBackendField(backend, "wifiNetworksReader", {
                    listOf(
                        snap(active = true, wifi = false, eth = false, vpn = true, notVpn = false, rssi = null),
                        snap(active = false, wifi = true, eth = false, vpn = false, notVpn = true, rssi = -127)
                    ) to { fallbackCalls++; -60 }
                })
                checkEq("[BUG-026] transportInfo.rssi == -127 falls back to WifiManager.connectionInfo (-60)", -60, backend.statusLiteJson()["wifiRssi"])
                checkEq("[BUG-026] WifiManager fallback queried once when transportInfo.rssi == -127", 1, fallbackCalls)

                // (c) Negative criteria: genuinely offline or Ethernet-only (even under VPN) reports -127 without bogus WifiManager RSSI
                var ethFallbackCalled = false
                setBackendField(backend, "wifiNetworksReader", {
                    listOf(
                        snap(active = true, wifi = false, eth = false, vpn = true, notVpn = false, rssi = null),
                        snap(active = false, wifi = false, eth = true, vpn = false, notVpn = true, rssi = null)
                    ) to { ethFallbackCalled = true; -48 }
                })
                checkEq("[BUG-026] VPN over Ethernet-only reports -127", -127, backend.statusLiteJson()["wifiRssi"])
                checkEq("[BUG-026] Ethernet-only never queries WifiManager.connectionInfo", false, ethFallbackCalled)

                setBackendField(backend, "wifiNetworksReader", {
                    emptyList<Any>() to { ethFallbackCalled = true; -48 }
                })
                checkEq("[BUG-026] offline device reports -127", -127, backend.statusLiteJson()["wifiRssi"])
                checkEq("[BUG-026] offline device never queries WifiManager.connectionInfo", false, ethFallbackCalled)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug063AfrApi33SdkGuard() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_bug063_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "displayModesProvider", {
                listOf(
                    Triple(3840, 2160, 23.976f), Triple(3840, 2160, 24.0f), Triple(3840, 2160, 25.0f),
                    Triple(3840, 2160, 29.97f), Triple(3840, 2160, 30.0f), Triple(3840, 2160, 50.0f),
                    Triple(3840, 2160, 59.94f), Triple(3840, 2160, 60.0f)
                )
            })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")
            val sentCmds = CopyOnWriteArrayList<String>()

            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    sentCmds.add(String(bytes, offset, length, Charsets.UTF_8).trim())
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                // 1. API 26..32 (e.g. Android 8.0=26, Android 12=31, Android 12L=32) MUST return unsupported_android_version (HTTP 400) & 0 FIFO writes!
                var curSdk = 31
                val hasSdkHook = setBackendField(backend, "sdkIntProvider", { curSdk })
                check("[BUG-063] LanWebRemoteBackend exposes sdkIntProvider hook", hasSdkHook)
                for (sdk in listOf(26, 31, 32)) {
                    curSdk = sdk
                    val r24 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","fps":24}""".toByteArray()))
                    checkEq("[BUG-063] SDK $sdk AFR fps=24 returns HTTP 400", 400, r24.status)
                    check("[BUG-063] SDK $sdk AFR fps=24 returns unsupported_android_version",
                        r24.body.toString(Charsets.UTF_8).contains("unsupported_android_version"), r24.body.toString(Charsets.UTF_8))
                    val rReset = backend.dispatchAction("afr", mapOf("fps" to 0))
                    checkEq("[BUG-063] SDK $sdk AFR reset fps=0 returns unsupported_android_version", false to "unsupported_android_version", rReset)
                }
                checkEq("[BUG-063] zero FIFO writes on SDK 26..32", 0, sentCmds.size)

                // 2. Negative criterion: API 33+ (Android 13/14) dispatches all standard TV rates + reset cleanly!
                curSdk = 33
                for (rate in listOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0)) {
                    val rOk = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"afr","refreshRate":$rate}""".toByteArray()))
                    checkEq("[BUG-063] SDK 33 AFR $rate returns HTTP 200", 200, rOk.status)
                }
                checkEq("[BUG-063] SDK 33 AFR reset fps=0 succeeds", true to "afr_0", backend.dispatchAction("afr", mapOf("fps" to 0)))
                checkEq("[BUG-063] SDK 33 dispatched all 9 AFR commands to FIFO", 9, sentCmds.size)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Proto015ForegroundChannelImportanceLowAndLegacyCleanup() {
        val svcSrc = readLauncherFile("src/com/will/ambienthome/LanWebRemoteService.kt")
        check("[PROTO-015] LanWebRemoteService uses NotificationManager.IMPORTANCE_LOW",
            svcSrc.contains("NotificationManager.IMPORTANCE_LOW"))
        check("[PROTO-015] LanWebRemoteService has zero IMPORTANCE_MIN occurrences",
            !svcSrc.contains("IMPORTANCE_MIN"))

        val svc = unsafeAlloc(LanWebRemoteService::class.java)
        val nm = unsafeAlloc(android.app.NotificationManager::class.java)
        val ensureM = LanWebRemoteService::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("ensureForegroundChannel") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[PROTO-015] LanWebRemoteService exposes ensureForegroundChannel helper", ensureM != null)
        if (ensureM != null) {
            val deletedIds = CopyOnWriteArrayList<String>()
            val createdMeta = CopyOnWriteArrayList<Triple<String, String, Int>>()
            val delFn: (android.app.NotificationManager, String) -> Unit = { _, oldId -> deletedIds.add(oldId) }
            val regFn: (android.app.NotificationManager, String, String, Int) -> Unit = { _, id, name, imp ->
                createdMeta.add(Triple(id, name, imp))
            }
            val imp = ensureM.invoke(svc, nm, delFn, regFn) as Int
            checkEq("[PROTO-015] ensureForegroundChannel returns IMPORTANCE_LOW (2)",
                android.app.NotificationManager.IMPORTANCE_LOW, imp)
            checkEq("[PROTO-015] legacy IMPORTANCE_MIN channel 'ambient_web_remote' deleted on upgrade",
                listOf("ambient_web_remote"), deletedIds.toList())
            check("[PROTO-015] bumped channel ID configured with IMPORTANCE_LOW",
                createdMeta.size == 1 &&
                    createdMeta[0].first != "ambient_web_remote" &&
                    createdMeta[0].first.startsWith("ambient_web_remote_v") &&
                    createdMeta[0].third == android.app.NotificationManager.IMPORTANCE_LOW,
                "created=$createdMeta")
        }
        check("[PROTO-015] notification remains silent (setShowBadge(false) + setSound(null, null))",
            svcSrc.contains("setShowBadge(false)") && svcSrc.contains("setSound(null, null)"))
    }

    private fun testCc7P42FeatQw03BackendVolumeSetPercentAndLevelCompat() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_featqw03_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val maxVol = AtomicInteger(15)
            val curVol = AtomicInteger(3)
            val curMuted = AtomicBoolean(false)
            val setCalls = CopyOnWriteArrayList<Int>()
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val hasAudioHook = setBackendField(
                backend,
                "audioStreamOps",
                Triple(
                    { curVol.get() to maxVol.get() },
                    { curMuted.get() },
                    { newLvl: Int -> curVol.set(newLvl); setCalls.add(newLvl); Unit }
                )
            )
            check("[FEAT-QW-03] LanWebRemoteBackend exposes audioStreamOps seam for JVM volume verification", hasAudioHook)
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // 1. Live end-to-end POST /api/action volume_set with percent (0, 35, 50, 100) on max=15 -> round(percent/100.0 * 15)
            for ((pct, expectedIdx) in listOf(0 to 0, 35 to 5, 50 to 8, 100 to 15)) {
                val resp = router.route(LanWebRemoteRouter.HttpRequest(
                    "POST", "/api/action", headers = auth,
                    body = """{"action":"volume_set","percent":$pct}""".toByteArray()
                ))
                checkEq("[FEAT-QW-03] POST /api/action volume_set percent=$pct -> HTTP 200", 200, resp.status)
                checkEq("[FEAT-QW-03] stream volume for percent=$pct (max=15) == $expectedIdx", expectedIdx, curVol.get())
                val parsed = MiniJson.parseObject(resp.body.toString(Charsets.UTF_8))
                val sliceVol = (parsed?.get("state") as? Map<*, *>)?.get("volume") as? Map<*, *>
                checkEq("[FEAT-QW-03] actionStateSlice volume.level matches $expectedIdx", expectedIdx, MiniJson.asInt(sliceVol?.get("level")))
            }

            // 2. Reject out-of-range / non-numeric percent cleanly with HTTP 400 (0 volume mutations)
            val callsBeforeBad = setCalls.size
            for (badJson in listOf(
                """{"action":"volume_set","percent":-1}""",
                """{"action":"volume_set","percent":101}""",
                """{"action":"volume_set","percent":"50"}""",
                """{"action":"volume_set","percent":false}""",
                """{"action":"volume_set"}"""
            )) {
                val badResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = badJson.toByteArray()))
                checkEq("[FEAT-QW-03] invalid volume_set $badJson -> HTTP 400", 400, badResp.status)
            }
            for (badParams in listOf<Map<String, Any?>>(
                mapOf("percent" to -1), mapOf("percent" to 101), mapOf("percent" to "50"), mapOf("percent" to true)
            )) {
                checkEq("[FEAT-QW-03] direct backend volume_set rejects $badParams", false, backend.dispatchAction("volume_set", badParams).first)
            }
            checkEq("[FEAT-QW-03] invalid percent payloads performed 0 volume mutations", callsBeforeBad, setCalls.size)

            // 3. 100% backward compatibility with 'level'
            val rLvl = router.route(LanWebRemoteRouter.HttpRequest(
                "POST", "/api/action", headers = auth,
                body = """{"action":"volume_set","level":11}""".toByteArray()
            ))
            checkEq("[FEAT-QW-03] backward-compat volume_set level=11 -> HTTP 200", 200, rLvl.status)
            checkEq("[FEAT-QW-03] backward-compat volume_set level=11 sets stream volume 11", 11, curVol.get())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug060AndConcurrency004HdmiWakeAndMidFadeWake() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_wake_").toFile()
        val origClock = SleepTimerController.elapsedClockMs
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        val origPause = SleepTimerController.sleepPauseDispatcher
        val sleepHookNames = listOf(
            "audioVolGetter", "audioVolSetter", "audioFocusAbandoner",
            "postDelayedHook", "removeCallbackHook", "postHook", "ioDispatcher",
            "alarmSchedulerHook", "alarmCancellerHook", "prefsHook", "bootIdHook"
        )
        val savedSleep = LinkedHashMap<String, Any?>()
        for (n in sleepHookNames) {
            SleepTimerController::class.java.declaredFields.firstOrNull { it.name == n }?.apply { isAccessible = true }
                ?.let { savedSleep[n] = it.get(SleepTimerController) }
        }
        try {
            RemoteEvent.consumePendingHdmiWake()
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            File(filesDir, "remote.fifo").writeText("fifo")
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val uiEvents = CopyOnWriteArrayList<RemoteEvent>()
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { ev -> uiEvents.add(ev); true }, balEligibleCheck = { true })

            fun setSleep(name: String, v: Any?) {
                SleepTimerController::class.java.declaredFields.firstOrNull { it.name == name }?.apply { isAccessible = true }?.set(SleepTimerController, v)
            }
            var nowMs = 200_000L
            val hdmiCalls = AtomicInteger(0)
            val pauseCalls = AtomicInteger(0)
            val blackoutCalls = AtomicInteger(0)
            val volumes = CopyOnWriteArrayList<Int>()
            val fadeTasks = CopyOnWriteArrayList<Runnable>()
            val writtenCmds = CopyOnWriteArrayList<String>()

            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
            SleepTimerController.sleepPauseDispatcher = { _ -> pauseCalls.incrementAndGet(); true }
            setSleep("ioDispatcher", { r: () -> Unit -> r() })
            setSleep("prefsHook", { _: Context -> InMemoryPrefs() })
            setSleep("bootIdHook", { "boot-wake-060" })
            setSleep("postHook", { r: Runnable -> r.run(); true })
            setSleep("removeCallbackHook", { r: Runnable -> fadeTasks.remove(r); Unit })
            setSleep("audioVolGetter", { _: Context -> 12 })
            setSleep("audioVolSetter", { _: Context, v: Int -> volumes.add(v); Unit })
            setSleep("audioFocusAbandoner", { _: Context -> Unit })
            // Queue 900ms fade steps so timer pauses MID-FADE at step 1/5!
            setSleep("postDelayedHook", { r: Runnable, d: Long ->
                if (d == 900L) fadeTasks.add(r)
                true
            })

            withTestFifoOps(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writtenCmds.add(String(bytes, offset, length, Charsets.UTF_8).trim()); return length
                }
                override fun close(handle: Any) {}
            }) {
                SleepTimerController.cancel(ctx)
                SleepTimerController.attachListeners(onState = {}, onBlackout = { blackoutCalls.incrementAndGet() })

                // 1. Armed countdown (not fading yet): remote key press MUST NOT cancel armed timer!
                SleepTimerController.armFromRemote(ctx, 15)
                backend.dispatchKeyOrText(android.view.KeyEvent.KEYCODE_DPAD_UP, null)
                checkEq("[CONCURRENCY-004] armed non-fading timer stays active on remote key", true, SleepTimerController.currentState().active)

                // 2. Fire alarm -> pauses MID-FADE at step 1/5 (vol stepped to 9, 900ms task queued)
                SleepTimerController.armFromRemote(ctx, 1) // 260_000L
                volumes.clear(); fadeTasks.clear(); uiEvents.clear()
                nowMs = 260_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                checkEq("[CONCURRENCY-004] mid-fade step 1 queued 900ms fade task", 1, fadeTasks.size)
                val staleFadeTask = fadeTasks.first()

                // 3. [BUG-060][CONCURRENCY-004] Dispatch 'hdmi_wake' MID-FADE:
                //    - aborts active fade & restores volume 12 immediately
                //    - marks RemoteEvent.markHdmiWakeEvent() & emits STATE_CHANGED to MainActivity listener
                //    - writes WAKE to remote.fifo
                val wakeRes = backend.dispatchAction("hdmi_wake", emptyMap())
                checkEq("[BUG-060] hdmi_wake returns (true, wake_sent)", true to "wake_sent", wakeRes)
                check("[BUG-060] hdmi_wake wrote WAKE to remote.fifo", writtenCmds.contains("WAKE"))
                checkEq("[BUG-060] hdmi_wake notified UI listener with STATE_CHANGED", listOf(RemoteEvent.STATE_CHANGED), uiEvents.toList())
                checkEq("[BUG-060] hdmi_wake marked pendingHdmiWake for blackout exit", true, RemoteEvent.consumePendingHdmiWake())
                checkEq("[CONCURRENCY-004] hdmi_wake mid-fade removed pendingFadeTask", 0, fadeTasks.size)
                checkEq("[CONCURRENCY-004] hdmi_wake mid-fade restored original volume 12", 12, volumes.lastOrNull())
                checkEq("[CONCURRENCY-004] SleepTimerState inactive after mid-fade wake", false, SleepTimerController.currentState().active)

                // Running stale fade task produces 0 blackout / 0 media pause / 0 HDMI SLEEP!
                staleFadeTask.run()
                checkEq("[CONCURRENCY-004] 0 blackout calls after mid-fade wake", 0, blackoutCalls.get())
                checkEq("[CONCURRENCY-004] 0 media pause calls after mid-fade wake", 0, pauseCalls.get())
                checkEq("[CONCURRENCY-004] 0 HDMI SLEEP calls after mid-fade wake", 0, hdmiCalls.get())

                // 4. [CONCURRENCY-004] Remote D-pad key press during active fade also aborts fade & restores volume!
                SleepTimerController.armFromRemote(ctx, 1) // 320_000L
                volumes.clear(); fadeTasks.clear()
                nowMs = 320_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                checkEq("[CONCURRENCY-004] second fade queued 900ms task", 1, fadeTasks.size)
                backend.dispatchKeyOrText(android.view.KeyEvent.KEYCODE_DPAD_CENTER, null)
                checkEq("[CONCURRENCY-004] remote DPAD_CENTER mid-fade restored volume 12", 12, volumes.lastOrNull())
                checkEq("[CONCURRENCY-004] remote DPAD_CENTER mid-fade cleared pendingFadeTask", 0, fadeTasks.size)
            }
        } finally {
            RemoteEvent.consumePendingHdmiWake()
            SleepTimerController.detachListeners()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            SleepTimerController.sleepPauseDispatcher = origPause
            for ((k, v) in savedSleep) {
                SleepTimerController::class.java.declaredFields.firstOrNull { it.name == k }?.apply { isAccessible = true }?.set(SleepTimerController, v)
            }
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42Bug004RemoteBackupImportRollbackStampsBootId() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_bug004_").toFile()
        val prevCodecBootHook = SettingsBackupCodec.bootIdProvider
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val procBootFile = File(tmpRoot, "proc/sys/kernel/random/boot_id").apply {
                parentFile?.mkdirs()
                writeText("boot-session-777\n", Charsets.UTF_8)
            }
            check("[BUG-004] synthetic boot_id fixture created", procBootFile.isFile)
            SettingsBackupCodec.bootIdProvider = { "" } // Simulate procRoot-driven or backend bootIdReader path too

            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "procRoot", tmpRoot)

            // 1. Import backup enabling bootAutoLaunch -> stamps lastHandledBootId = "boot-session-777"
            val importJson = """{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":"org.jellyfin.androidtv"}}"""
            val (impOk, impMsg, _) = backend.importBackupJsonDetailed(importJson)
            checkEq("[BUG-004] backup import enabling bootAutoLaunch succeeds", true to "backup_restored", impOk to impMsg)
            val afterImportBoot = store.readState().features.bootAutoLaunch
            checkEq("[BUG-004] import stamps lastHandledBootId to current boot_id", "boot-session-777", afterImportBoot.lastHandledBootId)
            checkEq("[BUG-004] BootAutoLaunch does NOT misfire in current boot session",
                false, com.will.ambienthome.model.BootAutoLaunch.shouldTrigger("boot-session-777", afterImportBoot))
            checkEq("[BUG-004] BootAutoLaunch DOES fire after next actual device reboot",
                true, com.will.ambienthome.model.BootAutoLaunch.shouldTrigger("boot-session-778", afterImportBoot))

            // 2. Disable bootAutoLaunch via second import (saving enabled state into pre_import_undo.json), then rollback on a new boot!
            procBootFile.writeText("boot-session-888\n", Charsets.UTF_8)
            val disableJson = """{"schemaVersion":3,"bootAutoLaunch":{"enabled":false,"packageName":"org.jellyfin.androidtv"}}"""
            checkEq("[BUG-004] second import disabling bootAutoLaunch succeeds", true, backend.importBackupJson(disableJson).first)
            val (rbOk, rbMsg) = backend.rollbackBackup()
            checkEq("[BUG-004] rollback re-enabling bootAutoLaunch succeeds", true to "backup_rolled_back", rbOk to rbMsg)
            val afterRollbackBoot = store.readState().features.bootAutoLaunch
            checkEq("[BUG-004] rollback stamps current boot_id 'boot-session-888'", "boot-session-888", afterRollbackBoot.lastHandledBootId)
            checkEq("[BUG-004] rollback does NOT hijack current session 'boot-session-888'",
                false, com.will.ambienthome.model.BootAutoLaunch.shouldTrigger("boot-session-888", afterRollbackBoot))
        } finally {
            SettingsBackupCodec.bootIdProvider = prevCodecBootHook
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42UxQw03BackendDryRunAndUndoSummaryStatus() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_uxqw03_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateAppearance { it.copy(homeMode = HomeMode.DOCK, dimPercent = 22) }
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 8765, pin = "654321")) }
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            val cand = """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":50},"webRemote":{"enabled":false,"port":9090}}"""
            val dryResp = router.route(LanWebRemoteRouter.HttpRequest(
                "POST", "/api/backup", query = mapOf("dryRun" to "1"), headers = auth, body = cand.toByteArray()
            ))
            checkEq("[UX-QW-03] POST /api/backup?dryRun=1 against real backend returns 200", 200, dryResp.status)
            val dryText = dryResp.body.toString(Charsets.UTF_8)
            val dryObj = MiniJson.parseObject(dryText)
            check("[UX-QW-03] dryRun=1 computes live LauncherStore diffs without leaking PIN",
                dryObj != null && dryObj["dryRun"] == true && dryObj["hasChanges"] == true &&
                    dryObj["disablesWebRemote"] == true && dryObj["webRemotePortChanged"] == true &&
                    !dryText.contains("654321"), dryText)
            checkEq("[UX-QW-03] dryRun=1 leaves LauncherStore homeMode untouched", HomeMode.DOCK, store.readState().appearance.homeMode)
            checkEq("[UX-QW-03] dryRun=1 never writes pre_import_undo.json", false, File(filesDir, "pre_import_undo.json").exists())

            // Real import writes pre_import_undo.json -> statusJson() exposes backupUndoSummary & backupUndoSavedAtMs > 0
            val applyJson = """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":50}}"""
            val impResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/backup", headers = auth, body = applyJson.toByteArray()))
            checkEq("[UX-QW-03] real POST /api/backup returns 200", 200, impResp.status)
            val stMap = backend.statusJson()
            val summary = stMap["backupUndoSummary"] as? String
            val savedAtMs = (stMap["backupUndoSavedAtMs"] as? Number)?.toLong() ?: 0L
            checkEq("[UX-QW-03] statusJson backupUndoAvailable == true", true, stMap["backupUndoAvailable"])
            check("[UX-QW-03] statusJson exposes non-empty Russian backupUndoSummary ('$summary')",
                !summary.isNullOrBlank() && summary.contains("Док"), "summary=$summary")
            check("[UX-QW-03] statusJson exposes positive backupUndoSavedAtMs ($savedAtMs)", savedAtMs > 0L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42UxQw04ServiceErrorRussianHintsAndContext() {
        class ForegroundServiceStartNotAllowedException(msg: String) : IllegalStateException(msg)

        val fmtM = LanWebRemoteService.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("formatServiceError") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[UX-QW-04] LanWebRemoteService exposes formatServiceError(prefix, throwable, port)", fmtM != null)
        if (fmtM != null) {
            val bindMsg = fmtM.invoke(LanWebRemoteService.Companion, "Ошибка запуска", java.net.BindException("Address already in use"), 8765) as String
            val secMsg = fmtM.invoke(LanWebRemoteService.Companion, "Ошибка запуска сервиса", SecurityException("Permission denied"), 0) as String
            val fgsMsg = fmtM.invoke(LanWebRemoteService.Companion, "Ошибка foreground-сервиса", ForegroundServiceStartNotAllowedException("not allowed"), 8765) as String
            val unkMsg = fmtM.invoke(LanWebRemoteService.Companion, "Ошибка запуска", IllegalArgumentException("custom_ctx_42"), 8765) as String

            check("[UX-QW-04] BindException mapped to Russian port hint without 'BindException' ('$bindMsg')",
                bindMsg.contains(":8765") && bindMsg.contains("занят") && !bindMsg.contains("BindException"), bindMsg)
            check("[UX-QW-04] SecurityException mapped to Russian permission hint without 'SecurityException' ('$secMsg')",
                secMsg.contains("разрешен") && !secMsg.contains("SecurityException"), secMsg)
            check("[UX-QW-04] ForegroundServiceStartNotAllowedException mapped to Russian FGS hint ('$fgsMsg')",
                fgsMsg.contains("Ambient Home") && !fgsMsg.contains("ForegroundServiceStartNotAllowedException"), fgsMsg)
            check("[UX-QW-04] unknown Throwable preserves class & message context ('$unkMsg')",
                unkMsg.contains("IllegalArgumentException") && unkMsg.contains("custom_ctx_42"), unkMsg)
        }
    }

    private fun testCc7P42FeatQw02AppearanceParityOledBlackoutAndPotdRefresh() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_featqw02_").toFile()
        try {
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, pin = "654321")) }
            val events = CopyOnWriteArrayList<RemoteEvent>()
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { ev -> events.add(ev); true }, balEligibleCheck = { true })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // 1. POST /api/config round-trips all 6 FEAT-QW-02 fields and surfaces them in GET /api/status
            val cfgBody = """{"wallpaperIntervalMin":240,"dimPercent":35,"nightDimPercent":68,"ambientTimeoutMin":30,"dockPinnedOnly":true,"showClock":false}"""
            val cfgResp = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/config", headers = auth, body = cfgBody.toByteArray()))
            checkEq("[FEAT-QW-02] POST /api/config with 6 new appearance/night fields -> HTTP 200", 200, cfgResp.status)
            val st = backend.statusJson()
            checkEq("[FEAT-QW-02] statusJson.wallpaperIntervalMin == 240", 240, st["wallpaperIntervalMin"])
            checkEq("[FEAT-QW-02] statusJson.dimPercent == 35", 35, st["dimPercent"])
            checkEq("[FEAT-QW-02] statusJson.nightDimPercent == 68", 68, st["nightDimPercent"])
            checkEq("[FEAT-QW-02] statusJson.ambientTimeoutMin == 30", 30, st["ambientTimeoutMin"])
            checkEq("[FEAT-QW-02] statusJson.dockPinnedOnly == true", true, st["dockPinnedOnly"])
            checkEq("[FEAT-QW-02] statusJson.showClock == false", false, st["showClock"])

            // 2. audio_blackout supports True OLED Black preset (trueBlack: true, preset: "TRUE_OLED_BLACK")
            events.clear()
            val boResp = router.route(LanWebRemoteRouter.HttpRequest(
                "POST", "/api/action", headers = auth,
                body = """{"action":"audio_blackout","trueBlack":true,"preset":"TRUE_OLED_BLACK"}""".toByteArray()
            ))
            checkEq("[FEAT-QW-02] POST /api/action audio_blackout TRUE_OLED_BLACK -> HTTP 200", 200, boResp.status)
            checkEq("[FEAT-QW-02] audio_blackout emitted RemoteEvent.AUDIO_BLACKOUT", listOf(RemoteEvent.AUDIO_BLACKOUT), events.toList())
            val consumePresetM = LanWebRemoteBackend.Companion::class.java.declaredMethods.firstOrNull {
                it.name == "consumeAudioBlackoutPreset" && it.parameterCount == 0
            }?.apply { isAccessible = true }
            check("[FEAT-QW-02] LanWebRemoteBackend exposes consumeAudioBlackoutPreset()", consumePresetM != null)
            if (consumePresetM != null) {
                checkEq("[FEAT-QW-02] consumeAudioBlackoutPreset() == 2 (TRUE_OLED_BLACK)", 2, consumePresetM.invoke(LanWebRemoteBackend.Companion))
            }

            // 3. POST /api/action refresh_daily_wallpaper triggers forceRefreshDailyOnline() & emits WALLPAPER_UPLOADED on update
            val refreshCalls = AtomicInteger(0)
            setBackendField(backend, "dailyWallpaperRefresher", { _: Context -> refreshCalls.incrementAndGet(); true })
            setBackendField(backend, "dailyRefreshRunner", { task: () -> Unit -> task(); true })
            events.clear()
            val potdResp = router.route(LanWebRemoteRouter.HttpRequest(
                "POST", "/api/action", headers = auth,
                body = """{"action":"refresh_daily_wallpaper"}""".toByteArray()
            ))
            checkEq("[FEAT-QW-02] POST /api/action refresh_daily_wallpaper -> HTTP 200", 200, potdResp.status)
            checkEq("[FEAT-QW-02] dailyWallpaperRefresher invoked once", 1, refreshCalls.get())
            checkEq("[FEAT-QW-02] updated POTD emits RemoteEvent.WALLPAPER_UPLOADED", listOf(RemoteEvent.WALLPAPER_UPLOADED), events.toList())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7P42FeatQw04SolarNightScheduleStatusAndConfigZeroHttp() {
        val tmpRoot = Files.createTempDirectory("cc7_p42_featqw04_").toFile()
        try {
            com.will.ambienthome.data.WeatherClient.clearCacheForTest()
            val filesDir = File(tmpRoot, "files").apply { mkdirs() }
            val extDir = File(tmpRoot, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestSystemContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(InMemoryPrefs(), legacySp = null)
            val cityCfg = WeatherConfig("Красноярск", 56.0153, 92.8932)
            store.updateFeatures { f ->
                f.copy(
                    weather = cityCfg,
                    night = NightConfig(mode = NightMode.AUTO, startHour = 22, endHour = 7, useSunSchedule = false),
                    webRemote = f.webRemote.copy(enabled = true, pin = "654321")
                )
            }

            // Seed WeatherClient RAM cache using an offline synthetic JSON payload (0 HTTP sockets opened!)
            val fetchCalls = AtomicInteger(0)
            val sampleForecastJson = """
                {
                  "timezone": "Asia/Krasnoyarsk",
                  "utc_offset_seconds": 25200,
                  "current": { "time": "2026-12-26T17:30", "temperature_2m": -14.2, "apparent_temperature": -19.0, "wind_speed_10m": 8.0, "weather_code": 1, "is_day": 0 },
                  "daily": {
                    "time": ["2026-12-26"],
                    "weather_code": [1],
                    "temperature_2m_max": [-11.0],
                    "temperature_2m_min": [-20.0],
                    "sunrise": ["2026-12-26T08:45"],
                    "sunset": ["2026-12-26T16:15"]
                  }
                }
            """.trimIndent()
            val seeded = com.will.ambienthome.data.WeatherClient.fetchForecastWith(cityCfg, force = true) {
                fetchCalls.incrementAndGet()
                sampleForecastJson
            }
            check("[FEAT-QW-04] offline WeatherSnapshot seeded with sunrise=08:45 sunset=16:15",
                seeded != null && seeded.sunrise == "08:45" && seeded.sunset == "16:15")
            fetchCalls.set(0)

            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            setBackendField(backend, "procRoot", tmpRoot)
            // Pin clock to 17:30 (outside fixed 22:00-07:00, but AFTER solar sunset 16:15!)
            var curHm = 17 to 30
            setBackendField(backend, "nowHourMinuteProvider", { curHm })
            val router = LanWebRemoteRouter(backend)
            val auth = mapOf("X-Auth-Token" to "654321")

            // 1. Before enabling useSunSchedule: at 17:30 fixed 22:00-07:00 schedule has nightActive == false
            val stFixed = backend.statusJson()
            checkEq("[FEAT-QW-04] fixed schedule useSunSchedule == false", false, stFixed["useSunSchedule"])
            checkEq("[FEAT-QW-04] fixed schedule at 17:30 has nightActive == false", false, stFixed["nightActive"])
            checkEq("[FEAT-QW-04] statusJson exposes cached sunrise=08:45", "08:45", stFixed["sunrise"])
            checkEq("[FEAT-QW-04] statusJson exposes cached sunset=16:15", "16:15", stFixed["sunset"])

            // 2. Enable useSunSchedule via POST /api/config -> persists solar minutes & activates night at 17:30 with 0 HTTP fetches!
            val sunResp = router.route(LanWebRemoteRouter.HttpRequest(
                "POST", "/api/config", headers = auth, body = """{"useSunSchedule":true}""".toByteArray()
            ))
            checkEq("[FEAT-QW-04] POST /api/config useSunSchedule=true -> HTTP 200", 200, sunResp.status)
            val stSun = backend.statusJson()
            val liteSun = backend.statusLiteJson()
            checkEq("[FEAT-QW-04] statusJson.useSunSchedule == true", true, stSun["useSunSchedule"])
            checkEq("[FEAT-QW-04] solar schedule at 17:30 (after 16:15 sunset) has nightActive == true", true, stSun["nightActive"])
            check("[FEAT-QW-04] nightLabel describes solar window 16:15–08:45 ('${stSun["nightLabel"]}')",
                (stSun["nightLabel"] as? String).orEmpty().contains("По солнцу 16:15–08:45"), "lbl=${stSun["nightLabel"]}")
            checkEq("[FEAT-QW-04] statusLiteJson agrees on solar nightActive == true", true, liteSun["nightActive"])
            checkEq("[FEAT-QW-04] 0 additional HTTP requests performed across status/config", 0, fetchCalls.get())

            // 3. Even after clearing RAM WeatherClient cache (cold-boot offline!), persisted sunriseMin/sunsetMin in LauncherStore keeps working!
            com.will.ambienthome.data.WeatherClient.clearCacheForTest()
            curHm = 12 to 0
            val stMiddayOffline = backend.statusJson()
            checkEq("[FEAT-QW-04] offline midday 12:00 with persisted solar times has nightActive == false", false, stMiddayOffline["nightActive"])
            checkEq("[FEAT-QW-04] offline statusJson preserves persisted sunrise=08:45", "08:45", stMiddayOffline["sunrise"])
            checkEq("[FEAT-QW-04] offline statusJson preserves persisted sunset=16:15", "16:15", stMiddayOffline["sunset"])
        } finally {
            com.will.ambienthome.data.WeatherClient.clearCacheForTest()
            tmpRoot.deleteRecursively()
        }
    }
}
