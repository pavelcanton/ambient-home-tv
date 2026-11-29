package com.will.ambienthome

import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.util.Locale
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Жёсткий standalone JVM-набор тестов политик жизненного цикла модуля app (Ambient Home 3.0.2):
 * 8 групп (T1..T8), 0 зависимостей от R / ui.* / Robolectric, независимые оракулы и стресс-тесты.
 */
object AppLifecycleHardTest {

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

    private fun runGroup(label: String, block: () -> Unit) {
        val beforePass = passed
        val beforeFail = failed
        block()
        val gPass = passed - beforePass
        val gFail = failed - beforeFail
        println("  [$label] passed=$gPass failed=$gFail")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        runGroup("T1 SafeDialogSlot") { testT1SafeDialogSlot() }
        runGroup("T2 SleepBlackoutMachine") { testT2SleepBlackoutMachine() }
        runGroup("T3 SettingsReturn & AppRefreshTracker") { testT3SettingsReturnAndAppRefreshTracker() }
        runGroup("T4 RemoteEventPlan") { testT4RemoteEventPlan() }
        runGroup("T5 GenerationGate & WeatherSyncGuard") { testT5GenerationGateAndWeatherSyncGuard() }
        runGroup("T6 Presets & 576 NightWindows") { testT6PresetsAndNightWindows() }
        runGroup("T7 CitySearch & WOL Validation") { testT7CitySearchAndWolValidation() }
        runGroup("T8 ClockMath, Formatting & Helpers") { testT8ClockMathFormattingAndHelpers() }

        println("AppLifecycleHardTest: total_passed=$passed total_failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // =========================================================================
    // T1: SafeDialogSlot — ordering, BadToken, IAE swallow, re-entrancy, stale dismiss
    // =========================================================================

    private class FakeDialog(val id: String, val throwOnDismiss: Boolean = false) {
        var onDismissCb: (() -> Unit)? = null
        var dismissCount: Int = 0
    }

    private fun testT1SafeDialogSlot() {
        val log = ArrayList<String>()
        var idleResets = 0
        val slot = SafeDialogSlot<FakeDialog>(
            dismissAction = { d ->
                d.dismissCount++
                log.add("dismiss:${d.id}")
                if (d.throwOnDismiss) throw IllegalArgumentException("View not attached to window manager")
            },
            onIdleReset = { idleResets++ }
        )

        checkEq("initially inactive", false, slot.isShowing)
        checkEq("initially null", null, slot.active)

        // Show A, then show B -> A MUST be dismissed strictly BEFORE B is built
        var dismissA: (() -> Unit)? = null
        var dismissB: (() -> Unit)? = null
        val dlgA = slot.show(canShow = { true }) { onDismiss ->
            log.add("build:A")
            FakeDialog("A").also { it.onDismissCb = onDismiss; dismissA = onDismiss }
        }
        checkEq("A active", dlgA, slot.active)
        checkEq("A showing", true, slot.isShowing)

        val dlgB = slot.show(canShow = { true }) { onDismiss ->
            log.add("build:B")
            FakeDialog("B").also { it.onDismissCb = onDismiss; dismissB = onDismiss }
        }
        checkEq("strict dismiss(A) before build(B)", listOf("build:A", "dismiss:A", "build:B"), log)
        checkEq("B active", dlgB, slot.active)

        // Delayed async onDismiss(A) MUST NOT clobber B or trigger idleReset
        dismissA?.invoke()
        checkEq("stale onDismiss(A) preserves B", dlgB, slot.active)
        checkEq("stale onDismiss(A) skips idleReset", 0, idleResets)

        // canShow() == false MUST NOT build C or dismiss B
        var cBuilt = false
        val dlgC = slot.show(canShow = { false }) {
            cBuilt = true
            FakeDialog("C")
        }
        checkEq("canShow=false returns null", null, dlgC)
        checkEq("canShow=false never calls build", false, cBuilt)
        checkEq("canShow=false keeps B active", dlgB, slot.active)

        // User-triggered onDismiss(B) clears active and triggers idleReset exactly once
        dismissB?.invoke()
        checkEq("onDismiss(B) clears active", null, slot.active)
        checkEq("onDismiss(B) triggers idleReset", 1, idleResets)
        dismissB?.invoke()
        checkEq("duplicate onDismiss(B) is no-op", 1, idleResets)

        // Throwing IllegalArgumentException during dismissCurrent() (simulating onDestroy) MUST NOT propagate
        val throwing = slot.show(canShow = { true }) { FakeDialog("IAE", throwOnDismiss = true) }
        check("throwing dialog created", throwing != null)
        var destroyAborted = false
        try {
            slot.dismissCurrent()
        } catch (_: Throwable) {
            destroyAborted = true
        }
        checkEq("IAE in dismissCurrent swallowed", false, destroyAborted)
        checkEq("active cleared despite IAE", null, slot.active)
        checkEq("isShowing false after IAE", false, slot.isShowing)

        // BadTokenException inside build() MUST leave active == null and NOT resurrect previous dialog
        val pre = slot.show(canShow = { true }) { FakeDialog("PRE") }
        check("PRE shown", pre != null)
        val failedDlg = slot.show(canShow = { true }) {
            throw RuntimeException("WindowManager.BadTokenException: Unable to add window")
        }
        checkEq("BadToken returns null", null, failedDlg)
        checkEq("BadToken leaves active null", null, slot.active)
        checkEq("PRE was dismissed before failed build", 1, pre?.dismissCount)

        // Synchronous re-entrant onDismiss inside dismissAction MUST NOT loop or fire idleReset
        var reentrantResets = 0
        var reentrantDismissCalls = 0
        val reSlot = SafeDialogSlot<FakeDialog>(
            dismissAction = { d ->
                reentrantDismissCalls++
                d.onDismissCb?.invoke()
            },
            onIdleReset = { reentrantResets++ }
        )
        reSlot.show(canShow = { true }) { onDismiss -> FakeDialog("RE").also { it.onDismissCb = onDismiss } }
        reSlot.dismissCurrent()
        checkEq("re-entrant dismiss called exactly once", 1, reentrantDismissCalls)
        checkEq("re-entrant dismissCurrent does not trigger idleReset", 0, reentrantResets)
        checkEq("re-entrant active null", null, reSlot.active)

        // Synchronous onDismiss inside build() before returning leaves active null
        var syncBuildResets = 0
        val syncSlot = SafeDialogSlot<FakeDialog>(dismissAction = {}, onIdleReset = { syncBuildResets++ })
        val syncRes = syncSlot.show(canShow = { true }) { onDismiss ->
            onDismiss()
            FakeDialog("SYNC")
        }
        checkEq("sync-dismissed build returns null", null, syncRes)
        checkEq("sync-dismissed build leaves active null", null, syncSlot.active)
        checkEq("sync-dismissed build invokes idleReset once", 1, syncBuildResets)
    }

    // =========================================================================
    // T2: SleepBlackoutMachine — armed/unarmed modes, stale pending trap, 500-step oracle walks
    // =========================================================================

    private fun testT2SleepBlackoutMachine() {
        // 1. Unarmed mode (MainActivity default): EXTRA_SLEEP_BLACKOUT works
        val mUnarmed = SleepBlackoutMachine(requireArmedGate = false)
        mUnarmed.onCreateIntent(hasBlackoutExtra = true)
        checkEq("unarmed onCreate sets pendingSleepBlackout", true, mUnarmed.pendingSleepBlackout)
        val r1 = mUnarmed.onResume(hasBlackoutExtra = false)
        checkEq("unarmed onResume enters blackout", true, r1.blackout)
        checkEq("unarmed onResume enters ambient", true, r1.enterAmbient)
        checkEq("unarmed onResume forceSync", true, r1.forceSyncAmbient)
        checkEq("unarmed onResume dismissDialog", true, r1.dismissDialog)
        checkEq("unarmed onResume clears keepScreenOn", false, r1.keepScreenOn)
        checkEq("unarmed onResume cancels idle", true, r1.cancelAmbientIdle)
        checkEq("unarmed pending consumed", false, mUnarmed.pendingSleepBlackout)
        checkEq("unarmed ambientBlackout true", true, mUnarmed.ambientBlackout)

        // 2. Stale pendingSleepBlackout trap: blackout while paused -> normal HOME before onResume MUST NOT blackout
        val mTrap = SleepBlackoutMachine(requireArmedGate = false)
        val dPausedBlk = mTrap.onNewIntent(hasBlackoutExtra = true, resumed = false)
        checkEq("paused blackout sets pending", true, mTrap.pendingSleepBlackout)
        checkEq("paused blackout dismisses dialog", true, dPausedBlk.dismissDialog)
        val dNormalHome = mTrap.onNewIntent(hasBlackoutExtra = false, resumed = false)
        checkEq("normal HOME clears pendingSleepBlackout", false, mTrap.pendingSleepBlackout)
        checkEq("normal HOME clears ambientBlackout", false, mTrap.ambientBlackout)
        checkEq("normal HOME keeps screen on", true, dNormalHome.keepScreenOn)
        checkEq("normal HOME triggers homePressed", true, dNormalHome.homePressed)
        val dAfterHomeResume = mTrap.onResume(hasBlackoutExtra = false)
        checkEq("no ghost blackout on resume after normal HOME", false, dAfterHomeResume.blackout)
        checkEq("keepScreenOn restored on normal resume", true, dAfterHomeResume.keepScreenOn)

        // 3. Armed mode (anti-spoof): unarmed spoofed extras NEVER trigger blackout or dismiss dialogs
        val mArmed = SleepBlackoutMachine(requireArmedGate = true)
        mArmed.onCreateIntent(hasBlackoutExtra = true)
        checkEq("armed rejects spoofed onCreate", false, mArmed.pendingSleepBlackout)
        val sp1 = mArmed.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("armed rejects spoofed onNewIntent(resumed=true)", false, sp1.handled)
        checkEq("armed spoofed never dismisses dialog", false, sp1.dismissDialog)
        checkEq("armed spoofed never blackouts", false, mArmed.ambientBlackout)
        val sp2 = mArmed.onNewIntent(hasBlackoutExtra = true, resumed = false)
        checkEq("armed rejects spoofed onNewIntent(resumed=false)", false, sp2.handled)
        checkEq("armed spoofed never sets pending", false, mArmed.pendingSleepBlackout)
        val sp3 = mArmed.onResume(hasBlackoutExtra = true)
        checkEq("armed rejects spoofed onResume", false, sp3.blackout)

        // Single-use armed token
        mArmed.armInternalBlackout()
        val legit = mArmed.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("armed allows single legit blackout", true, legit.blackout)
        checkEq("armed legit clears keepScreenOn", false, legit.keepScreenOn)
        mArmed.onUserActivity()
        val replay = mArmed.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("armed consumes token once (replay blocked)", false, replay.handled)
        checkEq("replay never re-enters blackout", false, mArmed.ambientBlackout)

        // 3b. Direct SleepTimerController.consumePendingBlackout() <-> SleepBlackoutMachine(requireArmedGate=true) handshake
        SleepTimerController.consumePendingBlackout() // drain any pre-existing singleton state
        try {
            val mHand = SleepBlackoutMachine(requireArmedGate = true)
            // Spoofed external intent without controller token MUST be blocked
            if (SleepTimerController.consumePendingBlackout()) mHand.armInternalBlackout()
            val spoof = mHand.onNewIntent(hasBlackoutExtra = true, resumed = true)
            checkEq("handshake spoofed intent rejected", false, spoof.handled)
            checkEq("handshake spoofed never blackouts", false, mHand.ambientBlackout)

            // Legitimate SleepTimerController arm -> single consumption activates blackout
            SleepTimerController.armPendingBlackoutForTest()
            checkEq("controller token consumed once", true, SleepTimerController.consumePendingBlackout().also {
                if (it) mHand.armInternalBlackout()
            })
            val okHand = mHand.onNewIntent(hasBlackoutExtra = true, resumed = true)
            checkEq("handshake legit blackout accepted", true, okHand.blackout)
            checkEq("handshake legit clears keepScreenOn", false, okHand.keepScreenOn)
            // Replay after consumption MUST fail
            checkEq("controller token drained on replay", false, SleepTimerController.consumePendingBlackout())
            mHand.onUserActivity()
            val replayHand = mHand.onNewIntent(hasBlackoutExtra = true, resumed = true)
            checkEq("handshake replay blocked", false, replayHand.handled)

            // Orphaned token drained by normal HOME intent cannot arm subsequent spoof
            SleepTimerController.armPendingBlackoutForTest()
            SleepTimerController.consumePendingBlackout() // normal HOME drain
            if (SleepTimerController.consumePendingBlackout()) mHand.armInternalBlackout()
            val postDrain = mHand.onNewIntent(hasBlackoutExtra = true, resumed = true)
            checkEq("handshake post-drain spoof blocked", false, postDrain.handled)
        } finally {
            SleepTimerController.consumePendingBlackout()
        }

        // 4. SleepTimer callback, remote ambient_now (resumed vs paused), user activity, ambient reported
        val mAct = SleepBlackoutMachine(requireArmedGate = false)
        val dSleep = mAct.onSleepTimerBlackout()
        checkEq("sleepTimer dismissDialog", true, dSleep.dismissDialog)
        checkEq("sleepTimer enterAmbient", true, dSleep.enterAmbient)
        checkEq("sleepTimer blackout", true, dSleep.blackout)
        checkEq("sleepTimer keepScreenOn=false", false, dSleep.keepScreenOn)
        checkEq("sleepTimer cancelAmbientIdle", true, dSleep.cancelAmbientIdle)

        val dRemPaused = mAct.onRemoteAmbientNow(resumed = false)
        checkEq("remote ambient_now paused is no-op", false, dRemPaused.handled)
        checkEq("remote ambient_now paused keeps blackout intact", true, mAct.ambientBlackout)

        val dRemResumed = mAct.onRemoteAmbientNow(resumed = true)
        checkEq("remote ambient_now resumed handled", true, dRemResumed.handled)
        checkEq("remote ambient_now dismissDialog", true, dRemResumed.dismissDialog)
        checkEq("remote ambient_now enterAmbient", true, dRemResumed.enterAmbient)
        checkEq("remote ambient_now clears blackout", false, dRemResumed.blackout)
        checkEq("remote ambient_now keepScreenOn=true", true, dRemResumed.keepScreenOn)

        mAct.onSleepTimerBlackout()
        val dUser = mAct.onUserActivity()
        checkEq("userActivity clears blackout", false, mAct.ambientBlackout)
        checkEq("userActivity keepScreenOn=true", true, dUser.keepScreenOn)
        checkEq("userActivity resetAmbientTimer=true", true, dUser.resetAmbientTimer)

        mAct.onSleepTimerBlackout()
        mAct.onAmbientModeReported(false)
        checkEq("ambient reported false clears inAmbientMode", false, mAct.inAmbientMode)
        checkEq("ambient reported false clears ambientBlackout", false, mAct.ambientBlackout)

        // 5. shouldSuppressAmbientIdle exhaustive 8-case truth table
        var suppressOk = true
        for (dlg in listOf(false, true)) {
            for (banner in listOf("", "Запуск через 3 с")) {
                for (warn in listOf(false, true)) {
                    val expected = dlg || banner.isNotEmpty() || warn
                    if (mAct.shouldSuppressAmbientIdle(dlg, banner, warn) != expected) suppressOk = false
                }
            }
        }
        check("shouldSuppressAmbientIdle exact across all 8 combinations", suppressOk)

        // 6. 500-step randomized walk against independent reference oracle for BOTH modes
        for (requireArmed in listOf(false, true)) {
            val rng = Random(if (requireArmed) 0xA11E_D001L else 0xB1AC_0002L)
            val sut = SleepBlackoutMachine(requireArmedGate = requireArmed)
            var refBlk = false
            var refPending = false
            var refAmbient = false
            var refArmed = false
            var walkOk = true
            var walkDetail = ""

            fun oracleAuthorize(hasExtra: Boolean): Boolean {
                if (!hasExtra) return false
                if (!requireArmed) {
                    refArmed = false
                    return true
                }
                if (!refArmed) return false
                refArmed = false
                return true
            }

            for (step in 0 until 500) {
                when (rng.nextInt(8)) {
                    0 -> { // armInternalBlackout
                        sut.armInternalBlackout()
                        refArmed = true
                    }
                    1 -> { // onCreateIntent
                        val extra = rng.nextBoolean()
                        sut.onCreateIntent(extra)
                        if (oracleAuthorize(extra)) refPending = true
                    }
                    2 -> { // onNewIntent
                        val extra = rng.nextBoolean()
                        val res = rng.nextBoolean()
                        val got = sut.onNewIntent(extra, res)
                        if (extra) {
                            if (oracleAuthorize(true)) {
                                if (res) {
                                    refPending = false; refBlk = true; refAmbient = true
                                    if (!got.handled || !got.dismissDialog || !got.enterAmbient || !got.blackout || got.keepScreenOn) {
                                        walkOk = false; walkDetail = "step=$step newIntent(extra,resumed) mismatch"; break
                                    }
                                } else {
                                    refPending = true
                                    if (!got.handled || !got.dismissDialog || got.enterAmbient || got.keepScreenOn) {
                                        walkOk = false; walkDetail = "step=$step newIntent(extra,paused) mismatch"; break
                                    }
                                }
                            } else {
                                if (got.handled || got.dismissDialog || got.enterAmbient) {
                                    walkOk = false; walkDetail = "step=$step spoofed newIntent leaked"; break
                                }
                            }
                        } else {
                            refBlk = false; refPending = false; refAmbient = false; refArmed = false
                            if (!got.handled || !got.dismissDialog || got.blackout || !got.keepScreenOn || !got.homePressed) {
                                walkOk = false; walkDetail = "step=$step normal newIntent mismatch"; break
                            }
                        }
                    }
                    3 -> { // onResume
                        val extra = rng.nextBoolean()
                        val got = sut.onResume(extra)
                        val blk = refPending || oracleAuthorize(extra)
                        refPending = false; refBlk = blk; refAmbient = blk
                        if (got.blackout != blk || got.keepScreenOn != !blk || got.enterAmbient != blk) {
                            walkOk = false; walkDetail = "step=$step onResume mismatch"; break
                        }
                    }
                    4 -> { // onSleepTimerBlackout
                        val got = sut.onSleepTimerBlackout()
                        refPending = false; refArmed = false; refBlk = true; refAmbient = true
                        if (!got.dismissDialog || !got.blackout || got.keepScreenOn || !got.enterAmbient) {
                            walkOk = false; walkDetail = "step=$step sleepTimerBlackout mismatch"; break
                        }
                    }
                    5 -> { // onRemoteAmbientNow
                        val res = rng.nextBoolean()
                        val got = sut.onRemoteAmbientNow(res)
                        if (res) {
                            refBlk = false; refPending = false; refAmbient = true
                            if (!got.handled || !got.dismissDialog || !got.enterAmbient || got.blackout || !got.keepScreenOn) {
                                walkOk = false; walkDetail = "step=$step remoteAmbient(resumed) mismatch"; break
                            }
                        } else {
                            if (got.handled || got.dismissDialog || got.enterAmbient) {
                                walkOk = false; walkDetail = "step=$step remoteAmbient(paused) not no-op"; break
                            }
                        }
                    }
                    6 -> { // onUserActivity
                        val got = sut.onUserActivity()
                        refBlk = false; refPending = false
                        if (!got.handled || got.blackout || !got.keepScreenOn || !got.resetAmbientTimer) {
                            walkOk = false; walkDetail = "step=$step userActivity mismatch"; break
                        }
                    }
                    7 -> { // onAmbientModeReported
                        val act = rng.nextBoolean()
                        sut.onAmbientModeReported(act)
                        refAmbient = act
                        if (!act) refBlk = false
                    }
                }
                if (sut.ambientBlackout != refBlk || sut.pendingSleepBlackout != refPending || sut.inAmbientMode != refAmbient) {
                    walkOk = false
                    walkDetail = "step=$step state drift sut=(${sut.ambientBlackout},${sut.pendingSleepBlackout},${sut.inAmbientMode}) ref=($refBlk,$refPending,$refAmbient)"
                    break
                }
                // Invariant: ambientBlackout implies inAmbientMode
                if (sut.ambientBlackout && !sut.inAmbientMode) {
                    walkOk = false
                    walkDetail = "step=$step invariant violated: ambientBlackout without inAmbientMode"
                    break
                }
            }
            check("SleepBlackoutMachine 500-step oracle walk (requireArmedGate=$requireArmed)", walkOk, walkDetail)
        }
    }

    // =========================================================================
    // T3: planSettingsReturn (64-case truth table) & AppRefreshTracker
    // =========================================================================

    private fun testT3SettingsReturnAndAppRefreshTracker() {
        val base = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.DOCK),
            layout = AppsLayoutState(dockOrder = listOf("a"), pinnedPackages = listOf("a"), hiddenPackages = emptySet()),
            features = FeatureState(
                weather = WeatherConfig("Москва", 55.75, 37.61),
                wol = WolTarget(mac = "AA:BB:CC:DD:EE:FF"),
                webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456")
            )
        )

        // Exhaustive 2^6 = 64 truth table with hasLoadedApps = true
        var all64Ok = true
        var detail64 = ""
        for (mask in 0 until 64) {
            val modeChanged = (mask and 1) != 0
            val layoutChanged = (mask and 2) != 0
            val wolChanged = (mask and 4) != 0
            val weatherChanged = (mask and 8) != 0
            val rotateExtra = (mask and 16) != 0
            val skipRefreshExtra = (mask and 32) != 0

            val next = base.copy(
                appearance = if (modeChanged) base.appearance.copy(homeMode = HomeMode.GRID) else base.appearance,
                layout = if (layoutChanged) base.layout.copy(hiddenPackages = setOf("x")) else base.layout,
                features = base.features.copy(
                    wol = if (wolChanged) WolTarget(mac = "11:22:33:44:55:66") else base.features.wol,
                    weather = if (weatherChanged) WeatherConfig("Казань", 55.79, 49.10) else base.features.weather
                )
            )
            val plan = planSettingsReturn(base, next, rotateExtra, skipRefreshExtra, hasLoadedApps = true)
            val expFull = !skipRefreshExtra || wolChanged
            val expLayoutOnly = !expFull && layoutChanged
            if (plan.forceMode != modeChanged ||
                plan.wolChanged != wolChanged ||
                plan.layoutChanged != layoutChanged ||
                plan.needsFullAppReload != expFull ||
                plan.needsLayoutReapplyOnly != expLayoutOnly ||
                (plan.needsFullAppReload && plan.needsLayoutReapplyOnly) ||
                plan.rotateWallpaper != rotateExtra ||
                plan.syncWebRemote ||
                !plan.shouldResetTopFocus
            ) {
                all64Ok = false
                detail64 = "mask=$mask plan=$plan expFull=$expFull expLayoutOnly=$expLayoutOnly"
                break
            }
        }
        check("planSettingsReturn exhaustive 64-case truth table & mutual exclusion", all64Ok, detail64)

        // hasLoadedApps = false ALWAYS requires full reload
        val noAppsPlan = planSettingsReturn(base, base, rotateExtra = false, skipRefreshExtra = true, hasLoadedApps = false)
        checkEq("noApps forces full reload", true, noAppsPlan.needsFullAppReload)
        checkEq("noApps never layout-only", false, noAppsPlan.needsLayoutReapplyOnly)

        // prev == null sets syncWebRemote = true, forceMode = false
        val nullPrev = planSettingsReturn(null, base, rotateExtra = true, skipRefreshExtra = true, hasLoadedApps = true)
        checkEq("prev=null syncWebRemote=true", true, nullPrev.syncWebRemote)
        checkEq("prev=null forceMode=false", false, nullPrev.forceMode)
        checkEq("prev=null rotateWallpaper=true", true, nullPrev.rotateWallpaper)

        // webRemote change sets syncWebRemote = true
        val webChanged = base.copy(features = base.features.copy(webRemote = base.features.webRemote.copy(enabled = false)))
        checkEq("webRemote change syncWebRemote=true", true, planSettingsReturn(base, webChanged, false, true, true).syncWebRemote)

        // AppRefreshTracker: seq-poisoning prevention, stale gen rejection, WOL & layout fast-skip
        val tracker = AppRefreshTracker()
        val wol1 = WolTarget(mac = "AA:BB:CC:DD:EE:FF")
        val wol2 = WolTarget(mac = "11:22:33:44:55:66")
        val layout1 = AppsLayoutState(dockOrder = listOf("a", "b"))
        val layout2 = AppsLayoutState(dockOrder = listOf("b", "a"))

        checkEq("initial lastPkgSeq == -1", -1, tracker.lastPkgSeq)
        val t1 = tracker.beginRefresh(onlyIfChanged = true, wol = wol1, hasApps = false)
        checkEq("cannot fast-skip without apps", false, t1.canFastSkip)
        val p1 = tracker.evaluateProbe(t1.prevSeq, null)
        checkEq("first probe null -> unchanged=false, candidate=0", ProbeOutcome(false, 0), p1)
        checkEq("evaluateProbe NEVER mutates lastPkgSeq", -1, tracker.lastPkgSeq)

        // Simulate loadAll failure -> lastPkgSeq MUST remain -1
        tracker.onLoadFailed(t1.gen)
        checkEq("onLoadFailed preserves lastPkgSeq=-1", -1, tracker.lastPkgSeq)
        checkEq("commitLoaded rejected after onLoadFailed", false, tracker.commitLoaded(t1.gen, 0, wol1, layout1))

        // Successful initial load commits seq=5
        val t2 = tracker.beginRefresh(onlyIfChanged = false, wol = wol1, hasApps = false)
        val p2 = tracker.evaluateProbe(t2.prevSeq, 5)
        checkEq("probe changed=5", ProbeOutcome(false, 5), p2)
        checkEq("evaluateProbe still leaves lastPkgSeq=-1", -1, tracker.lastPkgSeq)
        checkEq("commitLoaded succeeds", true, tracker.commitLoaded(t2.gen, p2.candidateSeq, wol1, layout1))
        checkEq("lastPkgSeq committed to 5", 5, tracker.lastPkgSeq)
        checkEq("lastLoadedWol committed", wol1, tracker.lastLoadedWol)
        checkEq("lastAppliedLayout committed", layout1, tracker.lastAppliedLayout)

        // Transient loadAll failure on pkg change 5 -> 9 MUST NOT poison lastPkgSeq
        val t3 = tracker.beginRefresh(onlyIfChanged = true, wol = wol1, hasApps = true)
        checkEq("canFastSkip=true for same wol with apps", true, t3.canFastSkip)
        val p3 = tracker.evaluateProbe(t3.prevSeq, 9)
        checkEq("probe detects seq 9", ProbeOutcome(false, 9), p3)
        tracker.onLoadFailed(t3.gen)
        checkEq("failed reload keeps lastPkgSeq=5 (no seq poisoning!)", 5, tracker.lastPkgSeq)

        // Next refresh still sees prevSeq=5 and detects change!
        val t4 = tracker.beginRefresh(onlyIfChanged = true, wol = wol1, hasApps = true)
        checkEq("next ticket still has prevSeq=5", 5, t4.prevSeq)
        val t5 = tracker.beginRefresh(onlyIfChanged = false, wol = wol2, hasApps = true)
        // Stale worker calling onLoadFailed(t4.gen) MUST NOT invalidate newer t5.gen (CAS safety)
        tracker.onLoadFailed(t4.gen)
        checkEq("stale onLoadFailed(t4) leaves newer t5 current", true, tracker.isCurrent(t5.gen))
        // Out-of-order stale commit from t4 MUST be rejected
        checkEq("stale gen t4 rejected", false, tracker.commitLoaded(t4.gen, 9, wol1, layout1))
        checkEq("stale gen did not alter lastPkgSeq", 5, tracker.lastPkgSeq)
        checkEq("stale gen did not alter lastLoadedWol", wol1, tracker.lastLoadedWol)
        // Current t5 succeeds
        checkEq("current gen t5 committed", true, tracker.commitLoaded(t5.gen, 9, wol2, layout1))
        checkEq("t5 updated lastPkgSeq=9", 9, tracker.lastPkgSeq)
        checkEq("t5 updated lastLoadedWol=wol2", wol2, tracker.lastLoadedWol)

        // WOL mismatch disables fast-skip even when onlyIfChanged=true
        val tWolDiff = tracker.beginRefresh(onlyIfChanged = true, wol = wol1, hasApps = true)
        checkEq("WOL changed -> canFastSkip=false", false, tWolDiff.canFastSkip)

        // Fast-skip layout reorder check
        val tFast = tracker.beginRefresh(onlyIfChanged = true, wol = wol2, hasApps = true)
        checkEq("same wol -> canFastSkip=true", true, tFast.canFastSkip)
        checkEq("unchanged layout -> no reorder", false, tracker.shouldReorderOnFastSkip(tFast.gen, layout1))
        checkEq("changed layout -> needs reorder", true, tracker.shouldReorderOnFastSkip(tFast.gen, layout2))
        checkEq("stale gen -> no reorder", false, tracker.shouldReorderOnFastSkip(tWolDiff.gen, layout2))
        tracker.commitLayoutApplied(layout2)
        checkEq("after commitLayoutApplied -> no reorder", false, tracker.shouldReorderOnFastSkip(tFast.gen, layout2))
    }

