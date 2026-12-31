package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import com.will.ambienthome.data.LanWebRemoteRouter
import com.will.ambienthome.data.LanWebRemoteServer
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.RootBridgeClient
import com.will.ambienthome.data.SettingsBackupCodec
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.WeatherClient
import com.will.ambienthome.data.WolSender
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunch
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.RemoteEvent
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.UsbVolumeInfo
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WifiActionResult
import com.will.ambienthome.model.WolTarget
import com.will.ambienthome.ui.FeatureDialogs
import java.io.File
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Жёсткий standalone JVM-набор тестов политик жизненного цикла модуля app (Ambient Home 3.2.2):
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

    private fun printTestFileSha256(fileName: String) {
        val repoRoot = System.getProperty("ambient.repo.root")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val cands = buildList {
            if (repoRoot != null) { add(File(repoRoot, "launcher/test/$fileName")); add(File(repoRoot, "test/$fileName")) }
            add(File("test/$fileName")); add(File("launcher/test/$fileName"))
        }
        val f = cands.firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        println("TEST_FILE=$fileName TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        printTestFileSha256("AppLifecycleHardTest.kt")
        val only = args.firstOrNull { it.startsWith("--only=") }?.removePrefix("--only=")
        if (only != null) {
            when (only) {
                "BUG-056", "BUG-056_lane2" -> {
                    runGroup("BUG-056 SleepWarning Ambient Idle Re-arm") { testBug056SleepWarningReArmsAmbientIdle() }
                    runGroup("Stage2B BUG-056 Virtual WOL Partial-Load Guard") { testStage2bBug056VirtualWolPartialLoad(requireAppShell = true) }
                }
                "SEC-021" -> runGroup("SEC-021 ArmedBlackout Disarm & AudioBlackout Spoof") { testSec021ArmedBlackoutDisarmAndAudioBlackoutSpoof() }
                "BUG-014" -> runGroup("BUG-014 WOL Unicode & Multicast Consistency") { testBug014WolUnicodeAndMulticastConsistency() }
                "BUG-055" -> runGroup("BUG-055 BackupImport Ordered & Safe Outcome") { testBug055BackupImportOrderedAndSafeOutcome() }
                "CONCURRENCY-006" -> {
                    runGroup("CONCURRENCY-006 ColdBoot Tokenized Tracker") { testConcurrency006ColdBootTokenizedTracker() }
                    runGroup("Stage2B CONCURRENCY-006 Backup Main-Thread Marshal") { testStage2bConcurrency006BackupMainThreadMarshal(requireAppShell = true) }
                }
                "CONCURRENCY-020" -> runGroup("CONCURRENCY-020 LanWebRemoteService Rapid Restart Race") { testConcurrency020And021LanWebRemoteServiceRaces(onlyRapidRestart = true) }
                "CONCURRENCY-021" -> runGroup("CONCURRENCY-021 LanWebRemoteService Destroy & Pool Leak Races") { testConcurrency020And021LanWebRemoteServiceRaces(onlyRapidRestart = false) }
                "BUG-021" -> {
                    runGroup("BUG-021 Validated Online Recovery & Cold Start") { test42eBug021OnlineRecoveryGate(requireAppShell = true) }
                    runGroup("Stage2B BUG-021 Pause Clears Stale Blackout") { testStage2bBug021PauseClearsStaleBlackout(requireAppShell = true) }
                }
                "BUG-022" -> {
                    runGroup("BUG-022 onNewIntent Preserves prevState Diff") { test42eBug022OnNewIntentPreservesState(requireAppShell = true) }
                    runGroup("Stage2B BUG-022 Attach Sleep Listeners Before features.onResume") { testStage2bBug022AttachSleepBeforeFeaturesResume(requireAppShell = true) }
                }
                "BUG-023" -> {
                    runGroup("BUG-023 Time/TZ/Date Broadcast Observers") { test42eBug023TimeBroadcastObservers(requireAppShell = true) }
                    runGroup("Stage2B BUG-023 Settings Return SkipRefresh Probe & SAF Mark") { testStage2bBug023SettingsReturnSkipRefreshStillProbes(requireAppShell = true) }
                }
                "CONCURRENCY-024" -> runGroup("Stage2B CONCURRENCY-024 SAF CancellationSignal & Timeout Guard") { testStage2bConcurrency024SafTimeoutSignalAndPoolResilience(requireAppShell = true) }
                "CONCURRENCY-027" -> runGroup("Stage2B CONCURRENCY-027 SAF Separate Wait Pool & Destroy Guard") { testStage2bConcurrency027SafSeparateWaitPoolAndDestroyedGuard(requireAppShell = true) }
                "CONCURRENCY-033" -> runGroup("Stage2B CONCURRENCY-033 Notif Perm Defers ColdBoot & Pause Clears Banner") { testStage2bConcurrency033NotifPermDefersColdBootAndPauseClearsBanner(requireAppShell = true) }
                "CONCURRENCY-036" -> runGroup("Stage2B CONCURRENCY-036 Weather In-Flight Coalescing") { testStage2bConcurrency036WeatherInFlightCoalescing(requireAppShell = true) }
                "CONCURRENCY-004", "CONCURRENCY-004_lane2" -> runGroup("Stage2B CONCURRENCY-004 Wake During Active Fade") { testStage2bConcurrency004WakeAbortsActiveSleepFade(requireAppShell = true) }
                "BUG-060", "BUG-060_lane2" -> runGroup("Stage2B BUG-060 WebRemote hdmi_wake Exits Blackout") { testStage2bBug060HdmiWakeExitsAmbientBlackout(requireAppShell = true) }
                "BUG-059" -> runGroup("Stage2B BUG-059 Media Keys Wake Sleep Blackout & Preserve Audio Blackout") { testStage2bBug059MediaKeysWakeSleepBlackoutPreserveAudioBlackoutAndReorder(requireAppShell = true) }
                "CONCURRENCY-026" -> runGroup("Stage2B CONCURRENCY-026 Graceful localIo.shutdown & STATE_CHANGED") { testStage2bConcurrency026GracefulShutdownAndBackupNotify(requireAppShell = true) }
                "BUG-004", "BUG-004_lane2" -> runGroup("Stage2B BUG-004 Backup Import & Rollback Stamp BootId") { testStage2bBug004BackupImportAndRollbackStampBootId(requireAppShell = true) }
                "UX-QW-03", "UX-QW-03_lane2" -> runGroup("Stage2B UX-QW-03 Backup Diff Preview, Rollback Summary & Corrupt Toast") { testStage2bUxQw03BackupDiffPreviewRollbackSummaryAndCorruptToast(requireAppShell = true) }
                "UX-QW-04", "UX-QW-04_lane2" -> runGroup("Stage2B UX-QW-04 Russian Backup Labels & Service Error Hints") { testStage2bUxQw04LocalizedWarningsSectionsAndServiceHints(requireAppShell = true) }
                "UX-QW-05" -> runGroup("Stage2B UX-QW-05 Obsidian Glass Settings Layout, Chevrons & Footer") { testStage2bUxQw05SettingsObsidianGlassLayoutChevronsAndFooter(requireAppShell = true) }
                "FEAT-QW-02", "FEAT-QW-02_lane2" -> runGroup("Stage2B FEAT-QW-02 Presets, NightDim, Picker, DailyRefresh & AudioBlackout") { testStage2bFeatQw02PresetsNightDimWallpaperPickerRefreshDailyAndAudioBlackout(requireAppShell = true) }
                "FEAT-QW-04", "FEAT-QW-04_lane2" -> runGroup("Stage2B FEAT-QW-04 Auto-Night Solar Schedule From Weather") { testStage2bFeatQw04AutoNightSunScheduleFromWeather(requireAppShell = true) }
                "BUG-024" -> runGroup("BUG-024 Stale Weather Cache Backoff & Recovery") { test42eBug024WeatherStaleCacheRecovery(requireAppShell = true) }
                "CONCURRENCY-006-42E" -> runGroup("CONCURRENCY-006 ColdBoot Coordinator Live Races") { test42eConcurrency006ColdBootCoordinator(requireAppShell = true) }
                "PERF-003" -> runGroup("PERF-003 Off-Main Dialog Probes & PIN Generation") { test42ePerf003OffMainDialogProbes(requireAppShell = true) }
                "PERF-006" -> runGroup("PERF-006 Steady Online RSSI Storm & 15m Backoff") { test42ePerf006RssiStormAndBackoff(requireAppShell = true) }
                "UX-005" -> runGroup("UX-005 Live WebRemote Dialog Error, API33 Perm & Cleanup") { test42eUx005WebRemoteDialogAndCleanup(requireAppShell = true) }
                "BUG-054" -> runGroup("BUG-054 Boot Auto-Launch Stamps lastHandledBootId") { test42eBug054BootPickerStampsBootId(requireAppShell = true) }
                "BUG-055-42E" -> runGroup("BUG-055 TV Backup Import Preserves Undo on NoOp/Err") { test42eBug055TvBackupImportAtomicUndo(requireAppShell = true) }
                "CONCURRENCY-017" -> runGroup("CONCURRENCY-017 Backup Sync Decoupled from UI Guards") { test42eConcurrency017BackupServiceSync(requireAppShell = true) }
                "CONCURRENCY-018" -> runGroup("CONCURRENCY-018 Split netDiagGen vs diagGen") { test42eConcurrency018SplitDiagGates(requireAppShell = true) }
                "CONCURRENCY-019" -> runGroup("CONCURRENCY-019 NightWindow Lock, Fresh Export & Off-Main PIN") { test42eConcurrency019NightWindowExportAndPin(requireAppShell = true) }
                "BUG-014-42E" -> runGroup("BUG-014 SettingsExtraHelper WOL Unicast Guard") { test42eBug014SettingsWolUnicastGuard(requireAppShell = true) }
                "CONCURRENCY-020-42E" -> runGroup("CONCURRENCY-020 MainFeatureCoordinator Non-Blocking UI Frame Probes") { test42eConcurrency020CoordinatorOffMainStress(requireAppShell = true) }
                "QW-FT-01-42E" -> runGroup("QW-FT-01 Dock Pinned-Only Shell/Settings/README") { test42eQwFt01DockPinnedOnlyWiring(requireAppShell = true) }
                "QW-FT-03-42E" -> runGroup("QW-FT-03 Diagnostics Freshness, Long Wi-Fi Toast & Re-Poll") { test42eQwFt03DiagnosticsAndWifiFeedback(requireAppShell = true) }
                "QW-UI-03-42E" -> runGroup("QW-UI-03 Quick Controls Keep-Open Toggle & Unhide-All Feedback") { test42eQwUi03QuickControlsAndUnhideFeedback(requireAppShell = true) }
                "QW-UI-06-42E" -> runGroup("QW-UI-06 Manual Weather Toasts, Backup Warnings & Launch Feedback") { test42eQwUi06ErrorAndRecoveryClarity(requireAppShell = true) }
                "BUG-087" -> runGroup("BUG-087 MainActivity OnlineDaily Wiring & Recovery") { testCc7Bug087MainActivityOnlineWallpaperWiring(requireAppShell = true) }
                "CC7-SEC-011" -> runGroup("CC7 SEC-011 SleepBlackoutMachine Pending TTL & Generation") { testCc7Sec011SleepBlackoutMachinePendingTtlAndGeneration() }
                "CC7-CONCURRENCY-008" -> runGroup("CC7 CONCURRENCY-008 SleepBlackoutMachine Wake Cancels Delayed HDMI Sleep") { testCc7Concurrency008SleepBlackoutMachineWakeCancelsDelayedHdmiSleep() }
                "CC7-BUG-018" -> runGroup("CC7 BUG-018 Deferred Ambient Exit Stale Callback") { testCc7Bug018DeferredAmbientExitStaleCallback() }
                "CC7-BUG-020" -> runGroup("CC7 BUG-020 submitGuarded Catches Throwable") { testCc7Bug020SubmitGuardedCatchesThrowable() }
                "CC7-SEC-013" -> runGroup("CC7 SEC-013 Strict 6-ASCII-Digit WebRemote PIN") { testCc7Sec013StrictSixAsciiDigitPin(requireAppShell = true) }
                "CC7-SEC-014" -> runGroup("CC7 SEC-014 City Search Forbidden Unicode & ZWSP") { testCc7Sec014CitySearchForbiddenUnicodeAndZwsp() }
                "CC7-CONCURRENCY-010" -> runGroup("CC7 CONCURRENCY-010 onNewIntent Spoof Guard & Resumed Diff") { testCc7Concurrency010NewIntentSpoofAndResumedDiff(requireAppShell = true) }
                "CC7-CONCURRENCY-011" -> runGroup("CC7 CONCURRENCY-011 Partial App Load Gen & Cold-Boot Check") { testCc7Concurrency011PartialAppLoadGenAndColdBoot(requireAppShell = true) }
                "CC7-BUG-019" -> runGroup("CC7 BUG-019 OnlineRecoveryGate Cold-Start & Backoff Overflow") { testCc7Bug019OnlineRecoveryColdStartAndBackoffOverflow(requireAppShell = true) }
                "CC7-CONCURRENCY-012" -> runGroup("CC7 CONCURRENCY-012 WebRemoteStatusSlot Atomic Attach/Detach") { testCc7Concurrency012WebRemoteStatusSlotAtomicity(requireAppShell = true) }
                "CC7-BUG-021" -> runGroup("CC7 BUG-021 Weather onResume Backoff/TTL & Disable Cleanup") { testCc7Bug021WeatherResumeBackoffTtlAndDisable(requireAppShell = true) }
                "CC7-CONCURRENCY-014" -> runGroup("CC7 CONCURRENCY-014 Notif Perm Result Detach (No Leak)") { testCc7Concurrency014NotifPermissionResultDetach(requireAppShell = true) }
                "CC7-CONCURRENCY-015" -> runGroup("CC7 CONCURRENCY-015 ColdBoot Exception & postMain Abort") { testCc7Concurrency015ColdBootExceptionAndPostMainAbort(requireAppShell = true) }
                "CC7-CONCURRENCY-016" -> runGroup("CC7 CONCURRENCY-016 Eject/Save/WOL Gates, Dedup & netRunner") { testCc7Concurrency016EjectSaveWolGatesDedupAndNetRunner(requireAppShell = true) }
                "CC7-CONCURRENCY-017" -> runGroup("CC7 CONCURRENCY-017 Transient Stopped WebRemote Status") { testCc7Concurrency017TransientStoppedWebRemoteStatus(requireAppShell = true) }
                "CC7-BUG-022" -> runGroup("CC7 BUG-022 Settings 9-Probe Isolation & Submit Rollback") { testCc7Bug022SettingsDiagnosticsIsolationAndSubmitRollback(requireAppShell = true) }
                "CC7-SEC-012" -> runGroup("CC7 SEC-012 Android 13+ WebRemote POST_NOTIFICATIONS & Docs") { testCc7Sec012Android13WebRemoteNotifPermissionAndDocs(requireAppShell = true) }
                "CC7-LEGAL-002" -> runGroup("CC7 LEGAL-002 Exact-Alarm UI Disclosure, 2-Arg Label & Listener") { testCc7Legal002ExactAlarmUiWiringAndListener(requireAppShell = true) }
                "CC7-BUG-023" -> runGroup("CC7 BUG-023 Settings openSleepDialog Async RootBridge Probe") { testCc7Bug023SettingsOpenSleepDialogAsyncBridgeProbe(requireAppShell = true) }
                "CC7-BUG-024" -> runGroup("CC7 BUG-024 Backup WebRemoteStatusSlot, Notif & Paused Diag Guard") { testCc7Bug024BackupSyncWebRemoteSlotNotifAndPausedDiagGuard(requireAppShell = true) }
                "CC7-CONCURRENCY-013" -> runGroup("CC7 CONCURRENCY-013 Backup Fallback Atomic Canonical NO_OP") { testCc7Concurrency013BackupFallbackAtomicCanonicalNoOp(requireAppShell = true) }
                "CC7-UX-001" -> runGroup("CC7 UX-001 SAF Fallback, Display Name, Timeout, Log.w & Dead OptIn") { testCc7Ux001SafFallbackDisplayNameTimeoutLoggingAndDeadOptIn(requireAppShell = true) }
                "CC7-TEST-004" -> runGroup("CC7 TEST-004 Full M13 15 Uncovered Paths Deterministic Coverage") { testCc7Test004M13All15UncoveredPathsCoverage(requireAppShell = true) }
                else -> {
                    System.err.println("Unknown --only target: $only")
                    System.exit(2)
                }
            }
            println("AppLifecycleHardTest[$only]: total_passed=$passed total_failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
        runGroup("T1 SafeDialogSlot") { testT1SafeDialogSlot() }
        runGroup("T2 SleepBlackoutMachine") { testT2SleepBlackoutMachine() }
        runGroup("T3 SettingsReturn & AppRefreshTracker") { testT3SettingsReturnAndAppRefreshTracker() }
        runGroup("T4 RemoteEventPlan") { testT4RemoteEventPlan() }
        runGroup("T5 GenerationGate & WeatherSyncGuard") { testT5GenerationGateAndWeatherSyncGuard() }
        runGroup("T6 Presets & 576 NightWindows") { testT6PresetsAndNightWindows() }
        runGroup("T7 CitySearch & WOL Validation") { testT7CitySearchAndWolValidation() }
        runGroup("T8 ClockMath, Formatting & Helpers") { testT8ClockMathFormattingAndHelpers() }
        runGroup("BUG-056 SleepWarning Ambient Idle Re-arm") { testBug056SleepWarningReArmsAmbientIdle() }
        runGroup("SEC-021 ArmedBlackout Disarm & AudioBlackout Spoof") { testSec021ArmedBlackoutDisarmAndAudioBlackoutSpoof() }
        runGroup("BUG-014 WOL Unicode & Multicast Consistency") { testBug014WolUnicodeAndMulticastConsistency() }
        runGroup("BUG-055 BackupImport Ordered & Safe Outcome") { testBug055BackupImportOrderedAndSafeOutcome() }
        runGroup("CONCURRENCY-006 ColdBoot Tokenized Tracker") { testConcurrency006ColdBootTokenizedTracker() }
        runGroup("CONCURRENCY-020/021 LanWebRemoteService Probes 1A/1B/1C") { testConcurrency020And021LanWebRemoteServiceRaces(onlyRapidRestart = null) }
        val reqShell = System.getProperty("ambient.requireAppShellClasses") == "true"
        runGroup("4.2E BUG-021 OnlineRecoveryGate") { test42eBug021OnlineRecoveryGate(reqShell) }
        runGroup("4.2E BUG-022 onNewIntent prevState") { test42eBug022OnNewIntentPreservesState(reqShell) }
        runGroup("4.2E BUG-023 Time Broadcast Observers") { test42eBug023TimeBroadcastObservers(reqShell) }
        runGroup("4.2E BUG-024 Stale Weather Recovery") { test42eBug024WeatherStaleCacheRecovery(reqShell) }
        runGroup("4.2E CONCURRENCY-006 ColdBoot Coordinator") { test42eConcurrency006ColdBootCoordinator(reqShell) }
        runGroup("4.2E PERF-003 Off-Main Dialog Probes") { test42ePerf003OffMainDialogProbes(reqShell) }
        runGroup("4.2E PERF-006 RSSI Storm & Backoff") { test42ePerf006RssiStormAndBackoff(reqShell) }
        runGroup("4.2E UX-005 WebRemote Dialog & Cleanup") { test42eUx005WebRemoteDialogAndCleanup(reqShell) }
        runGroup("4.2E BUG-054 Boot Picker BootId Stamp") { test42eBug054BootPickerStampsBootId(reqShell) }
        runGroup("4.2E BUG-055 TV Backup Atomic Undo") { test42eBug055TvBackupImportAtomicUndo(reqShell) }
        runGroup("4.2E CONCURRENCY-017 Backup Service Sync") { test42eConcurrency017BackupServiceSync(reqShell) }
        runGroup("4.2E CONCURRENCY-018 Split Diag Gates") { test42eConcurrency018SplitDiagGates(reqShell) }
        runGroup("4.2E CONCURRENCY-019 Night/Export/PIN") { test42eConcurrency019NightWindowExportAndPin(reqShell) }
        runGroup("4.2E BUG-014 Settings WOL Guard") { test42eBug014SettingsWolUnicastGuard(reqShell) }
        runGroup("4.2E CONCURRENCY-020 Off-Main Stress") { test42eConcurrency020CoordinatorOffMainStress(reqShell) }
        runGroup("4.2E QW-FT-01 Dock Pinned-Only") { test42eQwFt01DockPinnedOnlyWiring(reqShell) }
        runGroup("4.2E QW-FT-03 Diag/Wi-Fi/README") { test42eQwFt03DiagnosticsAndWifiFeedback(reqShell) }
        runGroup("4.2E QW-UI-03 QuickControls/Unhide") { test42eQwUi03QuickControlsAndUnhideFeedback(reqShell) }
        runGroup("4.2E QW-UI-06 Error/Recovery Clarity") { test42eQwUi06ErrorAndRecoveryClarity(reqShell) }
        runGroup("CC7 BUG-087 MainActivity OnlineDaily Wiring") { testCc7Bug087MainActivityOnlineWallpaperWiring(reqShell) }
        runGroup("CC7 SEC-011 SleepBlackoutMachine Pending TTL & Gen") { testCc7Sec011SleepBlackoutMachinePendingTtlAndGeneration() }
        runGroup("CC7 CONCURRENCY-008 SleepBlackoutMachine Wake Cancels Sleep") { testCc7Concurrency008SleepBlackoutMachineWakeCancelsDelayedHdmiSleep() }
        runGroup("CC7 BUG-018 Deferred Ambient Exit Stale Callback") { testCc7Bug018DeferredAmbientExitStaleCallback() }
        runGroup("CC7 BUG-020 submitGuarded Catches Throwable") { testCc7Bug020SubmitGuardedCatchesThrowable() }
        runGroup("CC7 SEC-013 Strict 6-ASCII-Digit WebRemote PIN") { testCc7Sec013StrictSixAsciiDigitPin(reqShell) }
        runGroup("CC7 SEC-014 City Search Forbidden Unicode & ZWSP") { testCc7Sec014CitySearchForbiddenUnicodeAndZwsp() }
        runGroup("CC7 CONCURRENCY-010 onNewIntent Spoof & Resumed Diff") { testCc7Concurrency010NewIntentSpoofAndResumedDiff(reqShell) }
        runGroup("CC7 CONCURRENCY-011 Partial App Load Gen & Cold-Boot") { testCc7Concurrency011PartialAppLoadGenAndColdBoot(reqShell) }
        runGroup("CC7 BUG-019 OnlineRecoveryGate Cold-Start & Overflow") { testCc7Bug019OnlineRecoveryColdStartAndBackoffOverflow(reqShell) }
        runGroup("CC7 CONCURRENCY-012 WebRemoteStatusSlot Atomicity") { testCc7Concurrency012WebRemoteStatusSlotAtomicity(reqShell) }
        runGroup("CC7 BUG-021 Weather Backoff/TTL & Disable Cleanup") { testCc7Bug021WeatherResumeBackoffTtlAndDisable(reqShell) }
        runGroup("CC7 CONCURRENCY-014 Notif Perm Result Detach") { testCc7Concurrency014NotifPermissionResultDetach(reqShell) }
        runGroup("CC7 CONCURRENCY-015 ColdBoot Exception/postMain Abort") { testCc7Concurrency015ColdBootExceptionAndPostMainAbort(reqShell) }
        runGroup("CC7 CONCURRENCY-016 Eject/Save/WOL Gates & netRunner") { testCc7Concurrency016EjectSaveWolGatesDedupAndNetRunner(reqShell) }
        runGroup("CC7 CONCURRENCY-017 Transient Stopped WebRemote Status") { testCc7Concurrency017TransientStoppedWebRemoteStatus(reqShell) }
        runGroup("CC7 BUG-022 Settings Probes & Submit Rollback") { testCc7Bug022SettingsDiagnosticsIsolationAndSubmitRollback(reqShell) }
        runGroup("CC7 SEC-012 Android 13+ POST_NOTIFICATIONS & Docs") { testCc7Sec012Android13WebRemoteNotifPermissionAndDocs(reqShell) }
        runGroup("CC7 LEGAL-002 Exact-Alarm UI & Listener") { testCc7Legal002ExactAlarmUiWiringAndListener(reqShell) }
        runGroup("CC7 BUG-023 Settings openSleepDialog Async Bridge") { testCc7Bug023SettingsOpenSleepDialogAsyncBridgeProbe(reqShell) }
        runGroup("CC7 BUG-024 Backup Slot, Notif & Paused Diag Guard") { testCc7Bug024BackupSyncWebRemoteSlotNotifAndPausedDiagGuard(reqShell) }
        runGroup("CC7 CONCURRENCY-013 Backup Fallback Atomic NO_OP") { testCc7Concurrency013BackupFallbackAtomicCanonicalNoOp(reqShell) }
        runGroup("CC7 UX-001 SAF Fallback, Name, Timeout & Log.w") { testCc7Ux001SafFallbackDisplayNameTimeoutLoggingAndDeadOptIn(reqShell) }
        runGroup("CC7 TEST-004 M13 15 Uncovered Paths") { testCc7Test004M13All15UncoveredPathsCoverage(reqShell) }
        runGroup("Stage2B BUG-021 Pause Clears Stale Blackout") { testStage2bBug021PauseClearsStaleBlackout(reqShell) }
        runGroup("Stage2B BUG-022 Attach Sleep Listeners Before features.onResume") { testStage2bBug022AttachSleepBeforeFeaturesResume(reqShell) }
        runGroup("Stage2B BUG-023 Settings Return SkipRefresh Probe & SAF Mark") { testStage2bBug023SettingsReturnSkipRefreshStillProbes(reqShell) }
        runGroup("Stage2B BUG-056 Virtual WOL Partial-Load Guard") { testStage2bBug056VirtualWolPartialLoad(reqShell) }
        runGroup("Stage2B CONCURRENCY-024 SAF CancellationSignal & Timeout Guard") { testStage2bConcurrency024SafTimeoutSignalAndPoolResilience(reqShell) }
        runGroup("Stage2B CONCURRENCY-027 SAF Separate Wait Pool & Destroy Guard") { testStage2bConcurrency027SafSeparateWaitPoolAndDestroyedGuard(reqShell) }
        runGroup("Stage2B CONCURRENCY-033 Notif Perm Defers ColdBoot & Pause Clears Banner") { testStage2bConcurrency033NotifPermDefersColdBootAndPauseClearsBanner(reqShell) }
        runGroup("Stage2B CONCURRENCY-036 Weather In-Flight Coalescing") { testStage2bConcurrency036WeatherInFlightCoalescing(reqShell) }
        runGroup("Stage2B CONCURRENCY-004 Wake During Active Fade") { testStage2bConcurrency004WakeAbortsActiveSleepFade(reqShell) }
        runGroup("Stage2B BUG-060 WebRemote hdmi_wake Exits Blackout") { testStage2bBug060HdmiWakeExitsAmbientBlackout(reqShell) }
        runGroup("Stage2B BUG-059 Media Keys Wake Sleep Blackout & Preserve Audio Blackout") { testStage2bBug059MediaKeysWakeSleepBlackoutPreserveAudioBlackoutAndReorder(reqShell) }
        runGroup("Stage2B CONCURRENCY-006 Backup Main-Thread Marshal") { testStage2bConcurrency006BackupMainThreadMarshal(reqShell) }
        runGroup("Stage2B CONCURRENCY-026 Graceful localIo.shutdown & STATE_CHANGED") { testStage2bConcurrency026GracefulShutdownAndBackupNotify(reqShell) }
        runGroup("Stage2B BUG-004 Backup Import & Rollback Stamp BootId") { testStage2bBug004BackupImportAndRollbackStampBootId(reqShell) }
        runGroup("Stage2B UX-QW-03 Backup Diff Preview, Rollback Summary & Corrupt Toast") { testStage2bUxQw03BackupDiffPreviewRollbackSummaryAndCorruptToast(reqShell) }
        runGroup("Stage2B UX-QW-04 Russian Backup Labels & Service Error Hints") { testStage2bUxQw04LocalizedWarningsSectionsAndServiceHints(reqShell) }
        runGroup("Stage2B UX-QW-05 Obsidian Glass Settings Layout, Chevrons & Footer") { testStage2bUxQw05SettingsObsidianGlassLayoutChevronsAndFooter(reqShell) }
        runGroup("Stage2B FEAT-QW-02 Presets, NightDim, Picker, DailyRefresh & AudioBlackout") { testStage2bFeatQw02PresetsNightDimWallpaperPickerRefreshDailyAndAudioBlackout(reqShell) }
        runGroup("Stage2B FEAT-QW-04 Auto-Night Solar Schedule From Weather") { testStage2bFeatQw04AutoNightSunScheduleFromWeather(reqShell) }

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
            var refDeferredExit = false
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
                                refDeferredExit = false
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
                            refBlk = false; refPending = false; refAmbient = false; refArmed = false; refDeferredExit = false
                            if (!got.handled || !got.dismissDialog || got.blackout || !got.keepScreenOn || !got.homePressed) {
                                walkOk = false; walkDetail = "step=$step normal newIntent mismatch"; break
                            }
                        }
                    }
                    3 -> { // onResume
                        val extra = rng.nextBoolean()
                        val got = sut.onResume(extra)
                        val auth = oracleAuthorize(extra)
                        val blk = refPending || auth
                        refArmed = false; refPending = false; refBlk = blk; refAmbient = blk; refDeferredExit = false
                        if (got.blackout != blk || got.keepScreenOn != !blk || got.enterAmbient != blk) {
                            walkOk = false; walkDetail = "step=$step onResume mismatch"; break
                        }
                    }
                    4 -> { // onSleepTimerBlackout
                        val got = sut.onSleepTimerBlackout()
                        refPending = false; refArmed = false; refBlk = true; refAmbient = true; refDeferredExit = false
                        if (!got.dismissDialog || !got.blackout || got.keepScreenOn || !got.enterAmbient) {
                            walkOk = false; walkDetail = "step=$step sleepTimerBlackout mismatch"; break
                        }
                    }
                    5 -> { // onRemoteAmbientNow
                        val res = rng.nextBoolean()
                        val got = sut.onRemoteAmbientNow(res)
                        if (res) {
                            refBlk = false; refPending = false; refAmbient = true; refArmed = false; refDeferredExit = false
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
                        val wasAmbient = refAmbient || refBlk
                        val got = sut.onUserActivity()
                        val deferExit = BlackoutDecision::class.java.declaredFields
                            .firstOrNull { it.name == "deferExitAmbient" }
                            ?.apply { isAccessible = true }?.getBoolean(got)
                        refBlk = false; refPending = false; refAmbient = false; refArmed = false
                        if (wasAmbient) refDeferredExit = true
                        if (!got.handled || got.blackout || !got.keepScreenOn || !got.resetAmbientTimer || got.exitAmbient || deferExit != wasAmbient) {
                            walkOk = false; walkDetail = "step=$step userActivity mismatch (exit=${got.exitAmbient} defer=$deferExit was=$wasAmbient)"; break
                        }
                    }
                    7 -> { // onAmbientModeReported
                        val act = rng.nextBoolean()
                        sut.onAmbientModeReported(act)
                        if (!act) {
                            refDeferredExit = false; refAmbient = false; refBlk = false
                        } else if (!refDeferredExit) {
                            refAmbient = true
                        }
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

        // When resumed=false, EVERY RemoteEvent MUST be strict all-false no-op
        var pausedAllNoOp = true
        for (ev in RemoteEvent.entries) {
            for (amb in listOf(false, true)) {
                val p = planRemoteEvent(ev, prev, prev.copy(features = prev.features.copy(weather = WeatherConfig())), resumed = false, inAmbientMode = amb)
                if (p != RemoteEventPlan()) pausedAllNoOp = false
            }
        }
        check("[ARCH-009] planRemoteEvent(resumed=false) is strict no-op for all typed RemoteEvent entries", pausedAllNoOp)

        // [ARCH-009] RemoteEvent typed contract: 6 entries, requiresStateReload, fromActionCode strict boundary
        checkEq("[ARCH-009] RemoteEvent has exactly 6 entries", 6, RemoteEvent.entries.size)
        checkEq("[ARCH-009] STATE_CHANGED requiresStateReload", true, RemoteEvent.STATE_CHANGED.requiresStateReload)
        checkEq("[ARCH-009] WALLPAPER_UPLOADED requiresStateReload", true, RemoteEvent.WALLPAPER_UPLOADED.requiresStateReload)
        checkEq("[ARCH-009] NEXT_WALLPAPER !requiresStateReload", false, RemoteEvent.NEXT_WALLPAPER.requiresStateReload)
        checkEq("[ARCH-009] PREV_WALLPAPER !requiresStateReload", false, RemoteEvent.PREV_WALLPAPER.requiresStateReload)
        checkEq("[ARCH-009] AMBIENT_NOW !requiresStateReload", false, RemoteEvent.AMBIENT_NOW.requiresStateReload)
        checkEq("[ARCH-009] AUDIO_BLACKOUT !requiresStateReload", false, RemoteEvent.AUDIO_BLACKOUT.requiresStateReload)
        for (ev in RemoteEvent.entries) {
            checkEq("[ARCH-009] fromActionCode round-trip ${ev.name}", ev, RemoteEvent.fromActionCode(ev.actionCode))
        }
        checkEq("[ARCH-009] removed media_play_pause rejected by RemoteEvent.fromActionCode", null, RemoteEvent.fromActionCode("media_play_pause"))
        checkEq("[ARCH-009] removed media_next rejected by RemoteEvent.fromActionCode", null, RemoteEvent.fromActionCode("media_next"))
        checkEq("[ARCH-009] unknown event rejected by RemoteEvent.fromActionCode", null, RemoteEvent.fromActionCode("bogus_event"))
        checkEq("[ARCH-009] blank event rejected by RemoteEvent.fromActionCode", null, RemoteEvent.fromActionCode(""))

        // Single-action events (strongly typed RemoteEvent)
        checkEq("next_wallpaper", RemoteEventPlan(nextWallpaper = true), planRemoteEvent(RemoteEvent.NEXT_WALLPAPER, prev, prev, true, false))
        checkEq("prev_wallpaper", RemoteEventPlan(prevWallpaper = true), planRemoteEvent(RemoteEvent.PREV_WALLPAPER, prev, prev, true, false))
        checkEq("ambient_now", RemoteEventPlan(ambientNow = true), planRemoteEvent(RemoteEvent.AMBIENT_NOW, prev, prev, true, false))
        checkEq("audio_blackout", RemoteEventPlan(audioBlackout = true), planRemoteEvent(RemoteEvent.AUDIO_BLACKOUT, prev, prev, true, false))
        checkEq("wallpaper_uploaded syncs state & widgets in single event", RemoteEventPlan(wallpaperUploaded = true, syncWallpaper = true, pushWidgets = true), planRemoteEvent(RemoteEvent.WALLPAPER_UPLOADED, prev, prev, true, false))

        // state_changed: night toggle only -> NO weather fetch, NO app reload, resyncAmbientClock iff inAmbientMode
        val nightNext = prev.copy(features = prev.features.copy(night = prev.features.night.copy(mode = NightMode.ON)))
        val pNightHome = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, nightNext, resumed = true, inAmbientMode = false)
        checkEq("night toggle (home): no weather hammer", false, pNightHome.forceWeatherRefresh)
        checkEq("night toggle (home): no app reload", false, pNightHome.needsFullAppReload)
        checkEq("night toggle (home): syncWallpaper", true, pNightHome.syncWallpaper)
        checkEq("night toggle (home): pushWidgets", true, pNightHome.pushWidgets)
        checkEq("night toggle (home): no ambient resync", false, pNightHome.resyncAmbientClock)
        val pNightAmb = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, nightNext, resumed = true, inAmbientMode = true)
        checkEq("night toggle (ambient): resyncAmbientClock=true", true, pNightAmb.resyncAmbientClock)

        // state_changed: clockStyle change while in ambient -> resyncAmbientClock=true, zero weather/app reload
        val styleNext = prev.copy(appearance = prev.appearance.copy(clockStyle = AmbientClockStyle.ANALOG))
        val pStyleAmb = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, styleNext, resumed = true, inAmbientMode = true)
        checkEq("clockStyle (ambient): resyncAmbientClock", true, pStyleAmb.resyncAmbientClock)
        checkEq("clockStyle (ambient): no weather fetch", false, pStyleAmb.forceWeatherRefresh)
        checkEq("clockStyle (ambient): no app reload", false, pStyleAmb.needsFullAppReload)
        checkEq("clockStyle (home): resyncAmbientClock=false", false, planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, styleNext, true, false).resyncAmbientClock)

        // state_changed: showClock change while in ambient -> resyncAmbientClock=true
        val showClockNext = prev.copy(appearance = prev.appearance.copy(showClock = false))
        checkEq("showClock (ambient): resyncAmbientClock", true, planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, showClockNext, true, true).resyncAmbientClock)

        // state_changed: weather change -> forceWeatherRefresh=true, no app reload
        val wNext = prev.copy(features = prev.features.copy(weather = WeatherConfig("Казань", 55.79, 49.10)))
        val pWeather = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, wNext, true, false)
        checkEq("weather change: forceWeatherRefresh=true", true, pWeather.forceWeatherRefresh)
        checkEq("weather change: no app reload", false, pWeather.needsFullAppReload)

        // state_changed: wol change + layout change -> full reload beats layout-only
        val wolAndLayout = prev.copy(
            layout = AppsLayoutState(pinnedPackages = listOf("b")),
            features = prev.features.copy(wol = WolTarget(mac = "11:22:33:44:55:66"))
        )
        val pWol = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, wolAndLayout, true, false)
        checkEq("wol+layout: full reload", true, pWol.needsFullAppReload)
        checkEq("wol+layout: layout-only false", false, pWol.needsLayoutReapplyOnly)

        // state_changed: layout change only -> layout-only true, full reload false
        val layoutOnly = prev.copy(layout = AppsLayoutState(hiddenPackages = setOf("z")))
        val pLay = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, layoutOnly, true, false)
        checkEq("layout only: full reload false", false, pLay.needsFullAppReload)
        checkEq("layout only: needsLayoutReapplyOnly true", true, pLay.needsLayoutReapplyOnly)

        // V-07: state_changed homeMode -> forceMode=true; ambientTimeoutMin -> resetAmbientTimer=true
        val modeNext = prev.copy(appearance = prev.appearance.copy(homeMode = HomeMode.GRID))
        val pMode = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, modeNext, true, false)
        checkEq("homeMode change sets forceMode=true (V-07)", true, pMode.forceMode)
        checkEq("homeMode change keeps resetAmbientTimer=false", false, pMode.resetAmbientTimer)
        val timeoutNext = prev.copy(appearance = prev.appearance.copy(ambientTimeoutMin = 15))
        val pTimeout = planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, timeoutNext, true, false)
        checkEq("ambientTimeoutMin change sets resetAmbientTimer=true (V-07)", true, pTimeout.resetAmbientTimer)
        checkEq("ambientTimeoutMin change keeps forceMode=false", false, pTimeout.forceMode)

        // [ARCH-009] Verified dead-code sweep: dead 0-caller ConnectivityRecoveryTracker.onOnlineDataLoaded removed
        checkEq(
            "[ARCH-009] dead ConnectivityRecoveryTracker.onOnlineDataLoaded removed",
            false,
            ConnectivityRecoveryTracker::class.java.declaredMethods.any { it.name == "onOnlineDataLoaded" }
        )

        // T1-1.4: SleepBlackoutMachine.onAudioBlackout keeps screen on & blackout active until user activity
        val sm = SleepBlackoutMachine(requireArmedGate = true)
        checkEq("onAudioBlackout(resumed=false) ignored", false, sm.onAudioBlackout(resumed = false).handled)
        val ab = sm.onAudioBlackout(resumed = true)
        checkEq("onAudioBlackout handled & blackout & keepScreenOn", true, ab.handled && ab.blackout && ab.keepScreenOn && ab.enterAmbient)
        checkEq("audioBlackout flag set", true, sm.audioBlackout && sm.ambientBlackout)
        sm.onUserActivity()
        checkEq("onUserActivity clears audioBlackout", false, sm.audioBlackout || sm.ambientBlackout)

        // V-43: SafeDialogSlot invokes onError callback on exception
        var caughtErr: Throwable? = null
        val errSlot = SafeDialogSlot<String>(dismissAction = {}, onError = { caughtErr = it })
        checkEq("SafeDialogSlot returns null on build throw", null, errSlot.show(canShow = { true }) { throw IllegalStateException("bad_token") })
        checkEq("SafeDialogSlot reports error to onError (V-43)", "bad_token", caughtErr?.message)

        // T1-1.6: stepPresetInt & stepNightWindow backward (-1) and forward (+1) wrap-around
        checkEq("stepPresetInt -1 wraps to last", WP_INTERVALS.last(), stepPresetInt(WP_INTERVALS, WP_INTERVALS.first(), -1))
        checkEq("stepPresetInt +1 wraps to first", WP_INTERVALS.first(), stepPresetInt(WP_INTERVALS, WP_INTERVALS.last(), +1))
        checkEq("stepNightWindow -1 wraps", NIGHT_WINDOWS.last(), stepNightWindow(NIGHT_WINDOWS.first().first, NIGHT_WINDOWS.first().second, -1))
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
            val errRef = AtomicReference<Throwable?>(null)
            val t1 = Thread {
                try {
                    rReady.countDown()
                    if (!rGo.await(2, TimeUnit.SECONDS)) throw AssertionError("round=$round rGo timeout")
                    newTokRef.set(rg.next())
                } catch (t: Throwable) { errRef.compareAndSet(null, t) } finally { rDone.countDown() }
            }.apply { isDaemon = true; start() }
            val t2 = Thread {
                try {
                    rReady.countDown()
                    if (!rGo.await(2, TimeUnit.SECONDS)) throw AssertionError("round=$round rGo timeout")
                    invResRef.set(rg.invalidateIfCurrent(oldTok))
                } catch (t: Throwable) { errRef.compareAndSet(null, t) } finally { rDone.countDown() }
            }.apply { isDaemon = true; start() }
            val readyOk = rReady.await(2, TimeUnit.SECONDS)
            rGo.countDown()
            val doneOk = rDone.await(2, TimeUnit.SECONDS)
            t1.join(1_000L); t2.join(1_000L)
            val newTok = newTokRef.get()
            // Regardless of scheduling order, newTok MUST ALWAYS remain current (never clobbered by oldTok!)
            if (!readyOk || !doneOk || errRef.get() != null || t1.isAlive || t2.isAlive || !rg.isCurrent(newTok)) {
                casRaceOk = false
                casDetail = "round=$round ready=$readyOk done=$doneOk err=${errRef.get()} oldTok=$oldTok newTok=$newTok invRes=${invResRef.get()} cur=${rg.current()}"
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
        val workers = (0 until threads).map { t ->
            Thread {
                try {
                    ready.countDown()
                    if (!go.await(5, TimeUnit.SECONDS)) {
                        dupDetected.compareAndSet(null, "worker#$t go timeout")
                        return@Thread
                    }
                    for (i in 0 until perThread) {
                        val tok = if ((i + t) % 5 == 0) stressGate.invalidate() else stressGate.next()
                        if (tok <= 0L || !seen.add(tok)) {
                            dupDetected.compareAndSet(null, "bad/duplicate token $tok")
                        }
                    }
                } catch (e: Throwable) {
                    dupDetected.compareAndSet(null, "worker#$t threw $e")
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        val readyOk = ready.await(5, TimeUnit.SECONDS)
        go.countDown()
        val doneOk = done.await(10, TimeUnit.SECONDS)
        workers.forEach { it.join(2_000L) }
        check("8-thread GenerationGate completed in time", readyOk && doneOk && workers.none { it.isAlive })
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
        checkEq("togglePin append + dedup", listOf("com.a.one", "com.b.two", "com.c.three"), togglePinnedPackage(listOf("com.a.one", "com.b.two", "com.a.one"), "com.c.three"))
        checkEq("togglePin remove existing", listOf("com.b.two"), togglePinnedPackage(listOf("com.a.one", "com.b.two", "com.a.one"), "com.a.one"))
        checkEq("togglePin blank ignored", listOf("com.a.one"), togglePinnedPackage(listOf("com.a.one", "com.a.one"), "  "))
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

    // =========================================================================
    // CC7 Lane 4.1B3 Regression Suites (BUG-056, SEC-021, BUG-014, BUG-055, CONCURRENCY-006)
    // =========================================================================

    private fun testBug056SleepWarningReArmsAmbientIdle() {
        // 1. Warning interrupts Ambient screensaver -> exits ambient & keeps Ambient idle timer armed (never permanently disabled on remote cancel!)
        val sm = SleepBlackoutMachine()
        sm.onRemoteAmbientNow(resumed = true)
        val dWarn = sm.onSleepWarningActive(true)
        checkEq("[BUG-056] warningActive(true) handled", true, dWarn.handled)
        checkEq("[BUG-056] warningActive(true) exits ambient", true, dWarn.exitAmbient)
        checkEq("[BUG-056] warningActive(true) sets keepScreenOn=true", true, dWarn.keepScreenOn)
        checkEq("[BUG-056] warningActive(true) re-arms ambient idle timer", true, dWarn.resetAmbientTimer)
        checkEq("[BUG-056] warningActive(true) does NOT permanently cancel ambient idle", false, dWarn.cancelAmbientIdle)
        checkEq("[BUG-056] shouldSuppressAmbientIdle protects active warning window", true, sm.shouldSuppressAmbientIdle(false, "", true))

        // 2. Remote cancel/snooze during warning (no TV D-pad event) -> onSleepWarningActive(false) re-arms ambient idle once
        val dClear = sm.onSleepWarningActive(false)
        checkEq("[BUG-056] warningActive(false) after warning handled", true, dClear.handled)
        checkEq("[BUG-056] warningActive(false) re-arms ambient idle timer", true, dClear.resetAmbientTimer)
        checkEq("[BUG-056] warningActive(false) keeps keepScreenOn=true", true, dClear.keepScreenOn)
        checkEq("[BUG-056] warningActive(false) does not set blackout", false, dClear.blackout)
        checkEq("[BUG-056] repeated warningActive(false) is no-op", false, sm.onSleepWarningActive(false).handled)
        checkEq("[BUG-056] ambient idle no longer suppressed after warning cleared", false, sm.shouldSuppressAmbientIdle(false, "", false))

        // 3. Warning while on active HOME (not in ambient) -> exit on warningActive(false) still re-arms ambient idle
        val smHome = SleepBlackoutMachine()
        checkEq("[BUG-056] warningActive(true) on active HOME does not trigger redundant exit", false, smHome.onSleepWarningActive(true).handled)
        val dHomeClear = smHome.onSleepWarningActive(false)
        checkEq("[BUG-056] warningActive(false) after active HOME warning re-arms idle", true, dHomeClear.handled && dHomeClear.resetAmbientTimer)

        // 4. Warning interrupting audioBlackout also re-arms ambient idle
        val smAudio = SleepBlackoutMachine()
        smAudio.onAudioBlackout(resumed = true)
        val dAudioWarn = smAudio.onSleepWarningActive(true)
        checkEq("[BUG-056] warning interrupts audioBlackout with resetAmbientTimer=true", true, dAudioWarn.handled && dAudioWarn.exitAmbient && dAudioWarn.resetAmbientTimer && !dAudioWarn.cancelAmbientIdle)
        checkEq("[BUG-056] audioBlackout cleared by warning", false, smAudio.audioBlackout || smAudio.ambientBlackout || smAudio.inAmbientMode)
    }

    private fun testSec021ArmedBlackoutDisarmAndAudioBlackoutSpoof() {
        // 1. Short-circuit onResume(true) when pendingSleepBlackout=true MUST still consume/disarm armedBlackout
        val m1 = SleepBlackoutMachine(requireArmedGate = true)
        m1.armInternalBlackout()
        m1.onCreateIntent(hasBlackoutExtra = true)
        checkEq("[SEC-021] pendingSleepBlackout set from create", true, m1.pendingSleepBlackout)
        m1.armInternalBlackout() // re-armed before onResume
        val r1 = m1.onResume(hasBlackoutExtra = true)
        checkEq("[SEC-021] onResume enters blackout", true, r1.blackout)
        m1.onUserActivity()
        val spoof1 = m1.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("[SEC-021] short-circuit onResume did NOT leak armedBlackout", false, spoof1.handled)
        checkEq("[SEC-021] spoof after short-circuit onResume never blackouts", false, m1.ambientBlackout)

        // 2. onResume(false) MUST disarm armedBlackout
        val m2 = SleepBlackoutMachine(requireArmedGate = true)
        m2.armInternalBlackout()
        m2.onResume(hasBlackoutExtra = false)
        val spoof2 = m2.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("[SEC-021] onResume(false) disarmed armedBlackout", false, spoof2.handled)

        // 3. onUserActivity() MUST disarm armedBlackout
        val m3 = SleepBlackoutMachine(requireArmedGate = true)
        m3.armInternalBlackout()
        m3.onUserActivity()
        val spoof3 = m3.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("[SEC-021] onUserActivity() disarmed armedBlackout", false, spoof3.handled)

        // 4. onRemoteAmbientNow(true) MUST disarm armedBlackout (resumed=false is no-op)
        val m4 = SleepBlackoutMachine(requireArmedGate = true)
        m4.armInternalBlackout()
        m4.onRemoteAmbientNow(resumed = true)
        val spoof4 = m4.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("[SEC-021] onRemoteAmbientNow(true) disarmed armedBlackout", false, spoof4.handled)

        // 5. onSleepWarningActive(true) MUST disarm armedBlackout both from ambient AND from active HOME
        val m5a = SleepBlackoutMachine(requireArmedGate = true)
        m5a.onRemoteAmbientNow(resumed = true)
        m5a.armInternalBlackout()
        m5a.onSleepWarningActive(true)
        checkEq("[SEC-021] onSleepWarningActive(true) from ambient disarmed armedBlackout", false, m5a.onNewIntent(hasBlackoutExtra = true, resumed = true).handled)

        val m5b = SleepBlackoutMachine(requireArmedGate = true)
        m5b.armInternalBlackout()
        m5b.onSleepWarningActive(true)
        checkEq("[SEC-021] onSleepWarningActive(true) on active HOME disarmed armedBlackout", false, m5b.onNewIntent(hasBlackoutExtra = true, resumed = true).handled)

        // 6. Spoofed EXTRA_SLEEP_BLACKOUT during audioBlackout MUST preserve keepScreenOn=true
        val m6 = SleepBlackoutMachine(requireArmedGate = true)
        val ab = m6.onAudioBlackout(resumed = true)
        checkEq("[SEC-021] audioBlackout keeps screen on", true, ab.blackout && ab.keepScreenOn && m6.audioBlackout)
        val spoofAudio = m6.onNewIntent(hasBlackoutExtra = true, resumed = true)
        checkEq("[SEC-021] spoofed intent during audioBlackout rejected", false, spoofAudio.handled)
        checkEq("[SEC-021] spoofed intent during audioBlackout preserves blackout=true", true, spoofAudio.blackout)
        checkEq("[SEC-021] spoofed intent during audioBlackout preserves keepScreenOn=true", true, spoofAudio.keepScreenOn)
    }

    private fun testBug014WolUnicodeAndMulticastConsistency() {
        val savedMac = "AA:BB:CC:DD:EE:FF"
        // 1. Forbidden Unicode controls (U+2028/U+2029/C1/BiDi) MUST NEVER map to Clear or Save
        val forbiddenControls = listOf("\u2028", "\u2029", "\u0085", "\u009F", "\u202A", "\u202E", "\u2066", "\u2069")
        for (ch in forbiddenControls) {
            checkEq("[BUG-014] classifyWolInput rejects bare U+${ch[0].code.toString(16)}", WolInputAction.Invalid, classifyWolInput(ch, savedMac))
            checkEq("[BUG-014] classifyWolInput rejects padded U+${ch[0].code.toString(16)}", WolInputAction.Invalid, classifyWolInput("  $ch  ", savedMac))
            checkEq("[BUG-014] classifyWolInput rejects MAC+U+${ch[0].code.toString(16)}", WolInputAction.Invalid, classifyWolInput("$savedMac$ch", savedMac))
        }
        // Non-ASCII whitespace (NBSP, ideographic space) must NOT silently Clear
        for (ws in listOf("\u00A0", "\u3000", "\u00A0$savedMac")) {
            checkEq("[BUG-014] classifyWolInput rejects non-ASCII space U+${ws[0].code.toString(16)}", WolInputAction.Invalid, classifyWolInput(ws, savedMac))
        }
        // 2. IEEE 802.3 multicast MACs rejected consistently across classifyWolInput, CustomShortcuts.normalizeMac, WolTarget.isConfigured
        for (mcast in listOf("01:00:5E:00:00:01", "33:33:00:00:00:01", "01-23-45-67-89-ab", "11:22:33:44:55:66", "FF:00:00:00:00:01", "03AABBCCDDEE")) {
            checkEq("[BUG-014] classifyWolInput rejects multicast $mcast", WolInputAction.Invalid, classifyWolInput(mcast, savedMac))
            checkEq("[BUG-014] CustomShortcuts.normalizeMac rejects multicast $mcast", null, com.will.ambienthome.model.CustomShortcuts.normalizeMac(mcast))
            checkEq("[BUG-014] WolTarget.isConfigured false for multicast $mcast", false, WolTarget(mac = mcast).isConfigured)
        }
        // 3. Valid unicast MAC & plain ASCII empty/spaces still work cleanly
        checkEq("[BUG-014] valid unicast MAC saved", WolInputAction.Save("02:00:00:00:00:01"), classifyWolInput("  02-00-00-00-00-01  ", savedMac))
        checkEq("[BUG-014] ASCII spaces still clear existing MAC", WolInputAction.Clear, classifyWolInput("   ", savedMac))
        checkEq("[BUG-014] empty with blank current is NoOp", WolInputAction.NoOp, classifyWolInput("", ""))
    }

    private fun testBug055BackupImportOrderedAndSafeOutcome() {
        // 1. executeBackupImportOrdered MUST distinguish undo-save failure (false to null) vs apply failure (true to null)!
        var applyRan = false
        val undoFailed = executeBackupImportOrdered(saveUndo = { false }, applyImport = { applyRan = true; "S1" })
        checkEq("[BUG-055] undo failure returns false to null", false to null, undoFailed)
        checkEq("[BUG-055] undo failure skips applyImport", false, applyRan)

        val applyFailed = executeBackupImportOrdered(saveUndo = { true }, applyImport = { null })
        checkEq("[BUG-055] apply failure after saved undo returns true to null (invalid-JSON toast reachable!)", true to null, applyFailed)

        val okTrace = ArrayList<String>()
        val okRes = executeBackupImportOrdered(saveUndo = { okTrace.add("undo"); true }, applyImport = { okTrace.add("apply"); "S1" })
        checkEq("[BUG-055] success returns true to S1", true to "S1", okRes)
        checkEq("[BUG-055] ordered trace undo before apply", listOf("undo", "apply"), okTrace)

        // 2. Sealed BackupImportOutcome + executeBackupImportSafe: decode & unchanged check strictly BEFORE saveUndo
        val policyCls = Class.forName("com.will.ambienthome.AppLifecyclePolicyKt")
        val safeM = policyCls.declaredMethods.firstOrNull { it.name == "executeBackupImportSafe" && it.parameterCount == 5 }?.apply { isAccessible = true }
        check("[BUG-055] AppLifecyclePolicy exposes executeBackupImportSafe(5 params)", safeM != null)
        if (safeM != null) {
            var undoCalls = 0; var applyCalls = 0
            val fut = safeM.invoke(null, { "S1" }, { _: Any -> false }, { undoCalls++; true }, { _: Any -> applyCalls++; "S1" }, { true })
            checkEq("[BUG-055] future schema returns UnsupportedFutureSchema", "UnsupportedFutureSchema", fut?.javaClass?.simpleName)
            checkEq("[BUG-055] future schema performs 0 undo/apply calls", 0 to 0, undoCalls to applyCalls)

            val bad = safeM.invoke(null, { null }, { _: Any -> false }, { undoCalls++; true }, { _: Any -> applyCalls++; "S1" }, { false })
            checkEq("[BUG-055] invalid decode returns InvalidBackup", "InvalidBackup", bad?.javaClass?.simpleName)
            checkEq("[BUG-055] invalid decode performs 0 undo/apply calls (preserves S0!)", 0 to 0, undoCalls to applyCalls)

            val noop = safeM.invoke(null, { "S0" }, { _: Any -> true }, { undoCalls++; true }, { _: Any -> applyCalls++; "S0" }, { false })
            checkEq("[BUG-055] unchanged state returns Unchanged", "Unchanged", noop?.javaClass?.simpleName)
            checkEq("[BUG-055] unchanged state performs 0 undo/apply calls (preserves S0!)", 0 to 0, undoCalls to applyCalls)

            val failUndo = safeM.invoke(null, { "S1" }, { _: Any -> false }, { undoCalls++; false }, { _: Any -> applyCalls++; "S1" }, { false })
            checkEq("[BUG-055] undo save error returns UndoSaveFailed", "UndoSaveFailed", failUndo?.javaClass?.simpleName)
            checkEq("[BUG-055] undo save error calls undo once and 0 apply", 1 to 0, undoCalls to applyCalls)

            val failApply = safeM.invoke(null, { "S1" }, { _: Any -> false }, { undoCalls++; true }, { _: Any -> applyCalls++; null }, { false })
            checkEq("[BUG-055] apply null returns InvalidBackup", "InvalidBackup", failApply?.javaClass?.simpleName)

            val order = ArrayList<String>()
            val applied = safeM.invoke(
                null,
                { order.add("decode"); "S1" },
                { _: Any -> order.add("unchanged"); false },
                { order.add("saveUndo"); true },
                { s: Any -> order.add("apply"); "${s}_done" },
                { false }
            )
            checkEq("[BUG-055] valid changed import returns Applied", "Applied", applied?.javaClass?.simpleName)
            val stateF = applied?.javaClass?.getDeclaredField("state")?.apply { isAccessible = true }
            checkEq("[BUG-055] Applied carries resulting state", "S1_done", stateF?.get(applied))
            checkEq("[BUG-055] strict order decode -> unchanged -> saveUndo -> apply", listOf("decode", "unchanged", "saveUndo", "apply"), order)
        }
    }

    private fun testConcurrency006ColdBootTokenizedTracker() {
        val cls = ColdBootLaunchTracker::class.java
        val beginM = cls.declaredMethods.firstOrNull { it.name == "beginCheck" && it.parameterCount == 0 }?.apply { isAccessible = true }
        val isCurM = cls.declaredMethods.firstOrNull { it.name == "isCurrent" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val abortTokM = cls.declaredMethods.firstOrNull { it.name == "onCheckAborted" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val notDueTokM = cls.declaredMethods.firstOrNull { it.name == "onCheckNotDue" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val startTokM = cls.declaredMethods.firstOrNull { it.name == "onCountdownStarted" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val canStartM = cls.declaredMethods.firstOrNull { it.name == "canStartCountdown" && it.parameterCount == 5 }?.apply { isAccessible = true }
        check("[CONCURRENCY-006] ColdBootLaunchTracker exposes tokenized beginCheck/isCurrent/onCheckAborted/onCheckNotDue/onCountdownStarted/canStartCountdown",
            beginM != null && isCurM != null && abortTokM != null && notDueTokM != null && startTokM != null && canStartM != null)
        if (beginM == null || isCurM == null || abortTokM == null || notDueTokM == null || startTokM == null || canStartM == null) return

        val bt = ColdBootLaunchTracker()
        val t1 = beginM.invoke(bt) as Long
        check("[CONCURRENCY-006] t1 > 0", t1 > 0L)
        checkEq("[CONCURRENCY-006] t1 current while in-flight", true, isCurM.invoke(bt, t1))
        checkEq("[CONCURRENCY-006] duplicate check blocked while t1 in-flight", false, bt.shouldCheck(true, "org.app", true, true))

        // Pause aborts t1 -> resume starts Check #2 (t2)
        bt.onCheckAborted()
        checkEq("[CONCURRENCY-006] t1 stale after pause abort", false, isCurM.invoke(bt, t1))
        checkEq("[CONCURRENCY-006] retry allowed after pause", true, bt.shouldCheck(true, "org.app", true, true))
        val t2 = beginM.invoke(bt) as Long
        check("[CONCURRENCY-006] t2 strictly monotonic > t1", t2 > t1)

        // Stale Check #1 returning onCheckAborted(t1) or onCheckNotDue(t1) MUST NOT clobber or settle Check #2!
        checkEq("[CONCURRENCY-006] stale onCheckAborted(t1) rejected", false, abortTokM.invoke(bt, t1))
        checkEq("[CONCURRENCY-006] t2 still current after stale onCheckAborted(t1)", true, isCurM.invoke(bt, t2))
        checkEq("[CONCURRENCY-006] t2 still in-flight (not clobbered)", false, bt.shouldCheck(true, "org.app", true, true))
        checkEq("[CONCURRENCY-006] stale onCheckNotDue(t1) rejected", false, notDueTokM.invoke(bt, t1))
        checkEq("[CONCURRENCY-006] t2 still current after stale onCheckNotDue(t1)", true, isCurM.invoke(bt, t2))
        checkEq("[CONCURRENCY-006] stale onCountdownStarted(t1) rejected", false, startTokM.invoke(bt, t1))

        // Abort t2 cleanly -> tracker NOT settled by stale t1, so Check #3 can run!
        checkEq("[CONCURRENCY-006] active onCheckAborted(t2) accepted", true, abortTokM.invoke(bt, t2))
        checkEq("[CONCURRENCY-006] tracker still unsettled after stale t1 + aborted t2", true, bt.shouldCheck(true, "org.app", true, true))

        // Live config re-validation in canStartCountdown
        val t3 = beginM.invoke(bt) as Long
        checkEq("[CONCURRENCY-006] canStartCountdown rejects stale t1", false, canStartM.invoke(bt, t1, true, "org.app", true, false))
        checkEq("[CONCURRENCY-006] canStartCountdown rejects live disabled", false, canStartM.invoke(bt, t3, false, "org.app", true, false))
        checkEq("[CONCURRENCY-006] canStartCountdown rejects live blank pkg", false, canStartM.invoke(bt, t3, true, "  ", true, false))
        checkEq("[CONCURRENCY-006] canStartCountdown rejects paused", false, canStartM.invoke(bt, t3, true, "org.app", false, false))
        checkEq("[CONCURRENCY-006] canStartCountdown rejects blackout", false, canStartM.invoke(bt, t3, true, "org.app", true, true))
        checkEq("[CONCURRENCY-006] canStartCountdown accepts valid live t3", true, canStartM.invoke(bt, t3, true, "org.app", true, false))
        checkEq("[CONCURRENCY-006] onCountdownStarted(t3) settles tracker", true, startTokM.invoke(bt, t3))
        checkEq("[CONCURRENCY-006] replay onCountdownStarted(t3) rejected", false, startTokM.invoke(bt, t3))
        checkEq("[CONCURRENCY-006] settled tracker blocks further checks", false, bt.shouldCheck(true, "org.app", true, true))

        // Active onCheckNotDue(tok) settles cleanly
        val bt2 = ColdBootLaunchTracker()
        val tn = beginM.invoke(bt2) as Long
        checkEq("[CONCURRENCY-006] active onCheckNotDue(tn) accepted", true, notDueTokM.invoke(bt2, tn))
        checkEq("[CONCURRENCY-006] settled after active onCheckNotDue", false, bt2.shouldCheck(true, "org.app", true, true))
    }

    // =========================================================================
    // CC7 Lane 4.1B3 R2: LanWebRemoteService Live Race Probes 1A, 1B, 1C
    // =========================================================================

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAllocSvc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        return unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private fun setSvcField(target: Any, name: String, value: Any?): Boolean {
        val f = target.javaClass.declaredFields.firstOrNull { it.name == name } ?: return false
        f.isAccessible = true; f.set(target, value); return true
    }

    private fun getSvcField(target: Any, name: String): Any? {
        val f = target.javaClass.declaredFields.firstOrNull { it.name == name } ?: return null
        f.isAccessible = true; return f.get(target)
    }

    private class SvcMemPrefs : SharedPreferences {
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

    private class SvcTestContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var sp: SharedPreferences = SvcMemPrefs()
        fun init(filesDir: File, prefs: SharedPreferences = SvcMemPrefs()): SvcTestContext { fDir = filesDir; sp = prefs; return this }
        override fun getFilesDir(): File = fDir!!
        override fun getExternalFilesDir(type: String?): File? = fDir
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getSystemService(name: String): Any? = null
    }

    private fun resetServiceCompanionStatus() {
        LanWebRemoteService.Companion::class.java.declaredMethods
            .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
            ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
    }

    private fun allocateFreePort(): Int = ServerSocket(0).use { it.reuseAddress = true; it.localPort }

    private fun testConcurrency020And021LanWebRemoteServiceRaces(onlyRapidRestart: Boolean? = null) {
        val tmpRoot = Files.createTempDirectory("cc7_svc_races_").toFile()
        try {
            val probeSvc = unsafeAllocSvc(LanWebRemoteService::class.java)
            val hasSeams = setSvcField(probeSvc, "foregroundStarter", { _: Int, _: Int -> true }) &&
                setSvcField(probeSvc, "mainPoster", { _: Runnable -> true }) &&
                setSvcField(probeSvc, "mainCallbacksCleaner", { Unit }) &&
                setSvcField(probeSvc, "serverFactory", null) &&
                setSvcField(probeSvc, "selfStopper", { _: Int -> Unit })
            check("[CONCURRENCY-020][CONCURRENCY-021] LanWebRemoteService exposes off-main lifecycle seams", hasSeams)
            if (!hasSeams) return

            // Probe 1A: onDestroy() while srv.start() ALREADY bound on ambient-web-io BEFORE postToMain runs -> ZERO leaked ServerSocket!
            if (onlyRapidRestart != true) {
                val svc1a = unsafeAllocSvc(LanWebRemoteService::class.java)
                val store1a = LauncherStore(SvcMemPrefs(), legacySp = null)
                store1a.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
                val ctx1a = unsafeAllocSvc(SvcTestContext::class.java).init(tmpRoot, SvcMemPrefs())
                val bk1a = LanWebRemoteBackend(ctx1a, store1a, unsafeAllocSvc(Handler::class.java), { true })
                val mainQueue = CopyOnWriteArrayList<Runnable>()
                val postQueued = CountDownLatch(1)
                val srvRef = AtomicReference<LanWebRemoteServer?>(null)
                val bkShutdownLatch = CountDownLatch(1)
                val srvRunningDuringBkShutdown = AtomicReference<Boolean?>(null)
                setSvcField(bk1a, "removeMainCallbacks", { _: Runnable ->
                    srvRunningDuringBkShutdown.compareAndSet(null, srvRef.get()?.isRunning() ?: false)
                    bkShutdownLatch.countDown()
                    Unit
                })
                setSvcField(svc1a, "store", store1a)
                setSvcField(svc1a, "backend", bk1a)
                setSvcField(svc1a, "foregroundStarter", { _: Int, _: Int -> true })
                setSvcField(svc1a, "mainPoster", { r: Runnable -> mainQueue.add(r); postQueued.countDown(); true })
                setSvcField(svc1a, "mainCallbacksCleaner", { mainQueue.clear(); Unit })
                setSvcField(svc1a, "selfStopper", { _: Int -> Unit })
                setSvcField(svc1a, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { srvRef.set(it) }
                })
                try {
                    svc1a.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-021][Probe 1A] start queued postToMain after off-main bind", postQueued.await(3, TimeUnit.SECONDS))
                    val srv1a = srvRef.get()
                    check("[CONCURRENCY-021][Probe 1A] server bound & running before onDestroy", srv1a != null && srv1a.isRunning())
                    val boundPort = srv1a?.boundPort() ?: 0
                    // Destroy BEFORE postToMain ever runs (clearMainHandlerCallbacks drops queued postToMain!)
                    try { svc1a.onDestroy() } catch (_: Throwable) {}
                    check("[CONCURRENCY-021][Probe 1A] backend.shutdown completed during teardown", bkShutdownLatch.await(3, TimeUnit.SECONDS))
                    val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (srv1a?.isRunning() == true && System.nanoTime() < stopDeadline) Thread.sleep(10L)
                    checkEq("[CONCURRENCY-021][Probe 1A] in-flight bound server stopped on destroy (0 ServerSocket leak)", false, srv1a?.isRunning() ?: true)
                    checkEq("[CONCURRENCY-021][Probe 1A] server stopped STRICTLY BEFORE backend.shutdown()", false, srvRunningDuringBkShutdown.get())
                    checkEq("[CONCURRENCY-021][Probe 1A] serverIo cleared after destroy", null, getSvcField(svc1a, "serverIo"))
                    if (boundPort > 0 && srv1a?.isRunning() == false) {
                        var rebound = false
                        val rebindDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                        while (!rebound && System.nanoTime() < rebindDeadline) {
                            rebound = try {
                                ServerSocket().use { s ->
                                    s.reuseAddress = true
                                    s.bind(java.net.InetSocketAddress(boundPort))
                                    true
                                }
                            } catch (_: Throwable) {
                                Thread.sleep(10L)
                                false
                            }
                        }
                        check("[CONCURRENCY-021][Probe 1A] bound TCP port $boundPort immediately released", rebound)
                    }
                } finally {
                    srvRef.get()?.stop()
                    (getSvcField(svc1a, "serverIo") as? ExecutorService)?.shutdownNow()
                    resetServiceCompanionStatus()
                }

                // Probe 1A-mid: onDestroy() WHILE srv.start() is blocked mid-bind -> srv.stop() immediately post-bind, never published!
                val svc1aMid = unsafeAllocSvc(LanWebRemoteService::class.java)
                val store1aMid = LauncherStore(SvcMemPrefs(), legacySp = null)
                store1aMid.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
                val ctx1aMid = unsafeAllocSvc(SvcTestContext::class.java).init(tmpRoot, SvcMemPrefs())
                val bk1aMid = LanWebRemoteBackend(ctx1aMid, store1aMid, unsafeAllocSvc(Handler::class.java), { true })
                val midEntered = CountDownLatch(1)
                val midRelease = CountDownLatch(1)
                val midBkDone = CountDownLatch(1)
                val midSrvRef = AtomicReference<LanWebRemoteServer?>(null)
                val midRunningAtBk = AtomicReference<Boolean?>(null)
                setSvcField(bk1aMid, "removeMainCallbacks", { _: Runnable ->
                    midRunningAtBk.compareAndSet(null, midSrvRef.get()?.isRunning() ?: false)
                    midBkDone.countDown()
                    Unit
                })
                setSvcField(svc1aMid, "store", store1aMid)
                setSvcField(svc1aMid, "backend", bk1aMid)
                setSvcField(svc1aMid, "foregroundStarter", { _: Int, _: Int -> true })
                setSvcField(svc1aMid, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(svc1aMid, "mainCallbacksCleaner", { Unit })
                setSvcField(svc1aMid, "selfStopper", { _: Int -> Unit })
                setSvcField(svc1aMid, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { srv ->
                        midSrvRef.set(srv)
                        setSvcField(srv, "serverSocketFactory", {
                            midEntered.countDown()
                            check("[CONCURRENCY-021][Probe 1A-mid] release latch reached", midRelease.await(3, TimeUnit.SECONDS))
                            ServerSocket()
                        })
                    }
                })
                try {
                    svc1aMid.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-021][Probe 1A-mid] start entered socket bind", midEntered.await(3, TimeUnit.SECONDS))
                    try { svc1aMid.onDestroy() } catch (_: Throwable) {}
                    midRelease.countDown()
                    check("[CONCURRENCY-021][Probe 1A-mid] teardown finished after mid-bind destroy", midBkDone.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-021][Probe 1A-mid] mid-bind server immediately stopped", false, midSrvRef.get()?.isRunning() ?: true)
                    checkEq("[CONCURRENCY-021][Probe 1A-mid] server stopped BEFORE backend.shutdown()", false, midRunningAtBk.get())
                    checkEq("[CONCURRENCY-021][Probe 1A-mid] server ref never published post-destroy", null, getSvcField(svc1aMid, "server"))
                } finally {
                    midRelease.countDown()
                    midSrvRef.get()?.stop()
                    (getSvcField(svc1aMid, "serverIo") as? ExecutorService)?.shutdownNow()
                    resetServiceCompanionStatus()
                }

                // Probe 1B: late queued postToMain executing AFTER onDestroy() MUST NOT re-create serverIo ExecutorService & MUST leave server stopped!
                val svc1b = unsafeAllocSvc(LanWebRemoteService::class.java)
                val store1b = LauncherStore(SvcMemPrefs(), legacySp = null)
                store1b.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
                val ctx1b = unsafeAllocSvc(SvcTestContext::class.java).init(tmpRoot, SvcMemPrefs())
                val bk1b = LanWebRemoteBackend(ctx1b, store1b, unsafeAllocSvc(Handler::class.java), { true })
                val latePosts = CopyOnWriteArrayList<Runnable>()
                val lateQueued = CountDownLatch(1)
                val srv1bRef = AtomicReference<LanWebRemoteServer?>(null)
                setSvcField(svc1b, "store", store1b)
                setSvcField(svc1b, "backend", bk1b)
                setSvcField(svc1b, "foregroundStarter", { _: Int, _: Int -> true })
                setSvcField(svc1b, "mainPoster", { r: Runnable -> latePosts.add(r); lateQueued.countDown(); true })
                setSvcField(svc1b, "mainCallbacksCleaner", { Unit }) // simulate callback already dequeued before removeCallbacksAndMessages
                setSvcField(svc1b, "selfStopper", { _: Int -> Unit })
                setSvcField(svc1b, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { srv1bRef.set(it) }
                })
                try {
                    svc1b.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-021][Probe 1B] postToMain captured before destroy", lateQueued.await(3, TimeUnit.SECONDS))
                    try { svc1b.onDestroy() } catch (_: Throwable) {}
                    checkEq("[CONCURRENCY-021][Probe 1B] serverIo is null right after onDestroy", null, getSvcField(svc1b, "serverIo"))
                    // Deliver stale postToMain AFTER onDestroy() + also test post-destroy onStartCommand
                    for (r in latePosts) r.run()
                    svc1b.onStartCommand(null, 0, 2)
                    checkEq("[CONCURRENCY-021][Probe 1B] post-destroy late postToMain MUST NOT re-create serverIo", null, getSvcField(svc1b, "serverIo"))
                    checkEq("[CONCURRENCY-021][Probe 1B] server stays null after late postToMain", null, getSvcField(svc1b, "server"))
                    val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (srv1bRef.get()?.isRunning() == true && System.nanoTime() < stopDeadline) Thread.sleep(10L)
                    checkEq("[CONCURRENCY-021][Probe 1B] server stopped cleanly (zero ServerSocket leak)", false, srv1bRef.get()?.isRunning() ?: true)
                } finally {
                    srv1bRef.get()?.stop()
                    (getSvcField(svc1b, "serverIo") as? ExecutorService)?.shutdownNow()
                    resetServiceCompanionStatus()
                }
            }

            // Probe 1C: Rapid double onStartCommand() on SAME fixed port (both post-bind/pre-postToMain AND mid-bind) -> ZERO EADDRINUSE, ZERO stopSelfWithForeground!
            if (onlyRapidRestart != false) {
                // 1C-1: Call #2 arrives AFTER srv1 bound fixed port on ambient-web-io, BEFORE postToMain #1 executes
                val targetPort1 = allocateFreePort()
                val svc1c1 = unsafeAllocSvc(LanWebRemoteService::class.java)
                val store1c1 = LauncherStore(SvcMemPrefs(), legacySp = null)
                store1c1.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = targetPort1, pin = "654321")) }
                val ctx1c1 = unsafeAllocSvc(SvcTestContext::class.java).init(tmpRoot, SvcMemPrefs())
                val bk1c1 = LanWebRemoteBackend(ctx1c1, store1c1, unsafeAllocSvc(Handler::class.java), { true })
                val q1c1 = CopyOnWriteArrayList<Runnable>()
                val post1Latch = CountDownLatch(1)
                val created1c1 = CopyOnWriteArrayList<LanWebRemoteServer>()
                val selfStops1c1 = CopyOnWriteArrayList<Int>()
                val execDone1c1 = AtomicInteger(0)
                setSvcField(svc1c1, "store", store1c1)
                setSvcField(svc1c1, "backend", bk1c1)
                setSvcField(svc1c1, "foregroundStarter", { _: Int, _: Int -> true })
                setSvcField(svc1c1, "mainPoster", { r: Runnable -> q1c1.add(r); post1Latch.countDown(); true })
                setSvcField(svc1c1, "mainCallbacksCleaner", { Unit })
                setSvcField(svc1c1, "selfStopper", { sid: Int -> selfStops1c1.add(sid); Unit })
                setSvcField(svc1c1, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { created1c1.add(it); execDone1c1.incrementAndGet() }
                })
                try {
                    svc1c1.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-020][Probe 1C-1] start #1 bound & queued postToMain", post1Latch.await(3, TimeUnit.SECONDS))
                    // Call #2 BEFORE postToMain #1 runs!
                    svc1c1.onStartCommand(null, 0, 2)
                    // Allow any second IO task (if scheduled) to complete on ambient-web-io, then drain main queue
                    val settle = CountDownLatch(1)
                    (getSvcField(svc1c1, "serverIo") as? ExecutorService)?.execute { settle.countDown() }
                    check("[CONCURRENCY-020][Probe 1C-1] ambient-web-io drained cleanly", settle.await(3, TimeUnit.SECONDS))
                    while (q1c1.isNotEmpty()) q1c1.removeAt(0).run()
                    checkEq("[CONCURRENCY-020][Probe 1C-1] zero spurious stopSelfWithForeground (no EADDRINUSE)", 0, selfStops1c1.size)
                    checkEq("[CONCURRENCY-020][Probe 1C-1] zero lastStartError", "", LanWebRemoteService.lastStartError)
                    checkEq("[CONCURRENCY-020][Probe 1C-1] service stays running", true, LanWebRemoteService.isServerRunning)
                    checkEq("[CONCURRENCY-020][Probe 1C-1] strictly 1 active running server on :$targetPort1", 1, created1c1.count { it.isRunning() })
                    check("[CONCURRENCY-020][Probe 1C-1] zero BindException errors across created servers",
                        created1c1.none { it.lastStartError.isNotEmpty() }, "errors=${created1c1.map { it.lastStartError }}")
                } finally {
                    try { svc1c1.onDestroy() } catch (_: Throwable) {}
                    created1c1.forEach { it.stop() }
                    (getSvcField(svc1c1, "serverIo") as? ExecutorService)?.shutdownNow()
                    resetServiceCompanionStatus()
                }

                // 1C-2: Call #2 arrives WHILE srv1.start() is blocked IN-FLIGHT on ambient-web-io -> srv1 stopped immediately, srv2 binds cleanly!
                val targetPort2 = allocateFreePort()
                val svc1c2 = unsafeAllocSvc(LanWebRemoteService::class.java)
                val store1c2 = LauncherStore(SvcMemPrefs(), legacySp = null)
                store1c2.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = targetPort2, pin = "654321")) }
                val ctx1c2 = unsafeAllocSvc(SvcTestContext::class.java).init(tmpRoot, SvcMemPrefs())
                val bk1c2 = LanWebRemoteBackend(ctx1c2, store1c2, unsafeAllocSvc(Handler::class.java), { true })
                val q1c2 = CopyOnWriteArrayList<Runnable>()
                val bind1Entered = CountDownLatch(1)
                val bind1Release = CountDownLatch(1)
                val post2Latch = CountDownLatch(1)
                val created1c2 = CopyOnWriteArrayList<LanWebRemoteServer>()
                val selfStops1c2 = CopyOnWriteArrayList<Int>()
                val factoryCalls = AtomicInteger(0)
                setSvcField(svc1c2, "store", store1c2)
                setSvcField(svc1c2, "backend", bk1c2)
                setSvcField(svc1c2, "foregroundStarter", { _: Int, _: Int -> true })
                setSvcField(svc1c2, "mainPoster", { r: Runnable -> q1c2.add(r); post2Latch.countDown(); true })
                setSvcField(svc1c2, "mainCallbacksCleaner", { Unit })
                setSvcField(svc1c2, "selfStopper", { sid: Int -> selfStops1c2.add(sid); Unit })
                setSvcField(svc1c2, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    val idx = factoryCalls.incrementAndGet()
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { srv ->
                        created1c2.add(srv)
                        if (idx == 1) {
                            setSvcField(srv, "serverSocketFactory", {
                                bind1Entered.countDown()
                                check("[CONCURRENCY-020][Probe 1C-2] bind1 release latch reached", bind1Release.await(3, TimeUnit.SECONDS))
                                ServerSocket()
                            })
                        }
                    }
                })
                try {
                    svc1c2.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-020][Probe 1C-2] start #1 entered bind", bind1Entered.await(3, TimeUnit.SECONDS))
                    // Call #2 WHILE start #1 is still in-flight!
                    svc1c2.onStartCommand(null, 0, 2)
                    bind1Release.countDown()
                    check("[CONCURRENCY-020][Probe 1C-2] start #2 queued postToMain", post2Latch.await(3, TimeUnit.SECONDS))
                    val settle2 = CountDownLatch(1)
                    (getSvcField(svc1c2, "serverIo") as? ExecutorService)?.execute { settle2.countDown() }
                    check("[CONCURRENCY-020][Probe 1C-2] ambient-web-io drained cleanly", settle2.await(3, TimeUnit.SECONDS))
                    while (q1c2.isNotEmpty()) q1c2.removeAt(0).run()
                    checkEq("[CONCURRENCY-020][Probe 1C-2] zero spurious stopSelfWithForeground", 0, selfStops1c2.size)
                    checkEq("[CONCURRENCY-020][Probe 1C-2] zero lastStartError", "", LanWebRemoteService.lastStartError)
                    checkEq("[CONCURRENCY-020][Probe 1C-2] service stays running on :$targetPort2", true, LanWebRemoteService.isServerRunning)
                    checkEq("[CONCURRENCY-020][Probe 1C-2] superseded srv1 stopped", false, created1c2.firstOrNull()?.isRunning() ?: true)
                    checkEq("[CONCURRENCY-020][Probe 1C-2] strictly 1 running server on :$targetPort2", 1, created1c2.count { it.isRunning() })
                    check("[CONCURRENCY-020][Probe 1C-2] zero BindException errors", created1c2.none { it.lastStartError.isNotEmpty() }, "errors=${created1c2.map { it.lastStartError }}")
                } finally {
                    bind1Release.countDown()
                    try { svc1c2.onDestroy() } catch (_: Throwable) {}
                    created1c2.forEach { it.stop() }
                    (getSvcField(svc1c2, "serverIo") as? ExecutorService)?.shutdownNow()
                    resetServiceCompanionStatus()
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // =========================================================================
    // CC7 Lane 4.2E: App Shell & Settings Regression Suites (19 IDs)
    // =========================================================================

    private fun loadAppShellClass(fqcn: String, requireAppShell: Boolean, tag: String): Class<*>? {
        val cls = try { Class.forName(fqcn) } catch (_: ClassNotFoundException) { null }
        if (requireAppShell) check("[$tag] compiled class $fqcn present on classpath", cls != null)
        return cls
    }

    private fun launcherRootDir42e(): File {
        val explicitLauncher = System.getProperty("ambient.launcher.root")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val repoRoot = System.getProperty("ambient.repo.root")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val cwd = File(".").canonicalFile
        val cands = buildList {
            if (explicitLauncher != null) add(explicitLauncher)
            if (repoRoot != null) { add(File(repoRoot, "launcher")); add(repoRoot) }
            add(cwd); add(File(cwd, "launcher")); add(cwd.parentFile ?: cwd); add(File(cwd.parentFile ?: cwd, "launcher"))
        }
        return cands.first { File(it, "src/com/will/ambienthome/MainActivity.kt").isFile }
    }

    private fun readLauncherSrc42e(relPath: String): String =
        File(launcherRootDir42e(), relPath).readText(Charsets.UTF_8)

    private fun findMethod42e(cls: Class<*>, namePrefix: String, paramCount: Int): java.lang.reflect.Method? =
        cls.declaredMethods.firstOrNull {
            !it.isSynthetic && !it.isBridge &&
                (it.name == namePrefix || (it.name.startsWith("${namePrefix}$") && !it.name.contains("\$lambda\$") && !it.name.endsWith("\$default"))) &&
                it.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun buildFeatureCallbacksProxy(
        coordCls: Class<*>,
        stateRef: AtomicReference<LauncherState>,
        statusRef: AtomicReference<SystemStatus> = AtomicReference(SystemStatus(wifiConnected = true, ip = "192.168.50.50", ssid = "Home5G")),
        nightRef: AtomicBoolean = AtomicBoolean(false),
        blackoutRef: AtomicBoolean = AtomicBoolean(false),
        onlineNeededCount: AtomicInteger = AtomicInteger(0),
        eventsLog: CopyOnWriteArrayList<Pair<String, String>> = CopyOnWriteArrayList(),
        mutatedLog: CopyOnWriteArrayList<LauncherState> = CopyOnWriteArrayList(),
        dialogShowCount: AtomicInteger = AtomicInteger(0),
        onShowDialog: ((Function1<Function0<Unit>, Dialog>) -> Dialog?)? = null
    ): Any {
        val cbIface = Class.forName("${coordCls.name}\$Callbacks")
        return Proxy.newProxyInstance(coordCls.classLoader, arrayOf(cbIface)) { _, method, args ->
            when (method.name) {
                "currentState" -> stateRef.get()
                "currentStatus" -> statusRef.get()
                "isNightNow" -> nightRef.get()
                "isBlackoutActive" -> blackoutRef.get()
                "currentDailyWallpaperFile" -> null
                "onOnlineDataNeeded" -> { onlineNeededCount.incrementAndGet(); Unit }
                "onStateMutated" -> {
                    val next = args[0] as LauncherState
                    stateRef.set(next); mutatedLog.add(next); Unit
                }
                "showDialog" -> {
                    dialogShowCount.incrementAndGet()
                    @Suppress("UNCHECKED_CAST")
                    val fn = args[0] as Function1<Function0<Unit>, Dialog>
                    onShowDialog?.invoke(fn) ?: fn.invoke {}
                }
                "onEvent" -> {
                    val evName = (args[0] as Enum<*>).name
                    val arg = if (args.size > 1 && args[1] is String) args[1] as String else ""
                    eventsLog.add(evName to arg); Unit
                }
                "toString" -> "FakeFeatureCallbacks"
                "hashCode" -> 0
                "equals" -> false
                else -> Unit
            }
        }
    }

    private fun instantiateFeatureCoordinator(
        coordCls: Class<*>,
        store: LauncherStore,
        ioRunner: (() -> Unit) -> Boolean,
        netRunner: (() -> Unit) -> Boolean,
        callbacksProxy: Any
    ): Any {
        val ctor = coordCls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
        return ctor.newInstance(
            unsafeAllocSvc(Activity::class.java),
            store,
            unsafeAllocSvc(Handler::class.java),
            ioRunner,
            netRunner,
            callbacksProxy
        )
    }

    private fun buildSettingsHostProxy(
        extraCls: Class<*>,
        stateRef: AtomicReference<LauncherState>,
        resumedRef: AtomicBoolean = AtomicBoolean(true),
        dialogGate: GenerationGate = GenerationGate(),
        ipRef: AtomicReference<String> = AtomicReference("192.168.50.50"),
        ssidRef: AtomicReference<String> = AtomicReference("Home5G"),
        stateChangedLog: CopyOnWriteArrayList<LauncherState> = CopyOnWriteArrayList(),
        backupImportedLog: CopyOnWriteArrayList<LauncherState> = CopyOnWriteArrayList(),
        bootLabelLog: CopyOnWriteArrayList<Pair<String, String>> = CopyOnWriteArrayList(),
        dialogShowCount: AtomicInteger = AtomicInteger(0),
        bridgeAvailRef: AtomicBoolean = AtomicBoolean(true)
    ): Any {
        val hostIface = Class.forName("${extraCls.name}\$Host")
        return Proxy.newProxyInstance(extraCls.classLoader, arrayOf(hostIface)) { _, method, args ->
            when (method.name) {
                "currentState" -> stateRef.get()
                "currentIp" -> ipRef.get()
                "currentSsid" -> ssidRef.get()
                "isBridgeAvailable" -> bridgeAvailRef.get()
                "isNotifListenerGranted" -> true
                "bootAppLabel" -> ""
                "hasPreImportUndo" -> true
                "isResumedNow" -> resumedRef.get()
                "onStateChanged" -> {
                    val next = args[0] as LauncherState
                    stateRef.set(next); stateChangedLog.add(next); Unit
                }
                "showManagedDialog" -> {
                    dialogShowCount.incrementAndGet()
                    @Suppress("UNCHECKED_CAST")
                    val fn = args[0] as Function1<Function0<Unit>, Dialog>
                    fn.invoke {}
                }
                "nextDialogGen" -> dialogGate.next()
                "invalidateDialogGen" -> { dialogGate.invalidate(); Unit }
                "isDialogGenCurrent" -> dialogGate.isCurrent((args[0] as Number).toLong())
                "markExternalSettingsOpened" -> Unit
                "onBootLabelResolved" -> { bootLabelLog.add((args[0] as String) to (args[1] as String)); Unit }
                "onBackupImported" -> {
                    val next = args[0] as LauncherState
                    stateRef.set(next); backupImportedLog.add(next); Unit
                }
                "toString" -> "FakeSettingsHost"
                "hashCode" -> 0
                "equals" -> false
                else -> null
            }
        }
    }

    private fun instantiateSettingsExtraHelper(
        extraCls: Class<*>,
        store: LauncherStore,
        ioRunner: (() -> Unit) -> Unit,
        netRunner: (() -> Unit) -> Unit,
        hostProxy: Any
    ): Any {
        val ctor = extraCls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
        return ctor.newInstance(
            unsafeAllocSvc(Activity::class.java),
            store,
            unsafeAllocSvc(Handler::class.java),
            ioRunner,
            netRunner,
            hostProxy
        )
    }

    private fun test42eBug021OnlineRecoveryGate(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        val onResumeBody = mainSrc.substringAfter("override fun onResume()", "").substringBefore("override fun onPause()", "")
        check("[BUG-021] MainActivity.onResume() does NOT call markOnlineRecoveryIfMissing() synchronously", !onResumeBody.contains("markOnlineRecoveryIfMissing("))
        check("[BUG-021] MainActivity wires OnlineRecoveryGate + hasValidatedInternet", mainSrc.contains("OnlineRecoveryGate") && mainSrc.contains("hasValidatedInternet("))

        val gateCls = loadAppShellClass("com.will.ambienthome.OnlineRecoveryGate", requireAppShell, "BUG-021")
        val obsKtCls = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "BUG-021")
        if (gateCls == null || obsKtCls == null) return

        val evalValM = findMethod42e(obsKtCls, "evaluateValidatedInternet", 2)
        check("[BUG-021] evaluateValidatedInternet(hasInternet, isValidated) exists", evalValM != null)
        if (evalValM != null) {
            checkEq("[BUG-021] internet+validated -> true", true, evalValM.invoke(null, true, true))
            checkEq("[BUG-021] internet without validated -> false", false, evalValM.invoke(null, true, false))
            checkEq("[BUG-021] validated without internet -> false", false, evalValM.invoke(null, false, true))
            checkEq("[BUG-021] neither -> false", false, evalValM.invoke(null, false, false))
        }

        val ctor = gateCls.declaredConstructors.firstOrNull { it.parameterCount == 1 }?.apply { isAccessible = true }
        val onReadM = findMethod42e(gateCls, "onStatusRead", 5)
        val markMissingM = findMethod42e(gateCls, "markDataMissingIfOffline", 2)
        check("[BUG-021] OnlineRecoveryGate exposes constructor + onStatusRead + markDataMissingIfOffline", ctor != null && onReadM != null && markMissingM != null)
        if (ctor == null || onReadM == null || markMissingM == null) return

        // 1. Online cold start: initial missing snapshots (async still running) MUST NOT trigger forced fetch 400ms later!
        val g1 = ctor.newInstance(900_000L)
        val tr1 = ConnectivityRecoveryTracker()
        markMissingM.invoke(g1, true, tr1)
        checkEq("[BUG-021] online cold start first statusRead returns false (0 duplicate force fetches)", false, onReadM.invoke(g1, true, true, true, 1_000L, tr1))
        checkEq("[BUG-021] online cold start second statusRead returns false", false, onReadM.invoke(g1, true, true, true, 2_000L, tr1))

        // 2. WAN delay on ONLINE_DAILY: Wi-Fi connected (lanOnline=true) but NOT validated yet -> later validates -> recovers ONCE!
        val g2 = ctor.newInstance(900_000L)
        val tr2 = ConnectivityRecoveryTracker()
        checkEq("[BUG-021] unvalidated Wi-Fi returns false (waits for WAN)", false, onReadM.invoke(g2, true, false, true, 1_000L, tr2))
        checkEq("[BUG-021] still unvalidated returns false", false, onReadM.invoke(g2, true, false, true, 5_000L, tr2))
        checkEq("[BUG-021] unvalidated -> validated edge recovers ONLINE_DAILY + weather ONCE", true, onReadM.invoke(g2, true, true, true, 10_000L, tr2))
        checkEq("[BUG-021] post-recovery steady validated poll returns false", false, onReadM.invoke(g2, true, true, false, 15_000L, tr2))

        // 3. Offline cold start -> online validated -> recovers ONCE
        val g3 = ctor.newInstance(900_000L)
        val tr3 = ConnectivityRecoveryTracker()
        checkEq("[BUG-021] offline cold start returns false", false, onReadM.invoke(g3, false, false, true, 1_000L, tr3))
        markMissingM.invoke(g3, true, tr3)
        checkEq("[BUG-021] offline -> validated-online recovers ONCE", true, onReadM.invoke(g3, true, true, true, 6_000L, tr3))
        checkEq("[BUG-021] steady online after recovery returns false", false, onReadM.invoke(g3, true, true, true, 7_000L, tr3))
    }

    private fun test42ePerf006RssiStormAndBackoff(requireAppShell: Boolean) {
        val gateCls = loadAppShellClass("com.will.ambienthome.OnlineRecoveryGate", requireAppShell, "PERF-006")
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        check("[PERF-006] MainActivity routes onOnlineDataNeeded through recoveryGate.markFetchFailed", mainSrc.contains("markFetchFailed("))
        if (gateCls == null) return

        val ctor = gateCls.declaredConstructors.firstOrNull { it.parameterCount == 1 }?.apply { isAccessible = true }
        val markFailM = findMethod42e(gateCls, "markFetchFailed", 2)
        val onReadM = findMethod42e(gateCls, "onStatusRead", 5)
        check("[PERF-006] OnlineRecoveryGate exposes markFetchFailed & onStatusRead", ctor != null && markFailM != null && onReadM != null)
        if (ctor == null || markFailM == null || onReadM == null) return

        val backoffMs = 15L * 60L * 1000L
        val gate = ctor.newInstance(backoffMs)
        val tr = ConnectivityRecoveryTracker()
        // Establish steady validated-online state
        checkEq("[PERF-006] cold online start does not fire", false, onReadM.invoke(gate, true, true, true, 1_000L, tr))
        // Simulate server failure -> arms pendingRetry with failure timestamp t=2000
        markFailM.invoke(gate, 2_000L, tr)
        // Simulate 50 Wi-Fi RSSI capability ticks over the next 14m 55s -> ZERO forced retries!
        var stormHits = 0
        for (i in 1..50) {
            val t = 2_000L + i * 17_000L
            if (onReadM.invoke(gate, true, true, true, t, tr) == true) stormHits++
        }
        checkEq("[PERF-006] 50 steady-state RSSI ticks within 15m backoff trigger 0 forced fetches", 0, stormHits)

        // Simulate 30 RSSI ticks while on Wi-Fi WITHOUT WAN (internetValidated=false) -> ZERO forced retries!
        var noWanHits = 0
        for (i in 1..30) {
            val t = 900_000L + i * 5_000L
            if (onReadM.invoke(gate, true, false, true, t, tr) == true) noWanHits++
        }
        checkEq("[PERF-006] 30 RSSI ticks on Wi-Fi without WAN trigger 0 forced fetches", 0, noWanHits)

        // When WAN genuinely becomes validated -> exactly 1 recovery fires!
        checkEq("[PERF-006] genuine unvalidated->validated recovery fires once", true, onReadM.invoke(gate, true, true, true, 1_200_000L, tr))
        checkEq("[PERF-006] next RSSI tick after recovery does not fire", false, onReadM.invoke(gate, true, true, true, 1_205_000L, tr))

        // Steady-state failure backoff expiry after >= 15m allows exactly 1 retry when data is missing
        markFailM.invoke(gate, 2_000_000L, tr)
        checkEq("[PERF-006] 1ms before 15m backoff expires still blocked", false, onReadM.invoke(gate, true, true, true, 2_000_000L + backoffMs - 1L, tr))
        checkEq("[PERF-006] after 15m backoff expires 1 bounded retry allowed", true, onReadM.invoke(gate, true, true, true, 2_000_000L + backoffMs, tr))
        checkEq("[PERF-006] subsequent RSSI tick blocked again", false, onReadM.invoke(gate, true, true, true, 2_000_000L + backoffMs + 1_000L, tr))
    }

    private fun test42eBug022OnNewIntentPreservesState(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        val newIntentBody = mainSrc.substringAfter("override fun onNewIntent(", "").substringBefore("override fun onResume()", "")
        check("[BUG-022] MainActivity.onNewIntent does NOT unconditionally overwrite state = store.readState()", !newIntentBody.contains("state = store.readState()"))

        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-022")
        val obsKtCls = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "BUG-022")
        if (mainCls == null || obsKtCls == null) return

        val resolveM = findMethod42e(obsKtCls, "resolveNewIntentState", 3)
        val applyM = findMethod42e(mainCls, "applyNewIntentState", 1)
        check("[BUG-022] resolveNewIntentState & MainActivity.applyNewIntentState exist", resolveM != null && applyM != null)
        if (resolveM == null || applyM == null) return

        val dockMsk = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.DOCK),
            features = FeatureState(weather = WeatherConfig("Москва", 55.75, 37.62))
        )
        val gridKzn = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.GRID),
            features = FeatureState(weather = WeatherConfig("Казань", 55.79, 49.10))
        )

        // Real MainActivity instance while PAUSED (resumed=false): HOME return MUST preserve pre-resume state!
        val act = unsafeAllocSvc(mainCls)
        setSvcField(act, "state", dockMsk)
        setSvcField(act, "resumed", false)
        val returnedMode = applyM.invoke(act, gridKzn) as HomeMode
        val preservedState = getSvcField(act, "state") as LauncherState
        checkEq("[BUG-022] paused onNewIntent returns fresh GRID mode for onHomePressed", HomeMode.GRID, returnedMode)
        checkEq("[BUG-022] paused onNewIntent preserves prevState (DOCK/Москва) for onResume diff!", dockMsk, preservedState)
        checkEq("[BUG-022] subsequent onResume computes forceMode=true", true, shouldForceHomeModeOnResume(false, preservedState, gridKzn, null))
        checkEq("[BUG-022] subsequent onResume computes forceWeather=true", true, preservedState.features.weather != gridKzn.features.weather)

        // While RESUMED (resumed=true): onNewIntent updates state cleanly to fresh store state
        setSvcField(act, "resumed", true)
        val modeWhileResumed = applyM.invoke(act, gridKzn) as HomeMode
        checkEq("[BUG-022] resumed onNewIntent updates state to GRID/Казань", gridKzn, getSvcField(act, "state"))
        checkEq("[BUG-022] resumed onNewIntent returns GRID", HomeMode.GRID, modeWhileResumed)
    }

    private fun test42eBug023TimeBroadcastObservers(requireAppShell: Boolean) {
        val obsSrc = readLauncherSrc42e("src/com/will/ambienthome/MainSystemObservers.kt")
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        check("[BUG-023] MainSystemObservers registers TIME_CHANGED, TIMEZONE_CHANGED & DATE_CHANGED",
            obsSrc.contains("ACTION_TIME_CHANGED") && obsSrc.contains("ACTION_TIMEZONE_CHANGED") && obsSrc.contains("ACTION_DATE_CHANGED"))
        check("[BUG-023] MainActivity passes onTimeChanged callback syncing clock, night & minute tick",
            mainSrc.contains("onTimeChanged") && mainSrc.contains("syncClockAndNightSchedule"))

        val obsCls = loadAppShellClass("com.will.ambienthome.MainSystemObservers", requireAppShell, "BUG-023")
        val obsKtCls = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "BUG-023")
        if (obsCls == null || obsKtCls == null) return

        val consumeM = findMethod42e(obsKtCls, "shouldConsumeTimeBroadcast", 1)
        check("[BUG-023] shouldConsumeTimeBroadcast(action) exists", consumeM != null)
        if (consumeM != null) {
            checkEq("[BUG-023] consumes TIME_SET", true, consumeM.invoke(null, "android.intent.action.TIME_SET"))
            checkEq("[BUG-023] consumes TIMEZONE_CHANGED", true, consumeM.invoke(null, "android.intent.action.TIMEZONE_CHANGED"))
            checkEq("[BUG-023] consumes DATE_CHANGED", true, consumeM.invoke(null, "android.intent.action.DATE_CHANGED"))
            checkEq("[BUG-023] rejects TIME_TICK", false, consumeM.invoke(null, "android.intent.action.TIME_TICK"))
            checkEq("[BUG-023] rejects null action", false, consumeM.invoke(null, null))
            checkEq("[BUG-023] rejects unrelated broadcast", false, consumeM.invoke(null, "android.intent.action.BATTERY_CHANGED"))
        }

        val ctor5 = obsCls.declaredConstructors.firstOrNull { it.parameterCount == 5 }?.apply { isAccessible = true }
        check("[BUG-023] MainSystemObservers exposes 5-arg constructor with onTimeChanged", ctor5 != null)
        if (ctor5 == null) return

        val timeHits = AtomicInteger(0)
        val regActions = AtomicReference<List<String>>(emptyList())
        val dispatchRef = AtomicReference<((String?) -> Unit)?>(null)
        val unregCount = AtomicInteger(0)
        val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))
        val obs = ctor5.newInstance(ctx, unsafeAllocSvc(Handler::class.java), {}, {}, { timeHits.incrementAndGet(); Unit })
        val hasRegistrar = setSvcField(obs, "timeReceiverRegistrar", { actions: List<String>, dispatcher: (String?) -> Unit ->
            regActions.set(actions); dispatchRef.set(dispatcher)
            val unreg: () -> Unit = { unregCount.incrementAndGet(); Unit }
            unreg
        })
        check("[BUG-023] MainSystemObservers exposes timeReceiverRegistrar seam", hasRegistrar)
        if (!hasRegistrar) return

        val startM = findMethod42e(obsCls, "start", 0)!!
        val stopM = findMethod42e(obsCls, "stop", 0)!!
        startM.invoke(obs)
        checkEq("[BUG-023] registered all 3 time actions", setOf("android.intent.action.TIME_SET", "android.intent.action.TIMEZONE_CHANGED", "android.intent.action.DATE_CHANGED"), regActions.get().toSet())
        val disp = dispatchRef.get()
        check("[BUG-023] dispatcher installed on start()", disp != null)
        disp?.invoke("android.intent.action.TIME_SET")
        disp?.invoke("android.intent.action.TIMEZONE_CHANGED")
        disp?.invoke("android.intent.action.DATE_CHANGED")
        disp?.invoke("android.intent.action.BATTERY_CHANGED")
        checkEq("[BUG-023] all 3 valid time/tz/date broadcasts invoke onTimeChanged (unrelated ignored)", 3, timeHits.get())
        stopM.invoke(obs)
        checkEq("[BUG-023] stop() unregisters time receiver", 1, unregCount.get())
        disp?.invoke("android.intent.action.TIME_SET")
        checkEq("[BUG-023] stale broadcast after stop() ignored (0 background work)", 3, timeHits.get())
    }

    private fun test42eBug024WeatherStaleCacheRecovery(requireAppShell: Boolean) {
        val featSrc = readLauncherSrc42e("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        check("[BUG-024] MainFeatureCoordinator calls WeatherClient.fetchForecastDetailed", featSrc.contains("fetchForecastDetailed("))

        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "BUG-024") ?: return
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
        val stateRef = AtomicReference(LauncherState(features = FeatureState(weather = cfg)))
        val onlineNeeded = AtomicInteger(0)
        val events = CopyOnWriteArrayList<Pair<String, String>>()
        val cb = buildFeatureCallbacksProxy(coordCls, stateRef, onlineNeededCount = onlineNeeded, eventsLog = events)
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, cb)

        val postedDelays = CopyOnWriteArrayList<Long>()
        val nowRef = AtomicReference(100_000L)
        val staleSnap = WeatherSnapshot("Москва", 10, 8, 5, WeatherIcon.CLOUDY, "Пасмурно", emptyList(), emptyList(), fetchedAtMs = 1_000L)
        val freshSnap = WeatherSnapshot("Москва", 14, 13, 3, WeatherIcon.CLEAR, "Ясно", emptyList(), emptyList(), fetchedAtMs = 2_000L)
        val nextResult = AtomicReference(WeatherClient.ForecastFetchResult(staleSnap, isFresh = false, fromCache = true, failureReason = WeatherClient.ForecastFailureReason.NETWORK))

        val seamsOk = setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true }) &&
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, d: Long -> postedDelays.add(d); true }) &&
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit }) &&
            setSvcField(coord, "elapsedClockMs", { nowRef.get() }) &&
            setSvcField(coord, "weatherFetcher", { _: WeatherConfig, _: Boolean -> nextResult.get() }) &&
            setSvcField(coord, "activityAliveCheck", { true }) &&
            setSvcField(coord, "resumed", true)
        check("[BUG-024] MainFeatureCoordinator exposes weatherFetcher & timer seams", seamsOk)
        if (!seamsOk) return

        val refreshM = findMethod42e(coordCls, "refreshWeatherIfDue", 1)!!
        // 1. Stale cache fallback on NETWORK failure
        refreshM.invoke(coord, true)
        checkEq("[BUG-024] stale UI snapshot preserved on failure", staleSnap, getSvcField(coord, "weatherSnapshot"))
        checkEq("[BUG-024] lastWeatherFetchedElapsedMs NOT reset on stale failure", 0L, getSvcField(coord, "lastWeatherFetchedElapsedMs"))
        checkEq("[BUG-024] host.onOnlineDataNeeded() invoked on stale failure", 1, onlineNeeded.get())
        val retryDelay = postedDelays.lastOrNull() ?: -1L
        check("[BUG-024] failure schedules 15m backoff retry (not 45m TTL), got=$retryDelay",
            retryDelay in WeatherClient.FAILURE_BACKOFF_MS..(WeatherClient.FAILURE_BACKOFF_MS + 5_000L))

        // 2. Genuine fresh network success
        postedDelays.clear()
        nowRef.set(500_000L)
        nextResult.set(WeatherClient.ForecastFetchResult(freshSnap, isFresh = true, fromCache = false, failureReason = WeatherClient.ForecastFailureReason.NONE))
        refreshM.invoke(coord, true)
        checkEq("[BUG-024] fresh snapshot applied", freshSnap, getSvcField(coord, "weatherSnapshot"))
        checkEq("[BUG-024] lastWeatherFetchedElapsedMs updated to 500000 on fresh success", 500_000L, getSvcField(coord, "lastWeatherFetchedElapsedMs"))
        checkEq("[BUG-024] host.onOnlineDataNeeded() NOT incremented on fresh success", 1, onlineNeeded.get())
        val ttlDelay = postedDelays.lastOrNull() ?: -1L
        check("[BUG-024] fresh success schedules 45m TTL refresh, got=$ttlDelay",
            ttlDelay in WeatherClient.REFRESH_TTL_MS..(WeatherClient.REFRESH_TTL_MS + 5_000L))
    }

    private fun test42eConcurrency006ColdBootCoordinator(requireAppShell: Boolean) {
        val featSrc = readLauncherSrc42e("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        check("[CONCURRENCY-006] MainFeatureCoordinator uses tokenized bootTracker.beginCheck/canStartCountdown",
            featSrc.contains("bootTracker.beginCheck()") && featSrc.contains("bootTracker.canStartCountdown("))

        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-006") ?: return
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val initState = store.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.app.one", lastHandledBootId = "old-boot")) }
        val stateRef = AtomicReference(initState)
        val ioQueue = CopyOnWriteArrayList<() -> Unit>()
        val mainQueue = CopyOnWriteArrayList<Runnable>()
        val cb = buildFeatureCallbacksProxy(coordCls, stateRef)
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> ioQueue.add(r); true }, { r -> ioQueue.add(r); true }, cb)

        val bootIdRef = AtomicReference("boot-new-1")
        val seamsOk = setSvcField(coord, "mainPoster", { r: Runnable -> mainQueue.add(r); true }) &&
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true }) &&
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit }) &&
            setSvcField(coord, "bootIdReader", { bootIdRef.get() }) &&
            setSvcField(coord, "uptimeClockMs", { 10_000L }) &&
            setSvcField(coord, "activityAliveCheck", { true }) &&
            setSvcField(coord, "resumed", true)
        check("[CONCURRENCY-006] MainFeatureCoordinator exposes bootIdReader & poster seams", seamsOk)
        if (!seamsOk) return

        val checkM = findMethod42e(coordCls, "checkColdBootAutoLaunch", 2)!!
        val pauseM = findMethod42e(coordCls, "onPause", 0)!!

        // Race A: Check #1 starts -> pause -> resume -> Check #2 starts -> stale Check #1 callback arrives (notDue/aborted) MUST NOT clobber Check #2!
        checkM.invoke(coord, true, { p: String -> "Label:$p" })
        checkEq("[CONCURRENCY-006] Check #1 queued on IO", 1, ioQueue.size)
        pauseM.invoke(coord)
        setSvcField(coord, "resumed", true)
        checkM.invoke(coord, true, { p: String -> "Label:$p" })
        checkEq("[CONCURRENCY-006] Check #2 queued on IO after pause->resume", 2, ioQueue.size)

        // Run stale Check #1 with not-due bootId first -> must NOT settle tracker or clobber Check #2!
        bootIdRef.set("old-boot")
        ioQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()

        // Now run Check #2 with new bootId -> MUST start countdown!
        bootIdRef.set("boot-new-1")
        ioQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-006] Check #2 survived stale Check #1 and set bootPendingPkg", "org.app.one", getSvcField(coord, "bootPendingPkg"))
        checkEq("[CONCURRENCY-006] store recorded lastHandledBootId", "boot-new-1", store.readState().features.bootAutoLaunch.lastHandledBootId)

        // Race B: Live config disabled via Web Remote while check is in IO -> MUST NOT mutate store or launch!
        val storeB = LauncherStore(SvcMemPrefs(), legacySp = null)
        val initB = storeB.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.stale", lastHandledBootId = "old-boot")) }
        val stateB = AtomicReference(initB)
        val ioB = CopyOnWriteArrayList<() -> Unit>()
        val mainB = CopyOnWriteArrayList<Runnable>()
        val coordB = instantiateFeatureCoordinator(coordCls, storeB, { r -> ioB.add(r); true }, { r -> ioB.add(r); true }, buildFeatureCallbacksProxy(coordCls, stateB))
        setSvcField(coordB, "mainPoster", { r: Runnable -> mainB.add(r); true })
        setSvcField(coordB, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coordB, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coordB, "bootIdReader", { "boot-new-2" })
        setSvcField(coordB, "uptimeClockMs", { 10_000L })
        setSvcField(coordB, "activityAliveCheck", { true })
        setSvcField(coordB, "resumed", true)
        checkM.invoke(coordB, true, { p: String -> "Label:$p" })
        ioB.removeAt(0).invoke()
        // Disable in live state before main callback executes!
        val disabledB = storeB.updateFeatures { f -> f.copy(bootAutoLaunch = f.bootAutoLaunch.copy(enabled = false)) }
        stateB.set(disabledB)
        while (mainB.isNotEmpty()) mainB.removeAt(0).run()
        checkEq("[CONCURRENCY-006] live-disabled config blocked countdown", "", getSvcField(coordB, "bootPendingPkg"))
        checkEq("[CONCURRENCY-006] live-disabled config did NOT stamp lastHandledBootId", "old-boot", storeB.readState().features.bootAutoLaunch.lastHandledBootId)

        // Race C: Store concurrently stamped bootId before host.currentState() refreshed -> atomic STORE_LOCK guard blocks countdown!
        val storeC = LauncherStore(SvcMemPrefs(), legacySp = null)
        val initC = storeC.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.dup", lastHandledBootId = "old-boot")) }
        val stateC = AtomicReference(initC)
        val ioC = CopyOnWriteArrayList<() -> Unit>()
        val mainC = CopyOnWriteArrayList<Runnable>()
        val coordC = instantiateFeatureCoordinator(coordCls, storeC, { r -> ioC.add(r); true }, { r -> ioC.add(r); true }, buildFeatureCallbacksProxy(coordCls, stateC))
        setSvcField(coordC, "mainPoster", { r: Runnable -> mainC.add(r); true })
        setSvcField(coordC, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coordC, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coordC, "bootIdReader", { "boot-new-3" })
        setSvcField(coordC, "uptimeClockMs", { 10_000L })
        setSvcField(coordC, "activityAliveCheck", { true })
        setSvcField(coordC, "resumed", true)
        checkM.invoke(coordC, true, { p: String -> "Label:$p" })
        ioC.removeAt(0).invoke()
        storeC.updateFeatures { f -> f.copy(bootAutoLaunch = f.bootAutoLaunch.copy(lastHandledBootId = "boot-new-3")) }
        while (mainC.isNotEmpty()) mainC.removeAt(0).run()
        checkEq("[CONCURRENCY-006] atomic STORE_LOCK guard blocks countdown when store already handled bootId", "", getSvcField(coordC, "bootPendingPkg"))
    }

    private fun test42ePerf003OffMainDialogProbes(requireAppShell: Boolean) {
        val featSrc = readLauncherSrc42e("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        check("[PERF-003] MainFeatureCoordinator uses dialogProbeGen for off-main dialog probes", featSrc.contains("dialogProbeGen"))

        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "PERF-003") ?: return
        val bgExec = newDaemonSingleExecutor("test-perf003-io")
        try {
            val mainThread = Thread.currentThread()
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            val stateRef = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = ""))))
            val dialogShown = AtomicInteger(0)
            val cb = buildFeatureCallbacksProxy(coordCls, stateRef, dialogShowCount = dialogShown)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> submitGuarded(bgExec, true, {}) { r() } }, { r -> submitGuarded(bgExec, true, {}) { r() } }, cb)

            val usbThread = AtomicReference<Thread?>(null)
            val bridgeThread = AtomicReference<Thread?>(null)
            val pinThread = AtomicReference<Thread?>(null)
            val qcLatch = CountDownLatch(1)
            val sleepLatch = CountDownLatch(1)
            val webLatch = CountDownLatch(1)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))

            val seamsOk = setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true }) &&
                setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit }) &&
                setSvcField(coord, "activityAliveCheck", { true }) &&
                setSvcField(coord, "appContextProvider", { ctx }) &&
                setSvcField(coord, "usbVolumesReader", { _: Context -> usbThread.set(Thread.currentThread()); emptyList<UsbVolumeInfo>() }) &&
                setSvcField(coord, "bridgeAvailabilityReader", { _: Context -> bridgeThread.set(Thread.currentThread()); true }) &&
                setSvcField(coord, "pinEnsurer", { pinThread.set(Thread.currentThread()); "123456" }) &&
                setSvcField(coord, "quickControlsDialogBuilder", { _: Any, _: () -> Unit -> qcLatch.countDown(); unsafeAllocSvc(Dialog::class.java) }) &&
                setSvcField(coord, "sleepPickerDialogBuilder", { _: Boolean, _: () -> Unit -> sleepLatch.countDown(); unsafeAllocSvc(Dialog::class.java) }) &&
                setSvcField(coord, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, _: () -> Unit -> webLatch.countDown(); unsafeAllocSvc(Dialog::class.java) }) &&
                setSvcField(coord, "resumed", true)
            check("[PERF-003] MainFeatureCoordinator exposes off-main dialog probe seams", seamsOk)
            if (!seamsOk) return

            findMethod42e(coordCls, "openQuickControls", 0)!!.invoke(coord)
            check("[PERF-003] openQuickControls completed via ioRunner", qcLatch.await(3, TimeUnit.SECONDS))
            check("[PERF-003] USB volume probe ran OFF main thread", usbThread.get() != null && usbThread.get() !== mainThread)
            check("[PERF-003] PIN generation in QuickControls ran OFF main thread", pinThread.get() != null && pinThread.get() !== mainThread)

            findMethod42e(coordCls, "openSleepPicker", 0)!!.invoke(coord)
            check("[PERF-003] openSleepPicker completed via ioRunner", sleepLatch.await(3, TimeUnit.SECONDS))
            check("[PERF-003] RootBridgeClient.isAvailable ran OFF main thread", bridgeThread.get() != null && bridgeThread.get() !== mainThread)

            // Reset PIN to blank and verify openWebRemoteDialog generates PIN off main thread
            stateRef.set(stateRef.get().copy(features = stateRef.get().features.copy(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = ""))))
            pinThread.set(null)
            findMethod42e(coordCls, "openWebRemoteDialog", 0)!!.invoke(coord)
            check("[PERF-003] openWebRemoteDialog completed via ioRunner", webLatch.await(3, TimeUnit.SECONDS))
            check("[PERF-003] PIN generation in openWebRemoteDialog ran OFF main thread", pinThread.get() != null && pinThread.get() !== mainThread)
        } finally {
            LanWebRemoteService.setStatusListener(null)
            bgExec.shutdownNow()
        }
    }

    private fun test42eConcurrency020CoordinatorOffMainStress(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-020") ?: return
        val bgExec = newDaemonSingleExecutor("test-conc020-io")
        try {
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            val stateRef = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "112233"))))
            val qcShown = AtomicInteger(0)
            val sleepShown = AtomicInteger(0)
            val sleepDone = CountDownLatch(1)
            val blockUsbEntered = CountDownLatch(1)
            val blockUsbRelease = CountDownLatch(1)
            val usbReleased = AtomicBoolean(false)
            val cb = buildFeatureCallbacksProxy(coordCls, stateRef)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> submitGuarded(bgExec, true, {}) { r() } }, { r -> submitGuarded(bgExec, true, {}) { r() } }, cb)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))

            val seamsOk = setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true }) &&
                setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit }) &&
                setSvcField(coord, "activityAliveCheck", { true }) &&
                setSvcField(coord, "appContextProvider", { ctx }) &&
                setSvcField(coord, "usbVolumesReader", { _: Context ->
                    blockUsbEntered.countDown()
                    usbReleased.set(blockUsbRelease.await(3, TimeUnit.SECONDS))
                    emptyList<UsbVolumeInfo>()
                }) &&
                setSvcField(coord, "bridgeAvailabilityReader", { _: Context -> true }) &&
                setSvcField(coord, "quickControlsDialogBuilder", { _: Any, _: () -> Unit -> qcShown.incrementAndGet(); unsafeAllocSvc(Dialog::class.java) }) &&
                setSvcField(coord, "sleepPickerDialogBuilder", { _: Boolean, _: () -> Unit -> sleepShown.incrementAndGet(); sleepDone.countDown(); unsafeAllocSvc(Dialog::class.java) }) &&
                setSvcField(coord, "resumed", true)
            check("[CONCURRENCY-020] MainFeatureCoordinator exposes off-main dialog seams", seamsOk)
            if (!seamsOk) return

            val t0 = System.nanoTime()
            findMethod42e(coordCls, "openQuickControls", 0)!!.invoke(coord)
            val uiMs = (System.nanoTime() - t0) / 1_000_000L
            check("[CONCURRENCY-020] Main thread returns in <50ms while USB probe blocks (${uiMs}ms)", uiMs < 50L)
            check("[CONCURRENCY-020] USB probe active on IO thread", blockUsbEntered.await(2, TimeUnit.SECONDS))
            // Supersede QuickControls with SleepPicker BEFORE USB probe finishes!
            findMethod42e(coordCls, "openSleepPicker", 0)!!.invoke(coord)
            blockUsbRelease.countDown()
            check("[CONCURRENCY-020] SleepPicker probe finished", sleepDone.await(3, TimeUnit.SECONDS))
            check("[CONCURRENCY-020] USB probe released cleanly", usbReleased.get())
            checkEq("[CONCURRENCY-020] superseded QuickControls ghost dialog suppressed (0 shown)", 0, qcShown.get())
            checkEq("[CONCURRENCY-020] winning SleepPicker dialog shown once", 1, sleepShown.get())
        } finally {
            bgExec.shutdownNow()
        }
    }

    private fun test42eUx005WebRemoteDialogAndCleanup(requireAppShell: Boolean) {
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[UX-005] SettingsActivity.onDestroy calls extraHelper.onDestroy()", setSrc.contains("extraHelper.onDestroy()"))
        check("[UX-005] SettingsActivity.onResume calls extraHelper.onResume()", setSrc.contains("extraHelper.onResume()"))
        check("[UX-005] SettingsExtraHelper refreshes open dialog via updateWebRemoteInfo", extraSrc.contains("updateWebRemoteInfo"))

        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "UX-005")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "UX-005")
        if (coordCls == null || extraCls == null) return

        try {
            // 1. MainFeatureCoordinator async BindException refreshes open dialog in place with st.error
            val store1 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val st1 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val coord = instantiateFeatureCoordinator(coordCls, store1, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
            val fakeDlg1 = unsafeAllocSvc(Dialog::class.java)
            val rebindErr1 = AtomicReference<String?>(null)
            val toasts1 = CopyOnWriteArrayList<String>()
            val cOk = setSvcField(coord, "activeWebRemoteDialog", fakeDlg1) &&
                setSvcField(coord, "awaitingWebRemoteStatus", true) &&
                setSvcField(coord, "resumed", true) &&
                setSvcField(coord, "activityAliveCheck", { true }) &&
                setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts1.add(m); Unit }) &&
                setSvcField(coord, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                    if (d === fakeDlg1) { rebindErr1.set(err); true } else false
                })
            check("[UX-005] MainFeatureCoordinator exposes activeWebRemoteDialog & webRemoteDialogUpdater", cOk)
            if (cOk) {
                findMethod42e(coordCls, "onWebRemoteStatus", 1)!!.invoke(coord, LanWebRemoteService.ServerStatus(false, 8765, "Порт :8765 занят"))
                checkEq("[UX-005] MainFeatureCoordinator refreshes open dialog with bind error", "Порт :8765 занят", rebindErr1.get())
                check("[UX-005] FeatureDialogs hides QR when startError non-empty",
                    FeatureDialogs.buildWebRemoteQrPayload(true, "http://192.168.50.50:8765", "Порт :8765 занят", "654321") == null)
                check("[UX-005] error toast emitted", toasts1.any { it.contains("8765") })
            }

            // 2. SettingsExtraHelper: API 33 permission prompt preserves status listener across onPause -> onResume AND owner-checked onDestroy()!
            val store2 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val st2 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val resumed2 = AtomicBoolean(true)
            val host2 = buildSettingsHostProxy(extraCls, st2, resumedRef = resumed2)
            val extra = instantiateSettingsExtraHelper(extraCls, store2, { r -> r() }, { r -> r() }, host2)
            val fakeDlg2 = unsafeAllocSvc(Dialog::class.java)
            val rebindErr2 = AtomicReference<String?>(null)
            val toasts2 = CopyOnWriteArrayList<String>()
            val bindCalls2 = AtomicInteger(0)
            val eOk = setSvcField(extra, "activeWebRemoteDialog", fakeDlg2) &&
                setSvcField(extra, "activityAliveCheck", { true }) &&
                setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true }) &&
                setSvcField(extra, "toastEmitter", { m: String -> toasts2.add(m); Unit }) &&
                setSvcField(extra, "rowsBinder", { bindCalls2.incrementAndGet(); Unit }) &&
                setSvcField(extra, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                    if (d === fakeDlg2) { rebindErr2.set(err); true } else false
                })
            val attachM = findMethod42e(extraCls, "attachWebRemoteStatusListenerForToggle", 0)
            val onResumeM = findMethod42e(extraCls, "onResume", 0)
            val onDestroyM = findMethod42e(extraCls, "onDestroy", 0)
            check("[UX-005] SettingsExtraHelper exposes attach/onResume/onDestroy & dialog updater", eOk && attachM != null && onResumeM != null && onDestroyM != null)
            if (eOk && attachM != null && onResumeM != null && onDestroyM != null) {
                setSvcField(extra, "awaitingNotifPermission", true)
                attachM.invoke(extra)
                // Permission prompt pauses SettingsActivity
                resumed2.set(false)
                findMethod42e(extraCls, "onPause", 0)!!.invoke(extra)
                // Async BindException arrives WHILE permission prompt is showing!
                LanWebRemoteService.reportServerStatus(false, 8765, "Порт :8765 занят")
                checkEq("[UX-005] dialog updated immediately even during API33 permission pause", "Порт :8765 занят", rebindErr2.get())
                // Permission prompt closes -> onResume() delivers toast + bindRows!
                resumed2.set(true)
                onResumeM.invoke(extra)
                check("[UX-005] pending bind error toast delivered on resume after API33 prompt", toasts2.any { it.contains("8765") })
                check("[UX-005] bindRows invoked after resume delivery", bindCalls2.get() >= 1)

                // Owner-checked onDestroy(): another owner's listener MUST NOT be wiped when SettingsExtraHelper already detached its own!
                val otherReceived = AtomicInteger(0)
                LanWebRemoteService.setStatusListener { otherReceived.incrementAndGet() }
                onDestroyM.invoke(extra)
                LanWebRemoteService.reportServerStatus(true, 8765, "")
                checkEq("[UX-005] SettingsExtraHelper.onDestroy() preserves other owner's listener", 1, otherReceived.get())
            }

            // 3. Stale async D1.onDismiss MUST NOT clobber D2 in MainFeatureCoordinator OR SettingsExtraHelper, AND cold-start in-flight bind refreshes open dialog!
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val store3 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val st3 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val coord3 = instantiateFeatureCoordinator(coordCls, store3, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st3))
            val dlgC1 = unsafeAllocSvc(Dialog::class.java)
            val dlgC2 = unsafeAllocSvc(Dialog::class.java)
            val dismissCallbacksC = CopyOnWriteArrayList<() -> Unit>()
            val rebindErrC = AtomicReference<String?>(null)
            val openSeqC = AtomicInteger(0)
            setSvcField(coord3, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord3, "resumed", true)
            setSvcField(coord3, "activityAliveCheck", { true })
            setSvcField(coord3, "toastEmitter", { _: String, _: Boolean -> Unit })
            setSvcField(coord3, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, onDis: () -> Unit ->
                dismissCallbacksC.add(onDis)
                if (openSeqC.incrementAndGet() == 1) dlgC1 else dlgC2
            })
            setSvcField(coord3, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                if (d === dlgC2) { rebindErrC.set(err); true } else false
            })
            val openWebCoordM = findMethod42e(coordCls, "openWebRemoteDialog", 0)!!
            openWebCoordM.invoke(coord3) // opens D1 + attaches in-flight bind listener
            openWebCoordM.invoke(coord3) // replaces D1 with D2 (e.g. toggle / PIN rotate)
            dismissCallbacksC[0].invoke() // delayed async D1.onDismiss fires AFTER D2 is active!
            checkEq("[UX-005] MainFeatureCoordinator stale D1.onDismiss preserves D2", dlgC2, getSvcField(coord3, "activeWebRemoteDialog"))
            LanWebRemoteService.reportServerStatus(false, 8765, "Порт :8765 занят (cold-boot)")
            checkEq("[UX-005] MainFeatureCoordinator in-flight BindException refreshes D2 after stale D1.onDismiss", "Порт :8765 занят (cold-boot)", rebindErrC.get())
            dismissCallbacksC[1].invoke()
            checkEq("[UX-005] MainFeatureCoordinator D2.onDismiss clears activeWebRemoteDialog", null, getSvcField(coord3, "activeWebRemoteDialog"))

            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val store4 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val st4 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val resumed4 = AtomicBoolean(true)
            val extra4 = instantiateSettingsExtraHelper(extraCls, store4, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st4, resumedRef = resumed4))
            val dlgE1 = unsafeAllocSvc(Dialog::class.java)
            val dlgE2 = unsafeAllocSvc(Dialog::class.java)
            val dismissCallbacksE = CopyOnWriteArrayList<() -> Unit>()
            val rebindErrE = AtomicReference<String?>(null)
            val openSeqE = AtomicInteger(0)
            setSvcField(extra4, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra4, "activityAliveCheck", { true })
            setSvcField(extra4, "toastEmitter", { _: String -> Unit })
            setSvcField(extra4, "rowsBinder", { Unit })
            setSvcField(extra4, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, onDis: () -> Unit ->
                dismissCallbacksE.add(onDis)
                if (openSeqE.incrementAndGet() == 1) dlgE1 else dlgE2
            })
            setSvcField(extra4, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                if (d === dlgE2) { rebindErrE.set(err); true } else false
            })
            val openWebExtraM = findMethod42e(extraCls, "openWebRemoteDialog", 0)!!
            openWebExtraM.invoke(extra4) // opens D1 + attaches in-flight bind listener
            openWebExtraM.invoke(extra4) // replaces D1 with D2
            dismissCallbacksE[0].invoke() // stale async D1.onDismiss fires!
            checkEq("[UX-005] SettingsExtraHelper stale D1.onDismiss preserves D2", dlgE2, getSvcField(extra4, "activeWebRemoteDialog"))
            // Cross-owner slot test: extra4 pauses with awaitingNotifPermission, coord3 attaches newer listener, then extra4.onDestroy() MUST NOT wipe coord3!
            setSvcField(extra4, "awaitingNotifPermission", true)
            resumed4.set(false)
            findMethod42e(extraCls, "onPause", 0)!!.invoke(extra4)
            rebindErrC.set(null)
            openSeqC.set(1) // next open returns dlgC2
            openWebCoordM.invoke(coord3) // coord3 takes WebRemoteStatusSlot ownership
            findMethod42e(extraCls, "onDestroy", 0)!!.invoke(extra4) // extra4 still had ownedStatusListener != null, CAS MUST preserve coord3!
            LanWebRemoteService.reportServerStatus(false, 8765, "Порт :8765 занят (cross-owner)")
            checkEq("[UX-005] cross-owner SettingsExtraHelper.onDestroy preserves MainFeatureCoordinator listener", "Порт :8765 занят (cross-owner)", rebindErrC.get())
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
        }
    }

    private fun test42eBug054BootPickerStampsBootId(requireAppShell: Boolean) {
        val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[BUG-054] SettingsExtraHelper reads bootId & stamps lastHandledBootId",
            extraSrc.contains("readBootId(") && extraSrc.contains("lastHandledBootId"))

        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-054") ?: return
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val stRef = AtomicReference(store.readState())
        val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, stRef))
        val pickM = findMethod42e(extraCls, "applyBootAutoLaunchPick", 3)
        check("[BUG-054] SettingsExtraHelper exposes applyBootAutoLaunchPick(pkg, label, currentBootId)", pickM != null)
        if (pickM == null) return

        val next = pickM.invoke(extra, "org.smarttube.stable", "SmartTube", "boot-uuid-2026-cur") as LauncherState
        checkEq("[BUG-054] enabled=true persisted", true, next.features.bootAutoLaunch.enabled)
        checkEq("[BUG-054] packageName persisted", "org.smarttube.stable", next.features.bootAutoLaunch.packageName)
        checkEq("[BUG-054] lastHandledBootId stamped to current boot", "boot-uuid-2026-cur", next.features.bootAutoLaunch.lastHandledBootId)
        checkEq("[BUG-054] does NOT immediately launch in current boot", false, BootAutoLaunch.shouldTrigger("boot-uuid-2026-cur", next.features.bootAutoLaunch))
        checkEq("[BUG-054] DOES trigger after next cold reboot", true, BootAutoLaunch.shouldTrigger("boot-uuid-2026-next", next.features.bootAutoLaunch))
    }

    private fun test42eBug055TvBackupImportAtomicUndo(requireAppShell: Boolean) {
        val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[BUG-055] SettingsExtraHelper routes JSON import via applyImportedJsonWithContext",
            extraSrc.contains("applyImportedJsonWithContext("))

        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-055") ?: return
        val applyM = findMethod42e(extraCls, "executeTvBackupApply", 2)
        val toastM = findMethod42e(extraCls, "formatBackupApplyToast", 1)
        check("[BUG-055] SettingsExtraHelper exposes executeTvBackupApply & formatBackupApplyToast", applyM != null && toastM != null)
        if (applyM == null || toastM == null) return

        val tmpDir = Files.createTempDirectory("cc7_42e_bug055_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            val s0 = store.updateAppearance { it.copy(dimPercent = 15) }
            val s1 = s0.copy(appearance = s0.appearance.copy(dimPercent = 35))
            val jsonS1 = SettingsBackupCodec.encode(s1)
            val stRef = AtomicReference(s0)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, stRef))

            // 1. Real changed import S0 -> S1 saves S0 in pre_import_undo.json
            val r1 = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = jsonS1)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[BUG-055] changed import S0->S1 returns APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, r1.status)
            val undoFile = File(tmpDir, "pre_import_undo.json")
            checkEq("[BUG-055] pre_import_undo.json contains S0 (dim=15)", 15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 2. Unchanged re-import of S1 MUST return NO_OP and preserve S0 (dim=15) in undo!
            val rNoop = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = jsonS1)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[BUG-055] unchanged re-import returns NO_OP", SettingsBackupCodec.ImportStatus.NO_OP, rNoop.status)
            checkEq("[BUG-055] NO_OP preserves original rollback S0 (dim=15)", 15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 3. Invalid JSON MUST return INVALID_JSON and preserve S0!
            val rBad = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = "{not-valid")) as SettingsBackupCodec.ImportApplyResult
            checkEq("[BUG-055] invalid JSON returns INVALID_JSON", SettingsBackupCodec.ImportStatus.INVALID_JSON, rBad.status)
            checkEq("[BUG-055] INVALID_JSON preserves S0 (dim=15)", 15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 4. Future schema v99 MUST return UNSUPPORTED_FUTURE_SCHEMA and preserve S0!
            val rFut = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = "{\"schemaVersion\":99,\"appearance\":{\"dimPercent\":50}}")) as SettingsBackupCodec.ImportApplyResult
            checkEq("[BUG-055] future schema returns UNSUPPORTED_FUTURE_SCHEMA", SettingsBackupCodec.ImportStatus.UNSUPPORTED_FUTURE_SCHEMA, rFut.status)
            checkEq("[BUG-055] future schema preserves S0 (dim=15)", 15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 5. Fallback rawJson==null unchanged state MUST also preserve S0!
            val rNullNoop = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = null)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[BUG-055] null-rawJson unchanged returns NO_OP", SettingsBackupCodec.ImportStatus.NO_OP, rNullNoop.status)
            checkEq("[BUG-055] null-rawJson NO_OP preserves S0 (dim=15)", 15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 6. Distinct reachable toast messages for every outcome
            val tUndo = toastM.invoke(extra, SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED)) as String
            val tInv = toastM.invoke(extra, SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.INVALID_JSON)) as String
            val tNoop = toastM.invoke(extra, SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.NO_OP)) as String
            val tFut = toastM.invoke(extra, SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.UNSUPPORTED_FUTURE_SCHEMA)) as String
            check("[BUG-055] distinct toasts for undo-fail vs invalid-json vs no-op vs future-schema",
                setOf(tUndo, tInv, tNoop, tFut).size == 4 && tInv.contains("Некорректный JSON"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun test42eConcurrency017BackupServiceSync(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-017") ?: return
        val impM = findMethod42e(extraCls, "commitBackupImportAsync", 3)
        val rbM = findMethod42e(extraCls, "commitBackupRollbackAsync", 2)
        check("[CONCURRENCY-017] SettingsExtraHelper exposes commitBackupImportAsync & commitBackupRollbackAsync", impM != null && rbM != null)
        if (impM == null || rbM == null) return

        val tmpDir = Files.createTempDirectory("cc7_42e_conc017_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            val s0 = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = false)) }
            val s1 = s0.copy(features = s0.features.copy(webRemote = s0.features.webRemote.copy(enabled = true)))
            val stRef = AtomicReference(s0)
            val resumed = AtomicBoolean(true)
            val gate = GenerationGate()
            val importedStates = CopyOnWriteArrayList<LauncherState>()
            val syncCalls = CopyOnWriteArrayList<Boolean>()
            val toasts = CopyOnWriteArrayList<String>()
            val mainQueue = CopyOnWriteArrayList<Runnable>()
            val host = buildSettingsHostProxy(extraCls, stRef, resumedRef = resumed, dialogGate = gate, backupImportedLog = importedStates)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, host)
            setSvcField(extra, "mainPoster", { r: Runnable -> mainQueue.add(r); true })
            setSvcField(extra, "webRemoteSync", { _: Context, en: Boolean -> syncCalls.add(en); Unit })
            setSvcField(extra, "toastEmitter", { m: String -> toasts.add(m); Unit })
            setSvcField(extra, "activityAliveCheck", { true })

            // Case 1: Backup import commits while dialogGen advances AND Activity pauses (!isResumedNow) -> syncRunning & onBackupImported MUST still run!
            val g1 = gate.next()
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = SettingsBackupCodec.encode(s1)), g1)
            gate.next() // user clicked another row
            resumed.set(false) // Activity paused
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-017] import calls webRemoteSync(true) unconditionally after commit", listOf(true), syncCalls.toList())
            checkEq("[CONCURRENCY-017] import still updates Activity state when !finishing && !destroyed", 1, importedStates.size)
            checkEq("[CONCURRENCY-017] UI toast suppressed while paused/stale dialogGen", 0, toasts.size)

            // Case 2: Backup rollback commits while dialogGen advances AND Activity pauses -> syncRunning(false) & onBackupImported MUST still run!
            syncCalls.clear(); importedStates.clear(); toasts.clear()
            val g2 = gate.next()
            rbM.invoke(extra, ctx, g2)
            gate.next()
            resumed.set(false)
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-017] rollback calls webRemoteSync(false) unconditionally after commit", listOf(false), syncCalls.toList())
            checkEq("[CONCURRENCY-017] rollback still updates Activity state when !finishing && !destroyed", 1, importedStates.size)
            checkEq("[CONCURRENCY-017] rollback UI toast suppressed while paused/stale dialogGen", 0, toasts.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun test42eConcurrency018SplitDiagGates(requireAppShell: Boolean) {
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        check("[CONCURRENCY-018] SettingsActivity splits netDiagGen from diagGen", setSrc.contains("netDiagGen"))

        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "CONCURRENCY-018") ?: return
        val applyDiagM = findMethod42e(setCls, "applyDiagnosticsResult", 12)
        val applyWifiM = findMethod42e(setCls, "applyWifiReconnectResult", 4)
        check("[CONCURRENCY-018] SettingsActivity exposes applyDiagnosticsResult & applyWifiReconnectResult", applyDiagM != null && applyWifiM != null)
        if (applyDiagM == null || applyWifiM == null) return

        val act = unsafeAllocSvc(setCls)
        val diagGate = GenerationGate()
        val netGate = GenerationGate()
        val wifiGate = GenerationGate()
        setSvcField(act, "diagGen", diagGate)
        setSvcField(act, "netDiagGen", netGate)
        setSvcField(act, "wifiActionGen", wifiGate)
        setSvcField(act, "state", LauncherState(features = FeatureState(bootAutoLaunch = BootAutoLaunchConfig(true, "org.tv"))))
        setSvcField(act, "resumed", true)
        setSvcField(act, "diagnosticsBinder", { _: DiagnosticsSnapshot -> Unit })
        setSvcField(act, "rowsBinder", { Unit })
        setSvcField(act, "toastEmitter", { _: String, _: Boolean -> Unit })
        setSvcField(act, "delayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(act, "callbacksRemover", { _: Runnable -> Unit })

        // Race 1: loadDiagnosticsAsync starts -> rowReconnectWifi runs & finishes -> loadDiagnosticsAsync finishes!
        val dGen1 = diagGate.next()
        val nGen1 = netGate.next()
        val wGen1 = wifiGate.next()
        val wnGen1 = netGate.next() // advances ONLY netDiagGen, NOT diagGen!
        val wifiSnap = DiagnosticsSnapshot(45f, 1000L, 2000L, 120L, "schedutil", 1200, 400, SystemStatus(wifiConnected = true, ssid = "Home5G", ip = "10.0.0.99"))
        checkEq("[CONCURRENCY-018] wifi reconnect applies fresher network snap", true,
            applyWifiM.invoke(act, wGen1, wnGen1, WifiActionResult(true, "Запрошено переподключение к Wi-Fi", wifiSnap.status), wifiSnap))
        checkEq("[CONCURRENCY-018] lastIp updated by reconnect", "10.0.0.99", getSvcField(act, "lastIp"))

        val fullSnapOld = DiagnosticsSnapshot(44f, 900L, 2000L, 100L, "schedutil", 1200, 400, SystemStatus(wifiConnected = true, ssid = "OldWifi", ip = "10.0.0.1"))
        checkEq("[CONCURRENCY-018] loadDiagnosticsAsync NOT cancelled by wifi reconnect", true,
            applyDiagM.invoke(act, dGen1, nGen1, fullSnapOld, true, 7, 3, true, true, true, "org.tv", "MyTV", "654321"))
        // All 8 capability/counter fields MUST have landed!
        checkEq("[CONCURRENCY-018] customWallpapersCount preserved (7)", 7, getSvcField(act, "customWallpapersCount"))
        checkEq("[CONCURRENCY-018] uploadedWallpapersCount preserved (3)", 3, getSvcField(act, "uploadedWallpapersCount"))
        checkEq("[CONCURRENCY-018] hasPreImportUndo preserved (true)", true, getSvcField(act, "hasPreImportUndo"))
        checkEq("[CONCURRENCY-018] bridgeAvailable preserved (true)", true, getSvcField(act, "bridgeAvailable"))
        checkEq("[CONCURRENCY-018] notifGranted preserved (true)", true, getSvcField(act, "notifGranted"))
        checkEq("[CONCURRENCY-018] bootAppLabel preserved (MyTV)", "MyTV", getSvcField(act, "bootAppLabel"))
        // Newer reconnect network snapshot MUST NOT be overwritten by older fullSnapOld!
        checkEq("[CONCURRENCY-018] newer reconnect IP 10.0.0.99 preserved over older diag IP", "10.0.0.99", getSvcField(act, "lastIp"))
        checkEq("[CONCURRENCY-018] newer reconnect SSID Home5G preserved", "Home5G", getSvcField(act, "lastSsid"))
    }

    private fun test42eConcurrency019NightWindowExportAndPin(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-019") ?: return
        val stepM = findMethod42e(extraCls, "stepNightWindowLocked", 1)
        val exportM = findMethod42e(extraCls, "exportBackup", 0)
        val webDlgM = findMethod42e(extraCls, "openWebRemoteDialog", 0)
        check("[CONCURRENCY-019] SettingsExtraHelper exposes stepNightWindowLocked, exportBackup, openWebRemoteDialog",
            stepM != null && exportM != null && webDlgM != null)
        if (stepM == null || exportM == null || webDlgM == null) return

        val bgExec = newDaemonSingleExecutor("test-conc019-io")
        try {
            val mainThread = Thread.currentThread()
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            // Stale UI state has night (22,7) & Moscow, while live store was updated by Web Remote to (23,8) & Kazan!
            val staleUiState = LauncherState(
                features = FeatureState(
                    night = NightConfig(startHour = 22, endHour = 7),
                    weather = WeatherConfig("Москва", 55.75, 37.62),
                    webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "")
                )
            )
            store.updateFeatures { f ->
                f.copy(
                    night = f.night.copy(startHour = 23, endHour = 8),
                    weather = WeatherConfig("Казань", 55.79, 49.10),
                    webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "")
                )
            }
            val stRef = AtomicReference(staleUiState)
            val stateChanged = CopyOnWriteArrayList<LauncherState>()
            val host = buildSettingsHostProxy(extraCls, stRef, stateChangedLog = stateChanged)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> submitGuarded(bgExec, true, {}) { r() } }, { r -> r() }, host)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))

            // 1. stepNightWindowLocked computes next window from locked store (23,8) -> (20,6), NOT stale UI (22,7) -> (21,7)!
            val stepped = stepM.invoke(extra, +1) as LauncherState
            checkEq("[CONCURRENCY-019] rowNightWindow stepped from live locked store (23,8)->(20,6)", 20 to 6, stepped.features.night.startHour to stepped.features.night.endHour)

            // 2. exportBackup reads fresh store.readState() on ioRunner (NOT stale host.currentState()!)
            val exportedRef = AtomicReference<LauncherState?>(null)
            val exportLatch = CountDownLatch(1)
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "toastEmitter", { _: String -> Unit })
            setSvcField(extra, "rowsBinder", { Unit })
            setSvcField(extra, "backupExporter", { _: Context, st: LauncherState ->
                exportedRef.set(st); exportLatch.countDown()
                SettingsBackupCodec.BackupResult(true, "ok", st, mirrored = true)
            })
            // Put stale UI state back in host while store still has Kazan!
            stRef.set(staleUiState)
            exportM.invoke(extra)
            check("[CONCURRENCY-019] exportBackup ran on ioRunner", exportLatch.await(3, TimeUnit.SECONDS))
            checkEq("[CONCURRENCY-019] exportBackup exported fresh store city Казань (not stale Москва)", "Казань", exportedRef.get()?.features?.weather?.cityName)

            // 3. openWebRemoteDialog generates blank PIN OFF main thread and propagates updated PIN to host.onStateChanged!
            val pinThread = AtomicReference<Thread?>(null)
            val dlgLatch = CountDownLatch(1)
            stateChanged.clear()
            setSvcField(extra, "pinEnsurer", { pinThread.set(Thread.currentThread()); "778899" })
            setSvcField(extra, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, _: () -> Unit ->
                dlgLatch.countDown(); unsafeAllocSvc(Dialog::class.java)
            })
            webDlgM.invoke(extra)
            check("[CONCURRENCY-019] openWebRemoteDialog completed off-main PIN generation", dlgLatch.await(3, TimeUnit.SECONDS))
            check("[CONCURRENCY-019] ensurePinGenerated ran OFF main thread", pinThread.get() != null && pinThread.get() !== mainThread)
            checkEq("[CONCURRENCY-019] generated PIN propagated to host.onStateChanged", "778899", stateChanged.lastOrNull()?.features?.webRemote?.pin)
        } finally {
            LanWebRemoteService.setStatusListener(null)
            bgExec.shutdownNow()
        }
    }

    private fun test42eBug014SettingsWolUnicastGuard(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-014") ?: return
        val applyWolM = findMethod42e(extraCls, "applyWolDialogInput", 1)
        check("[BUG-014] SettingsExtraHelper exposes applyWolDialogInput(raw)", applyWolM != null)
        if (applyWolM == null) return

        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val init = store.updateFeatures { f -> f.copy(wol = f.wol.copy(mac = "AA:BB:CC:DD:EE:FF")) }
        val stRef = AtomicReference(init)
        val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, stRef))

        for (bad in listOf("01:00:5E:00:00:01", "33:33:00:00:00:01", "11:22:33:44:55:66", "\u2028", "\u2029", "\u202EAA:BB:CC:DD:EE:FF")) {
            val res = applyWolM.invoke(extra, bad) as Pair<*, *>
            checkEq("[BUG-014] rejects invalid/multicast/unicode WOL input ($bad)", WolInputAction.Invalid, res.first)
            checkEq("[BUG-014] preserves previously saved valid MAC after rejecting ($bad)", "AA:BB:CC:DD:EE:FF", store.readState().features.wol.mac)
        }
        val ok = applyWolM.invoke(extra, " 02-11-22-33-44-55 ") as Pair<*, *>
        checkEq("[BUG-014] saves valid unicast MAC", WolInputAction.Save("02:11:22:33:44:55"), ok.first)
        checkEq("[BUG-014] store holds normalized unicast MAC", "02:11:22:33:44:55", store.readState().features.wol.mac)
    }

    private fun test42eQwFt01DockPinnedOnlyWiring(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        val readmeRu = readLauncherSrc42e("README.md")
        val readmeEn = readLauncherSrc42e("README.en.md")
        check("[QW-FT-01] MainActivity wires dockPinnedOnly to HomeCanvasView", mainSrc.contains("dockPinnedOnly"))
        check("[QW-FT-01] SettingsActivity exposes rowDockPinnedOnly toggle", setSrc.contains("rowDockPinnedOnly") && setSrc.contains("dockPinnedOnly"))
        check("[QW-FT-01] README.md documents dockPinnedOnly", readmeRu.contains("dockPinnedOnly"))
        check("[QW-FT-01] README.en.md documents dockPinnedOnly", readmeEn.contains("dockPinnedOnly"))

        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "QW-FT-01") ?: return
        val compCls = Class.forName("com.will.ambienthome.SettingsActivity\$Companion")
        val fmtM = findMethod42e(compCls, "formatDockPinnedOnlyValue", 2)
        val toggleM = findMethod42e(setCls, "toggleDockPinnedOnly", 0)
        check("[QW-FT-01] SettingsActivity exposes formatDockPinnedOnlyValue & toggleDockPinnedOnly", fmtM != null && toggleM != null)
        if (fmtM == null || toggleM == null) return

        val comp = setCls.getDeclaredField("Companion").get(null)
        check("[QW-FT-01] format(false, 0) indicates off/all", (fmtM.invoke(comp, false, 0) as String).contains("Выкл"))
        check("[QW-FT-01] format(true, 3) shows pinned count", (fmtM.invoke(comp, true, 3) as String).contains("3"))
        check("[QW-FT-01] format(true, 0) warns fallback to all", (fmtM.invoke(comp, true, 0) as String).contains("все"))

        val act = unsafeAllocSvc(setCls)
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        setSvcField(act, "store", store)
        setSvcField(act, "state", store.readState())
        setSvcField(act, "rowsBinder", { Unit })
        val s1 = toggleM.invoke(act) as LauncherState
        checkEq("[QW-FT-01] toggleDockPinnedOnly false -> true persisted", true, s1.appearance.dockPinnedOnly && store.readState().appearance.dockPinnedOnly)
        val s2 = toggleM.invoke(act) as LauncherState
        checkEq("[QW-FT-01] toggleDockPinnedOnly true -> false persisted", false, s2.appearance.dockPinnedOnly || store.readState().appearance.dockPinnedOnly)
    }

    private fun test42eQwFt03DiagnosticsAndWifiFeedback(requireAppShell: Boolean) {
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        val readmeRu = readLauncherSrc42e("README.md")
        val readmeEn = readLauncherSrc42e("README.en.md")
        check("[QW-FT-03] SettingsActivity tracks diagActionNote & postReconnectDiagTask",
            setSrc.contains("diagActionNote") && setSrc.contains("postReconnectDiagTask"))
        for ((name, txt) in listOf("README.md" to readmeRu, "README.en.md" to readmeEn)) {
            check("[QW-FT-03] $name documents uptimeSec/bridgeError/balEligible/notifListenerGranted",
                txt.contains("uptimeSec") && txt.contains("bridgeError") && txt.contains("balEligible") && txt.contains("notifListenerGranted"))
            check("[QW-FT-03] $name documents media_play/media_pause/appLabel & /api/open_url package",
                txt.contains("media_play") && txt.contains("media_pause") && txt.contains("appLabel") && txt.contains("package"))
        }

        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "QW-FT-03")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "QW-FT-03")
        if (setCls == null || coordCls == null) return

        val compCls = Class.forName("com.will.ambienthome.SettingsActivity\$Companion")
        val tsM = findMethod42e(compCls, "formatDiagTimestamp", 1)
        val noteM = findMethod42e(compCls, "conciseWifiRowNote", 1)
        val applyWifiM = findMethod42e(setCls, "applyWifiReconnectResult", 4)
        val cancelM = findMethod42e(setCls, "cancelPostReconnectPoll", 0)
        check("[QW-FT-03] SettingsActivity exposes formatDiagTimestamp, conciseWifiRowNote, applyWifiReconnectResult, cancelPostReconnectPoll",
            tsM != null && noteM != null && applyWifiM != null && cancelM != null)
        if (tsM == null || noteM == null || applyWifiM == null || cancelM == null) return

        val comp = setCls.getDeclaredField("Companion").get(null)
        val tsStr = tsM.invoke(comp, 0L) as String
        check("[QW-FT-03] formatDiagTimestamp matches 'Обновлено HH:mm:ss' ($tsStr)", Regex("^Обновлено \\d{2}:\\d{2}:\\d{2}$").matches(tsStr))
        val longMsg = "Поиск сетей запущен. Если связь не восстановилась, откройте системные настройки Wi-Fi"
        val concise = noteM.invoke(comp, WifiActionResult(true, longMsg, SystemStatus())) as String
        check("[QW-FT-03] conciseWifiRowNote avoids truncation (len=${concise.length} <= 36)", concise.isNotEmpty() && concise.length <= 36)

        // Live SettingsActivity Wi-Fi reconnect emits LENGTH_LONG full toast + schedules ONE 3.5s re-poll cancelled on pause
        val act = unsafeAllocSvc(setCls)
        val netGate = GenerationGate(); val wifiGate = GenerationGate()
        val toasts = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val delayed = CopyOnWriteArrayList<Pair<Runnable, Long>>()
        val removed = AtomicInteger(0)
        setSvcField(act, "netDiagGen", netGate)
        setSvcField(act, "wifiActionGen", wifiGate)
        setSvcField(act, "resumed", true)
        setSvcField(act, "diagnosticsBinder", { _: DiagnosticsSnapshot -> Unit })
        setSvcField(act, "rowsBinder", { Unit })
        setSvcField(act, "toastEmitter", { m: String, isLong: Boolean -> toasts.add(m to isLong); Unit })
        setSvcField(act, "delayedPoster", { r: Runnable, d: Long -> delayed.add(r to d); true })
        setSvcField(act, "callbacksRemover", { _: Runnable -> removed.incrementAndGet(); Unit })
        val wg = wifiGate.next(); val ng = netGate.next()
        val snap = DiagnosticsSnapshot(40f, 1000L, 2000L, 60L, "schedutil", 1000, 400, SystemStatus(wifiConnected = true, ip = "10.0.0.5"))
        applyWifiM.invoke(act, wg, ng, WifiActionResult(true, longMsg, snap.status), snap)
        checkEq("[QW-FT-03] SettingsActivity emits full message as LENGTH_LONG toast", listOf(longMsg to true), toasts.toList())
        checkEq("[QW-FT-03] SettingsActivity schedules 1 guarded 3500ms re-poll", listOf(3_500L), delayed.map { it.second })
        cancelM.invoke(act)
        check("[QW-FT-03] cancelPostReconnectPoll removes pending callback on pause", removed.get() >= 1)

        // Live MainFeatureCoordinator reconnectWifi emits LENGTH_LONG toast + 3.5s REFRESH_NETWORK cancelled on pause
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val events = CopyOnWriteArrayList<Pair<String, String>>()
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, AtomicReference(LauncherState()), eventsLog = events))
        val cToasts = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val cDelays = CopyOnWriteArrayList<Long>()
        val cRemoved = AtomicInteger(0)
        val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))
        setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(coord, "mainDelayedPoster", { _: Runnable, d: Long -> cDelays.add(d); true })
        setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> cRemoved.incrementAndGet(); Unit })
        setSvcField(coord, "activityAliveCheck", { true })
        setSvcField(coord, "appContextProvider", { ctx })
        setSvcField(coord, "resumed", true)
        setSvcField(coord, "toastEmitter", { m: String, isLong: Boolean -> cToasts.add(m to isLong); Unit })
        setSvcField(coord, "wifiReconnector", { _: Context -> WifiActionResult(true, longMsg, SystemStatus()) })
        findMethod42e(coordCls, "reconnectWifi", 0)!!.invoke(coord)
        check("[QW-FT-03] MainFeatureCoordinator emits full Wi-Fi toast with LENGTH_LONG", cToasts.any { it.first == longMsg && it.second })
        check("[QW-FT-03] MainFeatureCoordinator schedules 3500ms post-reconnect refresh", cDelays.contains(3_500L))
        findMethod42e(coordCls, "onPause", 0)!!.invoke(coord)
        check("[QW-FT-03] MainFeatureCoordinator onPause cancels post-reconnect callback", cRemoved.get() >= 1)
    }

    private fun test42eQwUi03QuickControlsAndUnhideFeedback(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "QW-UI-03")
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "QW-UI-03")
        if (coordCls == null || setCls == null) return

        // 1. MainFeatureCoordinator.toggleNightMode() atomic inside store.updateFeatures + emits feedback toast across rapid keep-open toggles!
        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        // Stale host reports night=false, while live store already has NightMode.ON (simulating Web Remote race + keepOpen toggle)
        store.updateFeatures { f -> f.copy(night = f.night.copy(mode = NightMode.ON)) }
        val stRef = AtomicReference(LauncherState(features = FeatureState(night = NightConfig(mode = NightMode.OFF))))
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef, nightRef = AtomicBoolean(false)))
        val toasts = CopyOnWriteArrayList<String>()
        setSvcField(coord, "resumed", true)
        setSvcField(coord, "activityAliveCheck", { true })
        setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })
        val toggleNightM = findMethod42e(coordCls, "toggleNightMode", 0)!!
        toggleNightM.invoke(coord)
        checkEq("[QW-UI-03] toggleNightMode reads locked live store (ON -> OFF, not stale host)", NightMode.OFF, store.readState().features.night.mode)
        toggleNightM.invoke(coord)
        checkEq("[QW-UI-03] second keep-open toggle flips OFF -> ON cleanly", NightMode.ON, store.readState().features.night.mode)
        checkEq("[QW-UI-03] emits toast feedback on both Quick Controls night toggles", 2, toasts.size)

        // 2. SettingsActivity.unhideAllApps() clears hiddenPackages & emits confirmation toast
        val unhideAllM = findMethod42e(setCls, "unhideAllApps", 0)
        check("[QW-UI-03] SettingsActivity exposes unhideAllApps()", unhideAllM != null)
        if (unhideAllM != null) {
            val act = unsafeAllocSvc(setCls)
            val sStore = LauncherStore(SvcMemPrefs(), legacySp = null)
            val withHidden = sStore.updateAppsLayout { it.copy(hiddenPackages = setOf("a.app", "b.app")) }
            val sToasts = CopyOnWriteArrayList<String>()
            setSvcField(act, "store", sStore)
            setSvcField(act, "state", withHidden)
            setSvcField(act, "rowsBinder", { Unit })
            setSvcField(act, "toastEmitter", { m: String, _: Boolean -> sToasts.add(m); Unit })
            val cleared = unhideAllM.invoke(act) as LauncherState
            checkEq("[QW-UI-03] unhideAllApps empties hiddenPackages", emptySet<String>(), cleared.layout.hiddenPackages)
            check("[QW-UI-03] unhideAllApps emits confirmation toast", sToasts.any { it.contains("возвращены") })
        }
    }

    private fun test42eQwUi06ErrorAndRecoveryClarity(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        val featSrc = readLauncherSrc42e("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[QW-UI-06] MainActivity toasts failed app launch", mainSrc.contains("Не удалось открыть"))
        check("[BUG-056/4.2E] MainActivity forwards both true & false warningActive to sleepMachine.onSleepWarningActive",
            mainSrc.contains("sleepMachine.onSleepWarningActive(st.warningActive)"))
        check("[QW-UI-06] MainFeatureCoordinator aligns API33 POST_NOTIFICATIONS & Wi-Fi button in WebRemote dialog",
            featSrc.contains("POST_NOTIFICATIONS") && featSrc.contains("onOpenWifiSettings"))
        check("[QW-UI-06] SettingsExtraHelper passes onOpenWifiSettings to WebRemote dialog", extraSrc.contains("onOpenWifiSettings"))

        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "QW-UI-06")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "QW-UI-06")
        if (coordCls == null || extraCls == null) return

        // 1. Manual weather refresh: loading toast -> error toast (preserving cache & TTL) -> fresh success toast
        val refresh2M = findMethod42e(coordCls, "refreshWeatherIfDue", 2)
        check("[QW-UI-06] MainFeatureCoordinator exposes refreshWeatherIfDue(force, userInitiated)", refresh2M != null)
        if (refresh2M != null) {
            val store = LauncherStore(SvcMemPrefs(), legacySp = null)
            val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
            val stRef = AtomicReference(LauncherState(features = FeatureState(weather = cfg)))
            val onlineNeeded = AtomicInteger(0)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef, onlineNeededCount = onlineNeeded))
            val toasts = CopyOnWriteArrayList<String>()
            val staleSnap = WeatherSnapshot("Москва", 9, 7, 4, WeatherIcon.CLOUDY, "Облачно", emptyList(), emptyList(), fetchedAtMs = 100L)
            val freshSnap = WeatherSnapshot("Москва", 15, 14, 2, WeatherIcon.CLEAR, "Ясно", emptyList(), emptyList(), fetchedAtMs = 200L)
            val nextRes = AtomicReference(WeatherClient.ForecastFetchResult(staleSnap, isFresh = false, fromCache = true, failureReason = WeatherClient.ForecastFailureReason.NETWORK))
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord, "elapsedClockMs", { 10_000L })
            setSvcField(coord, "weatherFetcher", { _: WeatherConfig, _: Boolean -> nextRes.get() })
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "resumed", true)
            setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })

            refresh2M.invoke(coord, true, true)
            check("[QW-UI-06] manual refresh emits loading toast", toasts.any { it.contains("Обновление погоды") })
            check("[QW-UI-06] manual refresh failure emits network error toast", toasts.any { it.contains("Не удалось обновить погоду") })
            checkEq("[QW-UI-06] manual refresh failure preserves stale snapshot", staleSnap, getSvcField(coord, "weatherSnapshot"))
            checkEq("[QW-UI-06] manual refresh failure keeps lastWeatherFetchedElapsedMs=0 (TTL preserved)", 0L, getSvcField(coord, "lastWeatherFetchedElapsedMs"))
            checkEq("[QW-UI-06] manual refresh failure calls onOnlineDataNeeded", 1, onlineNeeded.get())

            toasts.clear()
            nextRes.set(WeatherClient.ForecastFetchResult(freshSnap, isFresh = true, fromCache = false, failureReason = WeatherClient.ForecastFailureReason.NONE))
            refresh2M.invoke(coord, true, true)
            check("[QW-UI-06] manual refresh success emits 'Погода обновлена'", toasts.any { it.contains("Погода обновлена") })
        }

        // 2. Partial backup import warnings formatting in SettingsExtraHelper
        val warnM = findMethod42e(extraCls, "formatBackupImportWarnings", 1)
        check("[QW-UI-06] SettingsExtraHelper exposes formatBackupImportWarnings(warnings)", warnM != null)
        if (warnM != null) {
            val extra = instantiateSettingsExtraHelper(extraCls, LauncherStore(SvcMemPrefs(), legacySp = null), { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, AtomicReference(LauncherState())))
            checkEq("[QW-UI-06] 0 warnings -> clean imported toast", "Настройки импортированы", warnM.invoke(extra, emptyList<String>()))
            val w2 = warnM.invoke(extra, listOf("appearance.dimPercent", "wol.broadcastIp")) as String
            check("[QW-UI-06] partial warnings surfaced in toast ($w2)",
                (w2.contains("appearance.dimPercent") || w2.contains("Затемнение обоев")) &&
                    (w2.contains("wol.broadcastIp") || w2.contains("Широковещательный IP")))
            val w5 = warnM.invoke(extra, listOf("a", "b", "c", "d", "e")) as String
            check("[QW-UI-06] >3 warnings capped with (+2) summary ($w5)", w5.contains("+2"))
        }
    }

    private fun testCc7Bug087MainActivityOnlineWallpaperWiring(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        check("[BUG-087] MainActivity passes onOnlineRefreshFailed -> recoveryGate.markFetchFailed to WallpaperController",
            mainSrc.contains("onOnlineRefreshFailed") && mainSrc.contains("recoveryGate.markFetchFailed("))
        check("[BUG-087] MainActivity invokes wallpaperController.onTimeOrDateChanged() on time/date broadcasts",
            mainSrc.contains("wallpaperController.onTimeOrDateChanged()"))

        val gateCls = loadAppShellClass("com.will.ambienthome.OnlineRecoveryGate", requireAppShell, "BUG-087") ?: return
        val wpCtrlCls = loadAppShellClass("com.will.ambienthome.data.WallpaperController", requireAppShell, "BUG-087") ?: return
        val ctor7 = wpCtrlCls.constructors.firstOrNull { it.parameterCount == 7 }
        check("[BUG-087] WallpaperController exposes 7-arg constructor with onOnlineRefreshFailed", ctor7 != null)
        if (ctor7 == null) return

        val gateCtor = gateCls.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }
        val gate = gateCtor.newInstance(15L * 60L * 1000L)
        val markFailM = findMethod42e(gateCls, "markFetchFailed", 2)!!
        val onReadM = findMethod42e(gateCls, "onStatusRead", 5)!!
        val tracker = ConnectivityRecoveryTracker()

        // Prime steady online state at t=100s (no recovery yet)
        checkEq("[BUG-087] cold online prime does not fire spurious recovery", false, onReadM.invoke(gate, true, true, true, 100_000L, tracker))

        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        var nowMs = 200_000L
        val ctrl = ctor7.newInstance(
            unsafeAllocSvc(ContextWrapper::class.java),
            store,
            unsafeAllocSvc(Handler::class.java),
            { _: () -> Unit -> true },
            { _: () -> Unit -> false }, // simulate transient netRunner rejection / failure
            { markFailM.invoke(gate, nowMs, tracker); Unit },
            { _: android.graphics.Bitmap, _: String -> Unit }
        )
        setSvcField(ctrl, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(ctrl, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(ctrl, "mainCallbacksRemover", { _: Runnable -> Unit })
        val onResumeM = findMethod42e(wpCtrlCls, "onResume", 1)!!
        onResumeM.invoke(ctrl, LauncherState(appearance = AppearanceState(wallpaperSource = WallpaperSource.ONLINE_DAILY, wallpaperIntervalMin = 0)))

        // Immediately within 15m backoff -> gate holds back; after 15m -> gate fires recovery!
        checkEq("[BUG-087] within 15m after WallpaperController failure gate suppresses storm", false, onReadM.invoke(gate, true, true, true, nowMs + 60_000L, tracker))
        checkEq("[BUG-087] after 15m backoff gate triggers recovery for missing ONLINE_DAILY", true, onReadM.invoke(gate, true, true, true, nowMs + 15L * 60L * 1000L, tracker))
    }

    private class FakeSleepPolicyCtx : ContextWrapper(null) {
        var sp: SharedPreferences = SvcMemPrefs()
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getSystemService(name: String): Any? = null
    }

    private fun testCc7Sec011SleepBlackoutMachinePendingTtlAndGeneration() {
        val origClock = SleepTimerController.elapsedClockMs
        try {
            var nowMs = 1_000_000L
            SleepTimerController.elapsedClockMs = { nowMs }

            // 1. Paused onNewIntent(true) sets pendingSleepBlackout, which expires automatically after >5000ms!
            val m1 = SleepBlackoutMachine(requireArmedGate = true)
            m1.armInternalBlackout()
            val d1 = m1.onNewIntent(hasBlackoutExtra = true, resumed = false)
            checkEq("[SEC-011] paused blackout intent arms pendingSleepBlackout within TTL", true, d1.handled && m1.pendingSleepBlackout)
            nowMs += 5_000L
            checkEq("[SEC-011] pendingSleepBlackout still valid at exact 5000ms boundary", true, m1.pendingSleepBlackout)
            nowMs += 1L // 5001ms -> EXPIRED!
            checkEq("[SEC-011] pendingSleepBlackout expires automatically after 5000ms TTL", false, m1.pendingSleepBlackout)
            val rLate = m1.onResume(hasBlackoutExtra = false)
            checkEq("[SEC-011] onResume after >5s TTL does NOT enter delayed blackout", false, rLate.blackout)
            checkEq("[SEC-011] onResume after >5s TTL keeps screen on", true, rLate.keepScreenOn)

            // 2. Clock regression (< armedAtMs) expires pendingSleepBlackout!
            val m2 = SleepBlackoutMachine(requireArmedGate = false)
            nowMs = 2_000_000L
            m2.onCreateIntent(hasBlackoutExtra = true)
            checkEq("[SEC-011] onCreateIntent sets pendingSleepBlackout", true, m2.pendingSleepBlackout)
            nowMs = 1_999_999L
            checkEq("[SEC-011] pendingSleepBlackout rejects regressed clock", false, m2.pendingSleepBlackout)
            checkEq("[SEC-011] onResume after clock regression does not blackout", false, m2.onResume(false).blackout)

            // 3. armedBlackout left unconsumed >5s also expires!
            val m3 = SleepBlackoutMachine(requireArmedGate = true)
            nowMs = 3_000_000L
            m3.armInternalBlackout()
            nowMs += 5_001L
            val dSpoof = m3.onNewIntent(hasBlackoutExtra = true, resumed = true)
            checkEq("[SEC-011] armedBlackout expires after >5s TTL", false, dSpoof.handled)
            checkEq("[SEC-011] expired armedBlackout never blackouts", false, m3.ambientBlackout)

            // 4. Generation advance on SleepTimerController invalidates pendingSleepBlackout!
            val m4 = SleepBlackoutMachine(requireArmedGate = false)
            nowMs = 4_000_000L
            m4.onCreateIntent(hasBlackoutExtra = true)
            checkEq("[SEC-011] m4 pending armed before gen change", true, m4.pendingSleepBlackout)
            val ctx = unsafeAllocSvc(FakeSleepPolicyCtx::class.java).apply { sp = SvcMemPrefs() }
            SleepTimerController.cancel(ctx) // bumps triggerState generation!
            checkEq("[SEC-011] pendingSleepBlackout invalidated after SleepTimerController generation bump", false, m4.pendingSleepBlackout)
            checkEq("[SEC-011] onResume after generation bump does not blackout", false, m4.onResume(false).blackout)
        } finally {
            SleepTimerController.elapsedClockMs = origClock
        }
    }

    private fun testCc7Concurrency008SleepBlackoutMachineWakeCancelsDelayedHdmiSleep() {
        val origClock = SleepTimerController.elapsedClockMs
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        val hookNames = listOf(
            "audioVolGetter", "audioVolSetter", "audioFocusAbandoner",
            "postDelayedHook", "removeCallbackHook", "postHook", "ioDispatcher",
            "alarmSchedulerHook", "alarmCancellerHook", "prefsHook", "bootIdHook",
            "restoreDelayMs", "broadcastAnrGuardMs", "bridgeHomeDispatcher"
        )
        val saved = LinkedHashMap<String, Any?>()
        for (n in hookNames) {
            SleepTimerController::class.java.declaredFields.firstOrNull { it.name == n }?.apply { isAccessible = true }
                ?.let { saved[n] = it.get(SleepTimerController) }
        }
        fun setSleep(name: String, v: Any?) {
            SleepTimerController::class.java.declaredFields.firstOrNull { it.name == name }?.apply { isAccessible = true }?.set(SleepTimerController, v)
        }
        val ctx = unsafeAllocSvc(FakeSleepPolicyCtx::class.java).apply { sp = SvcMemPrefs() }
        try {
            var nowMs = 100_000L
            val hdmiCalls = AtomicInteger(0)
            val volumes = CopyOnWriteArrayList<Int>()
            val focusAbandoned = AtomicInteger(0)
            val queued = CopyOnWriteArrayList<Runnable>()
            SleepTimerController.cancel(ctx)
            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
            setSleep("ioDispatcher", { r: () -> Unit -> r() })
            setSleep("prefsHook", { _: Context -> SvcMemPrefs() })
            setSleep("bootIdHook", { "boot-life008" })
            setSleep("postHook", { r: Runnable -> r.run(); true })
            setSleep("removeCallbackHook", { _: Runnable -> Unit })
            setSleep("audioVolGetter", { _: Context -> 9 })
            setSleep("audioVolSetter", { _: Context, v: Int -> volumes.add(v); Unit })
            setSleep("audioFocusAbandoner", { _: Context -> focusAbandoned.incrementAndGet(); Unit })
            setSleep("restoreDelayMs", 800L)
            setSleep("postDelayedHook", { r: Runnable, d: Long ->
                when (d) {
                    800L -> { queued.add(r); true }
                    900L -> { r.run(); true }
                    else -> true
                }
            })

            val machine = SleepBlackoutMachine(requireArmedGate = true)
            SleepTimerController.attachListeners(onState = {}, onBlackout = { machine.onSleepTimerBlackout() })
            SleepTimerController.armFromRemote(ctx, 1) // 160_000L
            nowMs = 160_000L
            SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
            checkEq("[CONCURRENCY-008] machine entered sleep blackout", true, machine.ambientBlackout)
            checkEq("[CONCURRENCY-008] 800ms post-sleep cleanup queued", 1, queued.size)

            // User presses any key on TV remote during 800ms window -> machine.onUserActivity() MUST abort delayed HDMI SLEEP!
            machine.onUserActivity()
            checkEq("[CONCURRENCY-008] machine.onUserActivity restored volume 9 immediately", 9, volumes.lastOrNull())
            check("[CONCURRENCY-008] machine.onUserActivity abandoned AudioFocus immediately", focusAbandoned.get() >= 1)
            queued[0].run()
            Thread.sleep(60L)
            checkEq("[CONCURRENCY-008] machine.onUserActivity blocked delayed HDMI SLEEP", 0, hdmiCalls.get())

            // Round 2 regression: paused MainActivity + BAL-blocked KEY 3 (bridge_home) handoff!
            // Android singleTask delivers onNewIntent(hasBlackoutExtra=false, resumed=false) BEFORE onResume() -> attachListeners().
            // Non-resumed KEY 3 handoff MUST NOT self-abort bridgeBlackoutGen or delayed HDMI SLEEP!
            SleepTimerController.detachListeners()
            SleepTimerController.cancel(ctx)
            queued.clear(); volumes.clear(); hdmiCalls.set(0)
            val bridgeHomeSent = AtomicInteger(0)
            val hdmiFiredLatch = CountDownLatch(1)
            setSleep("bridgeHomeDispatcher", { _: Context -> bridgeHomeSent.incrementAndGet(); true to "" })
            SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); hdmiFiredLatch.countDown(); true to "" }
            val pausedMachine = SleepBlackoutMachine(requireArmedGate = true)
            nowMs = 200_000L
            SleepTimerController.armFromRemote(ctx, 1) // 260_000L
            nowMs = 260_000L
            SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
            checkEq("[CONCURRENCY-008] paused BAL-blocked sleep dispatched bridge KEY 3", 1, bridgeHomeSent.get())
            checkEq("[CONCURRENCY-008] paused BAL-blocked sleep queued 800ms cleanup", 1, queued.size)

            // Deliver singleTask HOME intent while resumed=false (NOT in blackout, NO pendingSleepBlackout)
            SleepTimerController.consumePendingBlackout()
            pausedMachine.onNewIntent(hasBlackoutExtra = false, resumed = false)
            pausedMachine.onResume(hasBlackoutExtra = false)
            var bridgeBlackoutCalls = 0
            SleepTimerController.attachListeners(
                onState = {},
                onBlackout = { bridgeBlackoutCalls++; pausedMachine.onSleepTimerBlackout() }
            )
            checkEq("[CONCURRENCY-008] non-resumed KEY 3 handoff preserves bridgeBlackout into attachListeners", 1, bridgeBlackoutCalls)
            checkEq("[CONCURRENCY-008] MainActivity enters ambientBlackout after KEY 3 handoff", true, pausedMachine.ambientBlackout)
            queued[0].run()
            check("[CONCURRENCY-008] delayed HDMI SLEEP fires after non-resumed KEY 3 handoff", hdmiFiredLatch.await(3, TimeUnit.SECONDS))
            checkEq("[CONCURRENCY-008] delayed HDMI SLEEP count == 1 after KEY 3 handoff", 1, hdmiCalls.get())

            // Verify ALL 3 legitimate onNewIntent(false, ...) wake paths STILL invoke onUserWakeHook() and abort HDMI SLEEP!
            fun armAndFirePausedPostSleep(): Runnable {
                SleepTimerController.detachListeners()
                SleepTimerController.cancel(ctx)
                queued.clear(); volumes.clear(); focusAbandoned.set(0); hdmiCalls.set(0)
                SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
                nowMs += 100_000L
                SleepTimerController.armFromRemote(ctx, 1)
                nowMs += 60_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                return queued[0]
            }

            // (a) onNewIntent(false, resumed=true) MUST abort delayed HDMI SLEEP
            val qResumed = armAndFirePausedPostSleep()
            val mResumed = SleepBlackoutMachine(requireArmedGate = true)
            mResumed.onNewIntent(hasBlackoutExtra = false, resumed = true)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=true) restores volume immediately", 9, volumes.lastOrNull())
            qResumed.run(); Thread.sleep(60L)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=true) aborts delayed HDMI SLEEP", 0, hdmiCalls.get())

            // (b) onNewIntent(false, resumed=false) while ambientBlackout==true MUST abort delayed HDMI SLEEP
            val qBlackout = armAndFirePausedPostSleep()
            val mBlackout = SleepBlackoutMachine(requireArmedGate = true)
            mBlackout.onSleepTimerBlackout()
            checkEq("[CONCURRENCY-008] mBlackout ambientBlackout active before wake", true, mBlackout.ambientBlackout)
            mBlackout.onNewIntent(hasBlackoutExtra = false, resumed = false)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=false) while ambientBlackout restores volume", 9, volumes.lastOrNull())
            qBlackout.run(); Thread.sleep(60L)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=false) while ambientBlackout aborts delayed HDMI SLEEP", 0, hdmiCalls.get())

            // (c) onNewIntent(false, resumed=false) while pendingSleepBlackout==true MUST abort delayed HDMI SLEEP
            val qPending = armAndFirePausedPostSleep()
            val mPending = SleepBlackoutMachine(requireArmedGate = true)
            mPending.armInternalBlackout()
            mPending.onNewIntent(hasBlackoutExtra = true, resumed = false)
            checkEq("[CONCURRENCY-008] mPending pendingSleepBlackout active before HOME wake", true, mPending.pendingSleepBlackout)
            mPending.onNewIntent(hasBlackoutExtra = false, resumed = false)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=false) while hadPending restores volume", 9, volumes.lastOrNull())
            qPending.run(); Thread.sleep(60L)
            checkEq("[CONCURRENCY-008] onNewIntent(false, resumed=false) while hadPending aborts delayed HDMI SLEEP", 0, hdmiCalls.get())
        } finally {
            SleepTimerController.detachListeners()
            SleepTimerController.cancel(ctx)
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            for ((k, v) in saved) setSleep(k, v)
        }
    }

    // =========================================================================
    // CC7 Lane 4_2E1: Lifecycle, Coordinator & Settings Regression Suites (15 IDs)
    // =========================================================================

    private class ThrowingExecutor(private val throwableFactory: () -> Throwable) : AbstractExecutorService() {
        @Volatile private var shut = false
        override fun shutdown() { shut = true }
        override fun shutdownNow(): MutableList<Runnable> { shut = true; return ArrayList() }
        override fun isShutdown(): Boolean = shut
        override fun isTerminated(): Boolean = shut
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = shut
        override fun execute(command: Runnable) { throw throwableFactory() }
    }

    private fun testCc7Bug018DeferredAmbientExitStaleCallback() {
        // 1. Active ambient + countdown banner: onUserActivity() defers exit; synchronous widget update reports ambient=true
        val m = SleepBlackoutMachine(requireArmedGate = true, onUserWakeHook = {})
        val dEnter = m.onRemoteAmbientNow(resumed = true)
        checkEq("[BUG-018] entered ambient mode", true, dEnter.enterAmbient && m.inAmbientMode)
        val dWake = m.onUserActivity()
        checkEq("[BUG-018] onUserActivity sets deferExitAmbient=true", true, dWake.deferExitAmbient)
        checkEq("[BUG-018] onUserActivity clears inAmbientMode immediately", false, m.inAmbientMode)

        // Stale synchronous widget update from CANCEL_COUNTDOWN / SNOOZE_SLEEP before homeView exits ambient
        m.onAmbientModeReported(true)
        checkEq("[BUG-018] stale synchronous onAmbientModeReported(true) does NOT revert inAmbientMode", false, m.inAmbientMode)
        checkEq("[BUG-018] syncAmbientExitTask condition (!inAmbientMode) stays true", true, !m.inAmbientMode)

        // Once homeView completes exit -> onAmbientModeReported(false) clears deferred-exit guard
        m.onAmbientModeReported(false)
        checkEq("[BUG-018] after exit reported false, inAmbientMode stays false", false, m.inAmbientMode)
        // Subsequent genuine idle timeout entering ambient works cleanly
        m.onAmbientModeReported(true)
        checkEq("[BUG-018] genuine later ambient entry sets inAmbientMode=true", true, m.inAmbientMode)

        // 2. Sleep blackout + wake + stale callback never restores ambient or blackout
        val mBlk = SleepBlackoutMachine(requireArmedGate = true, onUserWakeHook = {})
        mBlk.onSleepTimerBlackout()
        val dBlkWake = mBlk.onUserActivity()
        checkEq("[BUG-018] blackout wake defers ambient exit", true, dBlkWake.deferExitAmbient)
        mBlk.onAmbientModeReported(true)
        checkEq("[BUG-018] stale callback after blackout wake keeps inAmbientMode=false", false, mBlk.inAmbientMode)
        checkEq("[BUG-018] stale callback after blackout wake keeps ambientBlackout=false", false, mBlk.ambientBlackout)

        // 3. Explicit re-entry (e.g. sleep timer blackout / remote ambient) overrides deferred exit cleanly
        mBlk.onSleepTimerBlackout()
        checkEq("[BUG-018] explicit blackout re-entry sets inAmbientMode=true", true, mBlk.inAmbientMode && mBlk.ambientBlackout)
        // Negative: non-ambient user activity does NOT block immediate ambient entry
        val mHome = SleepBlackoutMachine(requireArmedGate = true, onUserWakeHook = {})
        checkEq("[BUG-018] non-ambient wake has deferExitAmbient=false", false, mHome.onUserActivity().deferExitAmbient)
        mHome.onAmbientModeReported(true)
        checkEq("[BUG-018] ambient entry after non-ambient wake sets inAmbientMode=true", true, mHome.inAmbientMode)
    }

    private fun testCc7Bug020SubmitGuardedCatchesThrowable() {
        val cases: List<Pair<String, () -> Throwable>> = listOf(
            "OutOfMemoryError" to { OutOfMemoryError("pthread_create (1040KB stack) failed: Try again") },
            "IllegalStateException" to { IllegalStateException("broken pool state") },
            "SecurityException" to { SecurityException("thread creation denied") },
            "RejectedExecutionException" to { RejectedExecutionException("queue saturated") }
        )
        for ((label, factory) in cases) {
            val exec = ThrowingExecutor(factory)
            val errRef = AtomicReference<Throwable?>(null)
            val ran = AtomicBoolean(false)
            var escaped: Throwable? = null
            val ok = try {
                submitGuarded(exec, canSubmit = true, onError = { errRef.set(it) }) { ran.set(true) }
            } catch (t: Throwable) {
                escaped = t
                true
            }
            checkEq("[BUG-020] $label never escapes submitGuarded", null, escaped)
            checkEq("[BUG-020] $label returns false for caller rollback", false, ok)
            checkEq("[BUG-020] $label invokes onError with exact throwable", label, errRef.get()?.javaClass?.simpleName)
            checkEq("[BUG-020] $label never runs task body", false, ran.get())
        }
        // Negative: canSubmit=false and shutdown executor return false without throwing or calling onError
        val shutExec = ThrowingExecutor { OutOfMemoryError("should not be called") }.apply { shutdown() }
        val errCount = AtomicInteger(0)
        checkEq("[BUG-020] canSubmit=false returns false", false, submitGuarded(shutExec, false, { errCount.incrementAndGet() }) {})
        checkEq("[BUG-020] shutdown executor returns false", false, submitGuarded(shutExec, true, { errCount.incrementAndGet() }) {})
        checkEq("[BUG-020] shutdown/canSubmit=false do not invoke onError", 0, errCount.get())
    }

    private fun testCc7Sec013StrictSixAsciiDigitPin(requireAppShell: Boolean) {
        // 1. mergeEnsuredPin strict 6 ASCII digits golden vectors
        checkEq("[SEC-013] heals 6-letter non-digit PIN", "482910", mergeEnsuredPin("abcdef", "482910"))
        checkEq("[SEC-013] heals 6-space PIN", "482910", mergeEnsuredPin("      ", "482910"))
        checkEq("[SEC-013] heals 6-control-char PIN", "482910", mergeEnsuredPin("\u0000\u0001\u0002\u0003\u0004\u0005", "482910"))
        checkEq("[SEC-013] heals mixed alnum PIN", "482910", mergeEnsuredPin("12345a", "482910"))
        checkEq("[SEC-013] heals Arabic-Indic non-ASCII 6-digit PIN", "482910", mergeEnsuredPin("\u0661\u0662\u0663\u0664\u0665\u0666", "482910"))
        checkEq("[SEC-013] rejects non-digit ensuredPin", "", mergeEnsuredPin("", "abcdef"))
        checkEq("[SEC-013] rejects space-containing ensuredPin", "", mergeEnsuredPin("", "12 456"))
        checkEq("[SEC-013] rejects NUL-containing ensuredPin", "", mergeEnsuredPin("", "\u000012345"))
        checkEq("[SEC-013] rejects corrupt currentPin when ensuredPin also invalid", "", mergeEnsuredPin("abcdef", "zzzzzz"))
        checkEq("[SEC-013] preserves valid 6 ASCII digit PIN over ensuredPin", "019283", mergeEnsuredPin("019283", "482910"))

        // 2. MainActivity.onCreate validates PIN strictly (no length!=6 shortcut)
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        check("[SEC-013] MainActivity.onCreate does not validate PIN by raw .pin.length != 6", !mainSrc.contains(".pin.length != 6"))
        check("[SEC-013] MainActivity.onCreate uses strict 6-digit PIN validation", mainSrc.contains("isValidWebRemotePin("))

        // 3. Live MainFeatureCoordinator & SettingsExtraHelper heal corrupt 6-char non-digit PIN via pinEnsurer()
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "SEC-013")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "SEC-013")
        if (coordCls == null || extraCls == null) return
        try {
            val store1 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val corruptState = LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "abcdef")))
            val stRef1 = AtomicReference(corruptState)
            val coord = instantiateFeatureCoordinator(coordCls, store1, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef1))
            val ensureCalls1 = AtomicInteger(0)
            val shownPin1 = AtomicReference<String?>(null)
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "resumed", true)
            setSvcField(coord, "pinEnsurer", { ensureCalls1.incrementAndGet(); "482910" })
            setSvcField(coord, "webRemoteDialogBuilder", { _: Boolean, _: String, pin: String, _: String, _: String, _: () -> Unit ->
                shownPin1.set(pin); unsafeAllocSvc(Dialog::class.java)
            })
            findMethod42e(coordCls, "openWebRemoteDialog", 0)!!.invoke(coord)
            checkEq("[SEC-013] MainFeatureCoordinator heals corrupt 'abcdef' PIN via pinEnsurer", 1, ensureCalls1.get())
            checkEq("[SEC-013] MainFeatureCoordinator shows healed 6-digit PIN", "482910", shownPin1.get())

            val store2 = LauncherStore(SvcMemPrefs(), legacySp = null)
            val stRef2 = AtomicReference(corruptState)
            val extra = instantiateSettingsExtraHelper(extraCls, store2, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, stRef2))
            val ensureCalls2 = AtomicInteger(0)
            val shownPin2 = AtomicReference<String?>(null)
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "pinEnsurer", { ensureCalls2.incrementAndGet(); "739104" })
            setSvcField(extra, "webRemoteDialogBuilder", { _: Boolean, _: String, pin: String, _: String, _: String, _: () -> Unit ->
                shownPin2.set(pin); unsafeAllocSvc(Dialog::class.java)
            })
            findMethod42e(extraCls, "openWebRemoteDialog", 0)!!.invoke(extra)
            checkEq("[SEC-013] SettingsExtraHelper heals corrupt 'abcdef' PIN via pinEnsurer", 1, ensureCalls2.get())
            checkEq("[SEC-013] SettingsExtraHelper shows healed 6-digit PIN", "739104", shownPin2.get())
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
        }
    }

    private fun testCc7Sec014CitySearchForbiddenUnicodeAndZwsp() {
        val rejectedVectors = listOf(
            "BiDi_RLO" to "\u202EМосква",
            "BiDi_LRI" to "\u2066Казань\u2069",
            "BiDi_LRE" to "\u202AМосква",
            "BiDi_RLE" to "\u202BМосква",
            "BiDi_PDF" to "Мос\u202Cква",
            "BiDi_LRO" to "\u202DМосква",
            "BiDi_RLI" to "\u2067Москва",
            "BiDi_FSI" to "\u2068Москва",
            "C1_NEL" to "Москва\u0085",
            "C1_0080" to "\u0080Казань",
            "C1_009F" to "Каз\u009Fань",
            "LineSep_2028" to "Москва\u2028Казань",
            "ParaSep_2029" to "Москва\u2029",
            "ZWSP_only_2" to "\u200B\u200B",
            "ZWSP_only_4" to "\u200B\u200B\u200B\u200B",
            "ZWSP_plus_1char" to "М\u200B",
            "ZWSP_embedded" to "Мос\u200Bква",
            "BOM_only" to "\uFEFF\uFEFF",
            "BiDi_LRM_RLM" to "\u200E\u200F",
            "BiDi_ALM" to "\u061C\u061C",
            "WordJoiner_only" to "\u2060\u2060",
            "SoftHyphen_only" to "\u00AD\u00AD",
            "Format_ZWNJ_ZWJ_only" to "\u200C\u200D",
            "BrailleBlank_only" to "\u2800\u2800",
            "NBSP_only" to "\u00A0\u00A0",
            "IdeographicSpace_only" to "\u3000\u3000",
            "LoneHighSurrogate" to "\uD800Москва",
            "LoneLowSurrogate" to "Москва\uDC00"
        )
        for ((name, vec) in rejectedVectors) {
            checkEq("[SEC-014] validateCitySearchQuery rejects $name", null, validateCitySearchQuery(vec))
        }
        // Positive golden vectors remain valid
        checkEq("[SEC-014] accepts Москва", "Москва", validateCitySearchQuery("Москва"))
        checkEq("[SEC-014] trims & accepts Санкт-Петербург", "Санкт-Петербург", validateCitySearchQuery("  Санкт-Петербург  "))
        checkEq("[SEC-014] accepts New York", "New York", validateCitySearchQuery("New York"))
        checkEq("[SEC-014] accepts München", "München", validateCitySearchQuery("München"))
        checkEq("[SEC-014] accepts 2-char Уф", "Уф", validateCitySearchQuery(" Уф "))
    }

    private fun testCc7Concurrency010NewIntentSpoofAndResumedDiff(requireAppShell: Boolean) {
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        check("[CONCURRENCY-010] MainActivity.onNewIntent does not eagerly invoke applyNewIntentState inside applyBlackoutDecision args",
            !mainSrc.contains("applyBlackoutDecision(sleepMachine.onNewIntent(hasBlackoutExtra, resumed = resumed), applyNewIntentState("))

        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "CONCURRENCY-010") ?: return
        val procM = findMethod42e(mainCls, "processNewIntent", 2)
        check("[CONCURRENCY-010] MainActivity exposes processNewIntent(hasBlackoutExtra, readStore)", procM != null)
        if (procM == null) return

        val s1 = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.DOCK, ambientTimeoutMin = 5, clockStyle = AmbientClockStyle.THIN),
            layout = AppsLayoutState(dockOrder = listOf("a")),
            features = FeatureState(weather = WeatherConfig("Москва", 55.75, 37.62), wol = WolTarget(mac = ""))
        )
        val s2 = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.GRID, ambientTimeoutMin = 15, clockStyle = AmbientClockStyle.ANALOG),
            layout = AppsLayoutState(dockOrder = listOf("b", "a")),
            features = FeatureState(weather = WeatherConfig("Казань", 55.79, 49.10), wol = WolTarget(mac = "02:11:22:33:44:55"))
        )

        val act = unsafeAllocSvc(mainCls)
        val machine = SleepBlackoutMachine(requireArmedGate = true, onUserWakeHook = {})
        val reconciled = CopyOnWriteArrayList<Pair<LauncherState, LauncherState>>()
        setSvcField(act, "sleepMachine", machine)
        setSvcField(act, "state", s1)
        setSvcField(act, "resumed", true)
        val hasHook = setSvcField(act, "resumedStateReconciler", { prev: LauncherState, next: LauncherState ->
            reconciled.add(prev to next); Unit
        })
        check("[CONCURRENCY-010] MainActivity exposes resumedStateReconciler hook for resumed diff reconciliation", hasHook)

        // 1. Rejected spoofed blackout intent (dec.handled==false) MUST NOT read store or mutate state
        val storeReads = AtomicInteger(0)
        val decSpoof = procM.invoke(act, true, { storeReads.incrementAndGet(); s2 }) as BlackoutDecision
        checkEq("[CONCURRENCY-010] spoofed blackout returns handled=false", false, decSpoof.handled)
        checkEq("[CONCURRENCY-010] spoofed blackout does not read store or mutate state", 0, storeReads.get())
        checkEq("[CONCURRENCY-010] spoofed blackout leaves MainActivity.state untouched (S1)", s1, getSvcField(act, "state"))
        checkEq("[CONCURRENCY-010] spoofed blackout triggers 0 reconciliations", 0, reconciled.size)

        // 2. Resumed HOME intent with queued RemoteEvent.STATE_CHANGED mutation S1->S2 reconciles ALL diffs
        val decHome = procM.invoke(act, false, { storeReads.incrementAndGet(); s2 }) as BlackoutDecision
        checkEq("[CONCURRENCY-010] resumed normal HOME handled", true, decHome.handled && decHome.homePressed)
        checkEq("[CONCURRENCY-010] resumed HOME updates MainActivity.state to S2", s2, getSvcField(act, "state"))
        checkEq("[CONCURRENCY-010] resumed HOME invokes diff reconciler for S1->S2", 1, reconciled.size)
        if (reconciled.isNotEmpty()) {
            val (rp, rn) = reconciled[0]
            val plan = planRemoteEvent(RemoteEvent.STATE_CHANGED, rp, rn, resumed = true, inAmbientMode = false)
            checkEq("[CONCURRENCY-010] reconciled diff captures forceMode", true, plan.forceMode)
            checkEq("[CONCURRENCY-010] reconciled diff captures resetAmbientTimer", true, plan.resetAmbientTimer)
            checkEq("[CONCURRENCY-010] reconciled diff captures forceWeatherRefresh", true, plan.forceWeatherRefresh)
            checkEq("[CONCURRENCY-010] reconciled diff captures needsFullAppReload (WOL)", true, plan.needsFullAppReload)
            checkEq("[CONCURRENCY-010] reconciled diff captures syncWallpaper & pushWidgets", true, plan.syncWallpaper && plan.pushWidgets)
        }

        // 3. Paused HOME intent preserves prevState for onResume() diff and does NOT reconcile while paused
        reconciled.clear()
        setSvcField(act, "state", s1)
        setSvcField(act, "resumed", false)
        val decPaused = procM.invoke(act, false, { s2 }) as BlackoutDecision
        checkEq("[CONCURRENCY-010] paused HOME handled", true, decPaused.handled)
        checkEq("[CONCURRENCY-010] paused HOME preserves prevState S1", s1, getSvcField(act, "state"))
        checkEq("[CONCURRENCY-010] paused HOME defers reconciliation to onResume", 0, reconciled.size)

        // 4. Legitimately armed blackout while resumed succeeds
        machine.armInternalBlackout()
        setSvcField(act, "resumed", true)
        val decLegit = procM.invoke(act, true, { s2 }) as BlackoutDecision
        checkEq("[CONCURRENCY-010] legit armed blackout handled=true & blackout=true", true, decLegit.handled && decLegit.blackout)
    }

    private fun testCc7Concurrency011PartialAppLoadGenAndColdBoot(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "CONCURRENCY-011")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-011")
        if (mainCls == null || coordCls == null) return

        val applyLoadedM = findMethod42e(mainCls, "applyLoadedAppsResult", 6)
        check("[CONCURRENCY-011] MainActivity exposes applyLoadedAppsResult(gen, seq, wol, loaded, queryComplete, preservePkg)", applyLoadedM != null)
        if (applyLoadedM == null) return

        val store = LauncherStore(SvcMemPrefs(), legacySp = null)
        val bootSt = store.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.tv.partial", lastHandledBootId = "prev-boot")) }
        val stRef = AtomicReference(bootSt)
        val bootIdCalls = AtomicInteger(0)
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef))
        setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord, "bootIdReader", { bootIdCalls.incrementAndGet(); "fresh-boot-011" })
        setSvcField(coord, "uptimeClockMs", { 5_000L })
        setSvcField(coord, "activityAliveCheck", { true })
        setSvcField(coord, "resumed", true)

        val act = unsafeAllocSvc(mainCls)
        val tracker = AppRefreshTracker()
        setSvcField(act, "appRefresh", tracker)
        setSvcField(act, "state", bootSt)
        setSvcField(act, "allApps", emptyList<AppEntry>())
        setSvcField(act, "features", coord)

        val wol1 = WolTarget(mac = "02:00:00:00:00:01")
        val wol2 = WolTarget(mac = "02:00:00:00:00:02")
        val t1 = tracker.beginRefresh(onlyIfChanged = false, wol = wol1, hasApps = false)
        val t2 = tracker.beginRefresh(onlyIfChanged = false, wol = wol2, hasApps = false)

        val staleApp = AppEntry("org.stale.app", "Main", "Stale", true, 1L)
        val currentApp = AppEntry("org.tv.partial", "Main", "PartialTV", true, 2L)

        // 1. Superseded stale partial load (t1.gen) MUST be rejected and NEVER populate allApps or trigger cold-boot
        val appliedStale = applyLoadedM.invoke(act, t1.gen, 1, wol1, listOf(staleApp), false, null) as Boolean
        checkEq("[CONCURRENCY-011] superseded stale partial load rejected", false, appliedStale)
        checkEq("[CONCURRENCY-011] allApps remains empty after stale partial load", emptyList<AppEntry>(), getSvcField(act, "allApps"))
        checkEq("[CONCURRENCY-011] stale partial load does not trigger cold-boot check", 0, bootIdCalls.get())

        // 2. Current partial load (t2.gen) populates allApps AND triggers cold-boot auto-launch check!
        val appliedCur = applyLoadedM.invoke(act, t2.gen, 2, wol2, listOf(currentApp), false, null) as Boolean
        checkEq("[CONCURRENCY-011] current partial load accepted when allApps empty", true, appliedCur)
        checkEq("[CONCURRENCY-011] allApps updated by current partial load", listOf(currentApp), getSvcField(act, "allApps"))
        checkEq("[CONCURRENCY-011] partial load leaves lastPkgSeq=-1 so next resume retries full query", -1, tracker.lastPkgSeq)
        checkEq("[CONCURRENCY-011] current partial load invokes triggerColdBootCheck()", 1, bootIdCalls.get())
        checkEq("[CONCURRENCY-011] cold-boot countdown armed for org.tv.partial", "org.tv.partial", getSvcField(coord, "bootPendingPkg"))

        // 3. Subsequent partial load when allApps is already non-empty does NOT clobber allApps
        val t3 = tracker.beginRefresh(onlyIfChanged = false, wol = wol2, hasApps = true)
        val appliedDup = applyLoadedM.invoke(act, t3.gen, 3, wol2, listOf(staleApp), false, null) as Boolean
        checkEq("[CONCURRENCY-011] partial load ignored once allApps already non-empty", false, appliedDup)
        checkEq("[CONCURRENCY-011] existing allApps preserved", listOf(currentApp), getSvcField(act, "allApps"))
    }

    private fun testCc7Bug019OnlineRecoveryColdStartAndBackoffOverflow(requireAppShell: Boolean) {
        val gateCls = loadAppShellClass("com.will.ambienthome.OnlineRecoveryGate", requireAppShell, "BUG-019") ?: return
        val ctor = gateCls.declaredConstructors.first { it.parameterCount == 1 }.apply { isAccessible = true }
        val markFailM = findMethod42e(gateCls, "markFetchFailed", 2)!!
        val onReadM = findMethod42e(gateCls, "onStatusRead", 5)!!

        // 1. Cold-start fetch failure BEFORE first debounced status read recovers immediately once WAN validates
        val g1 = ctor.newInstance(900_000L)
        val tr1 = ConnectivityRecoveryTracker()
        markFailM.invoke(g1, 50L, tr1)
        checkEq("[BUG-019] first validated-online read with pendingRetry && dataMissing recovers immediately", true, onReadM.invoke(g1, true, true, true, 400L, tr1))
        checkEq("[BUG-019] second steady-online read after cold recovery does not re-fire", false, onReadM.invoke(g1, true, true, true, 5_000L, tr1))

        // 2. Normal online cold start WITHOUT prior failure still returns false (no duplicate cold-start storm)
        val gNormal = ctor.newInstance(900_000L)
        val trNormal = ConnectivityRecoveryTracker()
        checkEq("[BUG-019] normal cold online start without failure stays false", false, onReadM.invoke(gNormal, true, true, true, 400L, trNormal))

        // 3. Clock regression (nowElapsedMs < lastFailureElapsedMs) MUST fail closed (never bypass 15m backoff)
        val gReg = ctor.newInstance(900_000L)
        val trReg = ConnectivityRecoveryTracker()
        checkEq("[BUG-019] prime steady online", false, onReadM.invoke(gReg, true, true, false, 10_000L, trReg))
        markFailM.invoke(gReg, 10_000L, trReg)
        checkEq("[BUG-019] regressed clock now=5000 < fail=10000 fails closed (false)", false, onReadM.invoke(gReg, true, true, true, 5_000L, trReg))
        checkEq("[BUG-019] backoff remains armed and fires once real 15m elapses", true, onReadM.invoke(gReg, true, true, true, 10_000L + 900_000L, trReg))

        // 4. Signed Long subtraction overflow MUST fail closed (never bypass 15m backoff)
        val overflowPairs = listOf(
            (Long.MIN_VALUE + 1L) to 1_000L,
            Long.MIN_VALUE to 1_000L,
            (-5_000L) to Long.MAX_VALUE
        )
        for ((failTs, nowTs) in overflowPairs) {
            val gOv = ctor.newInstance(900_000L)
            val trOv = ConnectivityRecoveryTracker()
            onReadM.invoke(gOv, true, true, false, 0L, trOv)
            markFailM.invoke(gOv, failTs, trOv)
            checkEq("[BUG-019] overflow delta (fail=$failTs, now=$nowTs) fails closed", false, onReadM.invoke(gOv, true, true, true, nowTs, trOv))
        }
    }

    private fun testCc7Concurrency012WebRemoteStatusSlotAtomicity(requireAppShell: Boolean) {
        val slotCls = loadAppShellClass("com.will.ambienthome.WebRemoteStatusSlot", requireAppShell, "CONCURRENCY-012") ?: return
        val slotObj = slotCls.getDeclaredField("INSTANCE").get(null)
        val attachM = findMethod42e(slotCls, "attach", 1)!!
        val detachM = findMethod42e(slotCls, "detach", 1)!!
        val svcListenerField = LanWebRemoteService::class.java.getDeclaredField("statusListener").apply { isAccessible = true }

        val lA: (LanWebRemoteService.ServerStatus) -> Unit = { _ -> }
        val lB: (LanWebRemoteService.ServerStatus) -> Unit = { _ -> }
        try {
            // Stress Race 1: Thread B detaches lB concurrently with Thread A attaching lA -> MUST ALWAYS end with statusListener === lA!
            // Uses 2 persistent barrier-synchronized daemon threads (tightest race collision, zero 6000-thread OS churn).
            var clobberedToNull = 0
            var wrongListener = 0
            val latchTimeouts = AtomicInteger(0)
            val rounds1 = 2_000
            val startBar1 = CyclicBarrier(3)
            val endBar1 = CyclicBarrier(3)
            val tB1 = Thread {
                for (i in 0 until rounds1) {
                    try {
                        if (startBar1.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                        detachM.invoke(slotObj, lB)
                        if (endBar1.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); return@Thread }
                }
            }.apply { isDaemon = true; start() }
            val tA1 = Thread {
                for (i in 0 until rounds1) {
                    try {
                        if (startBar1.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                        attachM.invoke(slotObj, lA)
                        if (endBar1.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); return@Thread }
                }
            }.apply { isDaemon = true; start() }
            try {
                for (i in 0 until rounds1) {
                    attachM.invoke(slotObj, lB)
                    try {
                        if (startBar1.await(3, TimeUnit.SECONDS) < 0 || endBar1.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); break }
                    val live = svcListenerField.get(null)
                    if (live == null) clobberedToNull++ else if (live !== lA) wrongListener++
                }
            } finally {
                tA1.join(1_000L); tB1.join(1_000L)
                if (tA1.isAlive) tA1.interrupt()
                if (tB1.isAlive) tB1.interrupt()
            }
            checkEq("[CONCURRENCY-012] 2000-round concurrent attach(A)/detach(B) clobberedToNull == 0", 0, clobberedToNull)
            checkEq("[CONCURRENCY-012] 2000-round concurrent attach(A)/detach(B) wrongListener == 0", 0, wrongListener)

            // Stress Race 2: Concurrent attach(A) vs attach(B) never leaves activeOwner diverged from LanWebRemoteService.statusListener!
            val ownerField = slotCls.declaredFields.firstOrNull { it.name == "activeOwner" }?.apply { isAccessible = true }
            var diverged = 0
            val rounds2 = 1_000
            val startBar2 = CyclicBarrier(3)
            val endBar2 = CyclicBarrier(3)
            val tA2 = Thread {
                for (i in 0 until rounds2) {
                    try {
                        if (startBar2.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                        attachM.invoke(slotObj, lA)
                        if (endBar2.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); return@Thread }
                }
            }.apply { isDaemon = true; start() }
            val tB2 = Thread {
                for (i in 0 until rounds2) {
                    try {
                        if (startBar2.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                        attachM.invoke(slotObj, lB)
                        if (endBar2.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); return@Thread }
                }
            }.apply { isDaemon = true; start() }
            try {
                for (i in 0 until rounds2) {
                    try {
                        if (startBar2.await(3, TimeUnit.SECONDS) < 0 || endBar2.await(3, TimeUnit.SECONDS) < 0) latchTimeouts.incrementAndGet()
                    } catch (_: Throwable) { latchTimeouts.incrementAndGet(); break }
                    val rawOwner = ownerField?.get(slotObj)
                    val owner = if (rawOwner is AtomicReference<*>) rawOwner.get() else rawOwner
                    val live = svcListenerField.get(null)
                    if (owner !== live || (live !== lA && live !== lB)) diverged++
                }
            } finally {
                tA2.join(1_000L); tB2.join(1_000L)
                if (tA2.isAlive) tA2.interrupt()
                if (tB2.isAlive) tB2.interrupt()
            }
            checkEq("[CONCURRENCY-012] 1000-round concurrent attach(A)/attach(B) owner/listener divergence == 0", 0, diverged)
            checkEq("[CONCURRENCY-012] stress latch timeouts == 0", 0, latchTimeouts.get())

            // Final cleanup detach leaves both null
            detachM.invoke(slotObj, lA)
            detachM.invoke(slotObj, lB)
            checkEq("[CONCURRENCY-012] final detach clears LanWebRemoteService.statusListener", null, svcListenerField.get(null))
        } finally {
            detachM.invoke(slotObj, lA)
            detachM.invoke(slotObj, lB)
            LanWebRemoteService.setStatusListener(null)
        }
    }

    private fun testCc7Bug021WeatherResumeBackoffTtlAndDisable(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "BUG-021") ?: return
        val origClock = WeatherClient.elapsedClockMs
        val origWall = WeatherClient.wallClockMs
        WeatherClient.clearCacheForTest()
        try {
            val nowRef = AtomicReference(100_000L)
            WeatherClient.elapsedClockMs = { nowRef.get() }
            WeatherClient.wallClockMs = { 1_700_000_000_000L }

            val cfg = WeatherConfig("Москва", 55.7558, 37.6173)
            val sampleJson = """{"current":{"temperature_2m":12.0,"apparent_temperature":10.0,"weather_code":0,"wind_speed_10m":5.0,"is_day":1,"relative_humidity_2m":50},"hourly":{"time":[],"temperature_2m":[],"weather_code":[]},"daily":{"time":[],"temperature_2m_max":[],"temperature_2m_min":[],"weather_code":[]}}"""

            // Case 1: 15m failure backoff preserved across onPause -> onResume (20s later -> ~881.5s, NOT 2701.5s!)
            val st1 = AtomicReference(LauncherState(features = FeatureState(weather = cfg)))
            val delays1 = CopyOnWriteArrayList<Long>()
            val coord1 = instantiateFeatureCoordinator(coordCls, LauncherStore(SvcMemPrefs(), null), { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
            setSvcField(coord1, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord1, "mainDelayedPoster", { _: Runnable, d: Long -> delays1.add(d); true })
            setSvcField(coord1, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord1, "elapsedClockMs", { nowRef.get() })
            setSvcField(coord1, "activityAliveCheck", { true })
            setSvcField(coord1, "weatherFetcher", { c: WeatherConfig, f: Boolean -> WeatherClient.fetchForecastDetailedWith(c, f) { null } })

            findMethod42e(coordCls, "onResume", 1)!!.invoke(coord1, false)
            checkEq("[BUG-021] WeatherClient entered 15m backoff after NETWORK fail", true, WeatherClient.isInFailureBackoff(cfg, 100_000L))
            val delayAfterFail = delays1.lastOrNull() ?: -1L
            check("[BUG-021] initial onResume after fail preserves 15m backoff (got=$delayAfterFail)", delayAfterFail in 899_000L..905_000L)

            findMethod42e(coordCls, "onPause", 0)!!.invoke(coord1)
            delays1.clear()
            nowRef.set(120_000L) // 20s elapsed -> 880_000ms remaining!
            findMethod42e(coordCls, "onResume", 1)!!.invoke(coord1, false)
            val delayAfterResume = delays1.lastOrNull() ?: -1L
            check("[BUG-021] pause/resume preserves remaining 15m backoff (~881500ms, got=$delayAfterResume)", delayAfterResume in 879_000L..885_000L)

            // Case 2: Fresh coordinator onResume with 40m-old cached weather schedules ~5m remaining TTL (NOT 45m / 85m!)
            WeatherClient.clearCacheForTest()
            nowRef.set(100_000L)
            val freshRes = WeatherClient.fetchForecastDetailedWith(cfg, force = true) { sampleJson }
            checkEq("[BUG-021] primed WeatherClient cache", true, freshRes.isFresh)
            nowRef.set(100_000L + 40L * 60_000L) // 40m old -> 5m = 300_000ms remaining
            val st2 = AtomicReference(LauncherState(features = FeatureState(weather = cfg)))
            val delays2 = CopyOnWriteArrayList<Long>()
            val coord2 = instantiateFeatureCoordinator(coordCls, LauncherStore(SvcMemPrefs(), null), { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st2))
            setSvcField(coord2, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord2, "mainDelayedPoster", { _: Runnable, d: Long -> delays2.add(d); true })
            setSvcField(coord2, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord2, "elapsedClockMs", { nowRef.get() })
            setSvcField(coord2, "activityAliveCheck", { true })
            findMethod42e(coordCls, "onResume", 1)!!.invoke(coord2, false)
            val delayCached = delays2.lastOrNull() ?: -1L
            check("[BUG-021] fresh coordinator honors remaining 5m cache TTL (~301500ms, got=$delayCached)", delayCached in 299_000L..305_000L)

            // Case 3: Disabled weather schedules 0 periodic timers
            val st3 = AtomicReference(LauncherState(features = FeatureState(weather = WeatherConfig())))
            val delays3 = CopyOnWriteArrayList<Long>()
            val coord3 = instantiateFeatureCoordinator(coordCls, LauncherStore(SvcMemPrefs(), null), { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st3))
            setSvcField(coord3, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord3, "mainDelayedPoster", { _: Runnable, d: Long -> delays3.add(d); true })
            setSvcField(coord3, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord3, "elapsedClockMs", { nowRef.get() })
            setSvcField(coord3, "activityAliveCheck", { true })
            findMethod42e(coordCls, "onResume", 1)!!.invoke(coord3, false)
            checkEq("[BUG-021] disabled weather schedules 0 periodic timers", 0, delays3.size)

            // Case 4: Disabling weather clears weatherSnapshotCfg, lastWeatherFetchedElapsedMs, and cancels timer
            val removed4 = AtomicInteger(0)
            setSvcField(coord2, "mainCallbacksRemover", { _: Runnable -> removed4.incrementAndGet(); Unit })
            setSvcField(coord2, "lastWeatherFetchedElapsedMs", 2_500_000L)
            st2.set(LauncherState(features = FeatureState(weather = WeatherConfig())))
            findMethod42e(coordCls, "refreshWeatherIfDue", 1)!!.invoke(coord2, false)
            checkEq("[BUG-021] disable clears weatherSnapshot", null, getSvcField(coord2, "weatherSnapshot"))
            checkEq("[BUG-021] disable clears weatherSnapshotCfg", null, getSvcField(coord2, "weatherSnapshotCfg"))
            checkEq("[BUG-021] disable resets lastWeatherFetchedElapsedMs to 0", 0L, getSvcField(coord2, "lastWeatherFetchedElapsedMs"))
            check("[BUG-021] disable removes pending weatherRefreshTask", removed4.get() >= 1)
        } finally {
            WeatherClient.clearCacheForTest()
            WeatherClient.elapsedClockMs = origClock
            WeatherClient.wallClockMs = origWall
        }
    }

    private fun testCc7Concurrency014NotifPermissionResultDetach(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "CONCURRENCY-014")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-014")
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "CONCURRENCY-014")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-014")
        if (mainCls == null || coordCls == null || setCls == null || extraCls == null) return

        val svcListenerField = LanWebRemoteService::class.java.getDeclaredField("statusListener").apply { isAccessible = true }
        val mainSrc = readLauncherSrc42e("src/com/will/ambienthome/MainActivity.kt")
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        try {
            // Part A: MainActivity overrides onRequestPermissionsResult & forwards REQ_NOTIF_PERM (3088) -> MainFeatureCoordinator clears awaitingNotifPermission -> onPause detaches!
            val mainPermM = mainCls.declaredMethods.firstOrNull { it.name == "onRequestPermissionsResult" && it.parameterCount == 3 }
            val mainHandleM = findMethod42e(mainCls, "handlePermissionResult", 1)
            val coordPermM = findMethod42e(coordCls, "onRequestPermissionsResult", 1)
            check("[CONCURRENCY-014] MainActivity overrides onRequestPermissionsResult(3 args)", mainPermM != null)
            check("[CONCURRENCY-014] MainActivity forwards onRequestPermissionsResult -> handlePermissionResult", mainSrc.contains("handlePermissionResult(requestCode)"))
            check("[CONCURRENCY-014] MainActivity exposes handlePermissionResult(Int) & MainFeatureCoordinator exposes onRequestPermissionsResult(Int)", mainHandleM != null && coordPermM != null)
            if (mainHandleM != null && coordPermM != null) {
                val store1 = LauncherStore(SvcMemPrefs(), null)
                val st1 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456"))))
                val coord = instantiateFeatureCoordinator(coordCls, store1, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
                setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
                setSvcField(coord, "activityAliveCheck", { true })
                setSvcField(coord, "resumed", true)
                setSvcField(coord, "awaitingNotifPermission", true)
                setSvcField(coord, "awaitingWebRemoteStatus", true)
                findMethod42e(coordCls, "attachOwnedStatusListener", 0)!!.invoke(coord)
                check("[CONCURRENCY-014] MainFeatureCoordinator listener attached before denial", svcListenerField.get(null) != null)

                val mainAct = unsafeAllocSvc(mainCls)
                setSvcField(mainAct, "features", coord)
                // Unrelated requestCode must NOT clear awaitingNotifPermission
                mainHandleM.invoke(mainAct, 2001)
                checkEq("[CONCURRENCY-014] MainActivity unrelated requestCode preserves awaitingNotifPermission", true, getSvcField(coord, "awaitingNotifPermission"))

                // REQ_NOTIF_PERM (3088) denial without pause/resume MUST clear awaitingNotifPermission
                mainHandleM.invoke(mainAct, 3088)
                checkEq("[CONCURRENCY-014] MainActivity handlePermissionResult(3088) clears awaitingNotifPermission", false, getSvcField(coord, "awaitingNotifPermission"))

                findMethod42e(coordCls, "onPause", 0)!!.invoke(coord)
                checkEq("[CONCURRENCY-014] MainFeatureCoordinator.onPause detaches ownedStatusListener after denial", null, getSvcField(coord, "ownedStatusListener"))
                checkEq("[CONCURRENCY-014] LanWebRemoteService singleton has 0 leaked listener (MainActivity)", null, svcListenerField.get(null))
            }

            // Part B: SettingsActivity forwards onRequestPermissionsResult(3088) -> SettingsExtraHelper clears awaitingNotifPermission -> onPause detaches!
            val setPermM = setCls.declaredMethods.firstOrNull { it.name == "onRequestPermissionsResult" && it.parameterCount == 3 }
            val setHandleM = findMethod42e(setCls, "handlePermissionResult", 1)
            val extraPermM = findMethod42e(extraCls, "onRequestPermissionsResult", 1)
            check("[CONCURRENCY-014] SettingsActivity overrides onRequestPermissionsResult(3 args)", setPermM != null)
            check("[CONCURRENCY-014] SettingsActivity forwards onRequestPermissionsResult -> handlePermissionResult", setSrc.contains("handlePermissionResult(requestCode)"))
            check("[CONCURRENCY-014] SettingsActivity exposes handlePermissionResult(Int) & SettingsExtraHelper exposes onRequestPermissionsResult(Int)", setHandleM != null && extraPermM != null)
            if (setHandleM != null && extraPermM != null) {
                val store2 = LauncherStore(SvcMemPrefs(), null)
                val st2 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456"))))
                val extra = instantiateSettingsExtraHelper(extraCls, store2, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st2))
                setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(extra, "activityAliveCheck", { true })
                setSvcField(extra, "awaitingNotifPermission", true)
                findMethod42e(extraCls, "attachWebRemoteStatusListenerForToggle", 0)!!.invoke(extra)
                check("[CONCURRENCY-014] SettingsExtraHelper listener attached before denial", svcListenerField.get(null) != null)

                val setAct = unsafeAllocSvc(setCls)
                setSvcField(setAct, "extraHelper", extra)
                // Unrelated requestCode must NOT clear awaitingNotifPermission
                setHandleM.invoke(setAct, 9999)
                checkEq("[CONCURRENCY-014] SettingsActivity unrelated requestCode preserves awaitingNotifPermission", true, getSvcField(extra, "awaitingNotifPermission"))

                setHandleM.invoke(setAct, 3088)
                checkEq("[CONCURRENCY-014] SettingsActivity handlePermissionResult(3088) clears awaitingNotifPermission", false, getSvcField(extra, "awaitingNotifPermission"))

                findMethod42e(extraCls, "onPause", 0)!!.invoke(extra)
                checkEq("[CONCURRENCY-014] SettingsExtraHelper.onPause detaches ownedStatusListener after denial", null, getSvcField(extra, "ownedStatusListener"))
                checkEq("[CONCURRENCY-014] LanWebRemoteService singleton has 0 leaked listener (SettingsActivity)", null, svcListenerField.get(null))
            }
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
        }
    }

    private fun testCc7Concurrency015ColdBootExceptionAndPostMainAbort(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-015") ?: return
        val checkM = findMethod42e(coordCls, "checkColdBootAutoLaunch", 2)!!

        // 1. Transient bootIdReader exception releases activeToken so retry succeeds!
        val store1 = LauncherStore(SvcMemPrefs(), null)
        val st1 = AtomicReference(store1.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(true, "org.tv.boot15", "old-boot")) })
        val ioCalls1 = AtomicInteger(0)
        val coord1 = instantiateFeatureCoordinator(coordCls, store1, { r -> ioCalls1.incrementAndGet(); try { r() } catch (_: Throwable) {}; true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
        val shouldThrow = AtomicBoolean(true)
        setSvcField(coord1, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(coord1, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord1, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord1, "uptimeClockMs", { 1_000L })
        setSvcField(coord1, "activityAliveCheck", { true })
        setSvcField(coord1, "resumed", true)
        setSvcField(coord1, "bootIdReader", {
            if (shouldThrow.get()) throw RuntimeException("transient procfs EIO") else "new-boot-15"
        })
        checkM.invoke(coord1, true, { p: String -> "Label:$p" })
        val tracker1 = getSvcField(coord1, "bootTracker") as ColdBootLaunchTracker
        checkEq("[CONCURRENCY-015] activeToken released after bootIdReader exception", 0L, getSvcField(tracker1, "activeToken"))

        shouldThrow.set(false)
        checkM.invoke(coord1, true, { p: String -> "Label:$p" })
        checkEq("[CONCURRENCY-015] retry after transient bootIdReader error runs IO", 2, ioCalls1.get())
        checkEq("[CONCURRENCY-015] retry starts cold-boot countdown", "org.tv.boot15", getSvcField(coord1, "bootPendingPkg"))

        // 2. Failed postMain (returns false) releases activeToken so subsequent retry succeeds!
        val store2 = LauncherStore(SvcMemPrefs(), null)
        val st2 = AtomicReference(store2.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(true, "org.tv.boot15b", "old-boot")) })
        val allowPost = AtomicBoolean(false)
        val coord2 = instantiateFeatureCoordinator(coordCls, store2, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st2))
        setSvcField(coord2, "mainPoster", { r: Runnable -> if (allowPost.get()) { r.run(); true } else false })
        setSvcField(coord2, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord2, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord2, "uptimeClockMs", { 1_000L })
        setSvcField(coord2, "activityAliveCheck", { true })
        setSvcField(coord2, "resumed", true)
        setSvcField(coord2, "bootIdReader", { "new-boot-15b" })

        checkM.invoke(coord2, true, { p: String -> "Label:$p" })
        val tracker2 = getSvcField(coord2, "bootTracker") as ColdBootLaunchTracker
        checkEq("[CONCURRENCY-015] activeToken released after postMain returns false (due)", 0L, getSvcField(tracker2, "activeToken"))

        allowPost.set(true)
        checkM.invoke(coord2, true, { p: String -> "Label:$p" })
        checkEq("[CONCURRENCY-015] retry after failed postMain starts countdown", "org.tv.boot15b", getSvcField(coord2, "bootPendingPkg"))

        // 3. Failed postMain on not-due bootId also releases activeToken cleanly
        val store3 = LauncherStore(SvcMemPrefs(), null)
        val st3 = AtomicReference(store3.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(true, "org.tv.boot15c", "same-boot")) })
        val coord3 = instantiateFeatureCoordinator(coordCls, store3, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st3))
        setSvcField(coord3, "mainPoster", { _: Runnable -> false })
        setSvcField(coord3, "activityAliveCheck", { true })
        setSvcField(coord3, "resumed", true)
        setSvcField(coord3, "bootIdReader", { "same-boot" })
        checkM.invoke(coord3, true, { p: String -> p })
        val tracker3 = getSvcField(coord3, "bootTracker") as ColdBootLaunchTracker
        checkEq("[CONCURRENCY-015] activeToken released after postMain returns false (not-due)", 0L, getSvcField(tracker3, "activeToken"))
    }

    private fun testCc7Concurrency016EjectSaveWolGatesDedupAndNetRunner(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-016") ?: return
        val ioQueue = CopyOnWriteArrayList<() -> Unit>()
        val netQueue = CopyOnWriteArrayList<() -> Unit>()
        val mainQueue = CopyOnWriteArrayList<Runnable>()
        val toasts = CopyOnWriteArrayList<String>()
        val nowRef = AtomicReference(10_000L)
        val dailyFile = File("daily_test.jpg")

        val store = LauncherStore(SvcMemPrefs(), null)
        val stRef = AtomicReference(LauncherState(features = FeatureState(wol = WolTarget(mac = "02:11:22:33:44:55"))))
        val cbIface = Class.forName("${coordCls.name}\$Callbacks")
        val cb = Proxy.newProxyInstance(coordCls.classLoader, arrayOf(cbIface)) { _, method, args ->
            when (method.name) {
                "currentState" -> stRef.get()
                "currentStatus" -> SystemStatus(wifiConnected = true, ip = "192.168.50.50", ssid = "Home5G")
                "isNightNow", "isBlackoutActive" -> false
                "currentDailyWallpaperFile" -> dailyFile
                "onStateMutated" -> { stRef.set(args[0] as LauncherState); Unit }
                else -> Unit
            }
        }
        val coord = instantiateFeatureCoordinator(
            coordCls, store,
            ioRunner = { r -> ioQueue.add(r); true },
            netRunner = { r -> netQueue.add(r); true },
            callbacksProxy = cb
        )
        val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))
        val storageOpens = AtomicInteger(0)
        val storageOpenReturn = AtomicBoolean(false)
        val ejectResult = AtomicReference(RootBridgeClient.BridgeResult(false, "bridge_not_running"))
        val wolCalls = AtomicInteger(0)
        val saveCalls = AtomicInteger(0)

        setSvcField(coord, "mainPoster", { r: Runnable -> mainQueue.add(r); true })
        setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord, "elapsedClockMs", { nowRef.get() })
        setSvcField(coord, "activityAliveCheck", { true })
        setSvcField(coord, "appContextProvider", { ctx })
        setSvcField(coord, "resumed", true)
        setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })
        val hasEjectSeams = setSvcField(coord, "usbEjector", { _: Context, _: String -> ejectResult.get() }) &&
            setSvcField(coord, "storageSettingsOpener", { _: Context -> storageOpens.incrementAndGet(); storageOpenReturn.get() }) &&
            setSvcField(coord, "wolSender", { _: WolTarget, _: String -> wolCalls.incrementAndGet(); WolSender.WolResult(true, "WOL отправлен") }) &&
            setSvcField(coord, "dailyWallpaperSaver", { _: Context, f: File -> saveCalls.incrementAndGet(); f })
        check("[CONCURRENCY-016] MainFeatureCoordinator exposes eject/storage/wol/save seams", hasEjectSeams)

        val ejectM = findMethod42e(coordCls, "ejectUsb", 1)
        val saveM = findMethod42e(coordCls, "saveDailyWallpaper", 1)
        val performM = findMethod42e(coordCls, "perform", 1)!!
        val pauseM = findMethod42e(coordCls, "onPause", 0)!!
        val wolAction = Class.forName("${coordCls.name}\$Action").enumConstants!!.first { (it as Enum<*>).name == "WOL" }

        // Pre-seam behavioral check: WOL MUST dispatch onto netRunner (NOT ioRunner) & dedup in-flight!
        performM.invoke(coord, wolAction)
        checkEq("[CONCURRENCY-016] WOL does NOT block localIo (ioRunner count == 0)", 0, ioQueue.size)
        checkEq("[CONCURRENCY-016] WOL dispatches UDP I/O on netRunner (count == 1)", 1, netQueue.size)
        performM.invoke(coord, wolAction) // rapid click while in-flight
        checkEq("[CONCURRENCY-016] WOL dedups rapid click while in-flight", 1, netQueue.size)
        if (!hasEjectSeams || ejectM == null || saveM == null) return

        // Complete the queued WOL from above and verify toast + cooldown rate-limit + pause invalidation
        netQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-016] WOL emits result toast on resumed completion", 1, toasts.size)
        nowRef.set(10_200L)
        performM.invoke(coord, wolAction)
        checkEq("[CONCURRENCY-016] WOL rate-limits rapid click within cooldown", 0, netQueue.size)
        nowRef.set(13_000L)
        toasts.clear()
        performM.invoke(coord, wolAction)
        checkEq("[CONCURRENCY-016] WOL allowed after cooldown expires", 1, netQueue.size)
        pauseM.invoke(coord)
        setSvcField(coord, "resumed", true)
        netQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-016] stale pre-pause WOL suppresses toast after resume", 0, toasts.size)

        // 1. ejectUsb: dedups rapid click, invalidates across pause/resume (no foreground hijack!), and toasts when openStorageSettings fails
        toasts.clear(); ioQueue.clear(); netQueue.clear()
        val vol = UsbVolumeInfo("public:8,1", "USB_DRIVE")
        ejectM.invoke(coord, vol)
        ejectM.invoke(coord, vol) // rapid duplicate click
        checkEq("[CONCURRENCY-016] ejectUsb dedups rapid duplicate clicks", 1, ioQueue.size)
        pauseM.invoke(coord)
        setSvcField(coord, "resumed", true)
        ioQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-016] stale pre-pause ejectUsb NEVER opens Storage Settings on resume", 0, storageOpens.get())
        checkEq("[CONCURRENCY-016] stale pre-pause ejectUsb emits 0 toasts", 0, toasts.size)

        // Fresh eject failure when openStorageSettings() returns false -> MUST show fallback error toast!
        ejectM.invoke(coord, vol)
        checkEq("[CONCURRENCY-016] fresh ejectUsb queued after pause cleared in-flight", 1, ioQueue.size)
        ioQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-016] failed eject attempts openStorageSettings", 1, storageOpens.get())
        check("[CONCURRENCY-016] failed openStorageSettings emits fallback error toast ($toasts)", toasts.any { it.contains("хранилищ", ignoreCase = true) || it.contains("Не удалось", ignoreCase = true) })

        // 2. saveDailyWallpaper: dedups rapid click, invokes onResult(false) on dedup, suppresses stale pre-pause completion
        toasts.clear()
        val cb1 = AtomicReference<Boolean?>(null)
        val cb2 = AtomicReference<Boolean?>(null)
        saveM.invoke(coord, { ok: Boolean -> cb1.set(ok); Unit })
        saveM.invoke(coord, { ok: Boolean -> cb2.set(ok); Unit })
        checkEq("[CONCURRENCY-016] saveDailyWallpaper dedups rapid click", 1, ioQueue.size)
        checkEq("[CONCURRENCY-016] deduped saveDailyWallpaper resolves onResult(false)", false, cb2.get())
        pauseM.invoke(coord)
        setSvcField(coord, "resumed", true)
        ioQueue.removeAt(0).invoke()
        while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
        checkEq("[CONCURRENCY-016] stale pre-pause saveDailyWallpaper suppresses stale toast", 0, toasts.size)
    }

    private fun testCc7Concurrency017TransientStoppedWebRemoteStatus(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-017")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-017")
        if (coordCls == null || extraCls == null) return

        try {
            // Part A: MainFeatureCoordinator ignores transient ServerStatus(false,0,'') while enabled==true so real bind error arrives!
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val st1 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val coord = instantiateFeatureCoordinator(coordCls, LauncherStore(SvcMemPrefs(), null), { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
            val dlg1 = unsafeAllocSvc(Dialog::class.java)
            val rebinds1 = CopyOnWriteArrayList<String>()
            val toasts1 = CopyOnWriteArrayList<String>()
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "activeWebRemoteDialog", dlg1)
            setSvcField(coord, "awaitingWebRemoteStatus", true)
            setSvcField(coord, "resumed", true)
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts1.add(m); Unit })
            setSvcField(coord, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                if (d === dlg1) { rebinds1.add(err); true } else false
            })
            findMethod42e(coordCls, "attachOwnedStatusListener", 0)!!.invoke(coord)

            LanWebRemoteService.reportServerStatus(false, 0, "")
            checkEq("[CONCURRENCY-017] Coord keeps awaitingWebRemoteStatus=true on transient stop", true, getSvcField(coord, "awaitingWebRemoteStatus"))
            check("[CONCURRENCY-017] Coord keeps ownedStatusListener attached on transient stop", getSvcField(coord, "ownedStatusListener") != null)
            LanWebRemoteService.reportServerStatus(false, 8765, "Порт :8765 занят")
            checkEq("[CONCURRENCY-017] Coord dialog receives subsequent bind error", listOf("Порт :8765 занят"), rebinds1.toList())
            check("[CONCURRENCY-017] Coord emits subsequent bind error toast", toasts1.any { it.contains("8765") })
            checkEq("[CONCURRENCY-017] Coord detaches listener after real bind error", null, getSvcField(coord, "ownedStatusListener"))

            // Part B: SettingsExtraHelper ignores transient ServerStatus(false,0,'') while enabled==true so rowWebRemote + dialog + toast update!
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val st2 = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "654321"))))
            val extra = instantiateSettingsExtraHelper(extraCls, LauncherStore(SvcMemPrefs(), null), { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st2))
            val dlg2 = unsafeAllocSvc(Dialog::class.java)
            val rebinds2 = CopyOnWriteArrayList<String>()
            val toasts2 = CopyOnWriteArrayList<String>()
            val bindRows2 = AtomicInteger(0)
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activeWebRemoteDialog", dlg2)
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "toastEmitter", { m: String -> toasts2.add(m); Unit })
            setSvcField(extra, "rowsBinder", { bindRows2.incrementAndGet(); Unit })
            setSvcField(extra, "webRemoteDialogUpdater", { d: Dialog?, _: Boolean, _: String, _: String, _: String, err: String ->
                if (d === dlg2) { rebinds2.add(err); true } else false
            })
            findMethod42e(extraCls, "attachWebRemoteStatusListenerForToggle", 0)!!.invoke(extra)

            LanWebRemoteService.reportServerStatus(false, 0, "")
            checkEq("[CONCURRENCY-017] Extra keeps awaitingWebRemoteStatus=true on transient stop", true, getSvcField(extra, "awaitingWebRemoteStatus"))
            check("[CONCURRENCY-017] Extra keeps ownedStatusListener attached on transient stop", getSvcField(extra, "ownedStatusListener") != null)
            LanWebRemoteService.reportServerStatus(false, 8765, "Порт :8765 занят")
            checkEq("[CONCURRENCY-017] Extra dialog receives subsequent bind error", listOf("Порт :8765 занят"), rebinds2.toList())
            check("[CONCURRENCY-017] Extra emits subsequent bind error toast", toasts2.any { it.contains("8765") })
            check("[CONCURRENCY-017] Extra updates rowWebRemote via bindRowsSafe()", bindRows2.get() >= 1)
            checkEq("[CONCURRENCY-017] Extra detaches listener after real bind error", null, getSvcField(extra, "ownedStatusListener"))

            // Part C: Intentional stop (enabled==false) MUST still detach listener cleanly (no leak!)
            st1.set(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = false, port = 8765, pin = "654321"))))
            setSvcField(coord, "awaitingWebRemoteStatus", true)
            findMethod42e(coordCls, "attachOwnedStatusListener", 0)!!.invoke(coord)
            LanWebRemoteService.reportServerStatus(false, 0, "")
            checkEq("[CONCURRENCY-017] Coord detaches listener on intentional stop (enabled=false)", null, getSvcField(coord, "ownedStatusListener"))
            checkEq("[CONCURRENCY-017] Coord clears awaitingWebRemoteStatus on intentional stop", false, getSvcField(coord, "awaitingWebRemoteStatus"))

            st2.set(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = false, port = 8765, pin = "654321"))))
            findMethod42e(extraCls, "attachWebRemoteStatusListenerForToggle", 0)!!.invoke(extra)
            LanWebRemoteService.reportServerStatus(false, 0, "")
            checkEq("[CONCURRENCY-017] Extra detaches listener on intentional stop (enabled=false)", null, getSvcField(extra, "ownedStatusListener"))
            checkEq("[CONCURRENCY-017] Extra clears awaitingWebRemoteStatus on intentional stop", false, getSvcField(extra, "awaitingWebRemoteStatus"))
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
        }
    }

    private fun testCc7Bug022SettingsDiagnosticsIsolationAndSubmitRollback(requireAppShell: Boolean) {
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "BUG-022")
        val obsKtCls = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "BUG-022")
        if (setCls == null || obsKtCls == null) return

        // 1. Isolated 9-probe collector survives any single probe throw and preserves the other 8 probes
        val collectM = findMethod42e(obsKtCls, "collectSettingsDiagnosticsBatch", 9)
        check("[BUG-022] collectSettingsDiagnosticsBatch (9 isolated probes) exists", collectM != null)
        if (collectM != null) {
            val goodSnap = DiagnosticsSnapshot(42f, 1500L, 4000L, 300L, "schedutil", 1200, 400, SystemStatus(wifiConnected = true, ssid = "Home", ip = "192.168.50.9"))
            val batch = collectM.invoke(
                null,
                { goodSnap },
                { true },
                { throw SecurityException("media denied") },
                { 4 },
                { true },
                { throw RuntimeException("fifo binder dead") },
                { true },
                { "123456" },
                { throw IllegalStateException("pm died") }
            )!!
            checkEq("[BUG-022] isolated batch preserves probe #1 snap", goodSnap, getSvcField(batch, "snap"))
            checkEq("[BUG-022] isolated batch preserves probe #2 perm", true, getSvcField(batch, "perm"))
            checkEq("[BUG-022] isolated batch falls back probe #3 customCount=0 on throw", 0, getSvcField(batch, "customCount"))
            checkEq("[BUG-022] isolated batch preserves probe #4 uploadedCount=4", 4, getSvcField(batch, "uploadedCount"))
            checkEq("[BUG-022] isolated batch preserves probe #5 undoAvail=true", true, getSvcField(batch, "undoAvail"))
            checkEq("[BUG-022] isolated batch falls back probe #6 bridgeOk=false on throw", false, getSvcField(batch, "bridgeOk"))
            checkEq("[BUG-022] isolated batch preserves probe #7 notifOk=true", true, getSvcField(batch, "notifOk"))
            checkEq("[BUG-022] isolated batch preserves probe #8 ensuredPin=123456", "123456", getSvcField(batch, "ensuredPin"))
            checkEq("[BUG-022] isolated batch falls back probe #9 resolvedBoot='' on throw", "", getSvcField(batch, "resolvedBoot"))

            // Throwing probe #1 (readDiagnostics) ALSO falls back to valid DiagnosticsSnapshot without crashing
            val batchSnapFail = collectM.invoke(
                null,
                { throw RuntimeException("sysfs dead") },
                { true }, { 2 }, { 1 }, { false }, { false }, { false }, { "654321" }, { "SmartTube" }
            )!!
            check("[BUG-022] throwing readDiagnostics falls back safely", getSvcField(batchSnapFail, "snap") is DiagnosticsSnapshot)
            checkEq("[BUG-022] remaining probes survive readDiagnostics throw", "SmartTube", getSvcField(batchSnapFail, "resolvedBoot"))
        }

        // 2. SettingsActivity loadDiagnosticsAsync & startWifiReconnectAsync clear progress notes on rejected submitGuarded (false) and worker throw!
        val loadDiagM = findMethod42e(setCls, "loadDiagnosticsAsync", 1)
        val wifiReconnM = findMethod42e(setCls, "startWifiReconnectAsync", 0)
        check("[BUG-022] SettingsActivity exposes loadDiagnosticsAsync(Boolean) & startWifiReconnectAsync()", loadDiagM != null && wifiReconnM != null)
        if (loadDiagM == null || wifiReconnM == null) return

        val act = unsafeAllocSvc(setCls)
        val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))
        val toasts = CopyOnWriteArrayList<String>()
        val rowBinds = AtomicInteger(0)
        setSvcField(act, "diagGen", GenerationGate())
        setSvcField(act, "netDiagGen", GenerationGate())
        setSvcField(act, "wifiActionGen", GenerationGate())
        setSvcField(act, "state", LauncherState())
        setSvcField(act, "resumed", true)
        setSvcField(act, "diagnosticsBinder", { _: DiagnosticsSnapshot -> Unit })
        setSvcField(act, "rowsBinder", { rowBinds.incrementAndGet(); Unit })
        setSvcField(act, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })
        setSvcField(act, "delayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(act, "callbacksRemover", { _: Runnable -> Unit })
        val seamsOk = setSvcField(act, "mainPoster", { r: Runnable -> r.run(); true }) &&
            setSvcField(act, "activityAliveCheck", { true }) &&
            setSvcField(act, "appContextProvider", { ctx }) &&
            setSvcField(act, "localIoSubmitter", { _: () -> Unit -> false })
        check("[BUG-022] SettingsActivity exposes mainPoster/localIoSubmitter seams", seamsOk)
        if (!seamsOk) return

        // Rejected loadDiagnosticsAsync(userInitiated=true) -> MUST clear diagActionNote from "обновление…" and emit error feedback!
        loadDiagM.invoke(act, true)
        val diagNoteRej = getSvcField(act, "diagActionNote") as String
        check("[BUG-022] rejected loadDiagnosticsAsync clears 'обновление…' (got='$diagNoteRej')", diagNoteRej != "обновление…" && diagNoteRej.isNotEmpty())
        check("[BUG-022] rejected loadDiagnosticsAsync emits error toast ($toasts)", toasts.isNotEmpty())

        // Rejected loadDiagnosticsAsync(userInitiated=false) -> STILL clears diagActionNote from "обновление…" without toast spam!
        toasts.clear()
        loadDiagM.invoke(act, false)
        val diagNoteBgRej = getSvcField(act, "diagActionNote") as String
        check("[BUG-022] rejected background loadDiagnosticsAsync clears 'обновление…' (got='$diagNoteBgRej')", diagNoteBgRej != "обновление…" && diagNoteBgRej.isNotEmpty())
        checkEq("[BUG-022] rejected background loadDiagnosticsAsync emits 0 spam toasts", 0, toasts.size)

        // Rejected startWifiReconnectAsync() -> MUST clear wifiActionNote from "переподключение…" and emit error feedback!
        toasts.clear()
        wifiReconnM.invoke(act)
        val wifiNoteRej = getSvcField(act, "wifiActionNote") as String
        check("[BUG-022] rejected startWifiReconnectAsync clears 'переподключение…' (got='$wifiNoteRej')", wifiNoteRej != "переподключение…" && wifiNoteRej.isNotEmpty())
        check("[BUG-022] rejected startWifiReconnectAsync emits error toast ($toasts)", toasts.isNotEmpty())

        // Throwing wifiReconnector inside startWifiReconnectAsync() -> MUST NOT leave wifiActionNote stuck!
        toasts.clear()
        setSvcField(act, "localIoSubmitter", { task: () -> Unit -> task(); true })
        setSvcField(act, "wifiReconnector", { _: Context -> throw RuntimeException("WifiManager dead") })
        setSvcField(act, "diagnosticsReader", { _: Context, _: SystemStatus? -> throw RuntimeException("diag dead") })
        wifiReconnM.invoke(act)
        val wifiNoteThrow = getSvcField(act, "wifiActionNote") as String
        check("[BUG-022] throwing Wi-Fi worker clears 'переподключение…' (got='$wifiNoteThrow')", wifiNoteThrow != "переподключение…" && wifiNoteThrow.isNotEmpty())
        check("[BUG-022] throwing Wi-Fi worker emits fallback toast ($toasts)", toasts.isNotEmpty())

        // Throwing probes inside SettingsActivity.loadDiagnosticsAsync(true) -> MUST NOT wedge diagActionNote at "обновление…"!
        val diagBinds = AtomicInteger(0)
        setSvcField(act, "diagnosticsBinder", { _: DiagnosticsSnapshot -> diagBinds.incrementAndGet(); Unit })
        loadDiagM.invoke(act, true)
        val diagNoteThrow = getSvcField(act, "diagActionNote") as String
        check("[BUG-022] throwing diagnostics probes clear 'обновление…' to timestamp (got='$diagNoteThrow')", diagNoteThrow.startsWith("Обновлено "))
        checkEq("[BUG-022] throwing diagnostics probes still bind fallback snapshot", 1, diagBinds.get())
    }

    private fun testCc7Sec012Android13WebRemoteNotifPermissionAndDocs(requireAppShell: Boolean) {
        // 1. WebRemoteConfig.enabled=true default preserved
        checkEq("[SEC-012] WebRemoteConfig default enabled=true preserved", true, WebRemoteConfig().enabled)

        // 2. Android 13+ (API 33+) cold-start / resumed Web Remote FGS auto-start requests POST_NOTIFICATIONS cleanly once per session!
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "SEC-012") ?: return
        val store = LauncherStore(SvcMemPrefs(), null)
        val stRef = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456"))))
        val blackoutRef = AtomicBoolean(false)
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef, blackoutRef = blackoutRef))
        val sdkRef = AtomicInteger(33)
        val grantedRef = AtomicBoolean(false)
        val requested = CopyOnWriteArrayList<Pair<List<String>, Int>>()
        setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord, "activityAliveCheck", { true })
        val permSeams = setSvcField(coord, "sdkIntProvider", { sdkRef.get() }) &&
            setSvcField(coord, "notifPermissionChecker", { grantedRef.get() }) &&
            setSvcField(coord, "notifPermissionRequester", { perms: Array<String>, req: Int -> requested.add(perms.toList() to req); Unit })
        check("[SEC-012] MainFeatureCoordinator exposes API 33+ POST_NOTIFICATIONS seams", permSeams)
        if (permSeams) {
            val resumeM = findMethod42e(coordCls, "onResume", 1)!!
            val permResM = findMethod42e(coordCls, "onRequestPermissionsResult", 1)
            // During sleep blackout -> does NOT pop permission dialog over blackout
            blackoutRef.set(true)
            resumeM.invoke(coord, false)
            checkEq("[SEC-012] blackout suppresses auto-start permission prompt", 0, requested.size)

            // Normal resumed cold start on API 33+ with WebRemote enabled & permission missing -> requests POST_NOTIFICATIONS(3088) ONCE!
            blackoutRef.set(false)
            resumeM.invoke(coord, false)
            checkEq("[SEC-012] API 33+ cold-start requests POST_NOTIFICATIONS once", 1, requested.size)
            checkEq("[SEC-012] requested exact permission + REQ_NOTIF_PERM=3088",
                listOf("android.permission.POST_NOTIFICATIONS") to 3088, requested.firstOrNull())

            // Denial + subsequent onResume in same session -> MUST NOT spam user!
            permResM?.invoke(coord, 3088)
            resumeM.invoke(coord, false)
            checkEq("[SEC-012] subsequent onResume after denial does not spam permission prompt", 1, requested.size)

            // Explicit toggle on API 33+ after initial denial still prompts once, then subsequent onResume does NOT double-prompt
            val maybeReqM = findMethod42e(coordCls, "maybeRequestNotifPermission", 2)
            check("[SEC-012] explicit toggle prompts when permission missing & marks session prompted", maybeReqM != null)
            if (maybeReqM != null) {
                setSvcField(coord, "autoStartNotifPrompted", false)
                maybeReqM.invoke(coord, true, true)
                checkEq("[SEC-012] explicit toggle prompts once", 2, requested.size)
                permResM?.invoke(coord, 3088)
                resumeM.invoke(coord, false)
                checkEq("[SEC-012] onResume right after explicit toggle denial does not double-prompt", 2, requested.size)
            }

            // API 32 (below Android 13) -> 0 prompts
            val coord32 = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef))
            val req32 = AtomicInteger(0)
            setSvcField(coord32, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord32, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord32, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord32, "activityAliveCheck", { true })
            setSvcField(coord32, "sdkIntProvider", { 32 })
            setSvcField(coord32, "notifPermissionChecker", { false })
            setSvcField(coord32, "notifPermissionRequester", { _: Array<String>, _: Int -> req32.incrementAndGet(); Unit })
            resumeM.invoke(coord32, false)
            checkEq("[SEC-012] API 32 never requests POST_NOTIFICATIONS", 0, req32.get())

            // API 33+ with Web Remote disabled -> 0 prompts
            val stOff = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = false))))
            val coordOff = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stOff))
            val reqOff = AtomicInteger(0)
            setSvcField(coordOff, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coordOff, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coordOff, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coordOff, "activityAliveCheck", { true })
            setSvcField(coordOff, "sdkIntProvider", { 33 })
            setSvcField(coordOff, "notifPermissionChecker", { false })
            setSvcField(coordOff, "notifPermissionRequester", { _: Array<String>, _: Int -> reqOff.incrementAndGet(); Unit })
            resumeM.invoke(coordOff, false)
            checkEq("[SEC-012] disabled WebRemote never requests POST_NOTIFICATIONS", 0, reqOff.get())
        }

        // 3. Documentation disclosure & UTF-8 NO-BOM LF parity across SECURITY.md, README.md, README.en.md
        val rootDir = launcherRootDir42e()
        for (docRel in listOf("SECURITY.md", "README.md", "README.en.md")) {
            val f = File(rootDir, docRel)
            val bytes = f.readBytes()
            val hasBom = bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
            val hasCr = bytes.any { it == 0x0D.toByte() }
            val txt = String(bytes, Charsets.UTF_8)
            check("[SEC-012] $docRel is UTF-8 NO-BOM & LF-only", !hasBom && !hasCr)
            check("[SEC-012] $docRel discloses Android 13+ POST_NOTIFICATIONS", txt.contains("POST_NOTIFICATIONS") && txt.contains("13"))
            check("[SEC-012] $docRel discloses default-on LAN Web Remote (8765)", txt.contains("8765") && (txt.contains("default", ignoreCase = true) || txt.contains("умолчанию", ignoreCase = true)))
        }
        // Preserve 6-doc unsigned APK SHA-256 parity
        val expectedSha = Regex("SOURCE_DATE_EPOCH=1704067200`?,\\s*SHA-256\\s+`([0-9a-f]{64})`")
            .find(readLauncherSrc42e("README.md"))?.groupValues?.get(1).orEmpty()
        val relNotesRel = if (File(rootDir, "docs/RELEASE_NOTES_v3.2.2.md").isFile) "docs/RELEASE_NOTES_v3.2.2.md" else "docs/RELEASE_NOTES_v3.2.1.md"
        for (docRel in listOf("README.md", "README.en.md", relNotesRel)) {
            val docText = readLauncherSrc42e(docRel)
            check("[SEC-012] $docRel preserves unsigned APK SHA-256 parity", expectedSha.length == 64 && docText.contains(expectedSha))
        }
    }

    // =========================================================================
    // CC7 Lane 4_2E2: Settings, Dialogs, Exact-Alarm & M13 Full Coverage (6 IDs)
    // =========================================================================

    private fun testCc7Legal002ExactAlarmUiWiringAndListener(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "LEGAL-002")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "LEGAL-002")
        if (coordCls == null || extraCls == null) return

        // 1. Source wiring checks across MainFeatureCoordinator, SettingsExtraHelper & FeatureDialogs
        val mfcSrc = readLauncherSrc42e("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        val sehSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[LEGAL-002] MainFeatureCoordinator uses 2-arg formatSleepLabel, canScheduleExactAlarms, exactAlarmDisclosure & openExactAlarmSettings",
            mfcSrc.contains("formatSleepLabel(sleep,") &&
                mfcSrc.contains("canScheduleExactAlarms(") &&
                mfcSrc.contains("exactAlarmDisclosure(") &&
                mfcSrc.contains("openExactAlarmSettings("))
        check("[LEGAL-002] SettingsExtraHelper uses 2-arg formatSleepLabel, canScheduleExactAlarms, exactAlarmDisclosure & openExactAlarmSettings",
            sehSrc.contains("formatSleepLabel(") &&
                !sehSrc.contains("formatSleepLabel(SleepTimerController.currentState())") &&
                sehSrc.contains("canScheduleExactAlarms(") &&
                sehSrc.contains("exactAlarmDisclosure(") &&
                sehSrc.contains("openExactAlarmSettings("))

        // 2. Live JVM verification: MainFeatureCoordinator.openQuickControls emits approximate label when exact alarms denied!
        val tmpDir = Files.createTempDirectory("cc7_legal002_ui_").toFile()
        val origClock = SleepTimerController.elapsedClockMs
        val origIo = SleepTimerController.ioDispatcher
        val origPost = SleepTimerController.postHook
        val origPostDel = SleepTimerController.postDelayedHook
        val origRem = SleepTimerController.removeCallbackHook
        val origSched = SleepTimerController.alarmSchedulerHook
        val origCancel = SleepTimerController.alarmCancellerHook
        val origPrefs = SleepTimerController.prefsHook
        val origBoot = SleepTimerController.bootIdHook
        val setPermListenerM = findMethod42e(SleepTimerController::class.java, "setExactAlarmPermissionListener", 1)
        val exactHookField = try { SleepTimerController::class.java.getDeclaredField("exactAlarmCheckHook").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
        try {
            val sp = SvcMemPrefs()
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, sp)
            SleepTimerController.elapsedClockMs = { 100_000L }
            SleepTimerController.ioDispatcher = { r -> r() }
            SleepTimerController.postHook = { r -> r.run(); true }
            SleepTimerController.postDelayedHook = { _, _ -> true }
            SleepTimerController.removeCallbackHook = { }
            SleepTimerController.alarmSchedulerHook = { _, _, _ -> }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-legal002-ui" }
            SleepTimerController.cancel(ctx)
            SleepTimerController.startTimer(ctx, 30)

            val store = LauncherStore(SvcMemPrefs(), null)
            val stRef = AtomicReference(LauncherState(features = FeatureState(webRemote = WebRemoteConfig(enabled = false, pin = "123456"))))
            val events = CopyOnWriteArrayList<Pair<String, String>>()
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef, eventsLog = events))
            val qcCaptured = AtomicReference<Any?>(null)
            val coordToasts = CopyOnWriteArrayList<String>()
            val exactRef = AtomicBoolean(false)
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "appContextProvider", { ctx })
            setSvcField(coord, "usbVolumesReader", { _: Context -> emptyList<UsbVolumeInfo>() })
            setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> coordToasts.add(m); Unit })
            setSvcField(coord, "quickControlsDialogBuilder", { qc: Any, _: () -> Unit -> qcCaptured.set(qc); unsafeAllocSvc(Dialog::class.java) })
            val hasExactCoordSeam = setSvcField(coord, "exactAlarmChecker", { _: Context -> exactRef.get() })
            check("[LEGAL-002] MainFeatureCoordinator exposes exactAlarmChecker seam", hasExactCoordSeam)

            findMethod42e(coordCls, "onResume", 1)!!.invoke(coord, false)
            findMethod42e(coordCls, "openQuickControls", 0)!!.invoke(coord)
            val qcDenied = qcCaptured.get()
            val sleepLabelDenied = qcDenied?.let { getSvcField(it, "sleepLabel") as? String }.orEmpty()
            checkEq("[LEGAL-002] QuickControls shows approximate sleepLabel when exact alarms denied", "~30м (приблизительно)", sleepLabelDenied)

            exactRef.set(true)
            findMethod42e(coordCls, "openQuickControls", 0)!!.invoke(coord)
            val sleepLabelGranted = qcCaptured.get()?.let { getSvcField(it, "sleepLabel") as? String }.orEmpty()
            checkEq("[LEGAL-002] QuickControls shows exact sleepLabel when exact alarms granted", "осталось 30м", sleepLabelGranted)

            // Active permission change broadcast while MainFeatureCoordinator resumed -> notifies user via toast & WIDGETS_DIRTY!
            if (exactHookField != null) {
                exactHookField.set(SleepTimerController, { _: Context -> false })
                coordToasts.clear(); events.clear()
                SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { }
                check("[LEGAL-002][BUG-014] MainFeatureCoordinator active listener notifies user on exact-alarm revoke ($coordToasts)",
                    coordToasts.any { it.contains("Точность таймера сна") })
                check("[LEGAL-002] MainFeatureCoordinator emits WIDGETS_DIRTY on exact-alarm state change",
                    events.any { it.first == "WIDGETS_DIRTY" })
            }
            findMethod42e(coordCls, "onPause", 0)!!.invoke(coord)

            // 3. Live JVM verification: SettingsExtraHelper 2-arg formatSleepLabel + active permission listener + bindRows!
            val extraStore = LauncherStore(SvcMemPrefs(), null)
            val extraStRef = AtomicReference(LauncherState())
            val extraHost = buildSettingsHostProxy(extraCls, extraStRef)
            val extra = instantiateSettingsExtraHelper(extraCls, extraStore, { r -> r() }, { r -> r() }, extraHost)
            val extraToasts = CopyOnWriteArrayList<String>()
            val extraBinds = AtomicInteger(0)
            val extraExactRef = AtomicBoolean(false)
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "toastEmitter", { m: String -> extraToasts.add(m); Unit })
            setSvcField(extra, "rowsBinder", { extraBinds.incrementAndGet(); Unit })
            val hasExactExtraSeam = setSvcField(extra, "exactAlarmChecker", { _: Context -> extraExactRef.get() })
            val fmtSleepRowM = findMethod42e(extraCls, "formatSleepRowValue", 0)
            check("[LEGAL-002] SettingsExtraHelper exposes exactAlarmChecker & formatSleepRowValue()", hasExactExtraSeam && fmtSleepRowM != null)
            if (hasExactExtraSeam && fmtSleepRowM != null) {
                findMethod42e(extraCls, "onResume", 0)!!.invoke(extra)
                val deniedRow = fmtSleepRowM.invoke(extra) as String
                check("[LEGAL-002] Settings sleep row discloses approximate timing when exact denied ($deniedRow)",
                    deniedRow.contains("~30м (приблизительно)"))
                extraExactRef.set(true)
                findMethod42e(extraCls, "onResume", 0)!!.invoke(extra)
                val grantedRow = fmtSleepRowM.invoke(extra) as String
                check("[LEGAL-002] Settings sleep row shows exact timing when granted ($grantedRow)",
                    grantedRow.contains("осталось 30м") && !grantedRow.contains("приблизительно"))

                // Revocation while Settings resumed -> refreshes rows & toasts disclosure!
                extraToasts.clear(); extraBinds.set(0)
                exactHookField?.set(SleepTimerController, { _: Context -> false })
                SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { }
                check("[LEGAL-002][BUG-014] SettingsExtraHelper active listener refreshes rows & notifies on revoke",
                    extraBinds.get() >= 1 && extraToasts.any { it.contains("Точность таймера сна") })
                findMethod42e(extraCls, "onPause", 0)!!.invoke(extra)
            }
        } finally {
            try { setPermListenerM?.invoke(SleepTimerController, null) } catch (_: Throwable) {}
            try { exactHookField?.set(SleepTimerController, null) } catch (_: Throwable) {}
            SleepTimerController.cancel(unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs()))
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Bug023SettingsOpenSleepDialogAsyncBridgeProbe(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-023") ?: return
        val openSleepM = findMethod42e(extraCls, "openSleepDialog", 0)
        check("[BUG-023] SettingsExtraHelper exposes openSleepDialog()", openSleepM != null)
        if (openSleepM == null) return

        val bgExec = newDaemonSingleExecutor("test-bug023-io")
        try {
            val mainThread = Thread.currentThread()
            val store = LauncherStore(SvcMemPrefs(), null)
            val stRef = AtomicReference(LauncherState())
            val resumed = AtomicBoolean(true)
            val dialogGate = GenerationGate()
            // Simulate diagnostics NOT finished yet: cached host.isBridgeAvailable() == FALSE!
            val cachedBridge = AtomicBoolean(false)
            val host = buildSettingsHostProxy(extraCls, stRef, resumedRef = resumed, dialogGate = dialogGate, bridgeAvailRef = cachedBridge)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> submitGuarded(bgExec, true, {}) { r() } }, { r -> r() }, host)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))

            val probeThread = AtomicReference<Thread?>(null)
            val capturedBridge = AtomicReference<Boolean?>(null)
            val capturedExact = AtomicReference<Boolean?>(null)
            val capturedNotice = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)

            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "appContextProvider", { ctx })
            val hasSeams = setSvcField(extra, "bridgeAvailabilityReader", { _: Context -> probeThread.set(Thread.currentThread()); true }) &&
                setSvcField(extra, "exactAlarmChecker", { _: Context -> false }) &&
                setSvcField(extra, "sleepPickerDialogBuilder", { bridgeOk: Boolean, exactOk: Boolean, notice: String, _: () -> Unit ->
                    capturedBridge.set(bridgeOk); capturedExact.set(exactOk); capturedNotice.set(notice); latch.countDown()
                    unsafeAllocSvc(Dialog::class.java)
                })
            check("[BUG-023] SettingsExtraHelper exposes async bridgeAvailabilityReader & sleepPickerDialogBuilder seams", hasSeams)
            if (!hasSeams) return

            // 1. Cached bridgeAvailable==false, real RootBridgeClient.isAvailable==true -> MUST probe off-main & pass bridgeAvailable=true!
            openSleepM.invoke(extra)
            check("[BUG-023] openSleepDialog completed asynchronously", latch.await(3, TimeUnit.SECONDS))
            check("[BUG-023] RootBridgeClient.isAvailable probed OFF main thread", probeThread.get() != null && probeThread.get() !== mainThread)
            checkEq("[BUG-023] HDMI-off toggle shown (bridgeAvailable=true despite stale cached false)", true, capturedBridge.get())
            checkEq("[BUG-023][LEGAL-002] exactAlarmGranted=false forwarded", false, capturedExact.get())
            check("[BUG-023][LEGAL-002] exactAlarmDisclosure forwarded", capturedNotice.get().orEmpty().contains("Точность таймера сна"))

            // 2. Stale dialogGen invalidation BEFORE probe completes suppresses ghost dialog!
            val blockEnter = CountDownLatch(1)
            val blockRelease = CountDownLatch(1)
            val ghostShown = AtomicInteger(0)
            setSvcField(extra, "bridgeAvailabilityReader", { _: Context ->
                blockEnter.countDown()
                check("[BUG-023] blocking probe released cleanly", blockRelease.await(3, TimeUnit.SECONDS))
                true
            })
            setSvcField(extra, "sleepPickerDialogBuilder", { _: Boolean, _: Boolean, _: String, _: () -> Unit ->
                ghostShown.incrementAndGet(); unsafeAllocSvc(Dialog::class.java)
            })
            openSleepM.invoke(extra)
            check("[BUG-023] blocking probe entered", blockEnter.await(2, TimeUnit.SECONDS))
            dialogGate.next() // another dialog superseded sleep picker!
            blockRelease.countDown()
            val settle = CountDownLatch(1)
            bgExec.execute { settle.countDown() }
            check("[BUG-023] bgExec drained", settle.await(3, TimeUnit.SECONDS))
            checkEq("[BUG-023] superseded openSleepDialog suppressed ghost dialog (0 shown)", 0, ghostShown.get())
        } finally {
            bgExec.shutdownNow()
        }
    }

    private fun testCc7Bug024BackupSyncWebRemoteSlotNotifAndPausedDiagGuard(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-024")
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "BUG-024")
        if (extraCls == null || setCls == null) return

        val tmpDir = Files.createTempDirectory("cc7_bug024_").toFile()
        try {
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)

            // Part A: Backup IMPORT & ROLLBACK attach WebRemoteStatusSlot + request POST_NOTIFICATIONS (API 33+ when resumed) BEFORE webRemoteSync -> async bind error surfaces immediately!
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), null)
            val sDisabled = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = false, port = 8765)) }
            val sEnabled = sDisabled.copy(features = sDisabled.features.copy(webRemote = sDisabled.features.webRemote.copy(enabled = true, port = 8766)))
            val stRef = AtomicReference(sDisabled)
            val resumed = AtomicBoolean(true)
            val gate = GenerationGate()
            val host = buildSettingsHostProxy(extraCls, stRef, resumedRef = resumed, dialogGate = gate)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, host)

            val orderLog = CopyOnWriteArrayList<String>()
            val toasts = CopyOnWriteArrayList<String>()
            val rowBinds = AtomicInteger(0)
            val svcListenerField = LanWebRemoteService::class.java.getDeclaredField("statusListener").apply { isAccessible = true }
            val listenerAttachedAtSync = AtomicBoolean(false)

            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "toastEmitter", { m: String -> toasts.add(m); Unit })
            setSvcField(extra, "rowsBinder", { rowBinds.incrementAndGet(); Unit })
            val hasPermSeams = setSvcField(extra, "sdkIntProvider", { 33 }) &&
                setSvcField(extra, "notifPermissionChecker", { false }) &&
                setSvcField(extra, "notifPermissionRequester", { perms: Array<String>, req: Int ->
                    orderLog.add("notif:${perms.firstOrNull()}:$req"); Unit
                })
            check("[BUG-024] SettingsExtraHelper exposes POST_NOTIFICATIONS test seams", hasPermSeams)
            setSvcField(extra, "webRemoteSync", { _: Context, en: Boolean ->
                listenerAttachedAtSync.set(svcListenerField.get(null) != null)
                orderLog.add("sync:$en")
                Unit
            })

            // 1. Backup import enabling Web Remote on :8766
            val impM = findMethod42e(extraCls, "commitBackupImportAsync", 3)!!
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", sEnabled, rawJson = SettingsBackupCodec.encode(sEnabled)), gate.next())
            checkEq("[BUG-024] import attached WebRemoteStatusSlot BEFORE webRemoteSync(true)", true, listenerAttachedAtSync.get())
            if (hasPermSeams) {
                checkEq("[BUG-024] import requested POST_NOTIFICATIONS before webRemoteSync on API 33+",
                    listOf("notif:android.permission.POST_NOTIFICATIONS:3088", "sync:true"), orderLog.toList())
            }
            // Simulate async port-bind error from LanWebRemoteService!
            stRef.set(sEnabled)
            toasts.clear(); rowBinds.set(0)
            LanWebRemoteService.reportServerStatus(false, 8766, "Порт :8766 занят")
            check("[BUG-024] async bind error after backup import surfaces immediately in Settings toast ($toasts)",
                toasts.any { it.contains("8766") })
            check("[BUG-024] async bind error refreshes Settings rows (rowBinds=${rowBinds.get()})", rowBinds.get() >= 1)

            // 2. Backup rollback restoring Web Remote enabled=true on :8767 -> ALSO attaches WebRemoteStatusSlot & surfaces bind errors!
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val sEnabled67 = sDisabled.copy(features = sDisabled.features.copy(webRemote = sDisabled.features.webRemote.copy(enabled = true, port = 8767)))
            store.replaceState { sEnabled67 }
            check("[BUG-024] saved pre-import undo with enabled=true :8767", SettingsBackupCodec.savePreImportUndo(ctx, sEnabled67))
            store.replaceState { sDisabled }
            stRef.set(sDisabled)
            orderLog.clear(); listenerAttachedAtSync.set(false); toasts.clear(); rowBinds.set(0)

            val rbM = findMethod42e(extraCls, "commitBackupRollbackAsync", 2)!!
            rbM.invoke(extra, ctx, gate.next())
            checkEq("[BUG-024] rollback attached WebRemoteStatusSlot BEFORE webRemoteSync(true)", true, listenerAttachedAtSync.get())
            if (hasPermSeams) {
                checkEq("[BUG-024] rollback requested POST_NOTIFICATIONS before webRemoteSync on API 33+",
                    listOf("notif:android.permission.POST_NOTIFICATIONS:3088", "sync:true"), orderLog.toList())
            }
            stRef.set(sEnabled67)
            toasts.clear(); rowBinds.set(0)
            LanWebRemoteService.reportServerStatus(false, 8767, "Порт :8767 занят")
            check("[BUG-024] async bind error after backup rollback surfaces immediately in Settings toast ($toasts)",
                toasts.any { it.contains("8767") })
            check("[BUG-024] async bind error after rollback refreshes Settings rows", rowBinds.get() >= 1)

            // Part B: SettingsActivity.onBackupImported MUST guard loadDiagnosticsAsync with `if (resumed)`!
            val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
            val applyImpM = findMethod42e(setCls, "applyBackupImported", 1)
            check("[BUG-024] SettingsActivity guards onBackupImported diagnostics with if (resumed)",
                applyImpM != null || setSrc.substringAfter("override fun onBackupImported(").substringBefore("private fun buildRootLayout(").contains("if (resumed)"))
            if (applyImpM != null) {
                val act = unsafeAllocSvc(setCls)
                val ioSubmissions = AtomicInteger(0)
                val bindCalls = AtomicInteger(0)
                setSvcField(act, "diagGen", GenerationGate())
                setSvcField(act, "netDiagGen", GenerationGate())
                setSvcField(act, "state", sDisabled)
                setSvcField(act, "resumed", false)
                setSvcField(act, "rowsBinder", { bindCalls.incrementAndGet(); Unit })
                setSvcField(act, "localIoSubmitter", { _: () -> Unit -> ioSubmissions.incrementAndGet(); true })
                setSvcField(act, "appContextProvider", { ctx })

                // While PAUSED (resumed=false): updates Activity state, starts ZERO diagnostics IO!
                applyImpM.invoke(act, sEnabled)
                checkEq("[BUG-024] paused onBackupImported updates Activity state", sEnabled, getSvcField(act, "state"))
                checkEq("[BUG-024] paused onBackupImported starts 0 diagnostics IO", 0, ioSubmissions.get())

                // While RESUMED (resumed=true): binds rows & starts diagnostics IO!
                setSvcField(act, "resumed", true)
                applyImpM.invoke(act, sEnabled67)
                checkEq("[BUG-024] resumed onBackupImported binds rows", 1, bindCalls.get())
                checkEq("[BUG-024] resumed onBackupImported starts diagnostics IO", 1, ioSubmissions.get())
            }
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
            tmpDir.deleteRecursively()
        }
    }

    private fun testCc7Concurrency013BackupFallbackAtomicCanonicalNoOp(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-013") ?: return
        val applyM = findMethod42e(extraCls, "executeTvBackupApply", 2)!!

        val tmpDir = Files.createTempDirectory("cc7_conc013_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), null)
            // Initial state S0: dimPercent=15 -> update to S1: dimPercent=70 (max clamped), save S0 as existing undo!
            val s0 = store.updateAppearance { it.copy(dimPercent = 15) }
            check("[CONCURRENCY-013] pre-seeded pre_import_undo.json with S0(dim=15)", SettingsBackupCodec.savePreImportUndo(ctx, s0))
            val s1 = store.updateAppearance { it.copy(dimPercent = 70) }
            val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, AtomicReference(s1)))

            // 1. Non-canonical fallback state (rawJson=null): dimPercent=999 clamps to 70 AND wallpaperIndices=emptyMap() differs from store's populated map!
            //    Canonicalized state == current S1 -> MUST return NO_OP and MUST NOT overwrite pre_import_undo.json(dim=15)!
            val nonCanonicalSame = s1.copy(
                appearance = s1.appearance.copy(dimPercent = 999, wallpaperIndices = emptyMap())
            )
            val resNoOp = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", nonCanonicalSame, rawJson = null)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[CONCURRENCY-013] non-canonical fallback NO_OP returns ImportStatus.NO_OP", SettingsBackupCodec.ImportStatus.NO_OP, resNoOp.status)
            val undoFile = File(tmpDir, "pre_import_undo.json")
            checkEq("[CONCURRENCY-013] non-canonical fallback NO_OP preserves pre_import_undo.json (dim=15)",
                15, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 2. Real change via fallback (rawJson=null, dim=35) -> saves S1(dim=70) to undo atomically and returns APPLIED!
            val realChange = s1.copy(appearance = s1.appearance.copy(dimPercent = 35, wallpaperIndices = emptyMap()))
            val resApplied = applyM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", realChange, rawJson = null)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[CONCURRENCY-013] real fallback change returns APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, resApplied.status)
            checkEq("[CONCURRENCY-013] store updated to dim=35", 35, store.readState().appearance.dimPercent)
            checkEq("[CONCURRENCY-013] pre_import_undo.json updated to S1(dim=70) on actual change",
                70, SettingsBackupCodec.decode(undoFile.readText())?.appearance?.dimPercent)

            // 3. Undo write failure (filesDir is a regular file so undo cannot be written) -> returns UNDO_WRITE_FAILED without mutating store!
            val badFilesDir = File(tmpDir, "not_a_dir").apply { writeText("x") }
            val badCtx = unsafeAllocSvc(SvcTestContext::class.java).init(badFilesDir, SvcMemPrefs())
            val nextChange = s1.copy(appearance = s1.appearance.copy(dimPercent = 50))
            val resUndoFail = applyM.invoke(extra, badCtx, SettingsBackupCodec.BackupResult(true, "ok", nextChange, rawJson = null)) as SettingsBackupCodec.ImportApplyResult
            checkEq("[CONCURRENCY-013] undo write failure returns UNDO_WRITE_FAILED", SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED, resUndoFail.status)
            checkEq("[CONCURRENCY-013] store unchanged (dim=35) on undo write failure", 35, store.readState().appearance.dimPercent)

            // 4. Verify production fallback routes through store.replaceStateIfChanged under BACKUP_IO_LOCK
            val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
            val fbBody = extraSrc.substringAfter("private fun applyBackupStateFallbackLocked(").substringBefore("internal fun commitBackupImportAsync(")
            check("[CONCURRENCY-013] applyBackupStateFallbackLocked uses store.replaceStateIfChanged under withBackupIoLock",
                fbBody.contains("withBackupIoLock") && fbBody.contains("replaceStateIfChanged("))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private val fakeUriClass: Class<out android.net.Uri> by lazy {
        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { d ->
            d.writeInt(0xCAFEBABE.toInt()); d.writeShort(0); d.writeShort(52)
            d.writeShort(5)
            d.writeByte(1); d.writeUTF("android/net/TestSafUri")
            d.writeByte(7); d.writeShort(1)
            d.writeByte(1); d.writeUTF("android/net/Uri")
            d.writeByte(7); d.writeShort(3)
            d.writeShort(0x0011) // ACC_PUBLIC | ACC_FINAL
            d.writeShort(2); d.writeShort(4)
            d.writeShort(0); d.writeShort(0); d.writeShort(0); d.writeShort(0)
        }
        val bytes = baos.toByteArray()
        val loader = object : ClassLoader(android.net.Uri::class.java.classLoader) {
            fun def(): Class<*> = defineClass("android.net.TestSafUri", bytes, 0, bytes.size)
        }
        @Suppress("UNCHECKED_CAST")
        loader.def() as Class<out android.net.Uri>
    }

    private fun allocFakeUri(): android.net.Uri = unsafeAllocSvc(fakeUriClass)

    private fun testCc7Ux001SafFallbackDisplayNameTimeoutLoggingAndDeadOptIn(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "UX-001") ?: return
        val obsKtCls = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "UX-001") ?: return

        // 1. Dead explicitOptIn=false calls removed from SettingsActivity.kt
        val setSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsActivity.kt")
        check("[UX-001] SettingsActivity has 0 dead explicitOptIn = false calls", !setSrc.contains("explicitOptIn = false"))

        // 2. Caught Throwables in SettingsExtraHelper logged via logAppWarn / Log.w (no silent catches in SAF/picker/notif/perms)
        val extraSrc = readLauncherSrc42e("src/com/will/ambienthome/SettingsExtraHelper.kt")
        check("[UX-001] SettingsExtraHelper logs caught Throwables via logAppWarn/Log.w",
            extraSrc.contains("logAppWarn(") || extraSrc.contains("Log.w("))

        // 3. Pure label helper: real SAF display name or 'выбранного файла' (NEVER hardcoded ambient_home_backup.json for SAF!)
        val labelM = findMethod42e(obsKtCls, "resolveBackupConfirmFileLabel", 3)
        check("[UX-001] MainSystemObserversKt exposes resolveBackupConfirmFileLabel(sourceFileName, explicitLabel, allowDefaultFilename)", labelM != null)
        if (labelM != null) {
            checkEq("[UX-001] SAF display name preferred", "living_room.json", labelM.invoke(null, null, "living_room.json", false))
            checkEq("[UX-001] SAF null display name falls back to 'выбранного файла' (NOT ambient_home_backup.json)",
                "выбранного файла", labelM.invoke(null, null, null, false))
            checkEq("[UX-001] SAF blank display name falls back to 'выбранного файла'",
                "выбранного файла", labelM.invoke(null, null, "   ", false))
            checkEq("[UX-001] local file uses sourceFile.name", "ambient_home_backup.json",
                labelM.invoke(null, "ambient_home_backup.json", null, true))
            checkEq("[UX-001] MediaStore local import (allowDefault=true) falls back to ambient_home_backup.json",
                "ambient_home_backup.json", labelM.invoke(null, null, null, true))
        }

        // 4. handleLoadedBackupResult offers SAF picker fallback when local backup is CORRUPT or UNSUPPORTED (not just notFound!)
        val handleM = findMethod42e(extraCls, "handleLoadedBackupResult", 4)
            ?: findMethod42e(extraCls, "handleLoadedBackupResult", 3)
        check("[UX-001] SettingsExtraHelper exposes internal handleLoadedBackupResult", handleM != null)

        val store = LauncherStore(SvcMemPrefs(), null)
        val stRef = AtomicReference(store.readState())
        val gate = GenerationGate()
        val ioCalls = AtomicInteger(0)
        val toasts = CopyOnWriteArrayList<String>()
        val safOpens = AtomicInteger(0)
        val safOpenReturn = AtomicBoolean(true)
        val confirmMessages = CopyOnWriteArrayList<String>()
        val extra = instantiateSettingsExtraHelper(extraCls, store, { r -> ioCalls.incrementAndGet(); r() }, { r -> r() }, buildSettingsHostProxy(extraCls, stRef, dialogGate = gate))
        val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(File("."))
        setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(extra, "activityAliveCheck", { true })
        setSvcField(extra, "appContextProvider", { ctx })
        setSvcField(extra, "toastEmitter", { m: String -> toasts.add(m); Unit })
        val hasUxSeams = setSvcField(extra, "safPickerOpener", { safOpens.incrementAndGet(); safOpenReturn.get() }) &&
            setSvcField(extra, "confirmDialogBuilder", { _: String, msg: String, _: String, _: () -> Unit, _: () -> Unit ->
                confirmMessages.add(msg); unsafeAllocSvc(Dialog::class.java)
            })
        check("[UX-001] SettingsExtraHelper exposes safPickerOpener & confirmDialogBuilder seams", hasUxSeams)
        if (handleM != null && hasUxSeams) {
            fun callHandle(gen: Long, res: SettingsBackupCodec.BackupResult, allowSaf: Boolean, label: String? = null) {
                if (handleM.parameterCount == 4) handleM.invoke(extra, gen, res, allowSaf, label)
                else handleM.invoke(extra, gen, res, allowSaf)
            }
            // 4a. Corrupt local backup (notFound=false) with allowSafFallback=true -> MUST open SAF picker!
            val corruptRes = SettingsBackupCodec.BackupResult(false, "Некорректный JSON бэкапа", notFound = false)
            callHandle(gate.next(), corruptRes, true)
            checkEq("[UX-001] corrupt local backup opens SAF picker fallback", 1, safOpens.get())

            // 4b. Unsupported future schema local backup (notFound=false) -> MUST open SAF picker!
            val futureRes = SettingsBackupCodec.BackupResult(false, "Бэкап создан в более новой версии приложения", notFound = false, unsupportedFutureSchema = true)
            callHandle(gate.next(), futureRes, true)
            checkEq("[UX-001] unsupported future schema local backup opens SAF picker fallback", 2, safOpens.get())

            // 4c. SAF picker unavailable (false) -> emits clear LAN Web Remote guidance toast
            safOpenReturn.set(false); toasts.clear()
            callHandle(gate.next(), corruptRes, true)
            check("[UX-001] unavailable SAF picker emits LAN Web Remote fallback hint ($toasts)",
                toasts.any { it.contains("LAN Web-пульт") })

            // 4d. Corrupt SAF file (allowSafFallback=false) -> does NOT loop SAF picker!
            val opensBefore = safOpens.get(); toasts.clear()
            callHandle(gate.next(), corruptRes, false)
            checkEq("[UX-001] corrupt SAF file does not re-open SAF picker", opensBefore, safOpens.get())
            check("[UX-001] corrupt SAF file shows error toast", toasts.any { it.contains("Некорректный JSON") })

            // 4e. Valid SAF result with real display name & null display name
            val validState = store.readState().copy(appearance = store.readState().appearance.copy(dimPercent = 35))
            val validSafRes = SettingsBackupCodec.BackupResult(true, "Импортировано", validState, sourceFile = null, rawJson = SettingsBackupCodec.encode(validState))
            confirmMessages.clear()
            callHandle(gate.next(), validSafRes, false, "tv_kitchen.json")
            check("[UX-001] SAF confirm dialog shows real display name tv_kitchen.json ($confirmMessages)",
                confirmMessages.lastOrNull().orEmpty().contains("Файл: tv_kitchen.json"))
            callHandle(gate.next(), validSafRes, false, null)
            check("[UX-001] SAF confirm dialog with null display name shows 'выбранного файла' (NOT ambient_home_backup.json): $confirmMessages",
                confirmMessages.lastOrNull().orEmpty().contains("Файл: выбранного файла") &&
                    !confirmMessages.lastOrNull().orEmpty().contains("ambient_home_backup.json"))
        }

        // 5. onSafImportUri reads SAF stream OFF shared localIo (0 ioRunner calls) AND times out cleanly on stalled provider!
        val hasSafReadSeams = setSvcField(extra, "safReadTimeoutMs", 120L) &&
            setSvcField(extra, "safStreamOpener", null)
        check("[UX-001] SettingsExtraHelper exposes safStreamOpener & safReadTimeoutMs seams", hasSafReadSeams)
        if (hasSafReadSeams) {
            try {
                // 5a. Valid SAF stream -> runs OFF localIo (ioCalls stays 0!) and displays real SAF name!
                val validState = store.readState().copy(appearance = store.readState().appearance.copy(dimPercent = 35))
                val jsonBytes = SettingsBackupCodec.encode(validState).toByteArray(Charsets.UTF_8)
                val doneValid = CountDownLatch(1)
                confirmMessages.clear(); ioCalls.set(0)
                setSvcField(extra, "confirmDialogBuilder", { _: String, msg: String, _: String, _: () -> Unit, _: () -> Unit ->
                    confirmMessages.add(msg); doneValid.countDown(); unsafeAllocSvc(Dialog::class.java)
                })
                setSvcField(extra, "safStreamOpener", { _: Context, _: android.net.Uri ->
                    "bedroom_tv.json" to java.io.ByteArrayInputStream(jsonBytes)
                })
                findMethod42e(extraCls, "onSafImportUri", 1)!!.invoke(extra, allocFakeUri())
                check("[UX-001] onSafImportUri valid stream delivered confirm dialog", doneValid.await(3, TimeUnit.SECONDS))
                checkEq("[UX-001] onSafImportUri did NOT run on shared localIo (ioCalls==0)", 0, ioCalls.get())
                check("[UX-001] onSafImportUri displays real SAF name bedroom_tv.json ($confirmMessages)",
                    confirmMessages.lastOrNull().orEmpty().contains("Файл: bedroom_tv.json"))

                // 5b. Stalled SAF provider -> times out cleanly (<800ms), closes stream, emits timeout toast, NEVER freezes localIo!
                val streamClosed = AtomicBoolean(false)
                val stallRelease = CountDownLatch(1)
                val timeoutToastLatch = CountDownLatch(1)
                toasts.clear(); ioCalls.set(0)
                setSvcField(extra, "toastEmitter", { m: String -> toasts.add(m); timeoutToastLatch.countDown(); Unit })
                setSvcField(extra, "safStreamOpener", { _: Context, _: android.net.Uri ->
                    val stalled = object : java.io.InputStream() {
                        override fun read(): Int {
                            try { stallRelease.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                            return -1
                        }
                        override fun close() { streamClosed.set(true); stallRelease.countDown() }
                    }
                    "stalled.json" to stalled
                })
                val t0 = System.nanoTime()
                findMethod42e(extraCls, "onSafImportUri", 1)!!.invoke(extra, allocFakeUri())
                check("[UX-001] stalled SAF provider timed out & emitted toast", timeoutToastLatch.await(2, TimeUnit.SECONDS))
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                check("[UX-001] stalled SAF provider timed out rapidly (${elapsedMs}ms < 1000ms)", elapsedMs < 1_000L)
                checkEq("[UX-001] stalled SAF read never touched shared localIo (ioCalls==0)", 0, ioCalls.get())
                checkEq("[UX-001] stalled SAF stream closed on timeout", true, streamClosed.get())
                check("[UX-001] stalled SAF emits timeout toast ($toasts)", toasts.any { it.contains("Таймаут", ignoreCase = true) || it.contains("Ошибка", ignoreCase = true) })
                stallRelease.countDown()
            } finally {
                findMethod42e(extraCls, "onDestroy", 0)!!.invoke(extra)
            }
        }
    }

    private fun testCc7Test004M13All15UncoveredPathsCoverage(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "TEST-004")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "TEST-004")
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "TEST-004")
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "TEST-004")
        if (coordCls == null || extraCls == null || setCls == null || mainCls == null) return

        val tmpDir = Files.createTempDirectory("cc7_test004_").toFile()
        try {
            resetServiceCompanionStatus()
            LanWebRemoteService.setStatusListener(null)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())

            // --- Path 1 & 3: MainFeatureCoordinator.toggleWebRemoteFromDialog + maybeRequestNotifPermission ---
            val toggleCoordM = findMethod42e(coordCls, "toggleWebRemoteFromDialog", 0)
            val maybeNotifCoordM = findMethod42e(coordCls, "maybeRequestNotifPermission", 2)
            check("[TEST-004] MainFeatureCoordinator exposes toggleWebRemoteFromDialog & maybeRequestNotifPermission",
                toggleCoordM != null && maybeNotifCoordM != null)
            if (toggleCoordM != null && maybeNotifCoordM != null) {
                val store1 = LauncherStore(SvcMemPrefs(), null)
                val st1 = AtomicReference(store1.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = false, pin = "123456")) })
                val coord1 = instantiateFeatureCoordinator(coordCls, store1, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st1))
                val syncLog = CopyOnWriteArrayList<Boolean>()
                val toasts = CopyOnWriteArrayList<String>()
                val permReqs = CopyOnWriteArrayList<Int>()
                val dlgs = AtomicInteger(0)
                setSvcField(coord1, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(coord1, "mainDelayedPoster", { _: Runnable, _: Long -> true })
                setSvcField(coord1, "mainCallbacksRemover", { _: Runnable -> Unit })
                setSvcField(coord1, "activityAliveCheck", { true })
                setSvcField(coord1, "appContextProvider", { ctx })
                setSvcField(coord1, "resumed", true)
                setSvcField(coord1, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })
                setSvcField(coord1, "sdkIntProvider", { 33 })
                setSvcField(coord1, "notifPermissionChecker", { false })
                setSvcField(coord1, "notifPermissionRequester", { _: Array<String>, req: Int -> permReqs.add(req); Unit })
                setSvcField(coord1, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, _: () -> Unit -> dlgs.incrementAndGet(); unsafeAllocSvc(Dialog::class.java) })
                val hasWebSync = setSvcField(coord1, "webRemoteSync", { _: Context, en: Boolean -> syncLog.add(en); Unit })
                check("[TEST-004] MainFeatureCoordinator exposes webRemoteSync seam", hasWebSync)
                if (hasWebSync) {
                    toggleCoordM.invoke(coord1) // false -> true
                    checkEq("[TEST-004] coord toggle ON persists enabled=true", true, store1.readState().features.webRemote.enabled)
                    checkEq("[TEST-004] coord toggle ON syncs service(true) & requests notif perm", listOf(true) to listOf(3088), syncLog.toList() to permReqs.toList())
                    check("[TEST-004] coord toggle ON attaches ownedStatusListener", getSvcField(coord1, "ownedStatusListener") != null)
                    toggleCoordM.invoke(coord1) // true -> false
                    checkEq("[TEST-004] coord toggle OFF persists enabled=false & detaches listener", false to null,
                        store1.readState().features.webRemote.enabled to getSvcField(coord1, "ownedStatusListener"))
                    checkEq("[TEST-004] coord toggle OFF syncs service(false)", listOf(true, false), syncLog.toList())
                    // Throwing requestPermissions resets awaitingNotifPermission=false
                    setSvcField(coord1, "notifPermissionRequester", { _: Array<String>, _: Int -> throw SecurityException("denied") })
                    maybeNotifCoordM.invoke(coord1, true, true)
                    checkEq("[TEST-004] coord maybeRequestNotifPermission throw clears awaitingNotifPermission", false, getSvcField(coord1, "awaitingNotifPermission"))
                }
            }

            // --- Path 2 & 4: SettingsExtraHelper.toggleWebRemoteFromDialog + maybeRequestNotifPermissionIfNeeded ---
            val toggleExtraM = findMethod42e(extraCls, "toggleWebRemoteFromDialog", 0)
            val maybeNotifExtraM = findMethod42e(extraCls, "maybeRequestNotifPermissionIfNeeded", 0)
            check("[TEST-004] SettingsExtraHelper exposes toggleWebRemoteFromDialog & maybeRequestNotifPermissionIfNeeded",
                toggleExtraM != null && maybeNotifExtraM != null)
            if (toggleExtraM != null && maybeNotifExtraM != null) {
                val store2 = LauncherStore(SvcMemPrefs(), null)
                val st2 = AtomicReference(store2.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = false, pin = "654321")) })
                val extra2 = instantiateSettingsExtraHelper(extraCls, store2, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st2))
                val syncLog2 = CopyOnWriteArrayList<Boolean>()
                val permReqs2 = CopyOnWriteArrayList<Int>()
                setSvcField(extra2, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(extra2, "activityAliveCheck", { true })
                setSvcField(extra2, "appContextProvider", { ctx })
                setSvcField(extra2, "toastEmitter", { _: String -> Unit })
                setSvcField(extra2, "webRemoteSync", { _: Context, en: Boolean -> syncLog2.add(en); Unit })
                setSvcField(extra2, "webRemoteDialogBuilder", { _: Boolean, _: String, _: String, _: String, _: String, _: () -> Unit -> unsafeAllocSvc(Dialog::class.java) })
                setSvcField(extra2, "sdkIntProvider", { 33 })
                setSvcField(extra2, "notifPermissionChecker", { false })
                setSvcField(extra2, "notifPermissionRequester", { _: Array<String>, req: Int -> permReqs2.add(req); Unit })
                toggleExtraM.invoke(extra2) // OFF -> ON
                checkEq("[TEST-004] extra toggle ON enables & syncs(true) & prompts notif",
                    Triple(true, listOf(true), listOf(3088)),
                    Triple(store2.readState().features.webRemote.enabled, syncLog2.toList(), permReqs2.toList()))
                toggleExtraM.invoke(extra2) // ON -> OFF
                checkEq("[TEST-004] extra toggle OFF disables & detaches listener",
                    false to null, store2.readState().features.webRemote.enabled to getSvcField(extra2, "ownedStatusListener"))
                // Throwing requestPermissions resets awaitingNotifPermission=false
                setSvcField(extra2, "notifPermissionRequester", { _: Array<String>, _: Int -> throw RuntimeException("boom") })
                maybeNotifExtraM.invoke(extra2)
                checkEq("[TEST-004] extra maybeRequestNotifPermissionIfNeeded throw resets awaitingNotifPermission", false, getSvcField(extra2, "awaitingNotifPermission"))
            }

            // --- Path 5: MainFeatureCoordinator.cancelBootAutoLaunch ---
            val store5 = LauncherStore(SvcMemPrefs(), null)
            val st5 = AtomicReference(LauncherState())
            val ev5 = CopyOnWriteArrayList<Pair<String, String>>()
            val coord5 = instantiateFeatureCoordinator(coordCls, store5, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st5, eventsLog = ev5))
            val removed5 = AtomicInteger(0)
            setSvcField(coord5, "mainCallbacksRemover", { _: Runnable -> removed5.incrementAndGet(); Unit })
            val cancelBootM = findMethod42e(coordCls, "cancelBootAutoLaunch", 0)!!
            checkEq("[TEST-004] cancelBootAutoLaunch returns false when idle", false, cancelBootM.invoke(coord5))
            setSvcField(coord5, "bootPendingPkg", "org.tv.app")
            setSvcField(coord5, "bootBannerText", "Автозапуск через 3с")
            checkEq("[TEST-004] cancelBootAutoLaunch returns true when active", true, cancelBootM.invoke(coord5))
            checkEq("[TEST-004] cancelBootAutoLaunch clears pkg & banner", "" to "", getSvcField(coord5, "bootPendingPkg") to getSvcField(coord5, "bootBannerText"))
            check("[TEST-004] cancelBootAutoLaunch removes tick callback & marks WIDGETS_DIRTY", removed5.get() >= 1 && ev5.any { it.first == "WIDGETS_DIRTY" })

            // --- Path 6 & 7: MainFeatureCoordinator.searchCityAsync & SettingsExtraHelper.searchCityAsync ---
            val searchCoordM = findMethod42e(coordCls, "searchCityAsync", 1)
            val searchExtraM = findMethod42e(extraCls, "searchCityAsync", 1)
            check("[TEST-004] MainFeatureCoordinator & SettingsExtraHelper expose searchCityAsync(raw)", searchCoordM != null && searchExtraM != null)
            if (searchCoordM != null && searchExtraM != null) {
                val store6 = LauncherStore(SvcMemPrefs(), null)
                val st6 = AtomicReference(LauncherState())
                val coord6 = instantiateFeatureCoordinator(coordCls, store6, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, st6))
                val toasts6 = CopyOnWriteArrayList<String>()
                val searchRes6 = AtomicReference(WeatherClient.CitySearchResult(listOf(com.will.ambienthome.model.CityPreset("Казань", "Татарстан", 55.79, 49.10)), false))
                setSvcField(coord6, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(coord6, "mainDelayedPoster", { _: Runnable, _: Long -> true })
                setSvcField(coord6, "mainCallbacksRemover", { _: Runnable -> Unit })
                setSvcField(coord6, "elapsedClockMs", { 100_000L })
                setSvcField(coord6, "activityAliveCheck", { true })
                setSvcField(coord6, "resumed", true)
                setSvcField(coord6, "toastEmitter", { m: String, _: Boolean -> toasts6.add(m); Unit })
                setSvcField(coord6, "weatherFetcher", { _: WeatherConfig, _: Boolean -> WeatherClient.ForecastFetchResult(null, false, false, WeatherClient.ForecastFailureReason.NETWORK) })
                val hasCitySeam6 = setSvcField(coord6, "citySearcher", { _: String -> searchRes6.get() })
                check("[TEST-004] MainFeatureCoordinator exposes citySearcher seam", hasCitySeam6)
                if (hasCitySeam6) {
                    searchCoordM.invoke(coord6, "а") // too short
                    check("[TEST-004] coord searchCityAsync rejects <2 chars", toasts6.any { it.contains("минимум 2") })
                    toasts6.clear()
                    searchCoordM.invoke(coord6, "Казань")
                    checkEq("[TEST-004] coord searchCityAsync persists found city", "Казань", store6.readState().features.weather.cityName)
                    toasts6.clear()
                    searchRes6.set(WeatherClient.CitySearchResult(emptyList(), networkError = true))
                    searchCoordM.invoke(coord6, "Омск")
                    check("[TEST-004] coord searchCityAsync network error toast", toasts6.any { it.contains("Нет ответа") })
                    toasts6.clear()
                    searchRes6.set(WeatherClient.CitySearchResult(emptyList(), networkError = false))
                    searchCoordM.invoke(coord6, "Атлантида")
                    check("[TEST-004] coord searchCityAsync not-found toast", toasts6.any { it.contains("не найден") })
                }

                val store7 = LauncherStore(SvcMemPrefs(), null)
                val st7 = AtomicReference(LauncherState())
                val extra7 = instantiateSettingsExtraHelper(extraCls, store7, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st7))
                val toasts7 = CopyOnWriteArrayList<String>()
                val searchRes7 = AtomicReference(WeatherClient.CitySearchResult(listOf(com.will.ambienthome.model.CityPreset("Томск", "Томская", 56.49, 84.97)), false))
                setSvcField(extra7, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(extra7, "activityAliveCheck", { true })
                setSvcField(extra7, "toastEmitter", { m: String -> toasts7.add(m); Unit })
                val hasCitySeam7 = setSvcField(extra7, "citySearcher", { _: String -> searchRes7.get() })
                check("[TEST-004] SettingsExtraHelper exposes citySearcher seam", hasCitySeam7)
                if (hasCitySeam7) {
                    searchExtraM.invoke(extra7, " ")
                    check("[TEST-004] extra searchCityAsync rejects blank", toasts7.any { it.contains("минимум 2") })
                    toasts7.clear()
                    searchExtraM.invoke(extra7, "Томск")
                    checkEq("[TEST-004] extra searchCityAsync persists found city", "Томск", store7.readState().features.weather.cityName)
                    toasts7.clear()
                    searchRes7.set(WeatherClient.CitySearchResult(emptyList(), networkError = true))
                    searchExtraM.invoke(extra7, "Пермь")
                    check("[TEST-004] extra searchCityAsync network error toast", toasts7.any { it.contains("Нет ответа") })
                }
            }

            // --- Path 8, 9, 10: ejectUsb (success + fallback), saveDailyWallpaper (null/ok/fail), triggerWol (ok + exception) ---
            val store8 = LauncherStore(SvcMemPrefs(), null)
            val st8 = AtomicReference(LauncherState(features = FeatureState(wol = WolTarget(mac = "02:11:22:33:44:55"))))
            val dailyFileRef = AtomicReference<File?>(File(tmpDir, "daily.jpg"))
            val cb8 = Proxy.newProxyInstance(coordCls.classLoader, arrayOf(Class.forName("${coordCls.name}\$Callbacks"))) { _, m, a ->
                when (m.name) {
                    "currentState" -> st8.get()
                    "currentStatus" -> SystemStatus(wifiConnected = true, ip = "192.168.50.50")
                    "isNightNow", "isBlackoutActive" -> false
                    "currentDailyWallpaperFile" -> dailyFileRef.get()
                    "onStateMutated" -> { st8.set(a[0] as LauncherState); Unit }
                    else -> Unit
                }
            }
            val coord8 = instantiateFeatureCoordinator(coordCls, store8, { r -> r(); true }, { r -> r(); true }, cb8)
            val toasts8 = CopyOnWriteArrayList<String>()
            val now8 = AtomicReference(50_000L)
            setSvcField(coord8, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord8, "elapsedClockMs", { now8.get() })
            setSvcField(coord8, "activityAliveCheck", { true })
            setSvcField(coord8, "appContextProvider", { ctx })
            setSvcField(coord8, "resumed", true)
            setSvcField(coord8, "toastEmitter", { m: String, _: Boolean -> toasts8.add(m); Unit })
            setSvcField(coord8, "usbEjector", { _: Context, _: String -> RootBridgeClient.BridgeResult(true, "") })
            setSvcField(coord8, "dailyWallpaperSaver", { _: Context, f: File -> f })
            setSvcField(coord8, "wolSender", { _: WolTarget, _: String -> throw RuntimeException("udp fail") })

            findMethod42e(coordCls, "ejectUsb", 1)!!.invoke(coord8, UsbVolumeInfo("public:8,1", "MY_USB"))
            check("[TEST-004] ejectUsb success toasts label MY_USB", toasts8.any { it.contains("MY_USB") })

            var saveOkRes: Boolean? = null
            findMethod42e(coordCls, "saveDailyWallpaper", 1)!!.invoke(coord8, { ok: Boolean -> saveOkRes = ok; Unit })
            checkEq("[TEST-004] saveDailyWallpaper success resolves true", true, saveOkRes)
            dailyFileRef.set(null)
            var saveNullRes: Boolean? = null
            findMethod42e(coordCls, "saveDailyWallpaper", 1)!!.invoke(coord8, { ok: Boolean -> saveNullRes = ok; Unit })
            checkEq("[TEST-004] saveDailyWallpaper null file resolves false", false, saveNullRes)

            toasts8.clear()
            val triggerWolM = findMethod42e(coordCls, "triggerWol", 0)
            check("[TEST-004] MainFeatureCoordinator exposes triggerWol()", triggerWolM != null)
            triggerWolM?.invoke(coord8)
            check("[TEST-004] triggerWol exception emits fallback toast ($toasts8)", toasts8.any { it.contains("WOL") })

            // --- Path 11 & 12: onSafImportUri & handleLoadedBackupResult (already deeply covered in UX-001; sanity-verify here too) ---
            check("[TEST-004] SettingsExtraHelper exposes onSafImportUri(Uri)", findMethod42e(extraCls, "onSafImportUri", 1) != null)
            check("[TEST-004] SettingsExtraHelper exposes handleLoadedBackupResult",
                findMethod42e(extraCls, "handleLoadedBackupResult", 4) != null || findMethod42e(extraCls, "handleLoadedBackupResult", 3) != null)

            // --- Path 13: SettingsExtraHelper.openBootAppPicker ---
            val openBootM = findMethod42e(extraCls, "openBootAppPicker", 0)
            check("[TEST-004] SettingsExtraHelper exposes openBootAppPicker()", openBootM != null)
            if (openBootM != null) {
                val store13 = LauncherStore(SvcMemPrefs(), null)
                val st13 = AtomicReference(store13.readState())
                val bootLabels = CopyOnWriteArrayList<Pair<String, String>>()
                val extra13 = instantiateSettingsExtraHelper(extraCls, store13, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, st13, bootLabelLog = bootLabels))
                val choicesCaptured = AtomicReference<List<Pair<String, String>>>(emptyList())
                setSvcField(extra13, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(extra13, "activityAliveCheck", { true })
                setSvcField(extra13, "appContextProvider", { ctx })
                setSvcField(extra13, "bootIdReader", { "boot-picker-13" })
                val hasBootSeams = setSvcField(extra13, "appsLoader", { _: Context -> listOf("org.b" to "Бета", "org.a" to "Альфа") }) &&
                    setSvcField(extra13, "choiceListDialogBuilder", { _: String, items: List<Pair<String, String>>, onPick: (String) -> Unit, _: () -> Unit ->
                        choicesCaptured.set(items)
                        onPick("org.a")
                        unsafeAllocSvc(Dialog::class.java)
                    })
                check("[TEST-004] SettingsExtraHelper exposes appsLoader & choiceListDialogBuilder seams", hasBootSeams)
                if (hasBootSeams) {
                    openBootM.invoke(extra13)
                    checkEq("[TEST-004] openBootAppPicker puts Выкл first then sorted apps", listOf("", "org.a", "org.b"), choicesCaptured.get().map { it.first })
                    checkEq("[TEST-004] openBootAppPicker pick persists pkg & bootId",
                        "org.a" to "boot-picker-13",
                        store13.readState().features.bootAutoLaunch.packageName to store13.readState().features.bootAutoLaunch.lastHandledBootId)
                    checkEq("[TEST-004] openBootAppPicker resolves boot label to host", listOf("org.a" to "Альфа"), bootLabels.toList())
                }
            }

            // --- Path 14: SettingsActivity.handleActivityResult / onActivityResult & MainActivity.handleActivityResult ---
            val setActResM = findMethod42e(setCls, "handleActivityResult", 3)
            check("[TEST-004] SettingsActivity exposes handleActivityResult(requestCode, resultCode, dataUri)", setActResM != null)
            if (setActResM != null) {
                val store14 = LauncherStore(SvcMemPrefs(), null)
                val extra14 = instantiateSettingsExtraHelper(extraCls, store14, { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, AtomicReference(store14.readState())))
                val safOpenedUris = CopyOnWriteArrayList<android.net.Uri>()
                val done14 = CountDownLatch(1)
                setSvcField(extra14, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(extra14, "activityAliveCheck", { true })
                setSvcField(extra14, "appContextProvider", { ctx })
                setSvcField(extra14, "toastEmitter", { _: String -> done14.countDown(); Unit })
                setSvcField(extra14, "safStreamOpener", { _: Context, u: android.net.Uri -> safOpenedUris.add(u); "f.json" to null })
                val setAct = unsafeAllocSvc(setCls)
                setSvcField(setAct, "extraHelper", extra14)
                val fakeUri = allocFakeUri()
                // Wrong requestCode / RESULT_CANCELED / null URI -> ignored!
                setActResM.invoke(setAct, 9999, Activity.RESULT_OK, fakeUri)
                setActResM.invoke(setAct, SettingsExtraHelper.REQ_IMPORT_BACKUP, Activity.RESULT_CANCELED, fakeUri)
                setActResM.invoke(setAct, SettingsExtraHelper.REQ_IMPORT_BACKUP, Activity.RESULT_OK, null)
                checkEq("[TEST-004] invalid activity results do not invoke onSafImportUri", 0, safOpenedUris.size)
                // Valid REQ_IMPORT_BACKUP + RESULT_OK + Uri -> dispatches to extraHelper.onSafImportUri!
                setActResM.invoke(setAct, SettingsExtraHelper.REQ_IMPORT_BACKUP, Activity.RESULT_OK, fakeUri)
                check("[TEST-004] valid REQ_IMPORT_BACKUP result dispatches to onSafImportUri", done14.await(3, TimeUnit.SECONDS))
                checkEq("[TEST-004] onSafImportUri received exact Uri", 1, safOpenedUris.size)
                findMethod42e(extraCls, "onDestroy", 0)!!.invoke(extra14)
            }
            val mainActResM = findMethod42e(mainCls, "handleActivityResult", 3)
            check("[TEST-004] MainActivity exposes handleActivityResult(requestCode, resultCode, data)", mainActResM != null)
            if (mainActResM != null) {
                val mainAct = unsafeAllocSvc(mainCls)
                setSvcField(mainAct, "resumed", false)
                mainActResM.invoke(mainAct, 9999, Activity.RESULT_OK, null)
                checkEq("[TEST-004] MainActivity ignores unrelated requestCode", null, getSvcField(mainAct, "pendingSettingsReturn"))
                mainActResM.invoke(mainAct, 1001, Activity.RESULT_OK, null)
                check("[TEST-004] MainActivity queues pendingSettingsReturn for REQ_SETTINGS while paused",
                    getSvcField(mainAct, "pendingSettingsReturn") != null)
            }

            // --- Path 15: SettingsActivity.handlePermissionResult (REQ_MEDIA_PERM + REQ_NOTIF_PERM) & MainActivity.handlePermissionResult ---
            val setPermM = findMethod42e(setCls, "handlePermissionResult", 1)!!
            val actPerm = unsafeAllocSvc(setCls)
            val permBinds = AtomicInteger(0)
            val permIo = AtomicInteger(0)
            val mediaGranted = AtomicBoolean(false)
            setSvcField(actPerm, "diagGen", GenerationGate())
            setSvcField(actPerm, "netDiagGen", GenerationGate())
            setSvcField(actPerm, "state", LauncherState())
            setSvcField(actPerm, "resumed", true)
            setSvcField(actPerm, "rowsBinder", { permBinds.incrementAndGet(); Unit })
            setSvcField(actPerm, "localIoSubmitter", { _: () -> Unit -> permIo.incrementAndGet(); true })
            setSvcField(actPerm, "appContextProvider", { ctx })
            val hasMediaSeam = setSvcField(actPerm, "mediaPermChecker", { mediaGranted.get() })
            check("[TEST-004] SettingsActivity exposes mediaPermChecker seam", hasMediaSeam)
            if (hasMediaSeam) {
                setPermM.invoke(actPerm, 2001) // REQ_MEDIA_PERM denied -> bindRows, 0 loadDiagnosticsAsync
                checkEq("[TEST-004] REQ_MEDIA_PERM denied updates hasMediaPerm=false, binds rows, 0 diag IO",
                    Triple(false, 1, 0), Triple(getSvcField(actPerm, "hasMediaPerm"), permBinds.get(), permIo.get()))
                mediaGranted.set(true)
                setPermM.invoke(actPerm, 2001) // REQ_MEDIA_PERM granted -> bindRows + loadDiagnosticsAsync!
                checkEq("[TEST-004] REQ_MEDIA_PERM granted updates hasMediaPerm=true & reloads diagnostics",
                    Triple(true, 2, 1), Triple(getSvcField(actPerm, "hasMediaPerm"), permBinds.get(), permIo.get()))
                val extraPerm = instantiateSettingsExtraHelper(extraCls, LauncherStore(SvcMemPrefs(), null), { r -> r() }, { r -> r() }, buildSettingsHostProxy(extraCls, AtomicReference(LauncherState())))
                setSvcField(extraPerm, "awaitingNotifPermission", true)
                setSvcField(actPerm, "extraHelper", extraPerm)
                setPermM.invoke(actPerm, 3088) // REQ_NOTIF_PERM delegates to extraHelper.onRequestPermissionsResult
                checkEq("[TEST-004] REQ_NOTIF_PERM clears extraHelper.awaitingNotifPermission", false, getSvcField(extraPerm, "awaitingNotifPermission"))
            }

            // --- Path 16: SettingsActivity post-reconnect polling (pollPostReconnectDiagnostics live + stale + paused) ---
            val pollM = findMethod42e(setCls, "pollPostReconnectDiagnostics", 0)
            check("[TEST-004] SettingsActivity exposes pollPostReconnectDiagnostics()", pollM != null)
            if (pollM != null) {
                val actPoll = unsafeAllocSvc(setCls)
                val netGate = GenerationGate()
                val nGen = netGate.next()
                val boundSnaps = CopyOnWriteArrayList<DiagnosticsSnapshot>()
                val pollRows = AtomicInteger(0)
                setSvcField(actPoll, "netDiagGen", netGate)
                setSvcField(actPoll, "postReconnectNetGen", nGen)
                setSvcField(actPoll, "resumed", true)
                setSvcField(actPoll, "activityAliveCheck", { true })
                setSvcField(actPoll, "appContextProvider", { ctx })
                setSvcField(actPoll, "mainPoster", { r: Runnable -> r.run(); true })
                setSvcField(actPoll, "localIoSubmitter", { r: () -> Unit -> r(); true })
                setSvcField(actPoll, "diagnosticsBinder", { d: DiagnosticsSnapshot -> boundSnaps.add(d); Unit })
                setSvcField(actPoll, "rowsBinder", { pollRows.incrementAndGet(); Unit })
                val polledSnap = DiagnosticsSnapshot(43f, 1000L, 2000L, 90L, "schedutil", 1200, 400, SystemStatus(wifiConnected = true, ssid = "Reconn5G", ip = "192.168.50.77"))
                setSvcField(actPoll, "diagnosticsReader", { _: Context, _: SystemStatus? -> polledSnap })

                pollM.invoke(actPoll)
                checkEq("[TEST-004] post-reconnect poll updates lastIp & lastSsid", "192.168.50.77" to "Reconn5G", getSvcField(actPoll, "lastIp") to getSvcField(actPoll, "lastSsid"))
                checkEq("[TEST-004] post-reconnect poll binds diagnostics & rows", 1 to 1, boundSnaps.size to pollRows.get())

                // Stale netDiagGen suppresses poll!
                netGate.next()
                pollM.invoke(actPoll)
                checkEq("[TEST-004] stale post-reconnect poll ignored", 1, boundSnaps.size)

                // Paused activity suppresses poll!
                val nGen2 = netGate.next()
                setSvcField(actPoll, "postReconnectNetGen", nGen2)
                setSvcField(actPoll, "resumed", false)
                pollM.invoke(actPoll)
                checkEq("[TEST-004] paused post-reconnect poll ignored", 1, boundSnaps.size)
            }
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
            tmpDir.deleteRecursively()
        }
    }

    // =========================================================================
    // Phase 4.2 Wave B Stage 2B — 19 Spec IDs + UX-QW-01 Reorder Wiring
    // =========================================================================

    private fun newSleepMachineStage2b(
        requireArmedGate: Boolean = false,
        elapsedClockMs: () -> Long = { 10_000L },
        pendingTtlMs: Long = 10_000L,
        sleepGenProvider: () -> Long = { 1L },
        onUserWakeHook: () -> Unit = {},
        isSleepFadingProvider: () -> Boolean = { false }
    ): SleepBlackoutMachine {
        val ctor6 = SleepBlackoutMachine::class.java.declaredConstructors.firstOrNull { it.parameterCount == 6 }
        if (ctor6 != null) {
            ctor6.isAccessible = true
            return ctor6.newInstance(requireArmedGate, elapsedClockMs, pendingTtlMs, sleepGenProvider, onUserWakeHook, isSleepFadingProvider) as SleepBlackoutMachine
        }
        val ctor5 = SleepBlackoutMachine::class.java.declaredConstructors.first { it.parameterCount == 5 }.apply { isAccessible = true }
        return ctor5.newInstance(requireArmedGate, elapsedClockMs, pendingTtlMs, sleepGenProvider, onUserWakeHook) as SleepBlackoutMachine
    }

    private fun extractMethodCallSequenceFromClassBytes(cls: Class<*>, targetMethodName: String): List<Pair<String, String>> {
        val bytes = cls.getResourceAsStream("${cls.simpleName}.class")?.use { it.readBytes() } ?: return emptyList()
        val buf = java.nio.ByteBuffer.wrap(bytes)
        if (buf.int != 0xCAFEBABE.toInt()) return emptyList()
        buf.short; buf.short
        val cpCount = buf.short.toInt() and 0xFFFF
        val utf8 = arrayOfNulls<String>(cpCount)
        val classIdx = IntArray(cpCount)
        val natName = IntArray(cpCount)
        val refClass = IntArray(cpCount)
        val refNat = IntArray(cpCount)
        var i = 1
        while (i < cpCount) {
            when (val tag = buf.get().toInt() and 0xFF) {
                1 -> { val len = buf.short.toInt() and 0xFFFF; val arr = ByteArray(len); buf.get(arr); utf8[i] = String(arr, Charsets.UTF_8) }
                7 -> classIdx[i] = buf.short.toInt() and 0xFFFF
                8, 16, 19, 20 -> buf.short
                3, 4 -> buf.int
                5, 6 -> { buf.long; i++ }
                9, 10, 11 -> { refClass[i] = buf.short.toInt() and 0xFFFF; refNat[i] = buf.short.toInt() and 0xFFFF }
                12 -> { natName[i] = buf.short.toInt() and 0xFFFF; buf.short }
                15 -> { buf.get(); buf.short }
                17, 18 -> { buf.short; buf.short }
                else -> throw IllegalStateException("Unknown CP tag $tag")
            }
            i++
        }
        buf.short; buf.short; buf.short
        val ifCount = buf.short.toInt() and 0xFFFF
        repeat(ifCount) { buf.short }
        val fCount = buf.short.toInt() and 0xFFFF
        repeat(fCount) { buf.short; buf.short; buf.short; val ac = buf.short.toInt() and 0xFFFF; repeat(ac) { buf.short; val al = buf.int; buf.position(buf.position() + al) } }
        val mCount = buf.short.toInt() and 0xFFFF
        val calls = ArrayList<Pair<String, String>>()
        repeat(mCount) {
            buf.short
            val mName = utf8[buf.short.toInt() and 0xFFFF].orEmpty()
            buf.short
            val ac = buf.short.toInt() and 0xFFFF
            repeat(ac) {
                val aName = utf8[buf.short.toInt() and 0xFFFF].orEmpty()
                val al = buf.int
                val endPos = buf.position() + al
                if (mName == targetMethodName && aName == "Code") {
                    buf.short; buf.short
                    val codeLen = buf.int
                    val codeStart = buf.position()
                    var pc = 0
                    while (pc < codeLen) {
                        val op = bytes[codeStart + pc].toInt() and 0xFF
                        when (op) {
                            0xB6, 0xB7, 0xB8, 0xB9 -> {
                                val idx = ((bytes[codeStart + pc + 1].toInt() and 0xFF) shl 8) or (bytes[codeStart + pc + 2].toInt() and 0xFF)
                                val owner = utf8[classIdx[refClass[idx]]].orEmpty()
                                val callee = utf8[natName[refNat[idx]]].orEmpty()
                                calls.add(owner to callee)
                                pc += if (op == 0xB9) 5 else 3
                            }
                            0xBA -> pc += 5
                            0xAA -> {
                                val aligned = (pc + 4) and -4
                                val low = java.nio.ByteBuffer.wrap(bytes, codeStart + aligned + 4, 8).let { it.int to it.int }
                                pc = aligned + 12 + (low.second - low.first + 1) * 4
                            }
                            0xAB -> {
                                val aligned = (pc + 4) and -4
                                val npairs = java.nio.ByteBuffer.wrap(bytes, codeStart + aligned + 4, 4).int
                                pc = aligned + 8 + npairs * 8
                            }
                            0xC4 -> {
                                val sub = bytes[codeStart + pc + 1].toInt() and 0xFF
                                pc += if (sub == 0x84) 6 else 4
                            }
                            0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC -> pc += 2
                            0x11, 0x13, 0x14, 0x84, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F, 0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7, 0xA8,
                            0xB2, 0xB3, 0xB4, 0xB5, 0xBB, 0xBD, 0xC0, 0xC1, 0xC6, 0xC7 -> pc += 3
                            0xC5 -> pc += 4
                            0xC8, 0xC9 -> pc += 5
                            else -> pc += 1
                        }
                    }
                }
                buf.position(endPos)
            }
        }
        return calls
    }

    private fun testStage2bBug021PauseClearsStaleBlackout(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-021") ?: return
        val pausePolicyM = findMethod42e(SleepBlackoutMachine::class.java, "onPause", 0)
        val actPauseM = findMethod42e(mainCls, "handleActivityPause", 0)
        check("[BUG-021] SleepBlackoutMachine.onPause() & MainActivity.handleActivityPause() exist", pausePolicyM != null && actPauseM != null)
        if (pausePolicyM == null || actPauseM == null) return

        val wakeCalls = AtomicInteger(0)
        val fading = AtomicBoolean(false)
        val genRef = AtomicReference(1L)
        val m = newSleepMachineStage2b(
            requireArmedGate = true,
            sleepGenProvider = { genRef.get() },
            onUserWakeHook = { wakeCalls.incrementAndGet() },
            isSleepFadingProvider = { fading.get() }
        )

        // 1. Enter audioBlackout while resumed, then pause MainActivity (e.g. launching another app via Web Remote)
        m.onAudioBlackout(resumed = true)
        wakeCalls.set(0)
        checkEq("[BUG-021] pre-pause audioBlackout active", Triple(true, true, true), Triple(m.ambientBlackout, m.audioBlackout, m.inAmbientMode))

        val act = unsafeAllocSvc(mainCls)
        setSvcField(act, "mainHandler", unsafeAllocSvc(Handler::class.java))
        setSvcField(act, "sleepMachine", m)
        setSvcField(act, "resumed", true)
        actPauseM.invoke(act)

        checkEq("[BUG-021] MainActivity.handleActivityPause clears resumed & stale blackout flags",
            listOf(false, false, false, false),
            listOf(getSvcField(act, "resumed"), m.ambientBlackout, m.audioBlackout, m.inAmbientMode))

        // 2. Subsequent BAL-blocked sleep timer fires bridge KEY 3 -> onNewIntent(false, resumed=false): MUST NOT self-abort via onUserWakeHook!
        genRef.set(2L)
        val decBridgeHome = m.onNewIntent(hasBlackoutExtra = false, resumed = false)
        checkEq("[BUG-021] paused bridge KEY 3 HOME handled without calling onUserWakeHook", true to 0, decBridgeHome.handled to wakeCalls.get())

        // 3. Returning to onResume + SleepTimerController.attachListeners enters blackout cleanly
        m.onResume(hasBlackoutExtra = false)
        val decSleep = m.onSleepTimerBlackout()
        checkEq("[BUG-021] bridge blackout enters ambientBlackout with keepScreenOn=false & 0 spurious wakes",
            Triple(true, false, 0), Triple(m.ambientBlackout, decSleep.keepScreenOn, wakeCalls.get()))

        // 4. Negative criterion: while MainActivity is still resumed in foreground, active blackout stays intact until user wakes
        checkEq("[BUG-021] resumed foreground sleep blackout remains active", true, m.ambientBlackout)
        m.onNewIntent(hasBlackoutExtra = false, resumed = true)
        checkEq("[BUG-021] foreground HOME press wakes & invokes onUserWakeHook", false to 1, m.ambientBlackout to wakeCalls.get())
    }

    private fun testStage2bBug022AttachSleepBeforeFeaturesResume(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-022")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "BUG-022")
        if (mainCls == null || coordCls == null) return

        // 1. Compiled bytecode call order in MainActivity.onResume(): SleepTimerController.attachListeners MUST precede MainFeatureCoordinator.onResume!
        val calls = extractMethodCallSequenceFromClassBytes(mainCls, "onResume")
        val attachIdx = calls.indexOfFirst { it.first.endsWith("SleepTimerController") && it.second == "attachListeners" }
        val featResumeIdx = calls.indexOfFirst { it.first.endsWith("MainFeatureCoordinator") && it.second.startsWith("onResume") }
        check("[BUG-022] MainActivity.onResume compiled bytecode calls SleepTimerController.attachListeners ($attachIdx) BEFORE features.onResume ($featResumeIdx)",
            attachIdx >= 0 && featResumeIdx >= 0 && attachIdx < featResumeIdx)

        // 2. Behavioral verification: bridge blackout attached before features.onResume() suppresses API 33 POST_NOTIFICATIONS popup,
        // while normal non-blackout onResume() still prompts POST_NOTIFICATIONS on first run!
        val tmpDir = Files.createTempDirectory("cc7_s2b_bug022_").toFile()
        try {
            val store = LauncherStore(SvcMemPrefs(), null)
            val webEnabledState = store.updateFeatures { f -> f.copy(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456")) }
            val stRef = AtomicReference(webEnabledState)
            val sleepMachine = newSleepMachineStage2b(requireArmedGate = true)
            val blackoutRef = AtomicBoolean(false)
            val permPrompts = AtomicInteger(0)
            val cb = buildFeatureCallbacksProxy(coordCls, stRef, blackoutRef = blackoutRef)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, cb)
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir)
            setSvcField(coord, "appContextProvider", { ctx })
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord, "sdkIntProvider", { 33 })
            setSvcField(coord, "notifPermissionChecker", { false })
            setSvcField(coord, "notifPermissionRequester", { _: Array<String>, _: Int -> permPrompts.incrementAndGet(); Unit })

            // Bridge blackout fires on attachListeners BEFORE features.onResume() -> blackoutRef becomes true -> 0 permission popups!
            sleepMachine.onResume(hasBlackoutExtra = false)
            sleepMachine.onSleepTimerBlackout()
            blackoutRef.set(sleepMachine.ambientBlackout || sleepMachine.pendingSleepBlackout)
            val resumeM = findMethod42e(coordCls, "onResume", 1)!!
            resumeM.invoke(coord, false)
            checkEq("[BUG-022] bridge blackout active before features.onResume suppresses POST_NOTIFICATIONS popup", 0, permPrompts.get())

            // Normal resume without blackout still prompts POST_NOTIFICATIONS!
            findMethod42e(coordCls, "onPause", 0)!!.invoke(coord)
            findMethod42e(SleepBlackoutMachine::class.java, "onPause", 0)?.invoke(sleepMachine) ?: sleepMachine.onNewIntent(false, true)
            blackoutRef.set(false)
            resumeM.invoke(coord, false)
            checkEq("[BUG-022] normal non-blackout resume prompts POST_NOTIFICATIONS on API 33+", 1, permPrompts.get())
            findMethod42e(coordCls, "onDestroy", 0)!!.invoke(coord)
        } finally {
            SleepTimerController.detachListeners()
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bBug023SettingsReturnSkipRefreshStillProbes(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-023")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-023")
        if (mainCls == null || extraCls == null) return

        val dispatchM = findMethod42e(mainCls, "dispatchResumeAppRefresh", 2)
        check("[BUG-023] MainActivity exposes dispatchResumeAppRefresh(first, settingsPlan)", dispatchM != null)
        if (dispatchM == null) return

        val act = unsafeAllocSvc(mainCls)
        val refreshCalls = CopyOnWriteArrayList<Pair<String?, Boolean>>()
        val hasHook = setSvcField(act, "refreshAppsHook", { pkg: String?, onlyIfChanged: Boolean ->
            refreshCalls.add(pkg to onlyIfChanged); Unit
        })
        check("[BUG-023] MainActivity exposes refreshAppsHook", hasHook)

        val s0 = LauncherState()
        val planSkip = planSettingsReturn(s0, s0, rotateExtra = false, skipRefreshExtra = true, hasLoadedApps = true)
        checkEq("[BUG-023] skipRefreshExtra=true sets needsFullAppReload=false", false, planSkip.needsFullAppReload)

        // Returning from SettingsActivity with EXTRA_SKIP_APP_REFRESH=true MUST still dispatch onlyIfChanged=true probe!
        dispatchM.invoke(act, false, planSkip)
        checkEq("[BUG-023] Settings return with skipRefreshExtra=true dispatches onlyIfChanged=true probe",
            listOf<Pair<String?, Boolean>>(null to true), refreshCalls.toList())

        // Verify tracker fast-skips unchanged sequence (0 icon decodes) and reloads when sequence advanced 5 -> 6 or partial
        val tracker = AppRefreshTracker()
        val wol = WolTarget()
        val tPartial = tracker.beginRefresh(onlyIfChanged = true, wol = wol, hasApps = true)
        checkEq("[BUG-023] partial load (lastLoadedWol==null) disables fast-skip to recover", false, tPartial.canFastSkip)
        tracker.commitLoaded(tPartial.gen, 5, wol, s0.layout, queryComplete = true)
        val tUnchanged = tracker.beginRefresh(onlyIfChanged = true, wol = wol, hasApps = true)
        checkEq("[BUG-023] committed load enables fast-skip & changedSeq=null stays unchanged",
            true to true, tUnchanged.canFastSkip to tracker.evaluateProbe(tUnchanged.prevSeq, null).unchanged)
        checkEq("[BUG-023] changedSeq 5->6 triggers reload",
            false to 6, tracker.evaluateProbe(tUnchanged.prevSeq, 6).let { it.unchanged to it.candidateSeq })

        // Verify openSafBackupPicker() marks external settings opened so MainActivity performs full refresh on return
        val extMarked = AtomicInteger(0)
        val hostIface = Class.forName("${extraCls.name}\$Host")
        val stRef = AtomicReference(s0)
        val host = Proxy.newProxyInstance(extraCls.classLoader, arrayOf(hostIface)) { _, method, _ ->
            when (method.name) {
                "markExternalSettingsOpened" -> { extMarked.incrementAndGet(); Unit }
                "currentState" -> stRef.get()
                "isResumedNow" -> true
                else -> null
            }
        }
        val extra = instantiateSettingsExtraHelper(extraCls, LauncherStore(SvcMemPrefs(), null), { it() }, { it() }, host)
        setSvcField(extra, "safPickerOpener", { false })
        val pickerM = findMethod42e(extraCls, "openSafBackupPicker", 0)!!
        checkEq("[BUG-023] failed SAF picker returns false & does not mark external", false to 0, (pickerM.invoke(extra) as Boolean) to extMarked.get())
        setSvcField(extra, "safPickerOpener", { true })
        checkEq("[BUG-023] opened SAF picker returns true & calls markExternalSettingsOpened()", true to 1, (pickerM.invoke(extra) as Boolean) to extMarked.get())
    }

    private fun testStage2bBug056VirtualWolPartialLoad(requireAppShell: Boolean) {
        val policyKt = loadAppShellClass("com.will.ambienthome.AppLifecyclePolicyKt", requireAppShell, "BUG-056_lane2")
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-056_lane2")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "BUG-056_lane2")
        if (policyKt == null || mainCls == null || coordCls == null) return

        val hasNonVirtualM = findMethod42e(policyKt, "hasNonVirtualApps", 1)
        val canPartialEntriesM = findMethod42e(AppRefreshTracker::class.java, "canApplyPartialEntries", 4)
        val applyLoadedM = findMethod42e(mainCls, "applyLoadedAppsResult", 6)
        check("[BUG-056_lane2] hasNonVirtualApps, canApplyPartialEntries & applyLoadedAppsResult exist",
            hasNonVirtualM != null && canPartialEntriesM != null && applyLoadedM != null)
        if (hasNonVirtualM == null || canPartialEntriesM == null || applyLoadedM == null) return

        val wol = WolTarget("Домашний ПК", "02:11:22:33:44:55", "192.168.50.255")
        val wolEntry = AppEntry(CustomShortcuts.WOL_PACKAGE, "", wol.name, false, Long.MAX_VALUE, isVirtual = true)
        val realEntry = AppEntry("org.tv.smarttube", "Main", "SmartTube", true, 10L, isVirtual = false)
        checkEq("[BUG-056_lane2] WOL-only list has 0 non-virtual apps", false, hasNonVirtualM.invoke(null, listOf(wolEntry)))
        checkEq("[BUG-056_lane2] WOL + real app has non-virtual apps", true, hasNonVirtualM.invoke(null, listOf(wolEntry, realEntry)))

        val store = LauncherStore(SvcMemPrefs(), null)
        val bootState = store.updateFeatures { f ->
            f.copy(wol = wol, bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.tv.smarttube", lastHandledBootId = "old-boot"))
        }
        val stRef = AtomicReference(bootState)
        val bootIdCalls = AtomicInteger(0)
        val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef))
        setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
        setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
        setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
        setSvcField(coord, "bootIdReader", { bootIdCalls.incrementAndGet(); "new-boot-056" })
        setSvcField(coord, "uptimeClockMs", { 4_000L })
        setSvcField(coord, "activityAliveCheck", { true })
        setSvcField(coord, "resumed", true)

        val act = unsafeAllocSvc(mainCls)
        val tracker = AppRefreshTracker()
        setSvcField(act, "appRefresh", tracker)
        setSvcField(act, "state", bootState)
        setSvcField(act, "allApps", emptyList<AppEntry>())
        setSvcField(act, "features", coord)

        // 1. Both PM queries fail while WOL is configured -> ([wolEntry], queryComplete=false): MUST be rejected & NOT consume cold-boot!
        val t1 = tracker.beginRefresh(onlyIfChanged = false, wol = wol, hasApps = false)
        val acceptedWolOnly = applyLoadedM.invoke(act, t1.gen, 0, wol, listOf(wolEntry), false, null) as Boolean
        checkEq("[BUG-056_lane2] WOL-only failed PM query rejected by applyLoadedAppsResult", false, acceptedWolOnly)
        checkEq("[BUG-056_lane2] allApps stays empty & cold-boot NOT prematurely consumed",
            0 to 0, (getSvcField(act, "allApps") as List<*>).size to bootIdCalls.get())

        // 2. Subsequent load with real app + WOL shortcut succeeds, keeps WOL shortcut visible, and triggers cold-boot!
        val t2 = tracker.beginRefresh(onlyIfChanged = false, wol = wol, hasApps = false)
        val acceptedReal = applyLoadedM.invoke(act, t2.gen, 1, wol, listOf(realEntry, wolEntry), true, null) as Boolean
        val finalApps = getSvcField(act, "allApps") as List<*>
        checkEq("[BUG-056_lane2] real+WOL load accepted & preserves WOL virtual shortcut", true to 2, acceptedReal to finalApps.size)
        checkEq("[BUG-056_lane2] cold-boot auto-launch triggers once real apps arrive", 1, bootIdCalls.get())
    }

    private fun testStage2bConcurrency024SafTimeoutSignalAndPoolResilience(requireAppShell: Boolean) {
        val obsKt = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "CONCURRENCY-024") ?: return
        val newPoolM = findMethod42e(obsKt, "newSafBackupExecutor", 0)
        val readSafM = findMethod42e(obsKt, "readSafBackupWithTimeout", 6)
        val newSigM = findMethod42e(obsKt, "newSafCancellationSignal", 0)
        check("[CONCURRENCY-024] MainSystemObserversKt exposes newSafCancellationSignal, newSafBackupExecutor & readSafBackupWithTimeout",
            newSigM != null && newPoolM != null && readSafM != null)
        if (newSigM == null || newPoolM == null || readSafM == null) return

        val qField = obsKt.declaredFields.firstOrNull { it.name == "safQueryDisplayNameHook" }?.apply { isAccessible = true }
        val oField = obsKt.declaredFields.firstOrNull { it.name == "safOpenStreamHook" }?.apply { isAccessible = true }
        val cField = obsKt.declaredFields.firstOrNull { it.name == "safSignalCancelHook" }?.apply { isAccessible = true }
        check("[CONCURRENCY-024] SAF CancellationSignal & query/open hooks wired", qField != null && oField != null && cField != null)
        if (qField == null || oField == null || cField == null) return

        val tmpDir = Files.createTempDirectory("cc7_s2b_conc024_").toFile()
        val pool = newPoolM.invoke(null) as ExecutorService
        val holdLatch = CountDownLatch(1)
        val startedLatch = CountDownLatch(6)
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir)
            val fakeUri = allocFakeUri()

            // Part A: query() hangs > timeoutMs -> CancellationSignal MUST be cancelled AND openInputStream MUST run 0 times!
            val signalCancels = AtomicInteger(0)
            val streamOpens = AtomicInteger(0)
            val queryUnblock = CountDownLatch(1)
            cField.set(null, { _: android.os.CancellationSignal? -> signalCancels.incrementAndGet(); queryUnblock.countDown(); Unit })
            qField.set(null, { _: Context, _: android.net.Uri, _: android.os.CancellationSignal?, _: AtomicBoolean ->
                check("[CONCURRENCY-024] queryUnblock signaled on timeout", queryUnblock.await(2, TimeUnit.SECONDS))
                "hung_backup.json"
            })
            oField.set(null, { _: Context, _: android.net.Uri, _: android.os.CancellationSignal?, _: AtomicBoolean ->
                streamOpens.incrementAndGet()
                java.io.ByteArrayInputStream("{}".toByteArray())
            })

            @Suppress("UNCHECKED_CAST")
            val timedOutPair = readSafM.invoke(
                null, ctx, fakeUri, 45L, pool, null,
                { s: java.io.InputStream, name: String -> SettingsBackupCodec.importFromInputStream(s, LauncherState(), name) }
            ) as Pair<SettingsBackupCodec.BackupResult, String?>
            Thread.sleep(25L)
            checkEq("[CONCURRENCY-024] hung query returns timeout result", false, timedOutPair.first.success)
            check("[CONCURRENCY-024] timeout message mentions Таймаут", timedOutPair.first.message.contains("Таймаут"))
            checkEq("[CONCURRENCY-024] CancellationSignal cancelled on timeout", 1, signalCancels.get())
            checkEq("[CONCURRENCY-024] openInputStream invoked 0 times after query timeout", 0, streamOpens.get())

            // Part B: Saturated SynchronousQueue(max=6) pool -> readSafBackupWithTimeout still succeeds via overflow fallback without RejectedExecutionException!
            qField.set(null, null); oField.set(null, null); cField.set(null, null)
            repeat(6) {
                pool.execute {
                    startedLatch.countDown()
                    val released = try { holdLatch.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) { true }
                    if (!released) holdLatch.countDown()
                }
            }
            check("[CONCURRENCY-024] 6 pool workers saturated", startedLatch.await(2, TimeUnit.SECONDS))
            val validJson = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 48)))
            @Suppress("UNCHECKED_CAST")
            val saturatedPair = readSafM.invoke(
                null, ctx, fakeUri, 1_500L, pool,
                { _: Context, _: android.net.Uri -> "usb_backup.json" to java.io.ByteArrayInputStream(validJson.toByteArray(Charsets.UTF_8)) },
                { s: java.io.InputStream, name: String -> SettingsBackupCodec.importFromInputStream(s, LauncherState(), name) }
            ) as Pair<SettingsBackupCodec.BackupResult, String?>
            checkEq("[CONCURRENCY-024] saturated pool SAF read succeeds without rejection", true to "usb_backup.json",
                saturatedPair.first.success to saturatedPair.second)
        } finally {
            qField.set(null, null); oField.set(null, null); cField.set(null, null)
            holdLatch.countDown()
            pool.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bConcurrency027SafSeparateWaitPoolAndDestroyedGuard(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-027") ?: return
        val hasWaitField = extraCls.declaredFields.any { it.name == "safWaitExecutor" }
        check("[CONCURRENCY-027] SettingsExtraHelper separates safWaitExecutor from safExecutor", hasWaitField)
        if (!hasWaitField) return

        val tmpDir = Files.createTempDirectory("cc7_s2b_conc027_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir)
            val store = LauncherStore(SvcMemPrefs(), null)
            val stRef = AtomicReference(store.readState())
            val ioCalls = AtomicInteger(0)
            val dialogCount = AtomicInteger(0)
            val doneLatch = CountDownLatch(6)
            val hostIface = Class.forName("${extraCls.name}\$Host")
            val gate = GenerationGate()
            val host = Proxy.newProxyInstance(extraCls.classLoader, arrayOf(hostIface)) { _, m, _ ->
                when (m.name) {
                    "currentState" -> stRef.get()
                    "isResumedNow" -> true
                    "nextDialogGen" -> gate.next()
                    "invalidateDialogGen" -> { gate.invalidate(); Unit }
                    "isDialogGenCurrent" -> true
                    "showManagedDialog" -> { dialogCount.incrementAndGet(); null }
                    else -> null
                }
            }
            val extra = instantiateSettingsExtraHelper(extraCls, store, { ioCalls.incrementAndGet(); it() }, { it() }, host)
            val json = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 35)))
            val enterBarrier = CountDownLatch(1)
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "safReadTimeoutMs", 2_000L)
            setSvcField(extra, "safStreamOpener", { _: Context, _: android.net.Uri ->
                check("[CONCURRENCY-027] enterBarrier released", enterBarrier.await(1, TimeUnit.SECONDS))
                "parallel.json" to java.io.ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))
            })
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); doneLatch.countDown(); true })

            // Submit 6 concurrent SAF imports (previously deadlocked/rejected when outer + inner shared SynchronousQueue(max=6))
            val onSafM = findMethod42e(extraCls, "onSafImportUri", 1)!!
            val fakeUri = allocFakeUri()
            repeat(6) { onSafM.invoke(extra, fakeUri) }
            enterBarrier.countDown()
            check("[CONCURRENCY-027] all 6 concurrent onSafImportUri calls complete without starvation", doneLatch.await(4, TimeUnit.SECONDS))
            checkEq("[CONCURRENCY-027] 0 localIo saturation & all 6 SAF results delivered", 0 to 6, ioCalls.get() to dialogCount.get())

            val waitExec = getSvcField(extra, "safWaitExecutor") as? ExecutorService
            val safExec = getSvcField(extra, "safExecutor") as? ExecutorService
            check("[CONCURRENCY-027] distinct non-null executors active before destroy", waitExec != null && safExec != null && waitExec !== safExec)

            // Destroy helper: executors shut down & subsequent onSafImportUri creates 0 executors
            findMethod42e(extraCls, "onDestroy", 0)!!.invoke(extra)
            checkEq("[CONCURRENCY-027] executors shut down and nulled on onDestroy",
                listOf(true, true, null, null),
                listOf(waitExec?.isShutdown, safExec?.isShutdown, getSvcField(extra, "safWaitExecutor"), getSvcField(extra, "safExecutor")))
            onSafM.invoke(extra, fakeUri)
            checkEq("[CONCURRENCY-027] destroyed guard blocks executor resurrection after onDestroy",
                null to null, getSvcField(extra, "safWaitExecutor") to getSvcField(extra, "safExecutor"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bConcurrency033NotifPermDefersColdBootAndPauseClearsBanner(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-033") ?: return
        val tmpDir = Files.createTempDirectory("cc7_s2b_conc033_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir)
            val store = LauncherStore(SvcMemPrefs(), null)
            val initSt = store.updateFeatures { f ->
                f.copy(
                    webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456"),
                    bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.tv.kodi", lastHandledBootId = "prev-boot")
                )
            }
            val stRef = AtomicReference(initSt)
            val events = CopyOnWriteArrayList<Pair<String, String>>()
            val onlineStatus = AtomicReference(SystemStatus(wifiConnected = true, ip = "192.168.50.20", ssid = "TV5G"))
            val cb = buildFeatureCallbacksProxy(coordCls, stRef, statusRef = onlineStatus, eventsLog = events)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, cb)
            val permRequests = AtomicInteger(0)
            val bootReads = AtomicInteger(0)
            val delayedTasks = CopyOnWriteArrayList<Runnable>()
            setSvcField(coord, "appContextProvider", { ctx })
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "mainDelayedPoster", { r: Runnable, _: Long -> delayedTasks.add(r); true })
            setSvcField(coord, "mainCallbacksRemover", { r: Runnable -> delayedTasks.remove(r); Unit })
            setSvcField(coord, "sdkIntProvider", { 33 })
            setSvcField(coord, "notifPermissionChecker", { false })
            setSvcField(coord, "notifPermissionRequester", { _: Array<String>, code: Int -> if (code == 3088) permRequests.incrementAndGet(); Unit })
            setSvcField(coord, "bootIdReader", { bootReads.incrementAndGet(); "cold-boot-33" })
            setSvcField(coord, "uptimeClockMs", { 1_000L })

            val resumeM = findMethod42e(coordCls, "onResume", 1)!!
            val checkBootM = findMethod42e(coordCls, "checkColdBootAutoLaunch", 2)!!
            val permResM = findMethod42e(coordCls, "onRequestPermissionsResult", 1)!!
            val pauseM = findMethod42e(coordCls, "onPause", 0)!!

            // 1. onResume triggers Android 13+ POST_NOTIFICATIONS prompt -> awaitingNotifPermission == true
            resumeM.invoke(coord, false)
            checkEq("[CONCURRENCY-033] POST_NOTIFICATIONS requested on API 33", 1, permRequests.get())
            checkBootM.invoke(coord, true, { _: String -> "Kodi" })
            checkEq("[CONCURRENCY-033] checkColdBootAutoLaunch deferred while awaitingNotifPermission==true (bootId NOT stamped)",
                "prev-boot" to "", store.readState().features.bootAutoLaunch.lastHandledBootId to (getSvcField(coord, "bootBannerText") as String))

            // 2. Permission result returns while resumed -> cold-boot auto-launch resumes & shows countdown banner!
            permResM.invoke(coord, 3088)
            val bannerDuringCountdown = getSvcField(coord, "bootBannerText") as String
            checkEq("[CONCURRENCY-033] after permission result, bootId stamped once & countdown banner active",
                "cold-boot-33" to true, store.readState().features.bootAutoLaunch.lastHandledBootId to bannerDuringCountdown.contains("Kodi"))

            // 3. onPause() mid-countdown clears banner AND emits WIDGETS_DIRTY so HomeCanvasView removes frozen banner!
            events.clear()
            pauseM.invoke(coord)
            checkEq("[CONCURRENCY-033] onPause clears bootBannerText & emits WIDGETS_DIRTY",
                "" to true, (getSvcField(coord, "bootBannerText") as String) to events.any { it.first == "WIDGETS_DIRTY" })
            findMethod42e(coordCls, "onDestroy", 0)!!.invoke(coord)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bConcurrency036WeatherInFlightCoalescing(requireAppShell: Boolean) {
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "CONCURRENCY-036") ?: return
        val hasInFlightField = coordCls.declaredFields.any { it.name == "inFlightWeatherToken" }
        check("[CONCURRENCY-036] MainFeatureCoordinator tracks inFlightWeatherToken for coalescing", hasInFlightField)
        if (!hasInFlightField) return

        val msk = WeatherConfig("Москва-S2B", 55.7511, 37.6111)
        val kzn = WeatherConfig("Казань-S2B", 55.7911, 49.1011)
        run {
            val store = LauncherStore(SvcMemPrefs(), null)
            val stRef = AtomicReference(store.updateFeatures { it.copy(weather = msk) })
            val onlineNeeded = AtomicInteger(0)
            val toasts = CopyOnWriteArrayList<String>()
            val netQueue = CopyOnWriteArrayList<() -> Unit>()
            val mainQueue = CopyOnWriteArrayList<Runnable>()
            val fetchCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
            val snapMsk = WeatherSnapshot("Москва-S2B", 18, 17, 10, WeatherIcon.CLEAR, "Ясно", emptyList(), emptyList(), fetchedAtMs = 10_000L, sunrise = "05:30", sunset = "20:45")
            val snapKzn = snapMsk.copy(cityName = "Казань-S2B", tempC = 21)

            val cb = buildFeatureCallbacksProxy(coordCls, stRef, onlineNeededCount = onlineNeeded)
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> netQueue.add(r); true }, cb)
            setSvcField(coord, "resumed", true)
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "elapsedClockMs", { 50_000L })
            setSvcField(coord, "mainPoster", { r: Runnable -> mainQueue.add(r); true })
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord, "toastEmitter", { m: String, _: Boolean -> toasts.add(m); Unit })
            setSvcField(coord, "weatherFetcher", { c: WeatherConfig, force: Boolean ->
                fetchCalls.add(c.cityName to force)
                WeatherClient.ForecastFetchResult(if (c.cityName == "Казань-S2B") snapKzn else snapMsk, isFresh = true, fromCache = false, failureReason = WeatherClient.ForecastFailureReason.NONE)
            })

            val refresh2M = findMethod42e(coordCls, "refreshWeatherIfDue", 2)!!
            // 1. Background periodic fetch starts for Москва-S2B -> 1 net task queued
            refresh2M.invoke(coord, false, false)
            checkEq("[CONCURRENCY-036] initial fetch queues 1 net task", 1, netQueue.size)

            // 2. Overlapping manual user refresh + periodic timer for SAME city coalesce into the in-flight request (preserving user toast!)
            refresh2M.invoke(coord, true, true)
            refresh2M.invoke(coord, false, false)
            checkEq("[CONCURRENCY-036] overlapping same-city refreshes do NOT stack duplicate net tasks", 1, netQueue.size)
            check("[CONCURRENCY-036] upgraded userInitiated emits progress toast once", toasts.count { it.contains("Обновление погоды") } == 1)

            netQueue.removeAt(0).invoke()
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-036] single network fetch executed & snapshot applied", 1 to "Москва-S2B",
                fetchCalls.size to (getSvcField(coord, "weatherSnapshot") as? WeatherSnapshot)?.cityName)
            check("[CONCURRENCY-036] coalesced userInitiated feedback delivers 'Погода обновлена'", toasts.any { it.contains("Погода обновлена") })

            // 3. Negative criterion: switching city Москва-S2B -> Казань-S2B while Москва-S2B is in flight MUST NOT coalesce across different cities!
            refresh2M.invoke(coord, true, false)
            checkEq("[CONCURRENCY-036] Москва-S2B re-queued", 1, netQueue.size)
            stRef.set(store.updateFeatures { it.copy(weather = kzn) })
            refresh2M.invoke(coord, true, false)
            checkEq("[CONCURRENCY-036] different city Казань-S2B supersedes Москва-S2B & queues new fetch", 2, netQueue.size)
            while (netQueue.isNotEmpty()) netQueue.removeAt(0).invoke()
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-036] winning snapshot is Казань-S2B (stale Москва-S2B discarded)", "Казань-S2B",
                (getSvcField(coord, "weatherSnapshot") as? WeatherSnapshot)?.cityName)
        }
    }

    private fun testStage2bConcurrency004WakeAbortsActiveSleepFade(requireAppShell: Boolean) {
        loadAppShellClass("com.will.ambienthome.SleepBlackoutMachine", requireAppShell, "CONCURRENCY-004_lane2") ?: return
        val ctor6 = SleepBlackoutMachine::class.java.declaredConstructors.firstOrNull { it.parameterCount == 6 }
        val remoteWakeM = findMethod42e(SleepBlackoutMachine::class.java, "onRemoteWake", 1)
        check("[CONCURRENCY-004_lane2] SleepBlackoutMachine exposes isSleepFadingProvider & onRemoteWake", ctor6 != null && remoteWakeM != null)
        if (ctor6 == null || remoteWakeM == null) return

        val wakes = AtomicInteger(0)
        val fading = AtomicBoolean(true)
        val m = newSleepMachineStage2b(
            requireArmedGate = true,
            onUserWakeHook = { wakes.incrementAndGet() },
            isSleepFadingProvider = { fading.get() }
        )

        // 1. Paused HOME press during active 5-step volume fade MUST call onUserWakeHook() even before ambientBlackout is entered!
        m.onNewIntent(hasBlackoutExtra = false, resumed = false)
        checkEq("[CONCURRENCY-004_lane2] paused HOME mid-fade invokes onUserWakeHook", 1, wakes.get())

        // 2. Normal onResume(false) during active fade MUST also call onUserWakeHook()!
        m.onResume(hasBlackoutExtra = false)
        checkEq("[CONCURRENCY-004_lane2] onResume(false) mid-fade invokes onUserWakeHook", 2, wakes.get())

        // 3. Remote wake (Web Remote hdmi_wake) mid-fade MUST also call onUserWakeHook()!
        remoteWakeM.invoke(m, false)
        checkEq("[CONCURRENCY-004_lane2] onRemoteWake mid-fade invokes onUserWakeHook", 3, wakes.get())

        // 4. Negative criterion: when NOT fading, NOT resumed, and NOT in blackout, paused HOME/resume does NOT spam onUserWakeHook
        fading.set(false)
        m.onNewIntent(hasBlackoutExtra = false, resumed = false)
        m.onResume(hasBlackoutExtra = false)
        checkEq("[CONCURRENCY-004_lane2] non-fading non-blackout transitions do not call onUserWakeHook", 3, wakes.get())
    }

    private fun testStage2bBug060HdmiWakeExitsAmbientBlackout(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-060_lane2") ?: return
        val remoteWakeField = RemoteEventPlan::class.java.declaredFields.firstOrNull { it.name == "wakeFromBlackout" }?.apply { isAccessible = true }
        val handleRemoteM = findMethod42e(mainCls, "handleRemoteEvent", 1)
        check("[BUG-060_lane2] RemoteEventPlan.wakeFromBlackout & MainActivity.handleRemoteEvent exist", remoteWakeField != null && handleRemoteM != null)
        if (remoteWakeField == null || handleRemoteM == null) return

        RemoteEvent.consumePendingHdmiWake()
        val wakes = AtomicInteger(0)
        val keepScreenLog = CopyOnWriteArrayList<Boolean>()
        val machine = newSleepMachineStage2b(requireArmedGate = true, onUserWakeHook = { wakes.incrementAndGet() })
        val decEnter = machine.onSleepTimerBlackout()
        checkEq("[BUG-060_lane2] entered pitch-black sleep blackout (keepScreenOn=false)", true to false, machine.ambientBlackout to decEnter.keepScreenOn)

        val act = unsafeAllocSvc(mainCls)
        val store = LauncherStore(SvcMemPrefs(), null)
        setSvcField(act, "mainHandler", unsafeAllocSvc(Handler::class.java))
        setSvcField(act, "dialogSlot", SafeDialogSlot<Dialog>(dismissAction = {}))
        setSvcField(act, "netRecovery", ConnectivityRecoveryTracker())
        setSvcField(act, "recoveryGate", OnlineRecoveryGate())
        setSvcField(act, "store", store)
        setSvcField(act, "state", store.readState())
        setSvcField(act, "sleepMachine", machine)
        setSvcField(act, "resumed", true)
        setSvcField(act, "keepScreenOnHook", { on: Boolean -> keepScreenLog.add(on); Unit })

        // Simulate Web Remote dispatchAction("hdmi_wake") -> markHdmiWakeEvent() + notifyUiEvent(STATE_CHANGED)
        RemoteEvent.markHdmiWakeEvent()
        handleRemoteM.invoke(act, RemoteEvent.STATE_CHANGED)

        checkEq("[BUG-060_lane2] hdmi_wake immediately clears ambientBlackout & inAmbientMode",
            false to false, machine.ambientBlackout to machine.inAmbientMode)
        checkEq("[BUG-060_lane2] hdmi_wake restores FLAG_KEEP_SCREEN_ON=true & calls onUserWake",
            listOf(true) to 1, keepScreenLog.toList() to wakes.get())
        checkEq("[BUG-060_lane2] pending hdmi_wake latch consumed atomically", false, RemoteEvent.consumePendingHdmiWake())
    }

    private fun testStage2bBug059MediaKeysWakeSleepBlackoutPreserveAudioBlackoutAndReorder(requireAppShell: Boolean) {
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "BUG-059") ?: return
        val onHomeEventM = findMethod42e(mainCls, "onHomeEvent", 1)
        val moveStartM = findMethod42e(mainCls, "moveAppToStart", 1)
        val shiftM = findMethod42e(mainCls, "shiftApp", 2)
        check("[BUG-059] MainActivity exposes onHomeEvent, shiftApp & moveAppToStart",
            onHomeEventM != null && moveStartM != null && shiftM != null)
        if (onHomeEventM == null || moveStartM == null || shiftM == null) return

        val wakes = AtomicInteger(0)
        val keepOn = AtomicBoolean(true)
        val machine = newSleepMachineStage2b(requireArmedGate = true, onUserWakeHook = { wakes.incrementAndGet() })
        val store = LauncherStore(SvcMemPrefs(), null)
        val act = unsafeAllocSvc(mainCls)
        setSvcField(act, "mainHandler", unsafeAllocSvc(Handler::class.java))
        setSvcField(act, "dialogSlot", SafeDialogSlot<Dialog>(dismissAction = {}))
        setSvcField(act, "store", store)
        setSvcField(act, "state", store.readState())
        setSvcField(act, "sleepMachine", machine)
        setSvcField(act, "resumed", true)
        setSvcField(act, "keepScreenOnHook", { on: Boolean -> keepOn.set(on); Unit })

        // 1. Sleep Timer Blackout (ambientBlackout=true, audioBlackout=false): hardware media keys MUST exit blackout & call onUserWake!
        for (ev in listOf(
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_PLAY_PAUSE,
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_NEXT,
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_PREV
        )) {
            machine.onSleepTimerBlackout()
            keepOn.set(false)
            val beforeWake = wakes.get()
            onHomeEventM.invoke(act, ev)
            checkEq("[BUG-059] $ev during Sleep Timer Blackout exits ambientBlackout & restores keepScreenOn",
                Triple(false, true, beforeWake + 1), Triple(machine.ambientBlackout, keepOn.get(), wakes.get()))
        }

        // 2. Audio Blackout (ambientBlackout=true, audioBlackout=true): hardware media keys MUST preserve silent screen-off playback!
        machine.onAudioBlackout(resumed = true)
        keepOn.set(true)
        val wakesBeforeAudioKeys = wakes.get()
        for (ev in listOf(
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_PLAY_PAUSE,
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_NEXT,
            com.will.ambienthome.ui.HomeCanvasView.HomeEvent.MEDIA_PREV
        )) {
            onHomeEventM.invoke(act, ev)
            checkEq("[BUG-059] $ev during Audio Blackout preserves screen-off playback",
                Triple(true, true, wakesBeforeAudioKeys), Triple(machine.ambientBlackout, machine.audioBlackout, wakes.get()))
        }

        // 3. Stage-1 UX-QW-01 inline reorder wiring in MainActivity (shiftApp + moveAppToStart respecting pinned zone)
        val apps = listOf(
            AppEntry("pkg.pin1", "A", "Pin1", true, 1L),
            AppEntry("pkg.pin2", "A", "Pin2", true, 2L),
            AppEntry("pkg.u1", "A", "Unpin1", true, 3L),
            AppEntry("pkg.u2", "A", "Unpin2", true, 4L),
            AppEntry("pkg.u3", "A", "Unpin3", true, 5L)
        )
        val laidOut = store.updateAppsLayout { it.copy(pinnedPackages = listOf("pkg.pin1", "pkg.pin2"), dockOrder = apps.map { a -> a.packageName }) }
        setSvcField(act, "appRefresh", AppRefreshTracker())
        setSvcField(act, "state", laidOut)
        setSvcField(act, "allApps", apps)
        setSvcField(act, "visibleApps", apps)
        checkEq("[UX-QW-01] moveAppToStart moves unpinned pkg.u3 to start of unpinned zone (after pinned)",
            true, moveStartM.invoke(act, "pkg.u3") as Boolean)
        val orderedAfterMove = (getSvcField(act, "visibleApps") as List<*>).map { (it as AppEntry).packageName }
        checkEq("[UX-QW-01] unpinned moveToStart respects pinned boundary",
            listOf("pkg.pin1", "pkg.pin2", "pkg.u3", "pkg.u1", "pkg.u2"), orderedAfterMove)
    }

    private fun testStage2bConcurrency006BackupMainThreadMarshal(requireAppShell: Boolean) {
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "CONCURRENCY-006")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-006")
        if (setCls == null || extraCls == null) return

        // 1. SettingsActivity.resumed MUST be @Volatile
        val resumedField = setCls.getDeclaredField("resumed")
        checkEq("[CONCURRENCY-006] SettingsActivity.resumed is @Volatile", true, java.lang.reflect.Modifier.isVolatile(resumedField.modifiers))

        val impM = findMethod42e(extraCls, "commitBackupImportAsync", 3)!!
        val tmpDir = Files.createTempDirectory("cc7_s2b_conc006_").toFile()
        val svcListenerField = LanWebRemoteService::class.java.getDeclaredField("statusListener").apply { isAccessible = true }
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), null)
            val s0 = store.updateFeatures { f -> f.copy(webRemote = WebRemoteConfig(enabled = false, port = 8765, pin = "123456")) }
            val s1 = s0.copy(features = s0.features.copy(webRemote = s0.features.webRemote.copy(enabled = true)))
            val stRef = AtomicReference(s0)
            val resumed = AtomicBoolean(true)
            val gate = GenerationGate()
            val callOrder = CopyOnWriteArrayList<String>()
            val mainQueue = CopyOnWriteArrayList<Runnable>()
            val toasts = CopyOnWriteArrayList<String>()

            val hostIface = Class.forName("${extraCls.name}\$Host")
            val host = Proxy.newProxyInstance(extraCls.classLoader, arrayOf(hostIface)) { _, m, a ->
                when (m.name) {
                    "currentState" -> stRef.get()
                    "currentIp" -> "192.168.50.50"
                    "currentSsid" -> "Home5G"
                    "isResumedNow" -> resumed.get()
                    "nextDialogGen" -> gate.next()
                    "invalidateDialogGen" -> { gate.invalidate(); Unit }
                    "isDialogGenCurrent" -> gate.isCurrent((a[0] as Number).toLong())
                    "onBackupImported" -> {
                        val next = a[0] as LauncherState
                        stRef.set(next)
                        callOrder.add("onBackupImported:${next.features.webRemote.enabled}")
                        Unit
                    }
                    else -> null
                }
            }
            val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, host)
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "rowsBinder", { Unit })
            setSvcField(extra, "mainPoster", { r: Runnable -> mainQueue.add(r); true })
            setSvcField(extra, "sdkIntProvider", { 33 })
            setSvcField(extra, "notifPermissionChecker", { false })
            setSvcField(extra, "notifPermissionRequester", { _: Array<String>, _: Int -> callOrder.add("requestNotifPerm"); Unit })
            setSvcField(extra, "toastEmitter", { m: String -> toasts.add(m); Unit })
            setSvcField(extra, "webRemoteSync", { _: Context, en: Boolean ->
                callOrder.add("webRemoteSync:$en")
                // Emit transient stopped status (from old instance teardown) followed by BindException error
                LanWebRemoteService.reportServerStatus(false, 0, "")
                LanWebRemoteService.reportServerStatus(false, 8765, "BindException: Address already in use")
                Unit
            })

            // Step A: Before mainQueue runs, syncWebRemoteAfterBackupApply MUST NOT have run off-main!
            val g1 = gate.next()
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = SettingsBackupCodec.encode(s1)), g1)
            checkEq("[CONCURRENCY-006] 0 off-main webRemoteSync or statusListener attach before mainQueue drain",
                emptyList<String>() to null, callOrder.toList() to svcListenerField.get(null))

            // Step B: Drain mainQueue -> onBackupImported runs FIRST, then requestNotifPerm, then webRemoteSync(true),
            // transient ServerStatus(false,0,"") is ignored (seeing enabled=true), and localized port-bind error surfaces!
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-006] strict main-thread ordering: onBackupImported -> requestNotifPerm -> webRemoteSync",
                listOf("onBackupImported:true", "requestNotifPerm", "webRemoteSync:true"), callOrder.toList())
            check("[CONCURRENCY-006] transient stopped ignored & BindException error surfaced in Russian ($toasts)",
                toasts.any { it.contains("Порт :8765") })

            // Step C: Unchanged webRemote config -> 0 webRemoteSync calls!
            callOrder.clear()
            val s2SameWeb = stRef.get().copy(appearance = stRef.get().appearance.copy(dimPercent = 48))
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s2SameWeb, rawJson = SettingsBackupCodec.encode(s2SameWeb)), gate.next())
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-006] unchanged webRemote config skips webRemoteSync", listOf("onBackupImported:true"), callOrder.toList())

            // Step D: Pausing between IO commit and mainQueue drain never leaks static statusListener!
            callOrder.clear()
            val s3Off = stRef.get().copy(features = stRef.get().features.copy(webRemote = stRef.get().features.webRemote.copy(enabled = false)))
            val s4On = s3Off.copy(features = s3Off.features.copy(webRemote = s3Off.features.webRemote.copy(enabled = true)))
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s3Off, rawJson = SettingsBackupCodec.encode(s3Off)), gate.next())
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            callOrder.clear()
            impM.invoke(extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s4On, rawJson = SettingsBackupCodec.encode(s4On)), gate.next())
            resumed.set(false)
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-006] paused activity syncs service without leaking static statusListener",
                null, svcListenerField.get(null))
            findMethod42e(extraCls, "onDestroy", 0)!!.invoke(extra)
        } finally {
            LanWebRemoteService.setStatusListener(null)
            resetServiceCompanionStatus()
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bConcurrency026GracefulShutdownAndBackupNotify(requireAppShell: Boolean) {
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "CONCURRENCY-026")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "CONCURRENCY-026")
        if (setCls == null || extraCls == null) return

        // 1. Bytecode verification on SettingsActivity.onDestroy(): localIo MUST use graceful shutdown() (NOT shutdownNow()!)
        val destroyCalls = extractMethodCallSequenceFromClassBytes(setCls, "onDestroy")
        val shutdownCount = destroyCalls.count { it.first.endsWith("ExecutorService") && it.second == "shutdown" }
        val shutdownNowCount = destroyCalls.count { it.first.endsWith("ExecutorService") && it.second == "shutdownNow" }
        checkEq("[CONCURRENCY-026] SettingsActivity.onDestroy calls graceful shutdown() on localIo (1 shutdown, 1 shutdownNow on netIo)",
            1 to 1, shutdownCount to shutdownNowCount)

        // 2. Live durable fsync write on localIo completes cleanly under graceful shutdown without ClosedByInterruptException
        // AND commitBackupImportAsync / commitBackupRollbackAsync emit RemoteEvent.STATE_CHANGED!
        val tmpDir = Files.createTempDirectory("cc7_s2b_conc026_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val localExec = newDaemonSingleExecutor("test-conc026-local-io")
            val started = CountDownLatch(1)
            val allowWrite = CountDownLatch(1)
            val writeDone = CountDownLatch(1)
            val exportResRef = AtomicReference<SettingsBackupCodec.BackupResult?>(null)
            val interruptedRef = AtomicBoolean(false)
            try {
                localExec.execute {
                    started.countDown()
                    val released = try { allowWrite.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { interruptedRef.set(true); false }
                    if (!released && !interruptedRef.get()) interruptedRef.set(true)
                    interruptedRef.compareAndSet(false, Thread.currentThread().isInterrupted)
                    exportResRef.set(SettingsBackupCodec.exportToDisk(ctx, LauncherState(appearance = AppearanceState(dimPercent = 60))))
                    writeDone.countDown()
                }
                check("[CONCURRENCY-026] in-flight durable write started", started.await(2, TimeUnit.SECONDS))
                // Graceful shutdown() (matching SettingsActivity.onDestroy) lets in-flight FileChannel.force(true) complete cleanly!
                if (shutdownCount >= 1) localExec.shutdown() else localExec.shutdownNow()
                allowWrite.countDown()
                check("[CONCURRENCY-026] in-flight durable write finished", writeDone.await(3, TimeUnit.SECONDS))
                checkEq("[CONCURRENCY-026] durable fsync write not interrupted & backup exported cleanly",
                    false to true, interruptedRef.get() to (exportResRef.get()?.success == true))
            } finally {
                allowWrite.countDown()
                localExec.shutdownNow()
            }

            // 3. Quick BACK after confirming backup import/rollback still notifies MainActivity via RemoteEvent.STATE_CHANGED!
            val uiEvents = CopyOnWriteArrayList<RemoteEvent>()
            LanWebRemoteService.setUiEventListener { ev -> uiEvents.add(ev) }
            val store = LauncherStore(SvcMemPrefs(), null)
            val s0 = store.updateAppearance { it.copy(dimPercent = 12) }
            val s1 = s0.copy(appearance = s0.appearance.copy(dimPercent = 48))
            val stRef = AtomicReference(s0)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, buildSettingsHostProxy(extraCls, stRef, resumedRef = AtomicBoolean(false)))
            setSvcField(extra, "mainPoster", { _: Runnable -> false }) // simulate SettingsActivity destroyed before mainHandler runs
            setSvcField(extra, "activityAliveCheck", { false })
            setSvcField(extra, "webRemoteSync", { _: Context, _: Boolean -> Unit })
            findMethod42e(extraCls, "commitBackupImportAsync", 3)!!.invoke(
                extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", s1, rawJson = SettingsBackupCodec.encode(s1)), 1L
            )
            checkEq("[CONCURRENCY-026] backup import emits RemoteEvent.STATE_CHANGED even on quick BACK",
                listOf(RemoteEvent.STATE_CHANGED), uiEvents.toList())
            uiEvents.clear()
            findMethod42e(extraCls, "commitBackupRollbackAsync", 2)!!.invoke(extra, ctx, 2L)
            checkEq("[CONCURRENCY-026] backup rollback emits RemoteEvent.STATE_CHANGED even on quick BACK",
                listOf(RemoteEvent.STATE_CHANGED), uiEvents.toList())
        } finally {
            LanWebRemoteService.setUiEventListener(null)
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bBug004BackupImportAndRollbackStampBootId(requireAppShell: Boolean) {
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "BUG-004_lane2") ?: return
        val applyM = findMethod42e(extraCls, "executeTvBackupApply", 2)!!
        val rbM = findMethod42e(extraCls, "commitBackupRollbackAsync", 2)!!
        val tmpDir = Files.createTempDirectory("cc7_s2b_bug004_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), null)
            val s0 = store.readState() // bootAutoLaunch disabled, lastHandledBootId = ""
            val stRef = AtomicReference(s0)
            val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, buildSettingsHostProxy(extraCls, stRef))
            setSvcField(extra, "bootIdReader", { "boot-current-2026" })
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "rowsBinder", { Unit })
            setSvcField(extra, "toastEmitter", { _: String -> Unit })
            setSvcField(extra, "webRemoteSync", { _: Context, _: Boolean -> Unit })

            // 1. Import JSON backup enabling bootAutoLaunch -> MUST stamp "boot-current-2026" (NOT leave "" to fire in current session!)
            val importedCandidate = s0.copy(
                features = s0.features.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.tv.kodi", lastHandledBootId = "old-foreign-boot"))
            )
            val res = applyM.invoke(
                extra, ctx, SettingsBackupCodec.BackupResult(true, "ok", importedCandidate, rawJson = SettingsBackupCodec.encode(importedCandidate))
            ) as SettingsBackupCodec.ImportApplyResult
            val afterBoot = store.readState().features.bootAutoLaunch
            checkEq("[BUG-004_lane2] backup import stamps current bootId on newly enabled bootAutoLaunch",
                SettingsBackupCodec.ImportStatus.APPLIED to "boot-current-2026", res.status to afterBoot.lastHandledBootId)
            checkEq("[BUG-004_lane2] does NOT trigger in current boot, DOES trigger on next reboot",
                false to true,
                BootAutoLaunch.shouldTrigger("boot-current-2026", afterBoot) to BootAutoLaunch.shouldTrigger("boot-next-2026", afterBoot))

            // 2. Rollback to a pre-import undo state that had bootAutoLaunch enabled with stale bootId while current state has it disabled -> ALSO stamps current bootId!
            val undoWithStaleBoot = s0.copy(
                features = s0.features.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "org.tv.vlc", lastHandledBootId = "stale-boot-0"))
            )
            store.updateFeatures { f -> f.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = false, packageName = "", lastHandledBootId = "")) }
            SettingsBackupCodec.savePreImportUndo(ctx, undoWithStaleBoot)
            rbM.invoke(extra, ctx, 1L)
            val rolledBoot = store.readState().features.bootAutoLaunch
            checkEq("[BUG-004_lane2] backup rollback stamps current bootId when re-enabling bootAutoLaunch",
                "org.tv.vlc" to "boot-current-2026", rolledBoot.packageName to rolledBoot.lastHandledBootId)
            checkEq("[BUG-004_lane2] rolled-back bootAutoLaunch triggers only after actual reboot",
                false to true,
                BootAutoLaunch.shouldTrigger("boot-current-2026", rolledBoot) to BootAutoLaunch.shouldTrigger("boot-reboot-2", rolledBoot))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bUxQw03BackupDiffPreviewRollbackSummaryAndCorruptToast(requireAppShell: Boolean) {
        val obsKt = loadAppShellClass("com.will.ambienthome.MainSystemObserversKt", requireAppShell, "UX-QW-03_lane2")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "UX-QW-03_lane2")
        if (obsKt == null || extraCls == null) return

        val fmtImpM = findMethod42e(obsKt, "formatBackupImportConfirmMessage", 4)
        val fmtRbM = findMethod42e(obsKt, "formatBackupRollbackConfirmMessage", 2)
        val handleResM = findMethod42e(extraCls, "handleLoadedBackupResult", 4)
        val rbM = findMethod42e(extraCls, "rollbackBackup", 0)
        check("[UX-QW-03_lane2] formatBackupImportConfirmMessage, formatBackupRollbackConfirmMessage, handleLoadedBackupResult & rollbackBackup exist",
            fmtImpM != null && fmtRbM != null && handleResM != null && rbM != null)
        if (fmtImpM == null || fmtRbM == null || handleResM == null || rbM == null) return

        // 1. Russian 'Было → Станет' preview + Web Remote warning without mutating store
        val cur = LauncherState(
            appearance = AppearanceState(dimPercent = 22),
            features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8765, pin = "123456"))
        )
        val cand = cur.copy(
            appearance = cur.appearance.copy(dimPercent = 48),
            features = cur.features.copy(webRemote = cur.features.webRemote.copy(enabled = false, port = 9090))
        )
        val preview = fmtImpM.invoke(null, "ambient_home_backup.json", cur, cand, SettingsBackupCodec.encode(cand)) as String
        check("[UX-QW-03_lane2] import confirm message shows 'Было → Станет' diff & Web Remote disable warning ($preview)",
            preview.contains("Было → Станет") && preview.contains("22%") && preview.contains("48%") && preview.contains("Web-пульт"))

        // 2. handleLoadedBackupResult MUST explicitly toast res.message when !res.notFound (corrupt/future schema) BEFORE opening SAF picker!
        val tmpDir = Files.createTempDirectory("cc7_s2b_uxqw03_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val store = LauncherStore(SvcMemPrefs(), null)
            store.replaceStateIfChanged({ cur }, { true }, true)
            val stRef = AtomicReference(cur)
            val gate = GenerationGate()
            val events = CopyOnWriteArrayList<String>()
            val confirmMessages = CopyOnWriteArrayList<String>()
            val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, buildSettingsHostProxy(extraCls, stRef, dialogGate = gate))
            setSvcField(extra, "appContextProvider", { ctx })
            setSvcField(extra, "activityAliveCheck", { true })
            setSvcField(extra, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(extra, "toastEmitter", { m: String -> events.add("toast:$m"); Unit })
            setSvcField(extra, "safPickerOpener", { events.add("safPicker"); true })
            setSvcField(extra, "confirmDialogBuilder", { _: String, msg: String, _: String, _: () -> Unit, _: () -> Unit ->
                confirmMessages.add(msg); unsafeAllocSvc(Dialog::class.java)
            })

            // Case A: Corrupt/future-schema disk file (!notFound) -> toast(res.message) strictly BEFORE safPicker!
            val gCorrupt = gate.next()
            handleResM.invoke(
                extra, gCorrupt,
                SettingsBackupCodec.BackupResult(false, "Бэкап создан в более новой версии приложения", notFound = false),
                true, null
            )
            checkEq("[UX-QW-03_lane2] corrupt/future-schema disk backup toasts error BEFORE opening SAF picker",
                listOf("toast:Бэкап создан в более новой версии приложения", "safPicker"), events.toList())

            // Case B: Missing disk file (notFound=true) -> opens SAF picker quietly without error toast!
            events.clear()
            handleResM.invoke(
                extra, gate.next(),
                SettingsBackupCodec.BackupResult(false, "Файл не найден", notFound = true),
                true, null
            )
            checkEq("[UX-QW-03_lane2] notFound disk backup opens SAF picker without error toast", listOf("safPicker"), events.toList())

            // Case C: Pre-import undo rollback confirmation shows savedAtMs ("Сохранено:") + summary + change count!
            SettingsBackupCodec.savePreImportUndo(ctx, cand)
            confirmMessages.clear()
            rbM.invoke(extra)
            check("[UX-QW-03_lane2] rollback confirm dialog includes savedAtMs ('Сохранено:') & change summary ($confirmMessages)",
                confirmMessages.size == 1 && confirmMessages[0].contains("Сохранено:") && confirmMessages[0].contains("Было → Станет"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bUxQw04LocalizedWarningsSectionsAndServiceHints(requireAppShell: Boolean) {
        val policyKt = loadAppShellClass("com.will.ambienthome.AppLifecyclePolicyKt", requireAppShell, "UX-QW-04_lane2")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "UX-QW-04_lane2")
        val svcCompCls = loadAppShellClass("com.will.ambienthome.LanWebRemoteService\$Companion", requireAppShell, "UX-QW-04_lane2")
        if (policyKt == null || extraCls == null || svcCompCls == null) return

        val locSecM = findMethod42e(extraCls, "localizeBackupSectionKey", 1)
        val warnM = findMethod42e(extraCls, "formatBackupImportWarnings", 1)
        val hintM = findMethod42e(policyKt, "localizeWebRemoteErrorHint", 2)
        val svcErrM = findMethod42e(svcCompCls, "formatServiceError", 3)
        check("[UX-QW-04_lane2] localizeBackupSectionKey, formatBackupImportWarnings, localizeWebRemoteErrorHint & formatServiceError exist",
            locSecM != null && warnM != null && hintM != null && svcErrM != null)
        if (locSecM == null || warnM == null || hintM == null || svcErrM == null) return

        val extra = instantiateSettingsExtraHelper(extraCls, LauncherStore(SvcMemPrefs(), null), { it() }, { it() }, buildSettingsHostProxy(extraCls, AtomicReference(LauncherState())))

        // 1. All 8 backup section keys map to Russian labels
        val secKeys = listOf("appearance", "layout", "night", "weather", "webRemote", "wol", "bootAutoLaunch", "sleep")
        val secLabels = secKeys.map { k -> k to (locSecM.invoke(extra, k) as String) }
        check("[UX-QW-04_lane2] all 8 backup section keys localized to distinct Russian labels ($secLabels)",
            secLabels.all { (k, v) -> v != k && v.any { ch -> ch in 'А'..'я' } } && secLabels.map { it.second }.toSet().size == 8)

        // 2. Warning dot-paths localized in UI formatter while raw wire keys from SettingsBackupCodec.collectImportWarnings stay English!
        val badWireJson = """{"schemaVersion":3,"appearance":{"dimPercent":"bad"},"wol":{"broadcastIp":"999.9.9.9"},"webRemote":{"port":"bad"}}"""
        val rawWarnings = SettingsBackupCodec.collectImportWarnings(badWireJson)
        check("[UX-QW-04_lane2] raw wire keys preserved for API compatibility ($rawWarnings)",
            rawWarnings.containsAll(listOf("appearance.dimPercent", "wol.broadcastIp", "webRemote.port")))
        val uiToast = warnM.invoke(extra, rawWarnings) as String
        check("[UX-QW-04_lane2] UI toast localizes dot-paths to Russian without raw English dot-paths ($uiToast)",
            uiToast.contains("Затемнение обоев") && uiToast.contains("Широковещательный IP (WoL)") &&
                uiToast.contains("Порт LAN Web-пульта") && !uiToast.contains("appearance.dimPercent"))

        // 3. Service start error formatting maps BindException / SecurityException / FGS restriction to Russian hints while keeping unknown Throwable context
        val bindHint = svcErrM.invoke(LanWebRemoteService.Companion, "Ошибка запуска", java.net.BindException("Address already in use"), 8765) as String
        val secHint = svcErrM.invoke(LanWebRemoteService.Companion, "Ошибка запуска", SecurityException("denied"), 8765) as String
        val fgsHint = hintM.invoke(null, "ForegroundServiceStartNotAllowedException: bg blocked", 8765) as String
        val unkHint = svcErrM.invoke(LanWebRemoteService.Companion, "Ошибка запуска", IllegalStateException("custom_socket_err"), 8765) as String
        check("[UX-QW-04_lane2] BindException mapped to Russian port hint ($bindHint)", bindHint.contains("Порт :8765") && !bindHint.contains("BindException"))
        check("[UX-QW-04_lane2] SecurityException mapped to Russian permission hint ($secHint)", secHint.contains("разрешений") && !secHint.contains("SecurityException"))
        check("[UX-QW-04_lane2] ForegroundServiceStartNotAllowedException mapped to Russian foreground hint ($fgsHint)", fgsHint.contains("Фоновый запуск ограничен"))
        check("[UX-QW-04_lane2] unknown Throwable preserves diagnostic context ($unkHint)", unkHint.contains("custom_socket_err"))
    }

    private fun testStage2bUxQw05SettingsObsidianGlassLayoutChevronsAndFooter(requireAppShell: Boolean) {
        val setCompCls = loadAppShellClass("com.will.ambienthome.SettingsActivity\$Companion", requireAppShell, "UX-QW-05")
        val extraKt = loadAppShellClass("com.will.ambienthome.SettingsExtraHelperKt", requireAppShell, "UX-QW-05")
        if (setCompCls == null || extraKt == null) return

        val metricsM = findMethod42e(setCompCls, "computeSettingsLayoutMetrics", 4)
        val fmtRowM = findMethod42e(extraKt, "formatSettingRowDisplayValue", 3)
        check("[UX-QW-05] SettingsActivity.computeSettingsLayoutMetrics & formatSettingRowDisplayValue exist",
            metricsM != null && fmtRowM != null)
        if (metricsM == null || fmtRowM == null) return

        // 1. Verify >=5% TV overscan margins, centered maxWidth = min(safeW, (1480*u).toInt()), Day vs Night Obsidian Glass tokens & D-pad footer
        for ((w, h, dens) in listOf(Triple(1280, 720, 1.33f), Triple(1920, 1080, 2.0f), Triple(2560, 1080, 2.0f), Triple(3840, 2160, 3.0f))) {
            val dayM = metricsM.invoke(SettingsActivity.Companion, w, h, dens, false)!!
            val nightM = metricsM.invoke(SettingsActivity.Companion, w, h, dens, true)!!
            val padH = getSvcField(dayM, "padH") as Int
            val padV = getSvcField(dayM, "padV") as Int
            val safeW = getSvcField(dayM, "safeW") as Int
            val colW = getSvcField(dayM, "columnWidthPx") as Int
            val u = com.will.ambienthome.ui.UiDesignSpec.scaleUnit(h)
            val expColW = minOf(safeW, (1480f * u).toInt())
            check("[UX-QW-05] ${w}x${h} enforces >=5% overscan margins (padH=$padH padV=$padV)",
                padH >= kotlin.math.ceil(w * 0.05).toInt() && padV >= kotlin.math.ceil(h * 0.05).toInt())
            checkEq("[UX-QW-05] ${w}x${h} constrains centered column width to min(safeW, 1480*u)", expColW, colW)
            val dayBg = (getSvcField(dayM, "backdropColors") as IntArray).toList()
            val nightBg = (getSvcField(nightM, "backdropColors") as IntArray).toList()
            val dayRim = getSvcField(dayM, "rimColor") as Int
            val nightRim = getSvcField(nightM, "rimColor") as Int
            check("[UX-QW-05] ${w}x${h} adapts Obsidian Glass backdrop & rim to Night Cinema warm tint",
                dayBg != nightBg && dayRim != nightRim)
            checkEq("[UX-QW-05] fixed D-pad footer text", "◀/▶ изменить · OK выбрать · Назад — выход", getSvcField(dayM, "footerText"))
        }

        // 2. Row affordances: cyclic '◀  val  ▶', picker/navigation trailing '›', instant action plain
        checkEq("[UX-QW-05] cyclic row affordance", "◀  35%  ▶", fmtRowM.invoke(null, "35%", true, false))
        checkEq("[UX-QW-05] picker row with value trailing chevron", "Москва  ›", fmtRowM.invoke(null, "Москва", false, true))
        checkEq("[UX-QW-05] navigation row empty value trailing chevron", "›", fmtRowM.invoke(null, "", false, true))
        checkEq("[UX-QW-05] instant action row omits chevron", "Сохранено", fmtRowM.invoke(null, "Сохранено", false, false))
    }

    private fun testStage2bFeatQw02PresetsNightDimWallpaperPickerRefreshDailyAndAudioBlackout(requireAppShell: Boolean) {
        val policyKt = loadAppShellClass("com.will.ambienthome.AppLifecyclePolicyKt", requireAppShell, "FEAT-QW-02_lane2")
        val setCls = loadAppShellClass("com.will.ambienthome.SettingsActivity", requireAppShell, "FEAT-QW-02_lane2")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "FEAT-QW-02_lane2")
        val mainCls = loadAppShellClass("com.will.ambienthome.MainActivity", requireAppShell, "FEAT-QW-02_lane2")
        if (policyKt == null || setCls == null || extraCls == null || mainCls == null) return

        val fmtWpIntM = findMethod42e(policyKt, "formatWallpaperIntervalLabel", 1)
        val buildChoicesM = findMethod42e(policyKt, "buildWallpaperChoiceItems", 4)
        val stepNightDimM = findMethod42e(extraCls, "stepNightDimLocked", 1)
        val openWpPickerM = findMethod42e(setCls, "openWallpaperItemPicker", 0)
        val prepDailyM = findMethod42e(setCls, "prepareRefreshDailyState", 0)
        val shortcutM = findMethod42e(mainCls, "onAmbientAudioBlackoutShortcut", 1)
        val audioBlackout2M = findMethod42e(SleepBlackoutMachine::class.java, "onAudioBlackout", 2)
        check("[FEAT-QW-02_lane2] all Stage-2B FEAT-QW-02 hooks & methods exist",
            fmtWpIntM != null && buildChoicesM != null && stepNightDimM != null &&
                openWpPickerM != null && prepDailyM != null && shortcutM != null && audioBlackout2M != null)
        if (fmtWpIntM == null || buildChoicesM == null || stepNightDimM == null ||
            openWpPickerM == null || prepDailyM == null || shortcutM == null || audioBlackout2M == null) return

        // 1. Expanded WP_INTERVALS (up to 1440m with hour labels), DIM_VALUES (22 -> 35 preserved), AMBIENT_VALUES (1/2/30/60m)
        check("[FEAT-QW-02_lane2] WP_INTERVALS includes 120..1440m", listOf(120, 240, 360, 720, 1440).all { it in WP_INTERVALS })
        checkEq("[FEAT-QW-02_lane2] hour labels for 120m and 1440m", "2 ч" to "24 ч",
            (fmtWpIntM.invoke(null, 120) as String) to (fmtWpIntM.invoke(null, 1440) as String))
        checkEq("[FEAT-QW-02_lane2] DIM_VALUES preserves 22 -> 35 step", 35, nextPresetInt(DIM_VALUES, 22))
        check("[FEAT-QW-02_lane2] AMBIENT_VALUES includes 1, 2, 30, 60m", listOf(1, 2, 30, 60).all { it in AMBIENT_VALUES })

        // 2. Cyclic 'Ночное затемнение' (nightDimPercent 30-82%) in SettingsExtraHelper
        val store = LauncherStore(SvcMemPrefs(), null)
        val stRef = AtomicReference(store.readState())
        val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, buildSettingsHostProxy(extraCls, stRef))
        val seenNightDims = LinkedHashSet<Int>()
        repeat(8) {
            val next = stepNightDimM.invoke(extra, 1) as LauncherState
            seenNightDims.add(next.features.night.nightDimPercent)
        }
        checkEq("[FEAT-QW-02_lane2] stepNightDimLocked cycles all 6 nightDimPercent presets 30..82%",
            setOf(30, 40, 50, 55, 68, 82), seenNightDims)

        // 3. TV 'Выбрать обои…' 0-bitmap choice-list picker & 'Обновить Фото дня'
        val tmpDir = Files.createTempDirectory("cc7_s2b_featqw02_").toFile()
        try {
            val ctx = unsafeAllocSvc(SvcTestContext::class.java).init(tmpDir, SvcMemPrefs())
            val setAct = unsafeAllocSvc(setCls)
            val setStore = LauncherStore(SvcMemPrefs(), null)
            val customState = setStore.updateAppearance { it.copy(wallpaperSource = WallpaperSource.ALL) }
            val pickedDialogItems = AtomicReference<List<Pair<String, String>>?>(null)
            val pickedCb = AtomicReference<((String) -> Unit)?>(null)
            val uiEvents = CopyOnWriteArrayList<RemoteEvent>()
            LanWebRemoteService.setUiEventListener { ev -> uiEvents.add(ev) }

            setSvcField(setAct, "store", setStore)
            setSvcField(setAct, "state", customState)
            setSvcField(setAct, "resumed", true)
            setSvcField(setAct, "dialogGen", GenerationGate())
            setSvcField(setAct, "dialogSlot", SafeDialogSlot<Dialog>(dismissAction = {}))
            setSvcField(setAct, "activityAliveCheck", { true })
            setSvcField(setAct, "appContextProvider", { ctx })
            setSvcField(setAct, "localIoSubmitter", { r: () -> Unit -> r(); true })
            setSvcField(setAct, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(setAct, "rowsBinder", { Unit })
            setSvcField(setAct, "toastEmitter", { _: String, _: Boolean -> Unit })
            setSvcField(setAct, "customWallpaperNamesReader", { _: Context -> listOf("aurora.jpg", "forest.png") })
            setSvcField(setAct, "wallpaperChoiceDialogBuilder", { _: String, items: List<Pair<String, String>>, onPick: (String) -> Unit, _: () -> Unit ->
                pickedDialogItems.set(items); pickedCb.set(onPick); unsafeAllocSvc(Dialog::class.java)
            })

            openWpPickerM.invoke(setAct)
            val items = pickedDialogItems.get().orEmpty()
            checkEq("[FEAT-QW-02_lane2] ALL wallpaper choice list has 2 custom + 5 builtin (0 bitmaps)", 7, items.size)
            pickedCb.get()?.invoke("3")
            checkEq("[FEAT-QW-02_lane2] picking wallpaper #3 persists index & notifies STATE_CHANGED",
                3 to listOf(RemoteEvent.STATE_CHANGED), setStore.wallpaperIndexFor(WallpaperSource.ALL) to uiEvents.toList())

            val dailySwitched = prepDailyM.invoke(setAct) as LauncherState
            checkEq("[FEAT-QW-02_lane2] prepareRefreshDailyState switches source to ONLINE_DAILY",
                WallpaperSource.ONLINE_DAILY, dailySwitched.appearance.wallpaperSource)
            val retPlan6M = findMethod42e(policyKt, "planSettingsReturn", 6)!!
            val planDaily = retPlan6M.invoke(null, customState, dailySwitched, false, true, true, true) as SettingsReturnPlan
            checkEq("[FEAT-QW-02_lane2] planSettingsReturn sets refreshDailyWallpaper=true",
                true, SettingsReturnPlan::class.java.getDeclaredField("refreshDailyWallpaper").apply { isAccessible = true }.getBoolean(planDaily))

            // 4. 3-state Audio Blackout clock preset + DPAD_DOWN shortcut keeping FLAG_KEEP_SCREEN_ON active!
            val keepOnFlags = CopyOnWriteArrayList<Boolean>()
            val mainAct = unsafeAllocSvc(mainCls)
            val machine = newSleepMachineStage2b(requireArmedGate = true)
            setSvcField(mainAct, "mainHandler", unsafeAllocSvc(Handler::class.java))
            setSvcField(mainAct, "dialogSlot", SafeDialogSlot<Dialog>(dismissAction = {}))
            setSvcField(mainAct, "state", customState)
            setSvcField(mainAct, "sleepMachine", machine)
            setSvcField(mainAct, "resumed", true)
            setSvcField(mainAct, "keepScreenOnHook", { on: Boolean -> keepOnFlags.add(on); Unit })
            for (preset in listOf(0, 1, 2)) {
                val ok = shortcutM.invoke(mainAct, preset) as Boolean
                val curPreset = SleepBlackoutMachine::class.java.getDeclaredField("blackoutBrightnessPreset").apply { isAccessible = true }.getInt(machine)
                checkEq("[FEAT-QW-02_lane2] Audio Blackout preset $preset keeps audioBlackout=true & FLAG_KEEP_SCREEN_ON=true",
                    listOf(true, true, true, preset, true),
                    listOf(ok, machine.ambientBlackout, machine.audioBlackout, curPreset, keepOnFlags.lastOrNull()))
            }
        } finally {
            LanWebRemoteService.setUiEventListener(null)
            tmpDir.deleteRecursively()
        }
    }

    private fun testStage2bFeatQw04AutoNightSunScheduleFromWeather(requireAppShell: Boolean) {
        val policyKt = loadAppShellClass("com.will.ambienthome.AppLifecyclePolicyKt", requireAppShell, "FEAT-QW-04_lane2")
        val coordCls = loadAppShellClass("com.will.ambienthome.MainFeatureCoordinator", requireAppShell, "FEAT-QW-04_lane2")
        val extraCls = loadAppShellClass("com.will.ambienthome.SettingsExtraHelper", requireAppShell, "FEAT-QW-04_lane2")
        if (policyKt == null || coordCls == null || extraCls == null) return

        val syncSolarM = findMethod42e(coordCls, "syncSolarScheduleFromSnapshot", 1)
        val toggleSunM = findMethod42e(extraCls, "toggleNightSunSchedule", 0)
        val fmtSunM = findMethod42e(policyKt, "formatNightSunScheduleValue", 2)
        check("[FEAT-QW-04_lane2] syncSolarScheduleFromSnapshot, toggleNightSunSchedule & formatNightSunScheduleValue exist",
            syncSolarM != null && toggleSunM != null && fmtSunM != null)
        if (syncSolarM == null || toggleSunM == null || fmtSunM == null) return

        run {
            val spb = WeatherConfig("СПб-S2B", 59.9311, 30.3311)
            val store = LauncherStore(SvcMemPrefs(), null)
            val initSt = store.updateFeatures { f ->
                f.copy(weather = spb, night = NightConfig(mode = NightMode.AUTO, startHour = 22, endHour = 7, nightDimPercent = 65, useSunSchedule = true))
            }
            val stRef = AtomicReference(initSt)
            val httpCalls = AtomicInteger(0)
            val solarSnap = WeatherSnapshot("СПб-S2B", -4, -7, 12, WeatherIcon.SNOW, "Снег", emptyList(), emptyList(), fetchedAtMs = 15_000L, sunrise = "09:42", sunset = "16:08")
            val coord = instantiateFeatureCoordinator(coordCls, store, { r -> r(); true }, { r -> r(); true }, buildFeatureCallbacksProxy(coordCls, stRef))
            setSvcField(coord, "resumed", true)
            setSvcField(coord, "activityAliveCheck", { true })
            setSvcField(coord, "elapsedClockMs", { 25_000L })
            setSvcField(coord, "mainPoster", { r: Runnable -> r.run(); true })
            setSvcField(coord, "mainDelayedPoster", { _: Runnable, _: Long -> true })
            setSvcField(coord, "mainCallbacksRemover", { _: Runnable -> Unit })
            setSvcField(coord, "weatherFetcher", { _: WeatherConfig, _: Boolean ->
                httpCalls.incrementAndGet()
                WeatherClient.ForecastFetchResult(solarSnap, isFresh = true, fromCache = false, failureReason = WeatherClient.ForecastFailureReason.NONE)
            })

            // 1. Single weather refresh feeds sunrise/sunset into NightConfig with 0 extra HTTP requests!
            findMethod42e(coordCls, "refreshWeatherIfDue", 1)!!.invoke(coord, true)
            val nightAfter = store.readState().features.night
            checkEq("[FEAT-QW-04_lane2] strictly 1 weather fetch (0 extra HTTP calls)", 1, httpCalls.get())
            checkEq("[FEAT-QW-04_lane2] sunrise 09:42 (582m) & sunset 16:08 (968m) persisted into NightConfig",
                (9 * 60 + 42) to (16 * 60 + 8), nightAfter.sunriseMin to nightAfter.sunsetMin)
            checkEq("[FEAT-QW-04_lane2] minute-accurate solar transitions at 16:07->false, 16:08->true, 09:41->true, 09:42->false",
                listOf(false, true, true, false),
                listOf(
                    NightSchedule.isNightActive(16, 7, nightAfter),
                    NightSchedule.isNightActive(16, 8, nightAfter),
                    NightSchedule.isNightActive(9, 41, nightAfter),
                    NightSchedule.isNightActive(9, 42, nightAfter)
                ))
            val sunLabel = fmtSunM.invoke(null, nightAfter, true) as String
            check("[FEAT-QW-04_lane2] active solar schedule formatted with sunset & sunrise ($sunLabel)",
                sunLabel.contains("16:08") && sunLabel.contains("09:42"))

            // 2. Disabling weather clears solar window cleanly so NightSchedule falls back to 22:00-07:00
            stRef.set(store.updateFeatures { it.copy(weather = WeatherConfig()) })
            findMethod42e(coordCls, "refreshWeatherIfDue", 1)!!.invoke(coord, false)
            val fallbackNight = store.readState().features.night
            checkEq("[FEAT-QW-04_lane2] unconfigured weather clears solar times & falls back to 22:00-07:00",
                listOf(false, false, true),
                listOf(fallbackNight.hasSolarWindow, NightSchedule.isNightActive(17, 0, fallbackNight), NightSchedule.isNightActive(22, 30, fallbackNight)))

            // 3. SettingsExtraHelper.toggleNightSunSchedule toggles useSunSchedule cleanly
            val extra = instantiateSettingsExtraHelper(extraCls, store, { it() }, { it() }, buildSettingsHostProxy(extraCls, stRef))
            val toggledOff = toggleSunM.invoke(extra) as LauncherState
            val toggledOn = toggleSunM.invoke(extra) as LauncherState
            checkEq("[FEAT-QW-04_lane2] toggleNightSunSchedule flips true -> false -> true",
                false to true, toggledOff.features.night.useSunSchedule to toggledOn.features.night.useSunSchedule)
        }
    }
}