    // =========================================================================
    // T4: planRemoteEvent — diff matrix & paused guard
    // =========================================================================

    private fun testT4RemoteEventPlan() {
        val prev = LauncherState(
            appearance = AppearanceState(clockStyle = AmbientClockStyle.THIN, showClock = true),
            layout = AppsLayoutState(pinnedPackages = listOf("a")),
            features = FeatureState(
                night = NightConfig(mode = NightMode.AUTO),
                weather = WeatherConfig("Москва", 55.75, 37.61),
                wol = WolTarget(mac = "AA:BB:CC:DD:EE:FF")
            )
        )

        // When resumed=false, EVERY event MUST be strict all-false no-op
        val allEvents = listOf("next_wallpaper", "ambient_now", "media_play_pause", "media_next", "wallpaper_uploaded", "state_changed", "unknown", "")
        var pausedAllNoOp = true
        for (ev in allEvents) {
            for (amb in listOf(false, true)) {
                val p = planRemoteEvent(ev, prev, prev.copy(features = prev.features.copy(weather = WeatherConfig())), resumed = false, inAmbientMode = amb)
                if (p != RemoteEventPlan()) pausedAllNoOp = false
            }
        }
        check("planRemoteEvent(resumed=false) is strict no-op for all events", pausedAllNoOp)

        // Single-action events
        checkEq("next_wallpaper", RemoteEventPlan(nextWallpaper = true), planRemoteEvent("next_wallpaper", prev, prev, true, false))
        checkEq("ambient_now", RemoteEventPlan(ambientNow = true), planRemoteEvent("ambient_now", prev, prev, true, false))
        checkEq("media_play_pause", RemoteEventPlan(mediaPlayPause = true), planRemoteEvent("media_play_pause", prev, prev, true, false))
        checkEq("media_next", RemoteEventPlan(mediaNext = true), planRemoteEvent("media_next", prev, prev, true, false))
        checkEq("wallpaper_uploaded", RemoteEventPlan(wallpaperUploaded = true), planRemoteEvent("wallpaper_uploaded", prev, prev, true, false))
        checkEq("unknown event ignored", RemoteEventPlan(), planRemoteEvent("bogus_event", prev, prev, true, true))
        checkEq("blank event ignored", RemoteEventPlan(), planRemoteEvent("", prev, prev, true, true))

        // state_changed: night toggle only -> NO weather fetch, NO app reload, resyncAmbientClock iff inAmbientMode
        val nightNext = prev.copy(features = prev.features.copy(night = prev.features.night.copy(mode = NightMode.ON)))
        val pNightHome = planRemoteEvent("state_changed", prev, nightNext, resumed = true, inAmbientMode = false)
        checkEq("night toggle (home): no weather hammer", false, pNightHome.forceWeatherRefresh)
        checkEq("night toggle (home): no app reload", false, pNightHome.needsFullAppReload)
        checkEq("night toggle (home): syncWallpaper", true, pNightHome.syncWallpaper)
        checkEq("night toggle (home): pushWidgets", true, pNightHome.pushWidgets)
        checkEq("night toggle (home): no ambient resync", false, pNightHome.resyncAmbientClock)
        val pNightAmb = planRemoteEvent("state_changed", prev, nightNext, resumed = true, inAmbientMode = true)
        checkEq("night toggle (ambient): resyncAmbientClock=true", true, pNightAmb.resyncAmbientClock)

        // state_changed: clockStyle change while in ambient -> resyncAmbientClock=true, zero weather/app reload
        val styleNext = prev.copy(appearance = prev.appearance.copy(clockStyle = AmbientClockStyle.ANALOG))
        val pStyleAmb = planRemoteEvent("state_changed", prev, styleNext, resumed = true, inAmbientMode = true)
        checkEq("clockStyle (ambient): resyncAmbientClock", true, pStyleAmb.resyncAmbientClock)
        checkEq("clockStyle (ambient): no weather fetch", false, pStyleAmb.forceWeatherRefresh)
        checkEq("clockStyle (ambient): no app reload", false, pStyleAmb.needsFullAppReload)
        checkEq("clockStyle (home): resyncAmbientClock=false", false, planRemoteEvent("state_changed", prev, styleNext, true, false).resyncAmbientClock)

        // state_changed: showClock change while in ambient -> resyncAmbientClock=true
        val showClockNext = prev.copy(appearance = prev.appearance.copy(showClock = false))
        checkEq("showClock (ambient): resyncAmbientClock", true, planRemoteEvent("state_changed", prev, showClockNext, true, true).resyncAmbientClock)

        // state_changed: weather change -> forceWeatherRefresh=true, no app reload
        val wNext = prev.copy(features = prev.features.copy(weather = WeatherConfig("Казань", 55.79, 49.10)))
        val pWeather = planRemoteEvent("state_changed", prev, wNext, true, false)
        checkEq("weather change: forceWeatherRefresh=true", true, pWeather.forceWeatherRefresh)
        checkEq("weather change: no app reload", false, pWeather.needsFullAppReload)

        // state_changed: wol change + layout change -> full reload beats layout-only
        val wolAndLayout = prev.copy(
            layout = AppsLayoutState(pinnedPackages = listOf("b")),
            features = prev.features.copy(wol = WolTarget(mac = "11:22:33:44:55:66"))
        )
        val pWol = planRemoteEvent("state_changed", prev, wolAndLayout, true, false)
        checkEq("wol+layout: full reload", true, pWol.needsFullAppReload)
        checkEq("wol+layout: layout-only false", false, pWol.needsLayoutReapplyOnly)

        // state_changed: layout change only -> layout-only true, full reload false
        val layoutOnly = prev.copy(layout = AppsLayoutState(hiddenPackages = setOf("z")))
        val pLay = planRemoteEvent("state_changed", prev, layoutOnly, true, false)
        checkEq("layout only: full reload false", false, pLay.needsFullAppReload)
        checkEq("layout only: needsLayoutReapplyOnly true", true, pLay.needsLayoutReapplyOnly)
    }

    // =========================================================================
    // T5: GenerationGate 8-thread concurrency & WeatherSyncGuard
    // =========================================================================

    private fun testT5GenerationGateAndWeatherSyncGuard() {
        val gate = GenerationGate()
        checkEq("initial current == 0", 0L, gate.current())
        checkEq("reject 0L", false, gate.isCurrent(0L))
        checkEq("reject -1L", false, gate.isCurrent(-1L))
        checkEq("reject Long.MIN_VALUE", false, gate.isCurrent(Long.MIN_VALUE))

        val g1 = gate.next()
        checkEq("g1 == 1", 1L, g1)
        checkEq("g1 current", true, gate.isCurrent(g1))
        checkEq("invalidateIfCurrent(0L) false", false, gate.invalidateIfCurrent(0L))
        checkEq("invalidateIfCurrent(-5L) false", false, gate.invalidateIfCurrent(-5L))
        checkEq("invalidateIfCurrent(Long.MIN_VALUE) false", false, gate.invalidateIfCurrent(Long.MIN_VALUE))
        checkEq("g1 still current after invalid CAS probes", true, gate.isCurrent(g1))
        checkEq("invalidateIfCurrent(g1) succeeds once", true, gate.invalidateIfCurrent(g1))
        checkEq("g1 no longer current after CAS invalidate", false, gate.isCurrent(g1))
        checkEq("second invalidateIfCurrent(g1) false", false, gate.invalidateIfCurrent(g1))

        val g2 = gate.next()
        val g3 = gate.next()
        checkEq("invalidateIfCurrent(superseded g2) false", false, gate.invalidateIfCurrent(g2))
        checkEq("newer g3 untouched after stale invalidateIfCurrent(g2)", true, gate.isCurrent(g3))
        val inv = gate.invalidate()
        check("invalidate monotonic", inv > g3)
        checkEq("g3 superseded by invalidate", false, gate.isCurrent(g3))

        // Multi-threaded CAS race: worker calls invalidateIfCurrent(oldTok) racing main calling next()
        var casRaceOk = true
        var casDetail = ""
        for (round in 0 until 200) {
            val rg = GenerationGate()
            val oldTok = rg.next()
            val rReady = CountDownLatch(2)
            val rGo = CountDownLatch(1)
            val rDone = CountDownLatch(2)
            val newTokRef = AtomicReference<Long>(0L)
            val invResRef = AtomicReference<Boolean>(false)
            Thread {
                rReady.countDown(); rGo.await(2, TimeUnit.SECONDS)
                newTokRef.set(rg.next())
                rDone.countDown()
            }.start()
            Thread {
                rReady.countDown(); rGo.await(2, TimeUnit.SECONDS)
                invResRef.set(rg.invalidateIfCurrent(oldTok))
                rDone.countDown()
            }.start()
            rReady.await(2, TimeUnit.SECONDS)
            rGo.countDown()
            rDone.await(2, TimeUnit.SECONDS)
            val newTok = newTokRef.get()
            // Regardless of scheduling order, newTok MUST ALWAYS remain current (never clobbered by oldTok!)
            if (!rg.isCurrent(newTok)) {
                casRaceOk = false
                casDetail = "round=$round oldTok=$oldTok newTok=$newTok invRes=${invResRef.get()} cur=${rg.current()}"
                break
            }
        }
        check("GenerationGate 200-round concurrent next() vs invalidateIfCurrent(old) NEVER clobbers newer token", casRaceOk, casDetail)

        // 8-thread x 500 concurrent bumps -> 4,000 strictly unique tokens, strictly 1 winner
        val stressGate = GenerationGate()
        val threads = 8
        val perThread = 500
        val seen = ConcurrentHashMap.newKeySet<Long>()
        val dupDetected = AtomicReference<String?>(null)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threads)
        for (t in 0 until threads) {
            Thread {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                for (i in 0 until perThread) {
                    val tok = if ((i + t) % 5 == 0) stressGate.invalidate() else stressGate.next()
                    if (tok <= 0L || !seen.add(tok)) {
                        dupDetected.compareAndSet(null, "bad/duplicate token $tok")
                    }
                }
                done.countDown()
            }.start()
        }
        ready.await(5, TimeUnit.SECONDS)
        go.countDown()
        check("8-thread GenerationGate completed in time", done.await(10, TimeUnit.SECONDS))
        checkEq("zero duplicate/non-positive tokens", null, dupDetected.get())
        checkEq("exact 4000 unique tokens", threads * perThread, seen.size)
        checkEq("final current == 4000", (threads * perThread).toLong(), stressGate.current())
        val winners = seen.count { stressGate.isCurrent(it) }
        checkEq("strictly 1 winning token at quiescence", 1, winners)

        // WeatherSyncGuard
        val wg = WeatherSyncGuard()
        val msk = WeatherConfig("Москва", 55.7558, 37.6173)
        val kzn = WeatherConfig("Казань", 55.7961, 49.1064)
        val kznAltCoords = WeatherConfig("Казань", 55.8000, 49.2000)
        val off = WeatherConfig()

        checkEq("evict when switching Москва->Казань on cache miss", true, wg.shouldEvictCachedOnSwitch("Москва", kzn, hasCacheHit = false))
        checkEq("no evict on cache hit", false, wg.shouldEvictCachedOnSwitch("Москва", kzn, hasCacheHit = true))
        checkEq("no evict when same city", false, wg.shouldEvictCachedOnSwitch("Москва", msk, hasCacheHit = false))
        checkEq("no evict when no previous snapshot", false, wg.shouldEvictCachedOnSwitch(null, kzn, hasCacheHit = false))
        checkEq("evict when disabled", true, wg.shouldEvictCachedOnSwitch("Москва", off, hasCacheHit = false))
        checkEq("evict when disabled even if null", true, wg.shouldEvictCachedOnSwitch(null, off, hasCacheHit = false))

        val tokMsk = wg.beginFetch()
        checkEq("valid Москва result accepted", true, wg.canApplyResult(tokMsk, msk, msk))
        checkEq("config mismatch rejected even with valid token", false, wg.canApplyResult(tokMsk, msk, kzn))
        checkEq("same city name different coords rejected", false, wg.canApplyResult(tokMsk, kzn, kznAltCoords))
        checkEq("disabled currentCfg rejected even with valid token", false, wg.canApplyResult(tokMsk, msk, off))

        // Disable invalidates token so re-enabling Москва still rejects pre-disable in-flight fetch
        wg.onDisabled()
        checkEq("delayed Москва rejected after onDisabled()", false, wg.canApplyResult(tokMsk, msk, msk))

        // Rapid switch Москва -> Казань rejects delayed Москва
        val tA = wg.beginFetch()
        val tB = wg.beginFetch()
        checkEq("superseded token A rejected", false, wg.canApplyResult(tA, msk, msk))
        checkEq("current token B for Казань accepted", true, wg.canApplyResult(tB, kzn, kzn))
    }

    // =========================================================================
    // T6: nextPresetInt monotonic cycling & exhaustive 576 NightWindows
    // =========================================================================

    private fun testT6PresetsAndNightWindows() {
        // Exact full cycles for all 3 preset arrays
        for ((name, arr) in listOf("WP_INTERVALS" to WP_INTERVALS, "DIM_VALUES" to DIM_VALUES, "AMBIENT_VALUES" to AMBIENT_VALUES)) {
            var cur = arr[0]
            var cycleOk = true
            for (i in 1..arr.size) {
                cur = nextPresetInt(arr, cur)
                if (cur != arr[i % arr.size]) cycleOk = false
            }
            check("$name full cycle", cycleOk)
        }

        // Monotonic non-preset stepping across -10..100 + extreme bounds
        var monoOk = true
        var monoDetail = ""
        val probeInputs = (-10..100).toList() + listOf(Int.MIN_VALUE, Int.MAX_VALUE)
        for (arr in listOf(WP_INTERVALS, DIM_VALUES, AMBIENT_VALUES)) {
            val maxV = arr.max()
            for (x in probeInputs) {
                val res = nextPresetInt(arr, x)
                val idx = arr.indexOf(x)
                val expected = when {
                    idx >= 0 -> arr[(idx + 1) % arr.size]
                    x >= maxV -> arr[0]
                    else -> arr.first { it > x }
                }
                if (res != expected) {
                    monoOk = false
                    monoDetail = "x=$x got=$res exp=$expected"
                    break
                }
            }
            if (!monoOk) break
        }
        check("nextPresetInt monotonic & wrap across -10..100 + MIN/MAX", monoOk, monoDetail)
        checkEq("custom dim 25 advances to 35 (not 0!)", 35, nextPresetInt(DIM_VALUES, 25))
        checkEq("custom interval 20 advances to 30", 30, nextPresetInt(WP_INTERVALS, 20))
        checkEq("empty preset array returns current", 17, nextPresetInt(IntArray(0), 17))
        checkEq("single-element preset array", 42, nextPresetInt(intArrayOf(42), 99))

        // Night windows: full cycle + ALL 24x24 = 576 pairs + out-of-range
        checkEq("night (22,7)->(21,7)", 21 to 7, nextNightWindow(22, 7))
        checkEq("night (21,7)->(23,8)", 23 to 8, nextNightWindow(21, 7))
        checkEq("night (23,8)->(20,6)", 20 to 6, nextNightWindow(23, 8))
        checkEq("night (20,6)->(22,7)", 22 to 7, nextNightWindow(20, 6))

        var all576Ok = true
        for (s in 0..23) {
            for (e in 0..23) {
                val res = nextNightWindow(s, e)
                val idx = NIGHT_WINDOWS.indexOfFirst { it.first == s && it.second == e }
                val exp = if (idx >= 0) NIGHT_WINDOWS[(idx + 1) % NIGHT_WINDOWS.size] else NIGHT_WINDOWS[0]
                if (res != exp) all576Ok = false
            }
        }
        check("nextNightWindow exact across ALL 576 (start,end) pairs", all576Ok)
        checkEq("out-of-range (-5, 25) -> NIGHT_WINDOWS[0]", NIGHT_WINDOWS[0], nextNightWindow(-5, 25))
        checkEq("out-of-range (MIN, MAX) -> NIGHT_WINDOWS[0]", NIGHT_WINDOWS[0], nextNightWindow(Int.MIN_VALUE, Int.MAX_VALUE))
    }

    // =========================================================================
    // T7: validateCitySearchQuery (33 CTL chars) & classifyWolInput
    // =========================================================================

    private fun testT7CitySearchAndWolValidation() {
        val ctlCodes = (0x00..0x1F).toList() + listOf(0x7F)
        checkEq("33 ASCII control codes", 33, ctlCodes.size)

        var cityCtlOk = true
        var wolCtlOk = true
        for (code in ctlCodes) {
            val ch = code.toChar()
            if (validateCitySearchQuery("${ch}Москва") != null ||
                validateCitySearchQuery("Мос${ch}ква") != null ||
                validateCitySearchQuery("Москва${ch}") != null
            ) {
                cityCtlOk = false
            }
            if (classifyWolInput("$ch", "") !is WolInputAction.Invalid ||
                classifyWolInput("${ch}AA:BB:CC:DD:EE:FF", "") !is WolInputAction.Invalid ||
                classifyWolInput("AA:BB:CC:DD:EE:FF${ch}", "") !is WolInputAction.Invalid
            ) {
                wolCtlOk = false
            }
        }
        check("validateCitySearchQuery rejects ALL 33 CTL chars before trim (99 vectors)", cityCtlOk)
        check("classifyWolInput rejects ALL 33 CTL chars before trim (99 vectors)", wolCtlOk)

        checkEq("city empty -> null", null, validateCitySearchQuery(""))
        checkEq("city spaces -> null", null, validateCitySearchQuery("    "))
        checkEq("city 1 char -> null", null, validateCitySearchQuery("М"))
        checkEq("city 1 char padded -> null", null, validateCitySearchQuery("  М  "))
        checkEq("city 2 chars -> ok", "Уф", validateCitySearchQuery("  Уф  "))
        checkEq("city 64 chars -> ok", "А".repeat(64), validateCitySearchQuery("А".repeat(64)))
        checkEq("city 65 chars -> null", null, validateCitySearchQuery("А".repeat(65)))
        checkEq("city Cyrillic hyphen trimmed", "Йошкар-Ола", validateCitySearchQuery("  Йошкар-Ола  "))

        checkEq("wol empty + blank cur -> NoOp", WolInputAction.NoOp, classifyWolInput("", ""))
        checkEq("wol spaces + spaces cur -> NoOp", WolInputAction.NoOp, classifyWolInput("   ", "  "))
        checkEq("wol empty + set cur -> Clear", WolInputAction.Clear, classifyWolInput("", "AA:BB:CC:DD:EE:FF"))
        checkEq("wol spaces + set cur -> Clear", WolInputAction.Clear, classifyWolInput("   ", "AA:BB:CC:DD:EE:FF"))
        checkEq("wol lower colon -> Save", WolInputAction.Save("AA:BB:CC:DD:EE:FF"), classifyWolInput("  aa:bb:cc:dd:ee:ff  ", ""))
        checkEq("wol dash -> Save", WolInputAction.Save("12:34:56:78:9A:BC"), classifyWolInput("12-34-56-78-9a-bc", ""))
        checkEq("wol compact hex -> Save", WolInputAction.Save("12:34:56:78:9A:BC"), classifyWolInput("123456789abc", ""))
        checkEq("wol all-zero -> Invalid", WolInputAction.Invalid, classifyWolInput("00:00:00:00:00:00", ""))
        checkEq("wol broadcast -> Invalid", WolInputAction.Invalid, classifyWolInput("FF:FF:FF:FF:FF:FF", ""))
        checkEq("wol mixed sep -> Invalid", WolInputAction.Invalid, classifyWolInput("AA:BB-CC:DD:EE:FF", ""))
        checkEq("wol garbage -> Invalid", WolInputAction.Invalid, classifyWolInput("not-a-mac", ""))
    }

    // =========================================================================
    // T8: Clock math, timeout bounds, formatting, Turkish-locale sort, broadcast & layout helpers
    // =========================================================================

    private fun testT8ClockMathFormattingAndHelpers() {
        // Minute tick floorMod: edge values + pre-1970 + Long.MIN/MAX + 1000 random signed Longs
        checkEq("tick(0) == 60060", 60_060L, computeMinuteTickDelayMs(0L))
        checkEq("tick(1) == 60059", 60_059L, computeMinuteTickDelayMs(1L))
        checkEq("tick(59999) == 61", 61L, computeMinuteTickDelayMs(59_999L))
        checkEq("tick(60000) == 60060", 60_060L, computeMinuteTickDelayMs(60_000L))
        checkEq("tick(-1) == 61 (no 2-min bug!)", 61L, computeMinuteTickDelayMs(-1L))
        checkEq("tick(-59999) == 60059", 60_059L, computeMinuteTickDelayMs(-59_999L))
        checkEq("tick(-60000) == 60060", 60_060L, computeMinuteTickDelayMs(-60_000L))
        check("tick(Long.MIN_VALUE) in 61..60060", computeMinuteTickDelayMs(Long.MIN_VALUE) in 61L..60_060L)
        check("tick(Long.MAX_VALUE) in 61..60060", computeMinuteTickDelayMs(Long.MAX_VALUE) in 61L..60_060L)

        val rng = Random(0xC10C_2026L)
        var randTicksOk = true
        for (i in 0 until 1000) {
            val ts = rng.nextLong()
            val d = computeMinuteTickDelayMs(ts)
            if (d !in 61L..60_060L) {
                randTicksOk = false
                break
            }
        }
        check("computeMinuteTickDelayMs 1000 random signed Longs strictly in 61..60060", randTicksOk)

        // Ambient idle delay bounds (zero overflow)
        checkEq("idle(MIN_VALUE) == 0", 0L, computeAmbientIdleDelayMs(Int.MIN_VALUE))
        checkEq("idle(-1) == 0", 0L, computeAmbientIdleDelayMs(-1))
        checkEq("idle(0) == 0", 0L, computeAmbientIdleDelayMs(0))
        checkEq("idle(3) == 180000", 180_000L, computeAmbientIdleDelayMs(3))
        checkEq("idle(15) == 900000", 900_000L, computeAmbientIdleDelayMs(15))
        checkEq("idle(240) == 14400000", 14_400_000L, computeAmbientIdleDelayMs(240))
        checkEq("idle(999) capped at 240m", 14_400_000L, computeAmbientIdleDelayMs(999))
        checkEq("idle(MAX_VALUE) capped at 240m (no overflow)", 14_400_000L, computeAmbientIdleDelayMs(Int.MAX_VALUE))

        // formatNowPlayingAmbientLine dedup & dangling separator
        checkEq("np null -> empty", "", formatNowPlayingAmbientLine(null))
        checkEq("np blank title deduplicates appLabel", "SmartTube", formatNowPlayingAmbientLine(NowPlayingState("p", "SmartTube", "", "", true)))
        checkEq("np same title/app (case-insensitive)", "SmartTube", formatNowPlayingAmbientLine(NowPlayingState("p", "smarttube", "SmartTube", "", true)))
        checkEq("np blank appLabel no dangling sep", "Track 1", formatNowPlayingAmbientLine(NowPlayingState("p", "", "Track 1", "", true)))
        checkEq("np both blank -> empty", "", formatNowPlayingAmbientLine(NowPlayingState("p", "  ", " ", "", true)))
        checkEq("np normal", "Track 1 · SmartTube", formatNowPlayingAmbientLine(NowPlayingState("p", "SmartTube", "Track 1", "Art", true)))

        // sortByRussianLabel under Turkish default locale Locale("tr", "TR")
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            val input = listOf(
                "com.z.kino" to "Kino",
                "com.b.iptv" to "IPTV",
                "com.a.iptv" to "IPTV",
                "com.ya" to "Яндекс",
                "com.ab" to "Амедиатека"
            )
            val sorted = sortByRussianLabel(input)
            checkEq(
                "sortByRussianLabel Turkish-locale safe + pkg tie-breaker",
                listOf("com.a.iptv", "com.b.iptv", "com.z.kino", "com.ab", "com.ya"),
                sorted.map { it.first }
            )
        } finally {
            Locale.setDefault(prevLocale)
        }

        // shouldResetOrderConfirmed 8-case truth table
        var resetOk = true
        for (cur in listOf(false, true)) {
            for (dock in listOf(emptyList(), listOf("a"))) {
                for (pin in listOf(emptyList(), listOf("b"))) {
                    val exp = cur && dock.isEmpty() && pin.isEmpty()
                    if (shouldResetOrderConfirmed(cur, AppsLayoutState(dock, pin)) != exp) resetOk = false
                }
            }
        }
        check("shouldResetOrderConfirmed exact across all 8 combinations", resetOk)

        // mergeEnsuredPin: heals empty/malformed PIN, NEVER clobbers valid 6-digit rotated PIN
        checkEq("mergeEnsuredPin heals empty", "123456", mergeEnsuredPin("", "123456"))
        checkEq("mergeEnsuredPin heals short", "123456", mergeEnsuredPin("123", "123456"))
        checkEq("mergeEnsuredPin heals overlong", "123456", mergeEnsuredPin("1234567", "123456"))
        checkEq("mergeEnsuredPin preserves live rotated PIN", "999999", mergeEnsuredPin("999999", "111111"))
        checkEq("mergeEnsuredPin preserves live PIN vs empty ensured", "999999", mergeEnsuredPin("999999", ""))
        checkEq("mergeEnsuredPin ignores malformed ensured", "", mergeEnsuredPin("", "123"))

        // formatDiagnosticsNetLine
        checkEq("diag ethernet with IP", "Сеть: Ethernet · IP 10.0.0.5", formatDiagnosticsNetLine(SystemStatus(ethernetConnected = true, ip = "10.0.0.5")))
        checkEq("diag ethernet no IP", "Сеть: Ethernet · IP —", formatDiagnosticsNetLine(SystemStatus(ethernetConnected = true, ip = "")))
        checkEq("diag wifi full", "Wi-Fi: Home5G · IP 10.0.0.8 · -52 dBm · 433 Мбит/с", formatDiagnosticsNetLine(SystemStatus(wifiConnected = true, ssid = "Home5G", ip = "10.0.0.8", rssi = -52, linkSpeedMbps = 433)))
        checkEq("diag wifi rssi==-120 omitted & speed==0 omitted", "Wi-Fi: подключён · IP —", formatDiagnosticsNetLine(SystemStatus(wifiConnected = true, ssid = "", ip = "", rssi = -120, linkSpeedMbps = 0)))
        checkEq("diag wifi rssi==-119 included", "Wi-Fi: Net · IP 1.2.3.4 · -119 dBm", formatDiagnosticsNetLine(SystemStatus(wifiConnected = true, ssid = "Net", ip = "1.2.3.4", rssi = -119, linkSpeedMbps = 0)))
        checkEq("diag offline", "Сеть: НЕТ ПОДКЛЮЧЕНИЯ", formatDiagnosticsNetLine(SystemStatus()))

        // formatCountdownBanner precedence
        val warnSleep = SleepTimerState(active = true, remainingSec = 10, warningActive = true)
        checkEq("banner boot > sleep", "Boot 3s", formatCountdownBanner("Boot 3s", warnSleep))
        check("banner sleep warning", formatCountdownBanner("", warnSleep).contains("10 с"))
        checkEq("banner sleep warning 0s ignored", "", formatCountdownBanner("", SleepTimerState(active = true, remainingSec = 0, warningActive = true)))
        checkEq("banner idle empty", "", formatCountdownBanner("", SleepTimerState()))

        // Misc formatting
        checkEq("settingsLine", "A    ·   B", settingsLine("A", "B"))
        checkEq("webRemoteUrl with IP", "http://10.0.0.2:8765", formatWebRemoteUrl(" 10.0.0.2 ", 8765))
        checkEq("webRemoteUrl blank IP", "http://<IP ТВ>:8765", formatWebRemoteUrl(" ", 8765))
        checkEq("sleepLabel active", "осталось 15м", formatSleepLabel(SleepTimerState(active = true, remainingSec = 900)))
        checkEq("sleepLabel off", "Выкл", formatSleepLabel(SleepTimerState()))
        checkEq("bootRow off", "Выкл", formatBootLaunchRowValue(false, "org.a", "App"))
        checkEq("bootRow blank pkg", "Выкл", formatBootLaunchRowValue(true, " ", "App"))
        checkEq("bootRow with label", "SmartTube (org.st)", formatBootLaunchRowValue(true, "org.st", "SmartTube"))
        checkEq("bootRow label==pkg dedup", "org.st", formatBootLaunchRowValue(true, "org.st", "org.st"))
        checkEq("bootRow blank label", "org.st", formatBootLaunchRowValue(true, "org.st", ""))
        checkEq("hiddenRow 0", "Нет", formatHiddenAppsRowValue(0))
        checkEq("hiddenRow -1", "Нет", formatHiddenAppsRowValue(-1))
        checkEq("hiddenRow 3", "3 (нажмите, чтобы вернуть)", formatHiddenAppsRowValue(3))

        // shouldConsumePackageBroadcast full matrix
        checkEq("ADDED replacing=false -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_ADDED", false))
        checkEq("ADDED replacing=true -> false", false, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_ADDED", true))
        checkEq("REMOVED replacing=false -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_REMOVED", false))
        checkEq("REMOVED replacing=true -> false", false, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_REMOVED", true))
        checkEq("REPLACED replacing=false -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_REPLACED", false))
        checkEq("REPLACED replacing=true -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_REPLACED", true))
        checkEq("CHANGED replacing=false -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_CHANGED", false))
        checkEq("CHANGED replacing=true -> true", true, shouldConsumePackageBroadcast("android.intent.action.PACKAGE_CHANGED", true))
        checkEq("null action -> false", false, shouldConsumePackageBroadcast(null, false))
        checkEq("unknown action -> false", false, shouldConsumePackageBroadcast("android.intent.action.BOOT_COMPLETED", false))

        // togglePinnedPackage & hidePackage
        checkEq("togglePin add to front + dedup", listOf("c", "a", "b"), togglePinnedPackage(listOf("a", "b", "a"), "c"))
        checkEq("togglePin remove existing", listOf("b"), togglePinnedPackage(listOf("a", "b", "a"), "a"))
        checkEq("togglePin blank ignored", listOf("a"), togglePinnedPackage(listOf("a", "a"), "  "))
        checkEq("hidePackage adds", setOf("a", "b"), hidePackage(setOf("a"), "b"))
        checkEq("hidePackage blank ignored", setOf("a"), hidePackage(setOf("a"), " "))

        // newDaemonSingleExecutor + submitGuarded (normal, canSubmit=false, exception swallow, shutdown rejection)
        val exec = newDaemonSingleExecutor("ambient-test-daemon")
        try {
            val threadRef = AtomicReference<Thread?>(null)
            val errRef = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(1)
            checkEq("submitGuarded canSubmit=false", false, submitGuarded(exec, false, {}) { })
            checkEq(
                "submitGuarded runs on daemon thread",
                true,
                submitGuarded(exec, true, { errRef.set(it) }) {
                    threadRef.set(Thread.currentThread())
                    latch.countDown()
                }
            )
            check("daemon executor ran task", latch.await(3, TimeUnit.SECONDS))
            checkEq("daemon executor thread name", "ambient-test-daemon", threadRef.get()?.name)
            checkEq("daemon executor thread isDaemon", true, threadRef.get()?.isDaemon)
            checkEq("no error on clean task", null, errRef.get())

            val errLatch = CountDownLatch(1)
            submitGuarded(exec, true, { errRef.set(it); errLatch.countDown() }) {
                throw IllegalStateException("boom")
            }
            check("submitGuarded catches task exception", errLatch.await(3, TimeUnit.SECONDS))
            checkEq("submitGuarded reported boom", "boom", errRef.get()?.message)
        } finally {
            exec.shutdownNow()
        }
        checkEq("submitGuarded rejects after shutdown", false, submitGuarded(exec, true, {}) { })
    }
}
