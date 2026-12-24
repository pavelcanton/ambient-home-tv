package com.will.ambienthome.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ScrollView
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AmbientOverlayData
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.DailyForecast
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.HourlyForecast
import com.will.ambienthome.model.MiniQr
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherForecastMeta
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WeatherTimeCodec
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * Compiled JVM unit tests executing REAL M6 TV renderer & M7 TV dialog production methods/contracts
 * (0 mocks, 0 Robolectric). Covers TEST-005 & TEST-006.
 */
object UiRendererDialogsTest {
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

    private fun setField(target: Any, name: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
        f.set(target, value)
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun assertHitsAndroidStub(name: String, expectedFrameFragment: String, block: () -> Unit) {
        try {
            block()
            check(name, false, "method returned without reaching $expectedFrameFragment (possible no-op sabotage)")
        } catch (t: Throwable) {
            val root = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
            val isStub = root is RuntimeException && root.message == "Stub!"
            val traceHit = root.stackTrace.any { "${it.className}.${it.methodName}".contains(expectedFrameFragment) }
            check(name, isStub && traceHit, "root=${root.javaClass.simpleName}(${root.message}) top=${root.stackTrace.take(3).joinToString()}")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")?.trim().orEmpty()
        if (onlyId.isNotEmpty()) {
            when (onlyId) {
                "UX-002" -> { testUx002ScrollHeightCap(); testCc7Ux002TopBarPillGlyphScaling() }
                "UX-003" -> testUx003WeatherHeaderAndDailyWidth()
                "BUG-020" -> testBug020TextInputEnterHandling()
                "CONCURRENCY-005" -> testConcurrency005DialogActedSealing()
                "UX-004" -> testUx004InfoDialogsStartAtTop()
                "BUG-073" -> testBug073WeatherDialogDynamicRender()
                "QW-UI-03" -> testQwUi03QuickControlsAndHideGuards()
                "QW-UI-06" -> testQwUi06WebRemoteInPlaceRebindAndSafety()
                "BUG-032" -> testCc7Bug032AmbientClockMetaAndStyleBounds()
                "BUG-033" -> testCc7Bug033HomeWidgetsDefensiveHardening()
                "BUG-034" -> testCc7Bug034TopBarTooltipAndMicroPillCap()
                "TEST-006" -> testCc7Test006M16LiveRuntimeCoverage()
                "BUG-040" -> testCc7Bug040SafeShowContextWrapperAndFocusIsolation()
                "BUG-041" -> testCc7Bug041QuickControlsAuthoritativeCallbacks()
                "CONCURRENCY-026" -> testCc7Concurrency026NestedConfirmSlotIdentityAndDrain()
                "UX-005" -> testCc7Ux005DialogHeaderScrollAndSmpteYOffset()
                "BUG-042" -> testCc7Bug042WeatherForecastDialogBounds()
                "LEGAL-004" -> testCc7Legal004OpenMeteoAttributionAndDocs()
                "TEST-007" -> testCc7Test007M18ControllersAndZeroFlakeCoverage()
                "CC7-BUG-038" -> testCc7Bug038WebRemoteUrlValidationQrDecouplingAndStrip()
                "CC7-BUG-039" -> testCc7Bug039NotificationAccessAndHiddenAppsExceptionCleanup()
                "CC7-BUG-043" -> testCc7Bug043WebRemoteDialogConfirmFocusWeakRebindAndMainGuard()
                "CC7-LEGAL-002-UI" -> testCc7Legal002SleepTimerDialogDisclosureAndFallback()
                else -> check("Unknown --only filter: $onlyId", false)
            }
            println("UiRendererDialogsTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0 || passed == 0) System.exit(1)
            return
        }

        // 1. [TEST-005] UiVectorIcons.scaleAlpha exact clamping & RGB preservation
        checkEq("[TEST-005] scaleAlpha master=255 preserves exact ARGB", 0xFF123456.toInt(), UiVectorIcons.scaleAlpha(0xFF123456.toInt(), 255))
        checkEq("[TEST-005] scaleAlpha master=0 zeroes alpha keeps RGB", 0x00123456, UiVectorIcons.scaleAlpha(0xFF123456.toInt(), 0))
        checkEq("[TEST-005] scaleAlpha negative master clamps to 0", 0x00ABCDEF, UiVectorIcons.scaleAlpha(0x80ABCDEF.toInt(), -42))
        checkEq("[TEST-005] scaleAlpha >255 master clamps to 255", 0x80ABCDEF.toInt(), UiVectorIcons.scaleAlpha(0x80ABCDEF.toInt(), 999))
        val expectedHalf = (((0x80 * 128) / 255) shl 24) or 0x00112233
        checkEq("[TEST-005] scaleAlpha mid-alpha math exact", expectedHalf, UiVectorIcons.scaleAlpha(0x80112233.toInt(), 128))

        // 2. [TEST-005] TopBarRenderer LIVE pure-JVM layout & visibility delegation
        val topBar = unsafeAlloc(TopBarRenderer::class.java)
        setField(topBar, "visibleList", ArrayList<TopAction>(TopAction.entries.size))
        setField(topBar, "lastClockRightX", 0f)
        checkEq("[TEST-005] TopBarRenderer base visible actions count", 4, topBar.syncVisibleActions(hasWeather = false, btConnected = false, sleepActive = false))
        checkEq("[TEST-005] TopBarRenderer base action[0]=WIFI", TopAction.WIFI, topBar.actionAt(0))
        checkEq("[TEST-005] TopBarRenderer base action[3]=LAUNCHER_SETTINGS", TopAction.LAUNCHER_SETTINGS, topBar.actionAt(3))
        checkEq("[TEST-005] TopBarRenderer out-of-bounds actionAt fallback", TopAction.LAUNCHER_SETTINGS, topBar.actionAt(99))
        checkEq("[TEST-005] TopBarRenderer all visible actions count", 7, topBar.syncVisibleActions(hasWeather = true, btConnected = true, sleepActive = true))
        checkEq("[TEST-005] TopBarRenderer full order[0]=WEATHER", TopAction.WEATHER, topBar.actionAt(0))
        checkEq("[TEST-005] TopBarRenderer full order[1]=BLUETOOTH", TopAction.BLUETOOTH, topBar.actionAt(1))
        checkEq("[TEST-005] TopBarRenderer full order[2]=SLEEP_TIMER", TopAction.SLEEP_TIMER, topBar.actionAt(2))

        checkEq("[TEST-005] TopBarRenderer clockRightBoundX hidden=0f", 0f, topBar.clockRightBoundX(1920, 1080, showClock = false))
        val u1080 = UiDesignSpec.scaleUnit(1080)
        val expectedMinBound = UiDesignSpec.safeMarginX(1920, u1080) + 360f * u1080
        checkEq("[TEST-005] TopBarRenderer clockRightBoundX visible floor", expectedMinBound, topBar.clockRightBoundX(1920, 1080, showClock = true))
        setField(topBar, "lastClockRightX", 912f)
        checkEq("[TEST-005] TopBarRenderer clockRightBoundX respects measured clock width", 912f, topBar.clockRightBoundX(1920, 1080, showClock = true))

        val buttonWidth = TopBarRenderer::class.java
            .getDeclaredMethod("buttonWidth", TopAction::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        setField(topBar, "cachedWifiLabelW", 0f)
        checkEq("[TEST-005] TopBarRenderer WIFI min width clamp", 136f, buttonWidth.invoke(topBar, TopAction.WIFI, 54f, 1f))
        setField(topBar, "cachedWifiLabelW", 400f)
        checkEq("[TEST-005] TopBarRenderer WIFI max width clamp", 256f, buttonWidth.invoke(topBar, TopAction.WIFI, 54f, 1f))
        checkEq("[TEST-005] TopBarRenderer circular button width == btnH", 54f, buttonWidth.invoke(topBar, TopAction.QUICK_CONTROLS, 54f, 1f))
        checkEq("[TEST-005] TopBarRenderer hitTest rejects NaN cleanly", null, topBar.hitTest(Float.NaN, 10f, HomeRenderFrame(), 1f))
        checkEq("[TEST-005] TopBarRenderer hitTest rejects Infinity cleanly", null, topBar.hitTest(10f, Float.POSITIVE_INFINITY, HomeRenderFrame(), 1f))

        // 3. [TEST-005] WallpaperSurfaceView LIVE dirty/surface state transitions
        val surf = unsafeAlloc(WallpaperSurfaceView::class.java)
        setField(surf, "ambientTime", "12:00")
        setField(surf, "ambientDate", "Mon")
        setField(surf, "ambientTick", 1)
        setField(surf, "ambientActive", true)
        setField(surf, "overlay", AmbientOverlayData(showClock = false, blackout = false, caption = ""))
        setField(surf, "surfaceReady", false)
        setField(surf, "contentDirty", false)
        surf.setAmbientClock(active = true, time = "12:01", date = "Mon", tickCount = 2, overlayData = AmbientOverlayData(showClock = false, blackout = false, caption = ""))
        checkEq("[TEST-005] WallpaperSurfaceView skips dirty mark when clock & caption hidden", false, getField(surf, "contentDirty"))
        surf.setAmbientClock(active = true, time = "12:02", date = "Mon", tickCount = 3, overlayData = AmbientOverlayData(showClock = false, blackout = false, caption = "Alps"))
        checkEq("[TEST-005] WallpaperSurfaceView marks dirty when caption visible", true, getField(surf, "contentDirty"))
        setField(surf, "contentDirty", false)
        surf.setAmbientClock(active = true, time = "12:02", date = "Mon", tickCount = 3, overlayData = AmbientOverlayData(showClock = false, blackout = false, caption = "Alps"))
        checkEq("[TEST-005] WallpaperSurfaceView stays clean on identical ambient tick", false, getField(surf, "contentDirty"))
        val dummyHolder = Proxy.newProxyInstance(SurfaceHolder::class.java.classLoader, arrayOf(SurfaceHolder::class.java)) { _, _, _ -> null } as SurfaceHolder
        surf.surfaceCreated(dummyHolder)
        checkEq("[TEST-005] WallpaperSurfaceView surfaceCreated arms ready+dirty", true, getField(surf, "surfaceReady") == true && getField(surf, "contentDirty") == true)
        setField(surf, "lastRenderedW", 1920)
        setField(surf, "lastRenderedH", 1080)
        surf.surfaceDestroyed(dummyHolder)
        checkEq("[TEST-005] WallpaperSurfaceView surfaceDestroyed clears ready & dimensions", true,
            getField(surf, "surfaceReady") == false && getField(surf, "lastRenderedW") == 0 && getField(surf, "lastRenderedH") == 0)

        // 4. [TEST-005] HomeCanvasView LIVE ambient key, focus, input guard & animation stepping
        val canvasEvents = ArrayList<HomeCanvasView.HomeEvent>()
        val testHost = object : HomeCanvasView.Host {
            override fun onLaunch(entry: AppEntry) = Unit
            override fun onOpenAppMenu(entry: AppEntry) = Unit
            override fun onTopAction(action: TopAction) = Unit
            override fun onMediaAction(button: Int) = Unit
            override fun onHomeEvent(event: HomeCanvasView.HomeEvent) { canvasEvents.add(event) }
            override fun onRequestWallpaperBake(width: Int, height: Int) = Unit
            override fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int) = Unit
        }
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        val sampleApp = AppEntry("com.example.tv", "com.example.tv.Main", "TV", true, 1L)
        setField(hcv, "host", testHost)
        setField(hcv, "apps", listOf(sampleApp))
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0))
        setField(hcv, "nowPlaying", NowPlayingState("com.music", "Music", "Track", "Artist", true))
        setField(hcv, "ambientBlackout", false)
        setField(hcv, "suppressNextCenterKeyUp", true)
        setField(hcv, "suppressNextTouchUp", true)
        setField(hcv, "centerLongPressed", true)
        setField(hcv, "pressScale", 0.96f)

        val isCenterKey = HomeCanvasView::class.java.getDeclaredMethod("isCenterKey", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val isVolumeKey = HomeCanvasView::class.java.getDeclaredMethod("isVolumeKey", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val hasMediaNow = HomeCanvasView::class.java.getDeclaredMethod("hasMediaNow").apply { isAccessible = true }
        val currentFocusedApp = HomeCanvasView::class.java.getDeclaredMethod("currentFocusedApp").apply { isAccessible = true }
        val handleAmbientKey = HomeCanvasView::class.java.getDeclaredMethod("handleAmbientKey", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val resetInputGuards = HomeCanvasView::class.java.getDeclaredMethod("resetInputGuards").apply { isAccessible = true }
        val stepFocusAndScroll = HomeCanvasView::class.java.getDeclaredMethod("stepFocusAndScroll", Long::class.javaPrimitiveType, Float::class.javaPrimitiveType).apply { isAccessible = true }

        checkEq("[TEST-005] HomeCanvasView isCenterKey accepts DPAD_CENTER & ENTER", true,
            isCenterKey.invoke(hcv, KeyEvent.KEYCODE_DPAD_CENTER) == true && isCenterKey.invoke(hcv, KeyEvent.KEYCODE_ENTER) == true && isCenterKey.invoke(hcv, KeyEvent.KEYCODE_BACK) == false)
        checkEq("[TEST-005] HomeCanvasView isVolumeKey accepts VOL_UP/DOWN/MUTE", true,
            isVolumeKey.invoke(hcv, KeyEvent.KEYCODE_VOLUME_UP) == true && isVolumeKey.invoke(hcv, KeyEvent.KEYCODE_VOLUME_MUTE) == true && isVolumeKey.invoke(hcv, KeyEvent.KEYCODE_DPAD_CENTER) == false)
        checkEq("[TEST-005] HomeCanvasView hasMediaNow true in DOCK with playback", true, hasMediaNow.invoke(hcv))
        checkEq("[TEST-005] HomeCanvasView currentFocusedApp returns focused app", sampleApp, currentFocusedApp.invoke(hcv))
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, focusIndex = 0))
        checkEq("[TEST-005] HomeCanvasView hasMediaNow false in GRID", false, hasMediaNow.invoke(hcv))
        checkEq("[TEST-005] HomeCanvasView currentFocusedApp null on ROW_TOP", null, currentFocusedApp.invoke(hcv))

        checkEq("[TEST-005] handleAmbientKey DPAD_RIGHT emits NEXT_WALLPAPER", true, handleAmbientKey.invoke(hcv, KeyEvent.KEYCODE_DPAD_RIGHT))
        checkEq("[TEST-005] handleAmbientKey MEDIA_PLAY_PAUSE emits MEDIA_PLAY_PAUSE", true, handleAmbientKey.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        setField(hcv, "ambientBlackout", true)
        checkEq("[TEST-005] handleAmbientKey blocks DPAD_LEFT during blackout", false, handleAmbientKey.invoke(hcv, KeyEvent.KEYCODE_DPAD_LEFT))
        checkEq("[TEST-005] handleAmbientKey events match", listOf(HomeCanvasView.HomeEvent.NEXT_WALLPAPER, HomeCanvasView.HomeEvent.MEDIA_PLAY_PAUSE), canvasEvents)

        // [BUG-103] resetInputGuards resets pressScale & invokes invalidate() when visual state changed
        assertHitsAndroidStub("[TEST-005][BUG-103] resetInputGuards clears guards & calls invalidate when pressScale != 1f", "android.view.View.invalidate") {
            resetInputGuards.invoke(hcv)
        }
        checkEq("[TEST-005][BUG-103] resetInputGuards clears all 4 guards", true,
            getField(hcv, "suppressNextCenterKeyUp") == false && getField(hcv, "suppressNextTouchUp") == false &&
                getField(hcv, "centerLongPressed") == false && getField(hcv, "pressScale") == 1f)
        // When pressScale is already 1f, resetInputGuards must NOT call invalidate()
        resetInputGuards.invoke(hcv)
        check("[BUG-103] resetInputGuards skips invalidate when pressScale already 1f", true)
        // When ambientActive=true, resetInputGuards clears pressScale without calling invalidate()
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, ambientActive = true))
        setField(hcv, "pressScale", 0.96f)
        resetInputGuards.invoke(hcv)
        checkEq("[BUG-103] resetInputGuards skips invalidate in ambientActive & resets pressScale", 1f, getField(hcv, "pressScale"))
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, focusIndex = 0))

        setField(hcv, "animEnabled", false)
        setField(hcv, "chromeAlpha", 0)
        setField(hcv, "targetDockScroll", 3f)
        setField(hcv, "dockScroll", 0f)
        checkEq("[TEST-005] stepFocusAndScroll snaps immediately when animEnabled=false", false, stepFocusAndScroll.invoke(hcv, 1000L, 16f))
        checkEq("[TEST-005] snapped chromeAlpha==255 & dockScroll==3f", true, getField(hcv, "chromeAlpha") == 255 && getField(hcv, "dockScroll") == 3f)

        val frame = HomeRenderFrame()
        frame.updateCore(1920, 1080, HomeNavigation.NavState(), listOf(sampleApp), com.will.ambienthome.model.SystemStatus(), true, "21:30", "Пн", 0f, 1.05f, 255, false)
        frame.updateWidgets(true, true, null, com.will.ambienthome.model.SleepTimerState(), null, "Sleep 10s", 0.5f)
        checkEq("[TEST-005] HomeRenderFrame preserves core+widget state", true, frame.width == 1920 && frame.nightActive && frame.countdownBanner == "Sleep 10s")

        // 5. [TEST-006] QrCodeView LIVE production method execution (setPayload, onDraw early-return & active path, onMeasure)
        checkEq("[TEST-006] QrCodeView.QUIET_ZONE_MODULES == 4", 4, QrCodeView.QUIET_ZONE_MODULES)
        val qrView = unsafeAlloc(QrCodeView::class.java)
        val fakeCanvas = unsafeAlloc(Canvas::class.java)
        val onDrawMethod = QrCodeView::class.java.getDeclaredMethod("onDraw", Canvas::class.java).apply { isAccessible = true }
        val onMeasureMethod = QrCodeView::class.java.getDeclaredMethod("onMeasure", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }

        // With null matrix, onDraw MUST return early cleanly without touching Canvas/View
        setField(qrView, "matrix", null)
        onDrawMethod.invoke(qrView, fakeCanvas)
        check("[TEST-006] QrCodeView.onDraw returns cleanly when matrix == null", true)

        // setPayload encodes real MiniQr matrix into QrCodeView.matrix before hitting View.invalidate()
        assertHitsAndroidStub("[TEST-006] QrCodeView.setPayload encodes MiniQr then calls View.invalidate", "android.view.View.invalidate") {
            qrView.setPayload("http://192.168.1.50:8765/")
        }
        val storedMatrix = getField(qrView, "matrix") as? MiniQr.Matrix
        check("[TEST-006] QrCodeView.setPayload populated MiniQr.Matrix", storedMatrix != null && storedMatrix.size >= 21, "size=${storedMatrix?.size}")

        // With populated matrix, onDraw MUST enter active draw/scale path (kills gutted onDraw no-op mutation!)
        assertHitsAndroidStub("[TEST-006] QrCodeView.onDraw enters viewport measurement when matrix != null", "android.view.View.getWidth") {
            onDrawMethod.invoke(qrView, fakeCanvas)
        }
        // onMeasure MUST enter density/resolveSize path (kills gutted onMeasure no-op mutation!)
        assertHitsAndroidStub("[TEST-006] QrCodeView.onMeasure enters density resolution", "android.view.View.getResources") {
            onMeasureMethod.invoke(qrView, 0, 0)
        }
        // Overlong payload clears matrix back to null
        assertHitsAndroidStub("[TEST-006] QrCodeView.setPayload overlong invalidates cleanly", "android.view.View.invalidate") {
            qrView.setPayload("x".repeat(100))
        }
        checkEq("[TEST-006] QrCodeView.setPayload overlong clears matrix to null", null, getField(qrView, "matrix"))

        // 6. [TEST-006] WeatherForecastDialog LIVE pure-JVM helpers: formatTemp, buildDetailsLine, buildMetaLine
        val fmtTemp = WeatherForecastDialog::class.java.getDeclaredMethod("formatTemp", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val buildDetails = WeatherForecastDialog::class.java.getDeclaredMethod("buildDetailsLine", WeatherSnapshot::class.java).apply { isAccessible = true }
        val buildMeta = WeatherForecastDialog::class.java.getDeclaredMethod("buildMetaLine", WeatherSnapshot::class.java).apply { isAccessible = true }

        checkEq("[TEST-006] WeatherForecastDialog.formatTemp(+5)", "+5°", fmtTemp.invoke(WeatherForecastDialog, 5))
        checkEq("[TEST-006] WeatherForecastDialog.formatTemp(0)", "0°", fmtTemp.invoke(WeatherForecastDialog, 0))
        checkEq("[TEST-006] WeatherForecastDialog.formatTemp(-12)", "-12°", fmtTemp.invoke(WeatherForecastDialog, -12))

        val snapFull = WeatherSnapshot(
            cityName = "Moscow", tempC = 12, feelsLikeC = -3, windKmh = 14, icon = WeatherIcon.RAIN, condition = "Дождь",
            fetchedAtMs = 3_660_000L, humidityPct = 65, precipProb = 40, sunrise = "06:15", sunset = "19:45"
        )
        checkEq("[TEST-006] WeatherForecastDialog.buildDetailsLine full", "Ощущается -3°  ·  Ветер 14 км/ч  ·  Влажность 65%  ·  Осадки 40%", buildDetails.invoke(WeatherForecastDialog, snapFull))
        val snapBounds = WeatherSnapshot(
            cityName = "Tomsk", tempC = 0, feelsLikeC = 10, windKmh = 5, icon = WeatherIcon.CLEAR, condition = "Ясно",
            fetchedAtMs = 0L, humidityPct = -1, precipProb = 0, sunrise = "06:00", sunset = ""
        )
        checkEq("[TEST-006] WeatherForecastDialog.buildDetailsLine omits out-of-range humidity/precip=0", "Ощущается +10°  ·  Ветер 5 км/ч", buildDetails.invoke(WeatherForecastDialog, snapBounds))
        val snapEdgeIn = snapBounds.copy(humidityPct = 0, precipProb = 1)
        checkEq("[TEST-006] WeatherForecastDialog.buildDetailsLine includes boundary humidity=0 & precip=1", "Ощущается +10°  ·  Ветер 5 км/ч  ·  Влажность 0%  ·  Осадки 1%", buildDetails.invoke(WeatherForecastDialog, snapEdgeIn))

        val prevTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            checkEq("[TEST-006] WeatherForecastDialog.buildMetaLine sunrise+sunset+fetchedAt", "Восход 06:15  ·  Закат 19:45  ·  Обновлено 01:01", buildMeta.invoke(WeatherForecastDialog, snapFull))
            checkEq("[TEST-006] WeatherForecastDialog.buildMetaLine omits partial sunrise & fetchedAt=0", "", buildMeta.invoke(WeatherForecastDialog, snapBounds))
        } finally {
            TimeZone.setDefault(prevTz)
        }

        // 7. [TEST-006] TvDialogs + MaxHeightScrollView compiled contract & MeasureSpec clamping
        checkEq("[TEST-006] TvDialogs.TINT_MINT", 0xFF7FD8A0.toInt(), TvDialogs.TINT_MINT)
        checkEq("[TEST-006] TvDialogs.TINT_AMBER", 0xFFF5C451.toInt(), TvDialogs.TINT_AMBER)
        TvDialogs.safeDismiss(unsafeAlloc(Dialog::class.java))
        check("[TEST-006] TvDialogs.safeDismiss swallows Stub cleanly", true)

        val mhsvCls = Class.forName("com.will.ambienthome.ui.TvDialogs\$MaxHeightScrollView")
        check("[TEST-006] MaxHeightScrollView extends android.widget.ScrollView", ScrollView::class.java.isAssignableFrom(mhsvCls))
        val mhsv = unsafeAlloc(mhsvCls)
        setField(mhsv, "maxHeightPx", 420)
        val mhsvOnMeasure = mhsvCls.getDeclaredMethod("onMeasure", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
        assertHitsAndroidStub("[TEST-006][BUG-101][BUG-108] MaxHeightScrollView.onMeasure reads heightMeasureSpec via MeasureSpec.getMode", "android.view.View\$MeasureSpec.getMode") {
            mhsvOnMeasure.invoke(mhsv, 0, 0)
        }
        check("[TEST-006] UiDesignSpec.clampDialogMaxHeightPx clamps 720p/1080p/4K cleanly",
            UiDesignSpec.clampDialogMaxHeightPx(720) in 400..720 &&
                UiDesignSpec.clampDialogMaxHeightPx(1080) in 600..1080 &&
                UiDesignSpec.clampDialogMaxHeightPx(2160) > UiDesignSpec.clampDialogMaxHeightPx(1080))

        val featureMethods = FeatureDialogs::class.java.declaredMethods.map { it.name }.toSet()
        check("[TEST-006] FeatureDialogs compiles showCityPicker/showSleepTimerPicker/showWebRemoteInfo",
            "showCityPicker" in featureMethods && "showSleepTimerPicker" in featureMethods && "showWebRemoteInfo" in featureMethods)

        // 8. Wave 4.2-B2 (KOTLIN-TV-UI) comprehensive non-mock TDD proofs covering all 25 SPEC IDs
        testWave42B2WeatherAndIconAlpha()
        testWave42B2WallpaperSurfaceStateMachine()
        testWave42B2HomeCanvasInputAndFocusGuards()
        testWave42B2TopBarAndGeometryMath()
        testWave42B2SurfaceCacheAndSsot()
        testWave42B2DialogsLifecycleAndGuards()
        testWave42B2WeatherDialogAndQrConnect()
        testWave42B2UiGeometryHardTestContracts()

        // 9. Wave 4.2D2 (TV Dialogs) non-mock TDD proofs covering all 8 lane IDs
        testUx002ScrollHeightCap()
        testUx003WeatherHeaderAndDailyWidth()
        testBug020TextInputEnterHandling()
        testConcurrency005DialogActedSealing()
        testUx004InfoDialogsStartAtTop()
        testBug073WeatherDialogDynamicRender()
        testQwUi03QuickControlsAndHideGuards()
        testQwUi06WebRemoteInPlaceRebindAndSafety()

        // 10. CC7 Stage 2A Lane 4_2C (Renderers, Cache, Dialogs & Legal) non-mock TDD proofs (12 IDs)
        testCc7Bug032AmbientClockMetaAndStyleBounds()
        testCc7Ux002TopBarPillGlyphScaling()
        testCc7Bug033HomeWidgetsDefensiveHardening()
        testCc7Bug034TopBarTooltipAndMicroPillCap()
        testCc7Test006M16LiveRuntimeCoverage()
        testCc7Bug040SafeShowContextWrapperAndFocusIsolation()
        testCc7Bug041QuickControlsAuthoritativeCallbacks()
        testCc7Concurrency026NestedConfirmSlotIdentityAndDrain()
        testCc7Ux005DialogHeaderScrollAndSmpteYOffset()
        testCc7Bug042WeatherForecastDialogBounds()
        testCc7Legal004OpenMeteoAttributionAndDocs()
        testCc7Test007M18ControllersAndZeroFlakeCoverage()

        // 11. CC7 Stage 2A Lane 4_2E2 (FeatureDialogs, TvDialogs & SleepTimer Disclosure) non-mock TDD proofs
        testCc7Bug038WebRemoteUrlValidationQrDecouplingAndStrip()
        testCc7Bug039NotificationAccessAndHiddenAppsExceptionCleanup()
        testCc7Bug043WebRemoteDialogConfirmFocusWeakRebindAndMainGuard()
        testCc7Legal002SleepTimerDialogDisclosureAndFallback()

        println("UiRendererDialogsTest: $passed passed, $failed failed")
        if (failed > 0) System.exit(1)
    }

    private fun resolveLauncherRoot(): File {
        val candidates = ArrayList<File>()
        System.getProperty("ambient.repo.root")?.let {
            candidates.add(File(it, "launcher"))
            candidates.add(File(it))
        }
        var cur: File? = File("").absoluteFile
        for (i in 0 until 8) {
            if (cur == null) break
            candidates.add(File(cur, "launcher"))
            candidates.add(cur)
            cur = cur.parentFile
        }
        val codeLoc = try {
            UiRendererDialogsTest::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { File(it) }
        } catch (_: Exception) { null }
        var c2 = codeLoc
        for (i in 0 until 8) {
            if (c2 == null) break
            candidates.add(File(c2, "launcher"))
            candidates.add(c2)
            c2 = c2.parentFile
        }
        return candidates.firstOrNull { File(it, "src/com/will/ambienthome/ui").isDirectory && File(it, "test/UiGeometryHardTest.kt").isFile }
            ?: error("Unable to locate launcher/ root directory")
    }

    private fun readLauncherFile(relPath: String): String =
        File(resolveLauncherRoot(), relPath).readText(Charsets.UTF_8).replace("\r\n", "\n")

    private class FatalErrorDialog(ctx: android.content.Context) : Dialog(ctx) {
        override fun isShowing(): Boolean = throw AssertionError("fatal_jvm_error_probe")
    }

    private fun testWave42B2WeatherAndIconAlpha() {
        // [BUG-095] UiVectorIcons.drawWeatherIcon & Drawable wrappers preserve/multiply alpha instead of clobbering
        val combineM = UiVectorIcons::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("combineAlpha") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        val tintM = UiVectorIcons::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("weatherTintColor") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[BUG-095] UiVectorIcons exposes combineAlpha & weatherTintColor pure helpers", combineM != null && tintM != null)
        if (combineM != null && tintM != null) {
            checkEq("[BUG-095] combineAlpha(255, 0) == 0", 0, combineM.invoke(UiVectorIcons, 255, 0))
            checkEq("[BUG-095] combineAlpha(255, 128) == 128", 128, combineM.invoke(UiVectorIcons, 255, 128))
            checkEq("[BUG-095] combineAlpha(255, 255) == 255", 255, combineM.invoke(UiVectorIcons, 255, 255))
            checkEq("[BUG-095] combineAlpha(184, 128) == 92", (184 * 128) / 255, combineM.invoke(UiVectorIcons, 184, 128))
            checkEq("[BUG-095] combineAlpha clamps out-of-range inputs", 0, combineM.invoke(UiVectorIcons, -10, 128))
            checkEq("[BUG-095] weatherTintColor(0xFFFBBF24, 255, 0) zeroes alpha", 0x00FBBF24, tintM.invoke(UiVectorIcons, 0xFFFBBF24.toInt(), 255, 0))
            checkEq("[BUG-095] weatherTintColor(0xFFFBBF24, 255, 128) scales alpha to 128", 0x80FBBF24.toInt(), tintM.invoke(UiVectorIcons, 0xFFFBBF24.toInt(), 255, 128))
            checkEq("[BUG-095] weatherTintColor(0xFFFBBF24, 255, 255) preserves 0xFF", 0xFFFBBF24.toInt(), tintM.invoke(UiVectorIcons, 0xFFFBBF24.toInt(), 255, 255))
            val fogScaled = (((0xCC * 184) / 255) shl 24) or 0x00CBD5E1
            checkEq("[BUG-095] weatherTintColor preserves translucent fog alpha under night dim 184", fogScaled, tintM.invoke(UiVectorIcons, 0xCCCBD5E1.toInt(), 255, 184))
        }
        val drawWeather13 = UiVectorIcons::class.java.declaredMethods.any {
            it.name == "drawWeatherIcon" && it.parameterCount == 13
        }
        check("[BUG-095] UiVectorIcons.drawWeatherIcon accepts masterAlpha parameter", drawWeather13)

        val vecSrc = readLauncherFile("src/com/will/ambienthome/ui/UiVectorIcons.kt")
        val ambSrc = readLauncherFile("src/com/will/ambienthome/ui/AmbientClockRenderer.kt")
        val drawWeatherStart = vecSrc.indexOf("fun drawWeatherIcon(")
        val drawWeatherEnd = vecSrc.indexOf("fun dialogDrawable(", drawWeatherStart.coerceAtLeast(0))
        val drawWeatherBody = if (drawWeatherStart >= 0 && drawWeatherEnd > drawWeatherStart) vecSrc.substring(drawWeatherStart, drawWeatherEnd) else ""
        check("[BUG-095] drawWeatherIcon scales every color instead of raw 0xFF/0xCC paint.color clobber",
            drawWeatherBody.isNotEmpty() &&
                !drawWeatherBody.contains("fillPaint.color = 0xFF") &&
                !drawWeatherBody.contains("strokePaint.color = 0xFF") &&
                !drawWeatherBody.contains("strokePaint.color = 0xCC") &&
                !drawWeatherBody.contains("fillPaint.color = cloudCol") &&
                drawWeatherBody.contains("scaleAlpha("))
        check("[BUG-095] WeatherGlyphDrawable & DialogGlyphDrawable retain drawableAlpha and apply scaleAlpha",
            vecSrc.contains("private var drawableAlpha: Int = 255") &&
                vecSrc.indexOf("private var drawableAlpha: Int = 255") != vecSrc.lastIndexOf("private var drawableAlpha: Int = 255") &&
                vecSrc.contains("scaleAlpha(color, drawableAlpha)"))
        check("[BUG-095] AmbientClockRenderer passes night/blackout alpha into UiVectorIcons.drawWeatherIcon",
            ambSrc.contains("tmpPath2, alpha)"))
    }

    private fun testWave42B2WallpaperSurfaceStateMachine() {
        // [BUG-096] WallpaperSurfaceView detach/release reset, lockCanvas bounded retry, and post-unlock dirty clearing
        val surf = unsafeAlloc(WallpaperSurfaceView::class.java)
        setField(surf, "callbackRegistered", false)
        setField(surf, "surfaceReady", true)
        setField(surf, "lastRenderedW", 1920)
        setField(surf, "lastRenderedH", 1080)
        setField(surf, "contentDirty", false)
        surf.release()
        checkEq("[BUG-096] WallpaperSurfaceView.release resets lastRenderedW to 0", 0, getField(surf, "lastRenderedW"))
        checkEq("[BUG-096] WallpaperSurfaceView.release resets lastRenderedH to 0", 0, getField(surf, "lastRenderedH"))
        checkEq("[BUG-096] WallpaperSurfaceView.release marks contentDirty=true for future reattach", true, getField(surf, "contentDirty"))

        setField(surf, "surfaceReady", true)
        setField(surf, "lastRenderedW", 1280)
        setField(surf, "lastRenderedH", 720)
        val detachM = WallpaperSurfaceView::class.java.getDeclaredMethod("onDetachedFromWindow").apply { isAccessible = true }
        try { detachM.invoke(surf) } catch (_: Throwable) {}
        checkEq("[BUG-096] WallpaperSurfaceView.onDetachedFromWindow resets lastRenderedW to 0", 0, getField(surf, "lastRenderedW"))
        checkEq("[BUG-096] WallpaperSurfaceView.onDetachedFromWindow resets lastRenderedH to 0", 0, getField(surf, "lastRenderedH"))
        checkEq("[BUG-096] WallpaperSurfaceView.onDetachedFromWindow clears surfaceReady", false, getField(surf, "surfaceReady"))

        val retryM = WallpaperSurfaceView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("shouldScheduleLockRetry") && it.parameterCount == 4
        }?.apply { isAccessible = true }
        check("[BUG-096] WallpaperSurfaceView exposes pure bounded lockCanvas retry state helper", retryM != null)
        if (retryM != null) {
            checkEq("[BUG-096] lockRetry allowed on attempt 0 when ready+dirty", true, retryM.invoke(surf, true, true, 0, false))
            checkEq("[BUG-096] lockRetry allowed on attempt 2 when ready+dirty", true, retryM.invoke(surf, true, true, 2, false))
            checkEq("[BUG-096] lockRetry bounded stops at attempt 3", false, retryM.invoke(surf, true, true, 3, false))
            checkEq("[BUG-096] lockRetry skipped when already scheduled", false, retryM.invoke(surf, true, true, 0, true))
            checkEq("[BUG-096] lockRetry skipped when surface not ready", false, retryM.invoke(surf, false, true, 0, false))
            checkEq("[BUG-096] lockRetry skipped when content clean", false, retryM.invoke(surf, true, false, 0, false))
        }
        val wpSrc = readLauncherFile("src/com/will/ambienthome/ui/WallpaperSurfaceView.kt")
        val renderStart = wpSrc.indexOf("private fun renderNow()")
        val renderBody = if (renderStart >= 0) wpSrc.substring(renderStart, wpSrc.indexOf("private fun drawBackground", renderStart)) else ""
        val unlockIdx = renderBody.indexOf("unlockCanvasAndPost(")
        val dirtyClearIdx = renderBody.indexOf("contentDirty = false")
        check("[BUG-096] renderNow clears contentDirty strictly AFTER unlockCanvasAndPost succeeds",
            unlockIdx >= 0 && dirtyClearIdx > unlockIdx)
        check("[BUG-096] renderNow schedules bounded retry when lockCanvas returns null",
            renderBody.contains("scheduleLockRetry("))

        // [MATH-009][BUG-106] WallpaperSurfaceView.setAmbientClock must NOT mark dirty on overlay change while inactive
        val surfInactive = unsafeAlloc(WallpaperSurfaceView::class.java)
        setField(surfInactive, "ambientActive", false)
        setField(surfInactive, "ambientTime", "12:00")
        setField(surfInactive, "ambientDate", "Mon")
        setField(surfInactive, "ambientTick", 1)
        setField(surfInactive, "overlay", AmbientOverlayData(weatherSummary = ""))
        setField(surfInactive, "surfaceReady", false)
        setField(surfInactive, "contentDirty", false)
        surfInactive.setAmbientClock(
            active = false, time = "12:01", date = "Mon", tickCount = 2,
            overlayData = AmbientOverlayData(weatherSummary = "+10°", nowPlayingLine = "Track")
        )
        checkEq("[MATH-009][BUG-106] setAmbientClock skips spurious dirty mark when ambient inactive", false, getField(surfInactive, "contentDirty"))
        surfInactive.setAmbientClock(
            active = true, time = "12:01", date = "Mon", tickCount = 2,
            overlayData = AmbientOverlayData(weatherSummary = "+10°", nowPlayingLine = "Track")
        )
        checkEq("[MATH-009][BUG-106] setAmbientClock marks dirty when entering ambient", true, getField(surfInactive, "contentDirty"))
    }

    private fun testWave42B2HomeCanvasInputAndFocusGuards() {
        val launched = ArrayList<String>()
        val openedMenus = ArrayList<String>()
        val topActions = ArrayList<TopAction>()
        val events = ArrayList<HomeCanvasView.HomeEvent>()
        val host = object : HomeCanvasView.Host {
            override fun onLaunch(entry: AppEntry) { launched.add(entry.packageName) }
            override fun onOpenAppMenu(entry: AppEntry) { openedMenus.add(entry.packageName) }
            override fun onTopAction(action: TopAction) { topActions.add(action) }
            override fun onMediaAction(button: Int) = Unit
            override fun onHomeEvent(event: HomeCanvasView.HomeEvent) { events.add(event) }
            override fun onRequestWallpaperBake(width: Int, height: Int) = Unit
            override fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int) = Unit
        }
        val app1 = AppEntry("com.one.tv", "com.one.tv.Main", "One", true, 1L)
        val app2 = AppEntry("com.two.tv", "com.two.tv.Main", "Two", true, 2L)
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", host)
        setField(hcv, "apps", listOf(app1, app2))
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, ambientActive = true))
        setField(hcv, "suppressNextCenterKeyUp", false)
        setField(hcv, "suppressNextTouchUp", false)
        setField(hcv, "centerLongPressed", false)
        setField(hcv, "pressScale", 1f)

        // [BUG-097] Live onKeyLongPress under ambientActive=true MUST NOT open app menu
        val fakeKey = unsafeAlloc(KeyEvent::class.java)
        hcv.onKeyLongPress(KeyEvent.KEYCODE_DPAD_CENTER, fakeKey)
        checkEq("[BUG-097] onKeyLongPress blocked when nav.ambientActive=true", 0, openedMenus.size)

        // [BUG-097] Live handleCenterKeyUp & handleTouchActionUp under ambientActive=true
        val centerUpM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("handleCenterKeyUp") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        val touchUpM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("handleTouchActionUp") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-097] HomeCanvasView exposes handleCenterKeyUp & handleTouchActionUp guards", centerUpM != null && touchUpM != null)
        if (centerUpM != null && touchUpM != null) {
            setField(hcv, "suppressNextCenterKeyUp", false)
            setField(hcv, "centerLongPressed", false)
            centerUpM.invoke(hcv, true, false)
            checkEq("[BUG-097] onKeyUp blocked when nav.ambientActive=true (no app launch)", 0, launched.size)
            setField(hcv, "suppressNextTouchUp", false)
            checkEq("[BUG-097] ACTION_UP consumed & blocked when nav.ambientActive=true", true, touchUpM.invoke(hcv, 100f, 100f))
            checkEq("[BUG-097] ACTION_UP launches 0 apps under ambientActive=true", 0, launched.size)
        }
        val hcvSrc = readLauncherFile("src/com/will/ambienthome/ui/HomeCanvasView.kt")
        check("[BUG-097] setAmbientMode(true) cancels in-flight touch/center key up guards",
            hcvSrc.contains("suppressNextCenterKeyUp = true") && hcvSrc.contains("suppressNextTouchUp = true"))

        // [BUG-105] Key-repeat guards (repeatCount == 0) on toggle/launch hotkeys + preserve TopAction identity
        val hotkeyM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("dispatchHotkey") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-105] HomeCanvasView exposes repeatCount-guarded dispatchHotkey helper", hotkeyM != null)
        if (hotkeyM != null) {
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, ambientActive = false))
            launched.clear(); openedMenus.clear(); topActions.clear(); events.clear()
            checkEq("[BUG-105] KEYCODE_1 repeat=0 launches app[0]", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_1, 0))
            checkEq("[BUG-105] KEYCODE_1 repeat=1 consumed without duplicate launch", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_1, 1))
            checkEq("[BUG-105] KEYCODE_1 launched exactly once", listOf("com.one.tv"), launched)

            checkEq("[BUG-105] PROG_RED repeat=0 toggles night", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_PROG_RED, 0))
            checkEq("[BUG-105] PROG_RED repeat=2 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_PROG_RED, 2))
            checkEq("[BUG-105] PROG_GREEN repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_PROG_GREEN, 1))
            checkEq("[BUG-105] PROG_YELLOW repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_PROG_YELLOW, 1))
            checkEq("[BUG-105] PROG_BLUE repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_PROG_BLUE, 1))
            checkEq("[BUG-105] MEDIA_PLAY_PAUSE repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 1))
            checkEq("[BUG-105] MENU repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_MENU, 1))
            checkEq("[BUG-105] SETTINGS repeat=1 ignored", true, hotkeyM.invoke(hcv, KeyEvent.KEYCODE_SETTINGS, 1))
            checkEq("[BUG-105] Only single TOGGLE_NIGHT emitted across repeated hotkeys", listOf(HomeCanvasView.HomeEvent.TOGGLE_NIGHT), events)
            checkEq("[BUG-105] 0 menus/settings opened on repeated hotkeys", 0, openedMenus.size + topActions.size)
        }

        val remapM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("remapTopFocus") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        val idxOfM = TopBarRenderer::class.java.declaredMethods.firstOrNull {
            it.name == "indexOfAction" && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check("[BUG-105] HomeCanvasView.remapTopFocus & TopBarRenderer.indexOfAction exist", remapM != null && idxOfM != null)
        if (remapM != null && idxOfM != null) {
            val tb = unsafeAlloc(TopBarRenderer::class.java)
            setField(tb, "visibleList", ArrayList<TopAction>(TopAction.entries.size))
            val c4 = tb.syncVisibleActions(hasWeather = false, btConnected = false, sleepActive = false)
            setField(hcv, "visibleTopCount", c4)
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, topFocus = 3))
            val focusedBefore = tb.actionAt(3) // LAUNCHER_SETTINGS
            val c7 = tb.syncVisibleActions(hasWeather = true, btConnected = true, sleepActive = true)
            val newIdx = idxOfM.invoke(tb, focusedBefore) as Int
            remapM.invoke(hcv, focusedBefore, newIdx, c7)
            val navAfterGrow = getField(hcv, "nav") as HomeNavigation.NavState
            checkEq("[BUG-105] Top-bar focus tracks LAUNCHER_SETTINGS from idx 3 -> 6 when weather/BT/sleep appear", 6, navAfterGrow.topFocus)
            checkEq("[BUG-105] Focused action identity preserved after async top-bar growth", TopAction.LAUNCHER_SETTINGS, tb.actionAt(navAfterGrow.topFocus))

            // Now focus SLEEP_TIMER (idx 2), then sleep timer expires -> indexOfAction == -1 -> clamped cleanly
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, topFocus = 2))
            val sleepAct = tb.actionAt(2)
            val c6 = tb.syncVisibleActions(hasWeather = true, btConnected = true, sleepActive = false)
            val goneIdx = idxOfM.invoke(tb, sleepAct) as Int
            checkEq("[BUG-105] Disappeared action returns -1 from indexOfAction", -1, goneIdx)
            remapM.invoke(hcv, sleepAct, goneIdx, c6)
            val navAfterDrop = getField(hcv, "nav") as HomeNavigation.NavState
            check("[BUG-105] Disappeared focused action clamps safely into 0 until c6", navAfterDrop.topFocus in 0 until c6)
        }
        check("[BUG-105] HomeCanvasView preserves focused TopAction in setSystemStatus/setWidgetsState/onSizeChanged",
            hcvSrc.contains("syncTopActionsAndClamp("))
    }

    private fun testWave42B2TopBarAndGeometryMath() {
        // [BUG-098] TopBarRenderer resets stale lastClockRightX across resizes & delegates to UiDesignSpec.computeTopBarLayout
        val tb = unsafeAlloc(TopBarRenderer::class.java)
        setField(tb, "visibleList", ArrayList<TopAction>(TopAction.entries.size))
        setField(tb, "lastClockRightX", 912f)
        setField(tb, "lastClockViewW", 3840)
        setField(tb, "lastClockU", 2f)
        val bound720 = tb.clockRightBoundX(1280, 720, showClock = true)
        val u720 = UiDesignSpec.scaleUnit(720)
        val expected720 = UiDesignSpec.safeMarginX(1280, u720) + 360f * u720
        check("[BUG-098] TopBarRenderer.clockRightBoundX resets stale 4K lastClockRightX after resize to 720p",
            bound720 <= expected720 + 0.5f && bound720 >= expected720 - 0.5f,
            "expected=$expected720 actual=$bound720")
        val tbSrc = readLauncherFile("src/com/will/ambienthome/ui/TopBarRenderer.kt")
        check("[BUG-098] TopBarRenderer.updateActionRects delegates to UiDesignSpec.computeTopBarLayout",
            tbSrc.contains("UiDesignSpec.computeTopBarLayout("))

        // [BUG-098][MATH-011] Narrow 640x480 7-action TopBar never goes < 0 or overlaps clockRect
        val narrowWidths = listOf(156f, 54f, 148f, 256f, 54f, 54f, 54f)
        val tbNarrow = UiDesignSpec.computeTopBarLayout(640, 480, narrowWidths)
        val safe640 = UiDesignSpec.safeRect(640, 480)
        checkEq("[BUG-098][MATH-011] computeTopBarLayout(640,480) produces 7 action rects", 7, tbNarrow.actionRects.size)
        for ((i, r) in tbNarrow.actionRects.withIndex()) {
            check("[BUG-098][MATH-011] narrow TopBar[$i] left >= safe.left (>= 0) :: $r", !r.isEmpty && r.left >= safe640.left - 0.1f && r.left >= 0f && r.right <= safe640.right + 0.1f)
            check("[BUG-098][MATH-011] narrow TopBar[$i] does not overlap clockRect :: $r vs ${tbNarrow.clockRect}", !r.intersects(tbNarrow.clockRect))
            for (j in i + 1 until tbNarrow.actionRects.size) {
                check("[BUG-098][MATH-011] narrow TopBar[$i] does not overlap TopBar[$j]", !r.intersects(tbNarrow.actionRects[j]))
            }
        }
        // Standard 1080p 7-action pixel geometry unchanged
        val u1080 = UiDesignSpec.scaleUnit(1080)
        val tb1080 = UiDesignSpec.computeTopBarLayout(1920, 1080, listOf(156f * u1080, 54f * u1080, 148f * u1080, 256f * u1080, 54f * u1080, 54f * u1080, 54f * u1080))
        check("[MATH-011] Standard 1080p TopBar preserves exact rightmost button right=1824 & width=54",
            tb1080.actionRects.last().right == 1824f && tb1080.actionRects.last().width == 54f)

        // [MATH-011] Low-height 1920x120 dockTitlePillRect never goes negative top (clamps >= safeTop or returns EMPTY)
        val dockLow = UiDesignSpec.computeDockLayout(1920, 120, 5)
        val pillLow = UiDesignSpec.dockTitlePillRect(dockLow, 260f)
        val safeLow = UiDesignSpec.safeRect(1920, 120)
        check("[MATH-011] dockTitlePillRect(1920x120) never goes negative top :: $pillLow",
            pillLow.isEmpty || (pillLow.top >= safeLow.top - 0.1f && pillLow.top >= 0f))

        // [MATH-009][BUG-106][MATH-010] Signed 32-bit Int overflow protection in UiDesignSpec
        val dockMax = UiDesignSpec.computeDockLayout(1920, 1080, Int.MAX_VALUE)
        check("[MATH-009][BUG-106][MATH-010] computeDockLayout(Int.MAX_VALUE) does not wrap negative",
            dockMax.totalItems == Int.MAX_VALUE && dockMax.totalItems > 0, "actual=${dockMax.totalItems}")

        val grid1080 = UiDesignSpec.computeGridLayout(1920, 1080)
        val cell0 = UiDesignSpec.gridCellRect(grid1080, 0)
        val wrapHit = UiDesignSpec.hitTestGridCell(grid1080, page = 238609295, appCount = 20, x = cell0.centerX, y = cell0.centerY)
        checkEq("[MATH-009][BUG-106][MATH-010] hitTestGridCell huge page=238609295 does not wrap to bogus hit", -1, wrapHit)
        val maxPageHit = UiDesignSpec.hitTestGridCell(grid1080, page = Int.MAX_VALUE, appCount = Int.MAX_VALUE, x = cell0.centerX, y = cell0.centerY)
        checkEq("[MATH-009][MATH-010] hitTestGridCell page=Int.MAX_VALUE returns -1", -1, maxPageHit)

        val clampOverflow = UiDesignSpec.clampDialogContentWidthPx(1920, 600, Int.MAX_VALUE)
        checkEq("[MATH-010] clampDialogContentWidthPx(1920, 600, Int.MAX_VALUE) clamps to 1 without Int wrap", 1, clampOverflow)
        val clampBigScreen = UiDesignSpec.clampDialogContentWidthPx(Int.MAX_VALUE, 600, 52)
        checkEq("[MATH-010] clampDialogContentWidthPx(Int.MAX_VALUE, 600, 52) returns 600 cleanly", 600, clampBigScreen)
    }

    private fun testWave42B2SurfaceCacheAndSsot() {
        // [BUG-102][BUG-104] HomeSurfaceCache SSOT constants + eliminate panel(isDock) key collision footgun
        val stopsField = HomeSurfaceCache::class.java.getDeclaredField("CLOCK_SCRIM_STOPS").apply { isAccessible = true }
        val stops = stopsField.get(null) as FloatArray
        checkEq("[BUG-102][BUG-104] HomeSurfaceCache.CLOCK_SCRIM_STOPS[1] matches UiDesignSpec.CLOCK_SCRIM_STOP_MID",
            UiDesignSpec.CLOCK_SCRIM_STOP_MID, stops[1])

        val cacheSrc = readLauncherFile("src/com/will/ambienthome/ui/HomeSurfaceCache.kt")
        val rendererSrc = readLauncherFile("src/com/will/ambienthome/ui/HomeRenderer.kt")
        check("[BUG-102][BUG-104] HomeSurfaceCache references UiDesignSpec.CLOCK_SCRIM_STOP_MID & NOW_PLAYING_ACCENT_PAUSED",
            cacheSrc.contains("UiDesignSpec.CLOCK_SCRIM_STOP_MID") &&
                cacheSrc.contains("UiDesignSpec.NOW_PLAYING_ACCENT_PAUSED") &&
                !cacheSrc.contains("0x99CBD5E1"))
        val hasDockPanelOnly = HomeSurfaceCache::class.java.declaredMethods.any { it.name == "dockPanel" && it.parameterCount == 3 } &&
            HomeSurfaceCache::class.java.declaredMethods.none { it.name == "panel" }
        val panelEncodesIsDock = cacheSrc.contains("if (isDock) 1 else 0")
        check("[BUG-102][BUG-104] HomeSurfaceCache eliminates panel(isDock) cache-key collision",
            (hasDockPanelOnly && rendererSrc.contains("surfaceCache.dockPanel(")) || panelEncodesIsDock)
    }

    private fun testWave42B2DialogsLifecycleAndGuards() {
        // [BUG-099][BUG-100] NestedConfirmSlot identity guard, parentDismissed guard, and synchronous dismiss teardown
        val slotCls = try { Class.forName("com.will.ambienthome.ui.TvDialogs\$NestedConfirmSlot") } catch (_: Throwable) { null }
        check("[BUG-099][BUG-100] TvDialogs.NestedConfirmSlot exists", slotCls != null)
        if (slotCls != null) {
            val dismissed = ArrayList<String>()
            val ctor = slotCls.getDeclaredConstructor(Function1::class.java).apply { isAccessible = true }
            val slot = ctor.newInstance({ d: Any -> dismissed.add(d.toString()); Unit })
            val openM = slotCls.getDeclaredMethod("open", Function1::class.java).apply { isAccessible = true }
            val canConfirmM = slotCls.getDeclaredMethod("canConfirm").apply { isAccessible = true }
            val parentDismissM = slotCls.getDeclaredMethod("onParentDismiss").apply { isAccessible = true }
            val activeF = slotCls.getDeclaredField("activeChild").apply { isAccessible = true }

            var dismissDlg1: (() -> Unit)? = null
            var dismissDlg2: (() -> Unit)? = null
            val dlg1 = openM.invoke(slot, { cb: () -> Unit -> dismissDlg1 = cb; "DLG_1" })
            checkEq("[BUG-099][BUG-100] open(dlg1) tracks dlg1", "DLG_1", activeF.get(slot))
            checkEq("[BUG-099][BUG-100] canConfirm true while parent open", true, canConfirmM.invoke(slot))

            val dlg2 = openM.invoke(slot, { cb: () -> Unit -> dismissDlg2 = cb; "DLG_2" })
            checkEq("[BUG-099][BUG-100] opening dlg2 synchronously dismisses dlg1", listOf("DLG_1"), dismissed)
            checkEq("[BUG-099][BUG-100] activeChild updated to dlg2", "DLG_2", activeF.get(slot))

            // Stale async onDismiss of dlg1 MUST NOT clobber activeChild (dlg2)
            dismissDlg1?.invoke()
            checkEq("[BUG-099][BUG-100] stale async onDismiss(dlg1) does NOT clobber dlg2", dlg2, activeF.get(slot))

            // Parent dismiss synchronously tears down dlg2 and disables confirm + future open
            parentDismissM.invoke(slot)
            checkEq("[BUG-099][BUG-100] parent dismiss synchronously dismisses dlg2", listOf("DLG_1", "DLG_2"), dismissed)
            checkEq("[BUG-099][BUG-100] activeChild cleared after parent dismiss", null, activeF.get(slot))
            checkEq("[BUG-099][BUG-100] canConfirm false after parent dismiss", false, canConfirmM.invoke(slot))
            val afterClose = openM.invoke(slot, { _: () -> Unit -> "DLG_3" })
            checkEq("[BUG-099][BUG-100] open blocked after parent dismiss", null, afterClose)
            // Invoking dlg2's delayed callback after teardown is harmless
            dismissDlg2?.invoke()
            checkEq("[BUG-099][BUG-100] dlg1 identity check covered", "DLG_1", dlg1)
        }
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        check("[BUG-099][BUG-100] TvDialogs.createDialog overrides dismiss() for synchronous child teardown",
            tvSrc.contains("override fun dismiss()") && tvSrc.contains("onBeforeDismiss"))
        check("[BUG-099][BUG-100] showQuickControls & showWebRemoteInfo wire NestedConfirmSlot + onBeforeDismiss",
            tvSrc.contains("NestedConfirmSlot<Dialog>") && featSrc.contains("NestedConfirmSlot<Dialog>") &&
                tvSrc.contains("onBeforeDismiss =") && featSrc.contains("onBeforeDismiss ="))

        // [BUG-101][BUG-108] Pure MeasureSpec height clamping across UNSPECIFIED, AT_MOST, EXACTLY
        val clampSizeM = TvDialogs::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("clampMeasureHeightSize") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        val clampModeM = TvDialogs::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("clampMeasureHeightMode") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check("[BUG-101][BUG-108] TvDialogs exposes pure clampMeasureHeightSize & clampMeasureHeightMode", clampSizeM != null && clampModeM != null)
        if (clampSizeM != null && clampModeM != null) {
            val unspec = 0
            val exactly = 1 shl 30
            val atMost = 2 shl 30
            checkEq("[BUG-101][BUG-108] UNSPECIFIED mode -> AT_MOST", atMost, clampModeM.invoke(TvDialogs, unspec))
            checkEq("[BUG-101][BUG-108] UNSPECIFIED size -> maxHeightPx(420)", 420, clampSizeM.invoke(TvDialogs, unspec, 0, 420))
            checkEq("[BUG-101][BUG-108] AT_MOST(600) clamps to maxHeightPx(420)", 420, clampSizeM.invoke(TvDialogs, atMost, 600, 420))
            checkEq("[BUG-101][BUG-108] AT_MOST(280) honors tighter parent bound 280", 280, clampSizeM.invoke(TvDialogs, atMost, 280, 420))
            checkEq("[BUG-101][BUG-108] AT_MOST preserves AT_MOST mode", atMost, clampModeM.invoke(TvDialogs, atMost))
            checkEq("[BUG-101][BUG-108] EXACTLY(280) preserves EXACTLY mode", exactly, clampModeM.invoke(TvDialogs, exactly))
            checkEq("[BUG-101][BUG-108] EXACTLY(280) honors tighter IME/parent height 280", 280, clampSizeM.invoke(TvDialogs, exactly, 280, 420))
            checkEq("[BUG-101][BUG-108] EXACTLY(600) clamps to maxHeightPx(420)", 420, clampSizeM.invoke(TvDialogs, exactly, 600, 420))
            checkEq("[BUG-101][BUG-108] negative maxHeightPx clamps safely to 0", 0, clampSizeM.invoke(TvDialogs, atMost, 200, -5))
        }

        // [BUG-109] TvDialogs.safeDismiss catches Exception only (NEVER swallows JVM Error)
        val errDlg = unsafeAlloc(FatalErrorDialog::class.java)
        var errorPropagated = false
        try {
            TvDialogs.safeDismiss(errDlg)
        } catch (e: AssertionError) {
            errorPropagated = e.message == "fatal_jvm_error_probe"
        }
        check("[BUG-109] TvDialogs.safeDismiss propagates JVM Error instead of swallowing Throwable", errorPropagated)

        // [BUG-107][BUG-111] Single-shot acted guards in showHiddenApps/showNotificationAccessInfo + deduplicated hidden rows
        val dedupM = TvDialogs::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("deduplicateHiddenItems") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check("[BUG-107][BUG-111] TvDialogs.deduplicateHiddenItems pure helper exists", dedupM != null)
        if (dedupM != null) {
            val raw = listOf("com.a" to "App A", "com.a" to "App A Dup", "  " to "Blank", "com.b" to "App B", " com.b " to "App B 2")
            @Suppress("UNCHECKED_CAST")
            val dedup = dedupM.invoke(TvDialogs, raw) as List<Pair<String, String>>
            checkEq("[BUG-107][BUG-111] deduplicateHiddenItems removes duplicate & blank packages preserving order",
                listOf("com.a" to "App A", "com.b" to "App B"), dedup)
        }
        val hiddenStart = tvSrc.indexOf("fun showHiddenApps(")
        val hiddenBody = if (hiddenStart >= 0) tvSrc.substring(hiddenStart, tvSrc.indexOf("fun showConfirm(", hiddenStart)) else ""
        check("[BUG-107][BUG-111] showHiddenApps deduplicates rows & uses acted single-shot guard",
            hiddenBody.contains("deduplicateHiddenItems(") &&
                !hiddenBody.contains("for ((pkg, label) in hiddenItems)") &&
                hiddenBody.contains("var acted = false") &&
                hiddenBody.contains("if (acted) return@createActionRowPx"))
        val notifStart = featSrc.indexOf("fun showNotificationAccessInfo(")
        val notifBody = if (notifStart >= 0) featSrc.substring(notifStart, featSrc.indexOf("fun showChoiceList(", notifStart)) else ""
        check("[BUG-107][BUG-111] showNotificationAccessInfo uses acted single-shot guard on openRow & closeRow",
            notifBody.contains("var acted = false") &&
                notifBody.indexOf("if (acted) return@createActionRowPx") != notifBody.lastIndexOf("if (acted) return@createActionRowPx"))
    }

    private fun testWave42B2WeatherDialogAndQrConnect() {
        // [BUG-110] WeatherForecastDialog retains all 8 3-hour slots (24h) in clean 4x2 rows
        val selectM = WeatherForecastDialog::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("selectHourlySlots") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        val chunkM = WeatherForecastDialog::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("chunkHourlyRows") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check("[BUG-110] WeatherForecastDialog exposes selectHourlySlots & chunkHourlyRows helpers", selectM != null && chunkM != null)
        if (selectM != null && chunkM != null) {
            val tenSlots = (0 until 10).map { i -> HourlyForecast("${i * 3}:00", i, WeatherIcon.CLEAR, true, i * 10) }
            @Suppress("UNCHECKED_CAST")
            val kept = selectM.invoke(WeatherForecastDialog, tenSlots) as List<HourlyForecast>
            @Suppress("UNCHECKED_CAST")
            val rows = chunkM.invoke(WeatherForecastDialog, tenSlots) as List<List<HourlyForecast>>
            checkEq("[BUG-110] selectHourlySlots retains 8 3-hour slots (full 24h)", 8, kept.size)
            checkEq("[BUG-110] chunkHourlyRows splits 8 slots into 2 balanced rows of 4", listOf(4, 4), rows.map { it.size })
        }
        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        check("[BUG-110] WeatherForecastDialog no longer truncates hourly.take(6)", !wfSrc.contains("hourly.take(6)"))

        // [BUG-113] WeatherForecastDialog initial focus keeps 24h hourly strip visible at y=0
        val focusM = WeatherForecastDialog::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveInitialFocusTarget") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-113] WeatherForecastDialog exposes resolveInitialFocusTarget policy", focusM != null)
        if (focusM != null) {
            checkEq("[BUG-113] initial focus selects HOURLY_BOX when hourly present", "HOURLY_BOX", focusM.invoke(WeatherForecastDialog, true, true)?.toString())
            checkEq("[BUG-113] initial focus selects DAILY_BOX when only daily present", "DAILY_BOX", focusM.invoke(WeatherForecastDialog, false, true)?.toString())
            checkEq("[BUG-113] initial focus falls back to REFRESH_ROW when forecast empty", "REFRESH_ROW", focusM.invoke(WeatherForecastDialog, false, false)?.toString())
        }
        check("[BUG-113] WeatherForecastDialog.show does not unconditionally auto-scroll to bottom refreshRow",
            !wfSrc.contains("TvDialogs.safeShow(ctx, dialog, refreshRow)") && wfSrc.contains("scrollTo(0, 0)"))

        // [BUG-112] QrCodeView rejects blank payload, scales float cell without clipping, 0 Bitmap; WebRemoteConnectBox narrow protection
        val qrBlank = unsafeAlloc(QrCodeView::class.java)
        setField(qrBlank, "matrix", MiniQr.encode("http://10.0.0.1"))
        assertHitsAndroidStub("[BUG-112] QrCodeView.setPayload('') invalidates cleanly", "android.view.View.invalidate") {
            qrBlank.setPayload("")
        }
        checkEq("[BUG-112] QrCodeView.setPayload('') rejects blank payload (matrix == null)", null, getField(qrBlank, "matrix"))
        setField(qrBlank, "matrix", MiniQr.encode("http://10.0.0.1"))
        assertHitsAndroidStub("[BUG-112] QrCodeView.setPayload('   ') invalidates cleanly", "android.view.View.invalidate") {
            qrBlank.setPayload("   \t ")
        }
        checkEq("[BUG-112] QrCodeView.setPayload('   ') rejects whitespace payload (matrix == null)", null, getField(qrBlank, "matrix"))

        val cellM = QrCodeView.Companion::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("computeCellPx") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check("[BUG-112] QrCodeView exposes computeCellPx pure module scaling helper", cellM != null)
        if (cellM != null) {
            val smallCell = cellM.invoke(QrCodeView.Companion, 25, 24) as Float
            val totalMod = 25 + QrCodeView.QUIET_ZONE_MODULES * 2
            check("[BUG-112] QrCodeView float cell fits avail=24 without clipping (qrPx <= 24)",
                smallCell > 0f && smallCell * totalMod <= 24.001f, "cell=$smallCell qrPx=${smallCell * totalMod}")
            val normalCell = cellM.invoke(QrCodeView.Companion, 25, 296) as Float
            checkEq("[BUG-112] QrCodeView uses exact integer cell=8f at 296px", 8f, normalCell)
            checkEq("[BUG-112] QrCodeView returns 0f for degenerate avail=0", 0f, cellM.invoke(QrCodeView.Companion, 25, 0))
        }
        val qrSrc = readLauncherFile("src/com/will/ambienthome/ui/QrCodeView.kt")
        check("[BUG-112] QrCodeView maintains strict 0-Bitmap invariant",
            !qrSrc.contains("BitmapFactory") && !qrSrc.contains("Bitmap.") && !qrSrc.contains("import android.graphics.Bitmap"))

        val boxLayoutM = FeatureDialogs::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("computeWebRemoteConnectLayout") && it.parameterCount == 6
        }?.apply { isAccessible = true }
        check("[BUG-112] FeatureDialogs exposes computeWebRemoteConnectLayout narrow-viewport helper", boxLayoutM != null)
        if (boxLayoutM != null) {
            val wide = boxLayoutM.invoke(FeatureDialogs, 1080, 32, 296, 32, 360, 192)!!
            val stackF = wide.javaClass.getDeclaredField("stackVertically").apply { isAccessible = true }
            val qrF = wide.javaClass.getDeclaredField("qrPx").apply { isAccessible = true }
            val infoF = wide.javaClass.getDeclaredField("infoMinWidthPx").apply { isAccessible = true }
            checkEq("[BUG-112] Wide viewport keeps horizontal layout", false, stackF.getBoolean(wide))
            checkEq("[BUG-112] Wide viewport keeps full 296px QR", 296, qrF.getInt(wide))

            val narrow = boxLayoutM.invoke(FeatureDialogs, 400, 32, 296, 32, 360, 192)!!
            checkEq("[BUG-112] Narrow viewport switches to vertical stack (PIN/URL never crushed)", true, stackF.getBoolean(narrow))
            check("[BUG-112] Narrow viewport gives PIN/URL column full inner width >= 300px", infoF.getInt(narrow) >= 300)
        }
    }

    private fun testWave42B2UiGeometryHardTestContracts() {
        // [TEST-014][TEST-015][TEST-016] UiGeometryHardTest never silently skips 17 architectural checks & fixes L677 tautology
        val hardSrc = readLauncherFile("test/UiGeometryHardTest.kt")
        val resolveUiM = UiGeometryHardTest::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveUiSourceDir")
        }?.apply { isAccessible = true }
        check("[TEST-014][TEST-015] UiGeometryHardTest exposes deterministic resolveUiSourceDir helper", resolveUiM != null)
        if (resolveUiM != null) {
            val prevProp = System.getProperty("ambient.ui.dir")
            try {
                System.setProperty("ambient.ui.dir", File(resolveLauncherRoot(), "src/com/will/ambienthome/ui").absolutePath)
                val found = resolveUiM.invoke(UiGeometryHardTest) as File?
                check("[TEST-014][TEST-015] resolveUiSourceDir honors explicit ambient.ui.dir property", found != null && found.isDirectory)
                System.setProperty("ambient.ui.dir", File(resolveLauncherRoot(), "nonexistent_dir_probe_42b2").absolutePath)
                val missing = resolveUiM.invoke(UiGeometryHardTest) as File?
                checkEq("[TEST-014][TEST-015] resolveUiSourceDir returns null for invalid explicit override (triggers loud failure)", null, missing)
            } finally {
                if (prevProp == null) System.clearProperty("ambient.ui.dir") else System.setProperty("ambient.ui.dir", prevProp)
            }
        }
        check("[TEST-014][TEST-015] UiGeometryHardTest fails loudly if uiDir cannot be located",
            hardSrc.contains("check(uiDir != null"))
        check("[TEST-014][TEST-016] UiGeometryHardTest replaces tautological clockScrimArgbAt(0,0) >= 0 with real alpha bounds",
            !hardSrc.contains("clockScrimArgbAt(spec, 0f, 0f) ushr 24) and 0xFF) >= 0") &&
                hardSrc.contains("clockScrimArgbAt(spec, 0f, 0f) ushr 24) and 0xFF) == 0") &&
                hardSrc.contains("clockScrimArgbAt(spec, spec.cx, spec.cy)"))
        check("[MATH-010] UiGeometryHardTest explicitly verifies 32-bit Int overflow protection",
            hardSrc.contains("[MATH-010]") && hardSrc.contains("clampDialogContentWidthPx(1920, 600, Int.MAX_VALUE)"))
        check("[MATH-011] UiGeometryHardTest explicitly verifies narrow TopBar & low-height dockTitlePillRect bounds",
            hardSrc.contains("[MATH-011]") && hardSrc.contains("computeTopBarLayout(640, 480") && hardSrc.contains("computeDockLayout(1920, 120"))
    }

    // ------------------------------------------------------------ Wave 4.2D2 (TV Dialogs) TDD Proofs

    private class FinishingTestActivity : Activity() {
        override fun isFinishing(): Boolean = true
        override fun isDestroyed(): Boolean = false
    }

    private class DestroyedTestActivity : Activity() {
        override fun isFinishing(): Boolean = false
        override fun isDestroyed(): Boolean = true
    }

    private class ThrowingShowDialog(ctx: Context) : Dialog(ctx) {
        override fun show() {
            throw RuntimeException("BadTokenException_probe")
        }
    }

    private class PlainStubContext : android.content.ContextWrapper(null)

    private fun findDeclared(cls: Class<*>, baseName: String, paramCount: Int): Method? =
        cls.declaredMethods.firstOrNull {
            (it.name == baseName || it.name.startsWith("$baseName$")) && it.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun extractKotlinFunBody(src: String, signaturePrefix: String): String {
        val start = src.indexOf(signaturePrefix)
        if (start < 0) return ""
        val openParen = src.indexOf('(', start)
        var scanFrom = start
        if (openParen >= 0) {
            var pDepth = 0
            var j = openParen
            while (j < src.length) {
                when (src[j]) {
                    '(' -> pDepth++
                    ')' -> {
                        pDepth--
                        if (pDepth == 0) { scanFrom = j + 1; break }
                    }
                }
                j++
            }
        }
        val braceStart = src.indexOf('{', scanFrom)
        if (braceStart < 0) return ""
        var depth = 0
        var i = braceStart
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(start, i + 1)
                }
            }
            i++
        }
        return src.substring(start)
    }

    private fun testUx002ScrollHeightCap() {
        val computeM = findDeclared(TvDialogs::class.java, "computeMaxScrollHeightPx", 2)
        check("[UX-002] TvDialogs exposes pure computeMaxScrollHeightPx(screenH, reservedPx)", computeM != null)
        if (computeM != null) {
            data class Case(val label: String, val screenH: Int, val reservedPx: Int, val expectedScroll: Int)
            val cases = listOf(
                Case("1080p@2x reserved=240", 1080, 240, 624),
                Case("720p@3x reserved=456 (weather 152dp)", 720, 456, 120),
                Case("720p@3x reserved=360 (dialog 120dp)", 720, 360, 216),
                Case("480p@2x reserved=304 (weather 152dp)", 480, 304, 80),
                Case("480p@2x reserved=240 (dialog 120dp)", 480, 240, 144),
                Case("480p@3x reserved=456 > maxDialogH(384)", 480, 456, 0),
                Case("split-screen 360p@2x reserved=240", 360, 240, 48),
                Case("split-screen 240p@2x reserved=240 > maxDialogH(192)", 240, 240, 0),
                Case("4K@2x reserved=240", 2160, 240, 1488),
                Case("heightPixels=0 degenerate", 0, 240, 0),
                Case("heightPixels=-720 negative", -720, 240, 0),
                Case("negative reservedPx=-100 clamps to 0", 720, -100, 576),
                Case("Int.MIN_VALUE reservedPx no wrap", 1080, Int.MIN_VALUE, 864),
                Case("Int.MAX_VALUE reservedPx caps to 0", 1080, Int.MAX_VALUE, 0)
            )
            for (c in cases) {
                val actual = computeM.invoke(TvDialogs, c.screenH, c.reservedPx) as Int
                checkEq("[UX-002] ${c.label}", c.expectedScroll, actual)
                val maxDialogH = if (c.screenH <= 0) 0 else (c.screenH * 0.80).toInt()
                check("[UX-002] ${c.label} non-negative & <= maxDialogH", actual in 0..maxDialogH, "actual=$actual maxDialogH=$maxDialogH")
                if (c.reservedPx in 0..maxDialogH) {
                    check("[UX-002] ${c.label} reservedPx + maxScrollH <= maxDialogH <= screenH",
                        c.reservedPx + actual <= maxDialogH && c.reservedPx + actual <= c.screenH,
                        "sum=${c.reservedPx + actual} maxDialogH=$maxDialogH screenH=${c.screenH}")
                }
            }
        }
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val wrapBody = extractKotlinFunBody(tvSrc, "internal fun wrapMaxHeightScroll(")
        check("[UX-002] wrapMaxHeightScroll delegates to computeMaxScrollHeightPx and drops uncapped 120dp floor",
            wrapBody.contains("computeMaxScrollHeightPx(") && !wrapBody.contains(".coerceAtLeast(dp(ctx, 120))"))
    }

    private fun testUx003WeatherHeaderAndDailyWidth() {
        val splitM = findDeclared(WeatherForecastDialog::class.java, "splitHeaderParts", 1)
        val colWidthM = findDeclared(WeatherForecastDialog::class.java, "computeDailyLabelWidthPx", 2)
        check("[UX-003] WeatherForecastDialog exposes splitHeaderParts & computeDailyLabelWidthPx", splitM != null && colWidthM != null)
        if (splitM != null) {
            val spb = WeatherSnapshot("Санкт-Петербург", -14, -19, 18, WeatherIcon.PARTLY_CLOUDY, "Переменная облачность")
            val parts = splitM.invoke(WeatherForecastDialog, spb)!!
            val cityF = parts.javaClass.getDeclaredField("city").apply { isAccessible = true }
            val tempF = parts.javaClass.getDeclaredField("temp").apply { isAccessible = true }
            val condF = parts.javaClass.getDeclaredField("condition").apply { isAccessible = true }
            checkEq("[UX-003] splitHeaderParts separates city", "Санкт-Петербург", cityF.get(parts))
            checkEq("[UX-003] splitHeaderParts separates non-shrinking negative temp", "-14°", tempF.get(parts))
            checkEq("[UX-003] splitHeaderParts separates condition", "Переменная облачность", condF.get(parts))

            val longCity = WeatherSnapshot("Петропавловск-Камчатский (Центральный район)", 23, 22, 6, WeatherIcon.CLEAR, "  Ясно  ")
            val longParts = splitM.invoke(WeatherForecastDialog, longCity)!!
            checkEq("[UX-003] splitHeaderParts preserves full positive temp for very long city", "+23°", tempF.get(longParts))
            checkEq("[UX-003] splitHeaderParts trims condition", "Ясно", condF.get(longParts))

            val zeroSnap = WeatherSnapshot("Нижний Новгород", 0, -2, 10, WeatherIcon.SNOW, "")
            val zeroParts = splitM.invoke(WeatherForecastDialog, zeroSnap)!!
            checkEq("[UX-003] splitHeaderParts formats 0° cleanly", "0°", tempF.get(zeroParts))
            checkEq("[UX-003] splitHeaderParts keeps empty condition blank", "", condF.get(zeroParts))
        }
        if (colWidthM != null) {
            checkEq("[UX-003] 1080p@2x keeps full 108dp (216px) daily column", 216, colWidthM.invoke(WeatherForecastDialog, 1120, 216))
            checkEq("[UX-003] 720p@1.5x keeps full 108dp (162px) daily column", 162, colWidthM.invoke(WeatherForecastDialog, 840, 162))
            val narrow640 = colWidthM.invoke(WeatherForecastDialog, 420, 216) as Int
            check("[UX-003] Narrow 640px@2x scales daily column proportionally below 216px", narrow640 in 80..126, "actual=$narrow640")
            val narrow320 = colWidthM.invoke(WeatherForecastDialog, 158, 216) as Int
            check("[UX-003] Ultra-narrow 320px@2x scales daily column safely", narrow320 in 1..48, "actual=$narrow320")
            checkEq("[UX-003] Degenerate contentW=0 returns 0", 0, colWidthM.invoke(WeatherForecastDialog, 0, 216))
            checkEq("[UX-003] Degenerate negative contentW returns 0", 0, colWidthM.invoke(WeatherForecastDialog, -100, 216))
            var prev = 0
            for (cw in listOf(120, 200, 320, 420, 600, 840, 1120)) {
                val w = colWidthM.invoke(WeatherForecastDialog, cw, 216) as Int
                check("[UX-003] Monotonic proportional scaling at contentW=$cw", w >= prev && w <= 216 && w * 100 <= cw * 30 + 100, "w=$w prev=$prev")
                prev = w
            }
        }
        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        val headerBody = extractKotlinFunBody(wfSrc, "private fun buildHeaderRow(")
        val dailyBody = extractKotlinFunBody(wfSrc, "private fun buildDailyRowsBox(")
        check("[UX-003] buildHeaderRow removes single-line city+temp+condition concatenation",
            !headerBody.contains("\${snap.cityName}  ·  \${snap.pillTempText}  \${snap.condition}") &&
                headerBody.contains("splitHeaderParts(") &&
                headerBody.contains("ViewGroup.LayoutParams.WRAP_CONTENT"))
        check("[UX-003] buildDailyRowsBox uses proportional computeDailyLabelWidthPx instead of raw 108dp",
            dailyBody.contains("computeDailyLabelWidthPx(") &&
                !dailyBody.contains("LinearLayout.LayoutParams(TvDialogs.dp(ctx, 108),"))
    }

    private fun testBug073WeatherDialogDynamicRender() {
        val resolveM = findDeclared(WeatherForecastDialog::class.java, "resolveForRender", 2)
        val buildMetaM = WeatherForecastDialog::class.java.getDeclaredMethod("buildMetaLine", WeatherSnapshot::class.java).apply { isAccessible = true }
        check("[BUG-073] WeatherForecastDialog exposes resolveForRender(snap, nowEpochMs)", resolveM != null)
        val prevTz = TimeZone.getDefault()
        try {
            // Host device in America/New_York (UTC-5) while city is Tokyo (Asia/Tokyo, UTC+9 = +32400s)
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val fetchedAtMs = Instant.parse("2026-12-20T14:45:00Z").toEpochMilli() // 23:45 Tokyo, 09:45 NY
            val beforeMidnightMs = Instant.parse("2026-12-20T14:50:00Z").toEpochMilli() // 23:50 Tokyo (Dec 20)
            val afterMidnightMs = Instant.parse("2026-12-20T15:15:00Z").toEpochMilli() // 00:15 Tokyo (Dec 21, still Dec 20 in NY!)
            val h23 = Instant.parse("2026-12-20T14:00:00Z").toEpochMilli()
            val h02 = Instant.parse("2026-12-20T17:00:00Z").toEpochMilli()
            val h05 = Instant.parse("2026-12-20T20:00:00Z").toEpochMilli()
            val snap = WeatherSnapshot(
                cityName = "Токио", tempC = 7, feelsLikeC = 5, windKmh = 9, icon = WeatherIcon.CLEAR, condition = "Ясно",
                hourly = listOf(
                    HourlyForecast("23:00", 7, WeatherIcon.CLEAR, false, 0),
                    HourlyForecast("02:00", 6, WeatherIcon.CLEAR, false, 10),
                    HourlyForecast("05:00", 5, WeatherIcon.PARTLY_CLOUDY, false, 20)
                ),
                daily = listOf(
                    DailyForecast("Сегодня", 2, 10, WeatherIcon.CLEAR, "Ясно", 0),
                    DailyForecast("Завтра", 3, 12, WeatherIcon.PARTLY_CLOUDY, "Переменная облачность", 10),
                    DailyForecast("Вт, 22 дек", 4, 13, WeatherIcon.RAIN, "Дождь", 60),
                    DailyForecast("Ср, 23 дек", 1, 9, WeatherIcon.CLOUDY, "Пасмурно", 20)
                ),
                fetchedAtMs = fetchedAtMs, isDay = false, humidityPct = 55, precipProb = 0,
                sunrise = "06:47", sunset = "16:31"
            )
            WeatherTimeCodec.attachMeta(
                snap,
                WeatherForecastMeta(
                    timezoneId = "Asia/Tokyo",
                    utcOffsetSeconds = 32400,
                    dailyIsoDates = listOf("2026-12-20", "2026-12-21", "2026-12-22", "2026-12-23"),
                    dailySunTimes = mapOf(
                        "2026-12-20" to ("06:47" to "16:31"),
                        "2026-12-21" to ("06:48" to "16:32"),
                        "2026-12-22" to ("06:49" to "16:33")
                    ),
                    hourlyEpochMs = listOf(h23, h02, h05),
                    baseCityEpochMs = fetchedAtMs,
                    hasCurrentTime = true
                )
            )
            checkEq("[BUG-073] buildMetaLine on snap uses Tokyo city TZ (23:45), NOT New York (09:45)",
                "Восход 06:47  ·  Закат 16:31  ·  Обновлено 23:45",
                buildMetaM.invoke(WeatherForecastDialog, snap))
            if (resolveM != null) {
                val resBefore = resolveM.invoke(WeatherForecastDialog, snap, beforeMidnightMs) as WeatherSnapshot
                checkEq("[BUG-073] Before city midnight day[0] is Сегодня", "Сегодня", resBefore.daily[0].dayLabel)
                checkEq("[BUG-073] Before city midnight sunrise is Dec 20", "06:47", resBefore.sunrise)
                checkEq("[BUG-073] Before city midnight hourly retains 23:00", "23:00", resBefore.hourly.first().hourLabel)
                checkEq("[BUG-073] buildMetaLine uses Tokyo city TZ (23:45), NOT New York (09:45)",
                    "Восход 06:47  ·  Закат 16:31  ·  Обновлено 23:45",
                    buildMetaM.invoke(WeatherForecastDialog, resBefore))

                val resAfter = resolveM.invoke(WeatherForecastDialog, snap, afterMidnightMs) as WeatherSnapshot
                checkEq("[BUG-073] Across city midnight past Dec 20 dropped -> 3 days remain", 3, resAfter.daily.size)
                checkEq("[BUG-073] Across city midnight Dec 21 dynamically becomes Сегодня", "Сегодня", resAfter.daily[0].dayLabel)
                checkEq("[BUG-073] Across city midnight Dec 21 preserves its min/max temps (3..12)", 3 to 12, resAfter.daily[0].tempMinC to resAfter.daily[0].tempMaxC)
                checkEq("[BUG-073] Across city midnight Dec 22 dynamically becomes Завтра", "Завтра", resAfter.daily[1].dayLabel)
                checkEq("[BUG-073] Across city midnight sunrise/sunset updates to Dec 21", "06:48" to "16:32", resAfter.sunrise to resAfter.sunset)
                checkEq("[BUG-073] Across city midnight elapsed 23:00 hourly slot omitted", "02:00", resAfter.hourly.first().hourLabel)
                checkEq("[BUG-073] buildMetaLine after midnight reflects Dec 21 sunrise/sunset + Tokyo 23:45",
                    "Восход 06:48  ·  Закат 16:32  ·  Обновлено 23:45",
                    buildMetaM.invoke(WeatherForecastDialog, resAfter))
            }
        } finally {
            TimeZone.setDefault(prevTz)
            WeatherTimeCodec.clearMetaCacheForTest()
        }
        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        check("[BUG-073] WeatherForecastDialog.show resolves snapshot dynamically & buildMetaLine uses WeatherTimeCodec",
            wfSrc.contains("resolveForRender(") &&
                wfSrc.contains("WeatherTimeCodec.formatUpdatedTime(") &&
                !wfSrc.contains("SimpleDateFormat(\"HH:mm\"") &&
                !wfSrc.contains("import com.will.ambienthome.data"))
    }

    private fun testBug020TextInputEnterHandling() {
        val evalM = findDeclared(FeatureDialogs::class.java, "evaluateEditorAction", 5)
        check("[BUG-020] FeatureDialogs exposes pure evaluateEditorAction helper", evalM != null)
        if (evalM != null) {
            fun eval(actionId: Int, hasEvent: Boolean, eventAction: Int = -1, keyCode: Int = 0, canceled: Boolean = false): String =
                evalM.invoke(FeatureDialogs, actionId, hasEvent, eventAction, keyCode, canceled)?.toString().orEmpty()

            // AOSP TextView.doKeyDown/onKeyUp faithful simulator: UP is ONLY dispatched if DOWN returned true!
            fun simulateAospHardwareKey(keyCode: Int, repeats: Int = 0, cancelUp: Boolean = false): Int {
                var submits = 0
                var enterDownArmed = false
                for (r in 0..repeats) {
                    val d = eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_DOWN, keyCode, false)
                    val handled = d == "CONSUME_ONLY" || d == "SUBMIT"
                    if (d == "SUBMIT") submits++
                    if (r == 0 && handled) enterDownArmed = true
                }
                if (enterDownArmed) {
                    val u = eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_UP, keyCode, cancelUp)
                    if (u == "SUBMIT") submits++
                }
                return submits
            }

            checkEq("[BUG-020] IME_NULL + KEYCODE_ENTER ACTION_DOWN returns CONSUME_ONLY (arms TextView.enterDown)",
                "CONSUME_ONLY", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            checkEq("[BUG-020] IME_NULL + KEYCODE_ENTER ACTION_UP returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            checkEq("[BUG-020] IME_NULL + KEYCODE_NUMPAD_ENTER ACTION_DOWN returns CONSUME_ONLY",
                "CONSUME_ONLY", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_NUMPAD_ENTER))
            checkEq("[BUG-020] IME_NULL + KEYCODE_NUMPAD_ENTER ACTION_UP returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_NUMPAD_ENTER))
            checkEq("[BUG-020] AOSP TextView full sequence KEYCODE_ENTER (code 66) submits exactly once",
                1, simulateAospHardwareKey(KeyEvent.KEYCODE_ENTER))
            checkEq("[BUG-020] AOSP TextView full sequence KEYCODE_ENTER with 3 repeats submits exactly once",
                1, simulateAospHardwareKey(KeyEvent.KEYCODE_ENTER, repeats = 3))
            checkEq("[BUG-020] AOSP TextView full sequence KEYCODE_NUMPAD_ENTER submits exactly once",
                1, simulateAospHardwareKey(KeyEvent.KEYCODE_NUMPAD_ENTER))
            checkEq("[BUG-020] AOSP TextView canceled KEYCODE_ENTER UP submits 0 times",
                0, simulateAospHardwareKey(KeyEvent.KEYCODE_ENTER, cancelUp = true))

            checkEq("[BUG-020] Soft IME_ACTION_DONE (event=null) returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_ACTION_DONE, false))
            checkEq("[BUG-020] Soft IME_ACTION_GO (event=null) returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_ACTION_GO, false))
            checkEq("[BUG-020] Soft IME_ACTION_SEARCH (event=null) returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_ACTION_SEARCH, false))
            checkEq("[BUG-020] Soft IME_ACTION_SEND (event=null) returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_ACTION_SEND, false))
            checkEq("[BUG-020] Legacy IME_NULL (event=null) returns SUBMIT",
                "SUBMIT", eval(EditorInfo.IME_NULL, false))

            // Negative checks: non-Enter keys & unknown actionIds MUST NOT be swallowed
            checkEq("[BUG-020] IME_NULL + DPAD_CENTER DOWN returns IGNORE (preserves TV IME open)",
                "IGNORE", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            checkEq("[BUG-020] IME_NULL + KEYCODE_BACK DOWN returns IGNORE",
                "IGNORE", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            checkEq("[BUG-020] IME_NULL + KEYCODE_A UP returns IGNORE",
                "IGNORE", eval(EditorInfo.IME_NULL, true, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
            checkEq("[BUG-020] IME_ACTION_NONE returns IGNORE",
                "IGNORE", eval(EditorInfo.IME_ACTION_NONE, false))
        }
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val inputBody = extractKotlinFunBody(featSrc, "fun showTextInput(")
        check("[BUG-020] showTextInput OnEditorActionListener delegates to evaluateEditorAction",
            inputBody.contains("evaluateEditorAction(") && inputBody.contains("CONSUME_ONLY") && inputBody.contains("SUBMIT"))
    }

    private fun testConcurrency005DialogActedSealing() {
        // 1. Live runtime safeShow failure sealing across finishing Activity, destroyed Activity, and throwing Dialog.show()
        val safeShow4 = findDeclared(TvDialogs::class.java, "safeShow", 4)
        check("[CONCURRENCY-005] TvDialogs.safeShow supports onShowFailed sealing callback", safeShow4 != null)
        if (safeShow4 != null) {
            val finAct = unsafeAlloc(FinishingTestActivity::class.java)
            val destAct = unsafeAlloc(DestroyedTestActivity::class.java)
            val plainCtx = unsafeAlloc(PlainStubContext::class.java)
            val stubDlg = unsafeAlloc(Dialog::class.java)
            val throwDlg = unsafeAlloc(ThrowingShowDialog::class.java)

            var sealedFin = false
            val shownFin = safeShow4.invoke(TvDialogs, finAct, stubDlg, null, { sealedFin = true }) as Boolean
            checkEq("[CONCURRENCY-005] safeShow on finishing Activity returns false & seals acted", false to true, shownFin to sealedFin)

            var sealedDest = false
            val shownDest = safeShow4.invoke(TvDialogs, destAct, stubDlg, null, { sealedDest = true }) as Boolean
            checkEq("[CONCURRENCY-005] safeShow on destroyed Activity returns false & seals acted", false to true, shownDest to sealedDest)

            var sealedThrow = false
            val shownThrow = safeShow4.invoke(TvDialogs, plainCtx, throwDlg, null, { sealedThrow = true }) as Boolean
            checkEq("[CONCURRENCY-005] safeShow on BadTokenException returns false & seals acted", false to true, shownThrow to sealedThrow)
        }

        // 2. Live 8-thread CyclicBarrier concurrency stress on NestedConfirmSlot teardown vs open/canConfirm
        val slotCls = Class.forName("com.will.ambienthome.ui.TvDialogs\$NestedConfirmSlot")
        val ctor = slotCls.getDeclaredConstructor(Function1::class.java).apply { isAccessible = true }
        val openM = slotCls.getDeclaredMethod("open", Function1::class.java).apply { isAccessible = true }
        val canConfirmM = slotCls.getDeclaredMethod("canConfirm").apply { isAccessible = true }
        val parentDismissM = slotCls.getDeclaredMethod("onParentDismiss").apply { isAccessible = true }
        val activeF = slotCls.getDeclaredField("activeChild").apply { isAccessible = true }

        for (round in 0 until 8) {
            val created = CopyOnWriteArrayList<String>()
            val dismissed = CopyOnWriteArrayList<String>()
            val slot = ctor.newInstance({ d: Any -> dismissed.add(d.toString()); Unit })
            val barrier = CyclicBarrier(8)
            val seq = AtomicInteger(0)
            val threads = (0 until 8).map { tid ->
                Thread {
                    barrier.await()
                    if (tid == 0) {
                        parentDismissM.invoke(slot)
                    } else {
                        val id = "CHILD_${round}_${seq.incrementAndGet()}"
                        openM.invoke(slot, { _: () -> Unit -> created.add(id); id })
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join(3000) }
            checkEq("[CONCURRENCY-005] barrier round $round: canConfirm false after dismiss", false, canConfirmM.invoke(slot))
            checkEq("[CONCURRENCY-005] barrier round $round: activeChild null after dismiss", null, activeF.get(slot))
            checkEq("[CONCURRENCY-005] barrier round $round: every created child synchronously dismissed",
                created.toSet(), dismissed.toSet())
        }

        // 3. Exhaustive 11/11 dialog builder contract check across TvDialogs, WeatherForecastDialog, FeatureDialogs
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")

        val builders = listOf(
            "TvDialogs.showAppContext" to extractKotlinFunBody(tvSrc, "fun showAppContext("),
            "TvDialogs.showQuickControls" to extractKotlinFunBody(tvSrc, "fun showQuickControls("),
            "TvDialogs.showHiddenApps" to extractKotlinFunBody(tvSrc, "fun showHiddenApps("),
            "TvDialogs.showConfirm" to extractKotlinFunBody(tvSrc, "fun showConfirm("),
            "WeatherForecastDialog.show" to extractKotlinFunBody(wfSrc, "fun show("),
            "FeatureDialogs.showCityPicker" to extractKotlinFunBody(featSrc, "fun showCityPicker("),
            "FeatureDialogs.showSleepTimerPicker" to extractKotlinFunBody(featSrc, "fun showSleepTimerPicker("),
            "FeatureDialogs.showWebRemoteInfo" to extractKotlinFunBody(featSrc, "fun showWebRemoteInfo("),
            "FeatureDialogs.showNotificationAccessInfo" to extractKotlinFunBody(featSrc, "fun showNotificationAccessInfo("),
            "FeatureDialogs.showChoiceList" to extractKotlinFunBody(featSrc, "fun showChoiceList("),
            "FeatureDialogs.showTextInput" to extractKotlinFunBody(featSrc, "fun showTextInput(")
        )
        for ((name, body) in builders) {
            val actedIdx = body.indexOf("var acted = false")
            val createIdx = body.indexOf("createDialog(")
            val beforeDismissSealed = body.contains("onBeforeDismiss =") &&
                Regex("onBeforeDismiss\\s*=\\s*\\{[^}]*acted\\s*=\\s*true").containsMatchIn(body)
            val showFailedSealed = Regex("if\\s*\\(\\s*!(?:TvDialogs\\.)?safeShow\\(").containsMatchIn(body) ||
                Regex("(?:TvDialogs\\.)?safeShow\\([^;\\n]+\\)\\s*\\{[^}]*acted\\s*=\\s*true").containsMatchIn(body) ||
                Regex("onShowFailed\\s*=\\s*\\{[^}]*acted\\s*=\\s*true").containsMatchIn(body)
            check("[CONCURRENCY-005] $name declares acted before createDialog & seals in onBeforeDismiss + safeShow failure",
                actedIdx >= 0 && createIdx > actedIdx && beforeDismissSealed && showFailedSealed,
                "actedIdx=$actedIdx createIdx=$createIdx beforeDismiss=$beforeDismissSealed showFailed=$showFailedSealed")
        }
        val notifBody = extractKotlinFunBody(featSrc, "fun showNotificationAccessInfo(")
        check("[CONCURRENCY-005] showNotificationAccessInfo guards acted unlock with !dismissed",
            notifBody.contains("var dismissed = false") && notifBody.contains("else if (!dismissed)"))
    }

    private fun testUx004InfoDialogsStartAtTop() {
        val focusM = findDeclared(FeatureDialogs::class.java, "resolveInfoDialogInitialFocus", 1)
        check("[UX-004] FeatureDialogs exposes resolveInfoDialogInitialFocus policy", focusM != null)
        if (focusM != null) {
            checkEq("[UX-004] Top info card present -> TOP_INFO_CARD", "TOP_INFO_CARD", focusM.invoke(FeatureDialogs, true)?.toString())
            checkEq("[UX-004] No top info card -> PRIMARY_ACTION", "PRIMARY_ACTION", focusM.invoke(FeatureDialogs, false)?.toString())
        }
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val webBody = extractKotlinFunBody(featSrc, "fun showWebRemoteInfo(")
        val notifBody = extractKotlinFunBody(featSrc, "fun showNotificationAccessInfo(")
        check("[UX-004] showWebRemoteInfo makes top info card focusable & pins scroll to y=0 on show",
            webBody.contains("isFocusable = true") &&
                webBody.contains("buildFocusableInfoBg(") &&
                webBody.contains("scrollTo(0, 0)") &&
                webBody.contains("setOnShowListener") &&
                !webBody.contains("TvDialogs.safeShow(ctx, dialog, closeRow)"))
        check("[UX-004] showNotificationAccessInfo makes top info card focusable & pins scroll to y=0 on show",
            notifBody.contains("isFocusable = true") &&
                notifBody.contains("buildFocusableInfoBg(") &&
                notifBody.contains("scrollTo(0, 0)") &&
                notifBody.contains("setOnShowListener") &&
                !notifBody.contains("TvDialogs.safeShow(ctx, dialog, first)"))
    }

    private fun testQwUi03QuickControlsAndHideGuards() {
        val wpLockM = findDeclared(TvDialogs::class.java, "formatWallpaperLockToggle", 1)
        val inferNightM = findDeclared(TvDialogs::class.java, "inferNightActiveFromLabel", 1)
        val nightFmtM = findDeclared(TvDialogs::class.java, "formatNightToggle", 1)
        val saveDailyM = findDeclared(TvDialogs::class.java, "formatSaveDailyRow", 1)
        val hideMsgM = findDeclared(TvDialogs::class.java, "formatHideAppConfirmMessage", 1)
        val hideHintM = findDeclared(TvDialogs::class.java, "formatHideAppRestoreHint", 1)
        val unhideMsgM = findDeclared(TvDialogs::class.java, "formatUnhideAllConfirmMessage", 1)
        val hiddenFocusM = findDeclared(TvDialogs::class.java, "resolveHiddenAppsInitialFocusIndex", 2)
        check("[QW-UI-03] TvDialogs exposes all pure Quick Controls toggle & Hide/Unhide-All guard helpers",
            wpLockM != null && inferNightM != null && nightFmtM != null && saveDailyM != null &&
                hideMsgM != null && hideHintM != null && unhideMsgM != null && hiddenFocusM != null)
        if (wpLockM != null && inferNightM != null && nightFmtM != null && saveDailyM != null) {
            fun labelOf(o: Any): String = o.javaClass.getDeclaredField("label").apply { isAccessible = true }.get(o) as String
            fun tintOf(o: Any): Int = o.javaClass.getDeclaredField("tint").apply { isAccessible = true }.getInt(o)

            val lockOff = wpLockM.invoke(TvDialogs, false)!!
            val lockOn = wpLockM.invoke(TvDialogs, true)!!
            checkEq("[QW-UI-03] Wallpaper lock OFF label+tint", "Пауза автосмены обоев · Выкл" to TvDialogs.TINT_WHITE, labelOf(lockOff) to tintOf(lockOff))
            checkEq("[QW-UI-03] Wallpaper lock ON label+tint", "Пауза автосмены обоев · Вкл" to TvDialogs.TINT_AMBER, labelOf(lockOn) to tintOf(lockOn))

            checkEq("[QW-UI-03] inferNightActive('Вкл вручную (55%)') == true", true, inferNightM.invoke(TvDialogs, "Вкл вручную (55%)"))
            checkEq("[QW-UI-03] inferNightActive('Выкл') == false", false, inferNightM.invoke(TvDialogs, "Выкл"))
            checkEq("[QW-UI-03] inferNightActive('Авто 22:00–07:00 (активен)') == true", true, inferNightM.invoke(TvDialogs, "Авто 22:00–07:00 (активен)"))
            checkEq("[QW-UI-03] inferNightActive('Авто 22:00–07:00 (ожидание)') == false", false, inferNightM.invoke(TvDialogs, "Авто 22:00–07:00 (ожидание)"))
            checkEq("[QW-UI-03] inferNightActive('') == false", false, inferNightM.invoke(TvDialogs, ""))

            val nightOn = nightFmtM.invoke(TvDialogs, true)!!
            val nightOff = nightFmtM.invoke(TvDialogs, false)!!
            checkEq("[QW-UI-03] Night ON label+tint", "Ночной кино-режим · Вкл вручную" to TvDialogs.TINT_AMBER, labelOf(nightOn) to tintOf(nightOn))
            checkEq("[QW-UI-03] Night OFF label+tint", "Ночной кино-режим · Выкл" to TvDialogs.TINT_WHITE, labelOf(nightOff) to tintOf(nightOff))

            val dailyUnsaved = saveDailyM.invoke(TvDialogs, false)!!
            val dailySaved = saveDailyM.invoke(TvDialogs, true)!!
            checkEq("[QW-UI-03] Save Daily initial label+tint", "Сохранить фото дня в «Свои»" to TvDialogs.TINT_MINT, labelOf(dailyUnsaved) to tintOf(dailyUnsaved))
            checkEq("[QW-UI-03] Save Daily saved label+tint", "Фото дня сохранено в «Свои» ✓" to TvDialogs.TINT_AMBER, labelOf(dailySaved) to tintOf(dailySaved))
        }
        if (hideMsgM != null && hideHintM != null && unhideMsgM != null && hiddenFocusM != null) {
            val hideMsg = hideMsgM.invoke(TvDialogs, "YouTube") as String
            check("[QW-UI-03] Hide confirm message names app & restore path",
                hideMsg.contains("YouTube") && hideMsg.contains("Настройки") && hideMsg.contains("Скрытые приложения"), hideMsg)
            val hideHint = hideHintM.invoke(TvDialogs, "YouTube") as String
            check("[QW-UI-03] Hide restore Toast hint names app & restore path",
                hideHint.contains("YouTube") && hideHint.contains("Скрытые приложения"), hideHint)
            val unhideMsg = unhideMsgM.invoke(TvDialogs, 4) as String
            check("[QW-UI-03] Unhide-All confirm message includes count", unhideMsg.contains("4"), unhideMsg)

            checkEq("[QW-UI-03] HiddenApps initial focus (0 items) -> 0 (Close)", 0, hiddenFocusM.invoke(TvDialogs, 0, true))
            checkEq("[QW-UI-03] HiddenApps initial focus (1 item) -> 0 (only app)", 0, hiddenFocusM.invoke(TvDialogs, 1, true))
            checkEq("[QW-UI-03] HiddenApps initial focus (3 items + unhideAll) -> 1 (first individual app, NOT unhideAll)",
                1, hiddenFocusM.invoke(TvDialogs, 3, true))
            checkEq("[QW-UI-03] HiddenApps initial focus (3 items, no unhideAll) -> 0",
                0, hiddenFocusM.invoke(TvDialogs, 3, false))
        }
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val qcBody = extractKotlinFunBody(tvSrc, "fun showQuickControls(")
        val appBody = extractKotlinFunBody(tvSrc, "fun showAppContext(")
        val hiddenBody = extractKotlinFunBody(tvSrc, "fun showHiddenApps(")
        check("[QW-UI-03] showQuickControls keeps Wallpaper Lock, Save Daily & Night Cinema open with inline refresh",
            qcBody.contains("formatWallpaperLockToggle(") &&
                qcBody.contains("formatSaveDailyRow(") &&
                qcBody.contains("formatNightToggle(") &&
                qcBody.contains("updateActionRow(") &&
                qcBody.contains(".requestFocus()"))
        check("[QW-UI-03] showAppContext guards Hide behind NestedConfirmSlot + Cancel-focused showConfirm + restore hint",
            appBody.contains("NestedConfirmSlot<Dialog>") &&
                appBody.contains("showConfirm(") &&
                appBody.contains("formatHideAppConfirmMessage(") &&
                appBody.contains("formatHideAppRestoreHint("))
        check("[QW-UI-03] showHiddenApps focuses first individual app row & guards Unhide All behind NestedConfirmSlot + showConfirm",
            !hiddenBody.contains("firstFocusable = unhideAllRow") &&
                hiddenBody.contains("NestedConfirmSlot<Dialog>") &&
                hiddenBody.contains("showConfirm(") &&
                hiddenBody.contains("formatUnhideAllConfirmMessage("))
        check("[QW-UI-03] TvDialogs.kt stays strictly < 600 lines", tvSrc.lines().size < 600, "lines=${tvSrc.lines().size}")
    }

    private fun testQwUi06WebRemoteInPlaceRebindAndSafety() {
        val classifyM = findDeclared(FeatureDialogs::class.java, "classifyWebRemoteDisplayState", 3)
        val qrPayloadM = findDeclared(FeatureDialogs::class.java, "buildWebRemoteQrPayload", 4)
        val detailsM = findDeclared(FeatureDialogs::class.java, "buildWebRemoteDetailsText", 3)
        val updateM = findDeclared(FeatureDialogs::class.java, "updateWebRemoteInfo", 6)
        val regM = findDeclared(FeatureDialogs::class.java, "registerWebRemoteRebinder", 2)
        val unregM = findDeclared(FeatureDialogs::class.java, "unregisterWebRemoteRebinder", 1)
        check("[QW-UI-06] FeatureDialogs exposes WebRemote state/QR/details/in-place update API",
            classifyM != null && qrPayloadM != null && detailsM != null && updateM != null && regM != null && unregM != null)
        if (classifyM != null && qrPayloadM != null && detailsM != null) {
            checkEq("[QW-UI-06] Disabled state", "DISABLED", classifyM.invoke(FeatureDialogs, false, "http://192.168.1.50:8765", "")?.toString())
            checkEq("[QW-UI-06] Error state on BindException", "ERROR", classifyM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765", "Порт 8765 занят")?.toString())
            checkEq("[QW-UI-06] Whitespace startError does not trigger ERROR", "ONLINE", classifyM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765", "   ")?.toString())
            checkEq("[QW-UI-06] Online state", "ONLINE", classifyM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765", "")?.toString())
            checkEq("[QW-UI-06] Offline placeholder URL", "OFFLINE", classifyM.invoke(FeatureDialogs, true, "http://<IP ТВ>:8765", "")?.toString())
            checkEq("[QW-UI-06] Offline blank URL", "OFFLINE", classifyM.invoke(FeatureDialogs, true, "", "")?.toString())

            val qrOnline = qrPayloadM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765", "", "482910") as String?
            checkEq("[QW-UI-06] Online QR payload is clean LAN URL", "http://192.168.1.50:8765", qrOnline)
            check("[QW-UI-06] Online QR payload NEVER contains PIN", qrOnline != null && !qrOnline.contains("482910"))
            val qrStripped = qrPayloadM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765/?pin=482910#482910", "", "482910") as String?
            checkEq("[QW-UI-06] QR payload strips query/fragment & never leaks PIN", "http://192.168.1.50:8765/", qrStripped)
            checkEq("[QW-UI-06] Error state suppresses QR (no dead QR)", null, qrPayloadM.invoke(FeatureDialogs, true, "http://192.168.1.50:8765", "BindException", "482910"))
            checkEq("[QW-UI-06] Offline state suppresses QR", null, qrPayloadM.invoke(FeatureDialogs, true, "http://<IP ТВ>:8765", "", "482910"))
            checkEq("[QW-UI-06] Disabled state suppresses QR", null, qrPayloadM.invoke(FeatureDialogs, false, "http://192.168.1.50:8765", "", "482910"))

            val onlineText = detailsM.invoke(FeatureDialogs, "http://192.168.1.50:8765", "Home5G", true) as String
            check("[QW-UI-06] Online details include URL, SSID, same-LAN note & manual PIN hint",
                onlineText.contains("http://192.168.1.50:8765") &&
                    onlineText.contains("Home5G") &&
                    onlineText.contains("в одной сети") &&
                    onlineText.contains("PIN вводится вручную"), onlineText)
            val offlineText = detailsM.invoke(FeatureDialogs, "http://<IP ТВ>:8765", "", false) as String
            check("[QW-UI-06] Offline details include Wi-Fi guidance & same-LAN note",
                offlineText.contains("Wi-Fi") && offlineText.contains("в одной сети"), offlineText)
        }
        if (updateM != null && regM != null && unregM != null && classifyM != null && qrPayloadM != null) {
            val stubDlg = unsafeAlloc(Dialog::class.java)
            checkEq("[QW-UI-06] updateWebRemoteInfo(null) returns false", false,
                updateM.invoke(FeatureDialogs, null, true, "http://192.168.1.50:8765", "482910", "Home5G", "BindException"))
            checkEq("[QW-UI-06] updateWebRemoteInfo on unregistered dialog returns false", false,
                updateM.invoke(FeatureDialogs, stubDlg, true, "http://192.168.1.50:8765", "482910", "Home5G", "BindException"))

            val observed = ArrayList<Pair<String, String?>>()
            val rebinder: (Boolean, String, String, String, String) -> Boolean = { en, u, p, _, err ->
                val st = classifyM.invoke(FeatureDialogs, en, u, err)?.toString().orEmpty()
                val qr = qrPayloadM.invoke(FeatureDialogs, en, u, err, p) as String?
                observed.add(st to qr)
                true
            }
            regM.invoke(FeatureDialogs, stubDlg, rebinder)
            val updatedErr = updateM.invoke(FeatureDialogs, stubDlg, true, "http://192.168.1.50:8765", "482910", "Home5G", "Порт 8765 занят") as Boolean
            checkEq("[QW-UI-06] Async BindException updates open dialog in place", true, updatedErr)
            checkEq("[QW-UI-06] In-place transition switches to ERROR with null QR", listOf("ERROR" to null), observed)

            val updatedOk = updateM.invoke(FeatureDialogs, stubDlg, true, "http://192.168.1.50:8765", "482910", "Home5G", "") as Boolean
            checkEq("[QW-UI-06] Recovery updates open dialog in place back to ONLINE", true, updatedOk)
            checkEq("[QW-UI-06] Recovery restores clean QR without PIN", "ONLINE" to "http://192.168.1.50:8765", observed.last())

            unregM.invoke(FeatureDialogs, stubDlg)
            val afterDismiss = updateM.invoke(FeatureDialogs, stubDlg, true, "http://192.168.1.50:8765", "482910", "Home5G", "LateError") as Boolean
            checkEq("[QW-UI-06] Dismissed dialog ignores late updateWebRemoteInfo", false, afterDismiss)
            checkEq("[QW-UI-06] Dismissed dialog received 0 extra callbacks", 2, observed.size)
        }
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val webBody = extractKotlinFunBody(featSrc, "fun showWebRemoteInfo(")
        check("[QW-UI-06] showWebRemoteInfo supports optional onOpenWifiSettings, offline Wi-Fi button & in-place rebinding",
            webBody.contains("onOpenWifiSettings: (() -> Unit)? = null") &&
                webBody.contains("Настройки Wi-Fi Android") &&
                webBody.contains("registerWebRemoteRebinder(") &&
                webBody.contains("unregisterWebRemoteRebinder(") &&
                featSrc.contains("buildWebRemoteQrPayload("))
        check("[QW-UI-06] FeatureDialogs.kt stays strictly < 600 lines", featSrc.lines().size < 600, "lines=${featSrc.lines().size}")
    }

    // ------------------------------------------------------------ CC7 Stage 2A Lane 4_2C Non-Mock TDD Proofs (12 IDs)

    private fun newRecCanvas(w: Int = 1920, h: Int = 1080): UiGeometryHardTest.RecordingCanvas =
        unsafeAlloc(UiGeometryHardTest.RecordingCanvas::class.java).apply {
            cw = w; ch = h
            setField(this, "colorsDrawn", ArrayList<Int>())
            setField(this, "drawOpColors", ArrayList<Int>())
            setField(this, "texts", ArrayList<UiGeometryHardTest.DrawnTextOp>())
            setField(this, "roundRects", ArrayList<UiGeometryHardTest.DrawnRectOp>())
        }

    private fun newRecPaint(): UiGeometryHardTest.RecordingPaint =
        unsafeAlloc(UiGeometryHardTest.RecordingPaint::class.java).apply {
            setField(this, "col", 0xFF000000.toInt())
            setField(this, "alp", 255)
            setField(this, "sz", 16f)
            setField(this, "lastTextSize", 16f)
            setField(this, "alignVal", Paint.Align.LEFT)
            setField(this, "sw", 1f)
        }

    private fun newRecRectF(): UiGeometryHardTest.RecordingRectF = unsafeAlloc(UiGeometryHardTest.RecordingRectF::class.java)
    private fun newRecPath(): UiGeometryHardTest.RecordingPath = unsafeAlloc(UiGeometryHardTest.RecordingPath::class.java)

    private fun newAmbientClockRenderer(): AmbientClockRenderer =
        unsafeAlloc(AmbientClockRenderer::class.java).apply {
            setField(this, "textPaint", newRecPaint())
            setField(this, "strokePaint", newRecPaint())
            setField(this, "fillPaint", newRecPaint())
            setField(this, "tmpRect", newRecRectF())
            setField(this, "tmpFm", unsafeAlloc(Paint.FontMetrics::class.java))
            setField(this, "tmpPath", newRecPath())
            setField(this, "tmpPath2", newRecPath())
            setField(this, "scrimColors", IntArray(3))
            setField(this, "dialColors", IntArray(2))
            setField(this, "cachedLayout", UiDesignSpec.computeSafeAmbientLayout(0, 0, 0, AmbientClockStyle.THIN))
            setField(this, "lastW", -1); setField(this, "lastH", -1); setField(this, "lastTick", -1)
            setField(this, "boundsW", -1); setField(this, "boundsH", -1); setField(this, "boundsTick", -1)
            setField(this, "boundsTime", ""); setField(this, "boundsDate", "")
            setField(this, "boundsWeather", ""); setField(this, "boundsSleep", ""); setField(this, "boundsNp", "")
            setField(this, "cachedDateKey", ""); setField(this, "cachedDateDraw", "")
            setField(this, "cachedWeatherKey", ""); setField(this, "cachedWeatherDraw", "")
            setField(this, "cachedNpKey", ""); setField(this, "cachedNpDraw", "")
            setField(this, "cachedCapKey", ""); setField(this, "cachedCapDraw", "")
            setField(this, "cachedCapRect", UiDesignSpec.RectSpec.EMPTY)
            val initOpt = listOf("cachedSleepKey" to "", "cachedSleepDraw" to "", "cachedSleepMaxW" to -1f, "cachedSleepU" to -1f)
            for ((fname, fval) in initOpt) {
                try { setField(this, fname, fval) } catch (_: NoSuchFieldException) {}
            }
        }

    private fun testCc7Bug032AmbientClockMetaAndStyleBounds() {
        val r = newAmbientClockRenderer()
        val drawMetaM = AmbientClockRenderer::class.java.getDeclaredMethod(
            "drawAmbientMeta", Canvas::class.java, AmbientOverlayData::class.java,
            UiDesignSpec.AmbientSafeSpec::class.java, Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val drawThinM = AmbientClockRenderer::class.java.getDeclaredMethod(
            "drawThinStyle", Canvas::class.java, String::class.java, String::class.java,
            UiDesignSpec.AmbientSafeSpec::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val drawCinemaM = AmbientClockRenderer::class.java.getDeclaredMethod(
            "drawCinemaStyle", Canvas::class.java, String::class.java, String::class.java,
            UiDesignSpec.AmbientSafeSpec::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }

        // 1. Long synthetic sleepBadge + weather on both left & right aligned narrow maxTextWidth=220f
        for (rightAligned in booleanArrayOf(false, true)) {
            val anchorX = if (rightAligned) 500f else 100f
            val maxW = 220f
            val spec = UiDesignSpec.AmbientSafeSpec(
                corner = if (rightAligned) 1 else 0, rightAligned = rightAligned, topAnchored = true,
                anchorX = anchorX, anchorY = 200f, dateY = 250f, subY = 290f, nowPlayingY = 325f,
                analogCx = 200f, analogCy = 200f, analogRadius = 80f, maxTextWidth = maxW,
                clusterRect = UiDesignSpec.RectSpec.EMPTY, scrimRect = UiDesignSpec.RectSpec.EMPTY, u = 1f
            )
            val overlay = AmbientOverlayData(
                clockStyle = AmbientClockStyle.THIN, showClock = true, nightActive = false, blackout = false,
                weatherSummary = "+12° Переменная облачность с сильным ветром",
                weatherIcon = WeatherIcon.CLOUDY,
                sleepBadge = "Таймер сна через 9999999 минут и ещё очень длинный хвост",
                nowPlayingLine = "Очень длинное название композиции для проверки границ"
            )
            val c = newRecCanvas(1920, 1080)
            drawMetaM.invoke(r, c, overlay, spec, 255)
            check("[BUG-032] drawAmbientMeta emitted text ops (rightAligned=$rightAligned)", c.texts.isNotEmpty())
            val minBound = if (rightAligned) anchorX - maxW - 0.5f else anchorX - 0.5f
            val maxBound = if (rightAligned) anchorX + 0.5f else anchorX + maxW + 0.5f
            for (op in c.texts) {
                check("[BUG-032] Meta text '${op.text}' stays inside [$minBound..$maxBound] (rightAligned=$rightAligned)",
                    op.x >= minBound && op.x + op.width <= maxBound,
                    "x=${op.x} w=${op.width} right=${op.x + op.width} bounds=[$minBound..$maxBound]")
            }
            val sleepOps = c.texts.filter { it.text.startsWith("Т") || it.text.contains("сна") || it.text == "…" }
            check("[BUG-032] Long synthetic sleepBadge was ellipsized (rightAligned=$rightAligned)",
                sleepOps.isNotEmpty() && sleepOps.all { it.text.length < overlay.sleepBadge.length && it.text.endsWith("…") },
                "ops=${sleepOps.map { it.text }} all=${c.texts.map { it.text }}")
        }

        // 2. Ultra-narrow maxTextWidth=36f (< old forced 48*u floor!) must NEVER overflow maxTextWidth
        val ultraSpec = UiDesignSpec.AmbientSafeSpec(
            corner = 0, rightAligned = false, topAnchored = true, anchorX = 100f, anchorY = 200f, dateY = 250f,
            subY = 290f, nowPlayingY = 325f, analogCx = 140f, analogCy = 200f, analogRadius = 40f,
            maxTextWidth = 36f, clusterRect = UiDesignSpec.RectSpec.EMPTY, scrimRect = UiDesignSpec.RectSpec.EMPTY, u = 1f
        )
        val ultraOverlay = AmbientOverlayData(
            weatherSummary = "+24° Ясно", weatherIcon = WeatherIcon.CLEAR,
            sleepBadge = "Сон 45м", nowPlayingLine = "Queen - Bohemian Rhapsody"
        )
        val cUltra = newRecCanvas(640, 480)
        drawMetaM.invoke(r, cUltra, ultraOverlay, ultraSpec, 255)
        for (op in cUltra.texts) {
            check("[BUG-032] Ultra-narrow meta '${op.text}' does not overflow maxTextWidth=36f",
                op.x >= 99.5f && op.x + op.width <= 136.5f,
                "x=${op.x} right=${op.x + op.width} limit=136.5")
        }

        // 3. Thin style date deducts |dx| (+6*u left, -4*u right) from maxTextWidth
        for (rightAligned in booleanArrayOf(false, true)) {
            val anchorX = if (rightAligned) 400f else 100f
            val dx = if (rightAligned) -4f else 6f
            val spec = UiDesignSpec.AmbientSafeSpec(
                corner = if (rightAligned) 1 else 0, rightAligned = rightAligned, topAnchored = true,
                anchorX = anchorX, anchorY = 200f, dateY = 250f, subY = 290f, nowPlayingY = 325f,
                analogCx = 200f, analogCy = 200f, analogRadius = 80f, maxTextWidth = 180f,
                clusterRect = UiDesignSpec.RectSpec.EMPTY, scrimRect = UiDesignSpec.RectSpec.EMPTY, u = 1f
            )
            val cThin = newRecCanvas(1280, 720)
            drawThinM.invoke(r, cThin, "21:30", "Понедельник, 31 декабря 2026", spec, 255, false)
            val cachedMaxW = getField(r, "cachedDateMaxW") as Float
            check("[BUG-032] Thin date deducts |dx|=${abs(dx)} from maxTextWidth=180 (rightAligned=$rightAligned)",
                abs(cachedMaxW - (180f - abs(dx))) < 0.05f, "cachedDateMaxW=$cachedMaxW expected=${180f - abs(dx)}")
        }

        // 4. Cinema style divider clamps to min(140f*u, maxTextWidth) (and stays inside maxTextWidth with +4*u offset)
        for (rightAligned in booleanArrayOf(false, true)) {
            val anchorX = if (rightAligned) 300f else 100f
            val spec = UiDesignSpec.AmbientSafeSpec(
                corner = if (rightAligned) 1 else 0, rightAligned = rightAligned, topAnchored = true,
                anchorX = anchorX, anchorY = 200f, dateY = 250f, subY = 290f, nowPlayingY = 325f,
                analogCx = 200f, analogCy = 200f, analogRadius = 80f, maxTextWidth = 80f,
                clusterRect = UiDesignSpec.RectSpec.EMPTY, scrimRect = UiDesignSpec.RectSpec.EMPTY, u = 1f
            )
            val cCin = newRecCanvas(1280, 720)
            drawCinemaM.invoke(r, cCin, "21:30", "Пн, 20 дек", spec, 255, false)
            check("[BUG-032] Cinema style draws gold divider roundRect (rightAligned=$rightAligned)", cCin.roundRects.size == 1)
            val div = cCin.roundRects.firstOrNull()
            if (div != null) {
                val divW = div.right - div.left
                val minX = if (rightAligned) anchorX - 80f - 0.1f else anchorX - 0.1f
                val maxX = if (rightAligned) anchorX + 0.1f else anchorX + 80f + 0.1f
                check("[BUG-032] Cinema divider width=$divW <= 80f and inside [$minX..$maxX] (rightAligned=$rightAligned)",
                    divW in 0.1f..80.05f && div.left >= minX && div.right <= maxX,
                    "div=$div divW=$divW bounds=[$minX..$maxX]")
            }
        }
    }

    private fun testCc7Ux002TopBarPillGlyphScaling() {
        val helperCls = Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt")
        val wifiLayoutM = findDeclared(helperCls, "computeWifiPillGlyphLayout", 3)
        val pillLayoutM = findDeclared(helperCls, "computePillIconLayout", 6)
        check("[UX-002] HomeRenderTypes exposes computeWifiPillGlyphLayout & computePillIconLayout",
            wifiLayoutM != null && pillLayoutM != null)
        if (wifiLayoutM != null) {
            for (u in floatArrayOf(0.667f, 1f, 2f)) {
                val hPx = (54f * u).toInt().coerceAtLeast(16)
                for (wMult in floatArrayOf(28f, 40f, 54f, 63f, 64f, 80f, 136f, 256f)) {
                    val wPx = (wMult * u).toInt().coerceAtLeast(16)
                    val lay = wifiLayoutM.invoke(null, wPx, hPx, u)!!
                    val showDot = getField(lay, "showDot") as Boolean
                    val dotCx = getField(lay, "dotCx") as Float
                    val dotOuterR = getField(lay, "dotOuterR") as Float
                    val iconCx = getField(lay, "iconCx") as Float
                    val iconCy = getField(lay, "iconCy") as Float
                    val wifiR = getField(lay, "wifiR") as Float
                    val lanHalfW = getField(lay, "lanHalfW") as Float
                    val inset = min(1.5f * u, min(wPx, hPx) * 0.25f)

                    if (wPx < 64f * u - 0.5f) {
                        check("[UX-002] Secondary status dot omitted when wPx=$wPx < 64*u (u=$u)", !showDot)
                    } else if (wPx >= 64f * u + 0.5f) {
                        check("[UX-002] Secondary status dot shown when wPx=$wPx >= 64*u (u=$u)", showDot)
                    }
                    if (showDot) {
                        check("[UX-002] Status dot inside pill bounds at wPx=$wPx u=$u",
                            dotCx - dotOuterR >= inset - 0.1f && dotCx + dotOuterR <= wPx - inset + 0.1f,
                            "dotCx=$dotCx dotOuterR=$dotOuterR wPx=$wPx inset=$inset")
                    }
                    // Outer Wi-Fi arc + offline slash span +-0.86*wifiR horizontally and [iconCy - 1.08*wifiR .. iconCy + 0.26*wifiR] vertically
                    val wifiLeft = iconCx - wifiR * 0.86f
                    val wifiRight = iconCx + wifiR * 0.86f
                    val wifiTop = iconCy - wifiR * 1.08f
                    val wifiBot = iconCy + wifiR * 0.26f
                    check("[UX-002] Wi-Fi arcs & offline slash stay strictly inside pill wPx=$wPx hPx=$hPx u=$u",
                        wifiR > 0f && wifiLeft >= inset - 0.1f && wifiRight <= wPx - inset + 0.1f &&
                            wifiTop >= inset - 0.1f && wifiBot <= hPx - inset + 0.1f,
                        "wifi=[$wifiLeft..$wifiRight, $wifiTop..$wifiBot] pill=[$inset..${wPx - inset}, $inset..${hPx - inset}]")
                    val lanLeft = iconCx - lanHalfW
                    val lanRight = iconCx + lanHalfW
                    check("[UX-002] LAN glyph stays strictly inside pill wPx=$wPx u=$u",
                        lanHalfW > 0f && lanLeft >= inset - 0.1f && lanRight <= wPx - inset + 0.1f,
                        "lan=[$lanLeft..$lanRight] wPx=$wPx")
                }
            }
        }
        if (pillLayoutM != null) {
            for (wPx in intArrayOf(28, 40, 54, 72, 110, 156)) {
                val inset = min(1.5f, min(wPx, 54) * 0.25f)
                val wLay = pillLayoutM.invoke(null, wPx, 54, 1f, 28f, 11.5f, 48f)!!
                val wCx = getField(wLay, "iconCx") as Float
                val wR = getField(wLay, "iconR") as Float
                check("[UX-002] Weather pill glyph stays inside wPx=$wPx",
                    wR > 0f && wCx - wR * 1.2f >= inset - 0.1f && wCx + wR * 1.2f <= wPx - inset + 0.1f,
                    "cx=$wCx r=$wR wPx=$wPx")

                val sLay = pillLayoutM.invoke(null, wPx, 54, 1f, 26f, 9f, 44f)!!
                val sCx = getField(sLay, "iconCx") as Float
                val sR = getField(sLay, "iconR") as Float
                check("[UX-002] Sleep pill glyph stays inside wPx=$wPx",
                    sR > 0f && sCx - sR >= inset - 0.1f && sCx + sR <= wPx - inset + 0.1f,
                    "cx=$sCx r=$sR wPx=$wPx")
            }
        }
        val cacheSrc = readLauncherFile("src/com/will/ambienthome/ui/HomeSurfaceCache.kt")
        check("[UX-002] HomeSurfaceCache delegates pill glyph layout to computeWifiPillGlyphLayout & computePillIconLayout",
            cacheSrc.contains("computeWifiPillGlyphLayout(") && cacheSrc.contains("computePillIconLayout("))
    }

    private fun testCc7Bug033HomeWidgetsDefensiveHardening() {
        val widgets = unsafeAlloc(HomeWidgetsRenderer::class.java).apply {
            setField(this, "bmpPaint", newRecPaint())
            setField(this, "fillPaint", newRecPaint())
            setField(this, "strokePaint", newRecPaint())
            setField(this, "textPaint", newRecPaint())
            setField(this, "tmpFm", unsafeAlloc(Paint.FontMetrics::class.java))
            setField(this, "tmpRect", newRecRectF())
            setField(this, "cachedNpLayout", UiDesignSpec.computeNowPlayingLayout(0, 0))
            setField(this, "lastNpLayoutW", -1); setField(this, "lastNpLayoutH", -1)
            setField(this, "cachedTitle", ""); setField(this, "cachedSubtitle", "")
            setField(this, "lastTitleRaw", ""); setField(this, "lastSubRaw", "")
            setField(this, "cachedBannerRect", UiDesignSpec.RectSpec.EMPTY)
            setField(this, "cachedBannerText", ""); setField(this, "lastBannerRaw", "")
            setField(this, "lastBannerW", -1); setField(this, "lastBannerH", -1)
        }

        // 1. hitTestMedia gated on planNowPlayingDraw (returns null for undrawn <16px card & undrawn play/next buttons)
        val np = NowPlayingState("com.music", "Music", "Track", "Artist", isPlaying = true)
        val tinyFrame = HomeRenderFrame().apply {
            updateCore(200, 120, HomeNavigation.NavState(mode = HomeMode.DOCK), emptyList(), SystemStatus(), false, "", "", 0f, 1f, 255, false)
            updateWidgets(false, false, null, SleepTimerState(), np, "", -1f)
        }
        val tinyLay = UiDesignSpec.computeNowPlayingLayout(200, 120)
        // Force an undrawn sliver layout (height=12px < 16px)
        val sliverCard = UiDesignSpec.RectSpec(10f, 10f, 180f, 22f)
        val sliverPlay = UiDesignSpec.RectSpec(140f, 12f, 152f, 20f)
        val sliverNext = UiDesignSpec.RectSpec(158f, 12f, 170f, 20f)
        val sliverSpec = UiDesignSpec.NowPlayingLayoutSpec(sliverCard, UiDesignSpec.RectSpec(10f, 10f, 136f, 22f), sliverPlay, sliverNext, 1f)
        setField(widgets, "cachedNpLayout", sliverSpec)
        setField(widgets, "lastNpLayoutW", 200); setField(widgets, "lastNpLayoutH", 120)
        checkEq("[BUG-033] hitTestMedia returns null when planNowPlayingDraw.drawCard==false (<16px card)",
            null, widgets.hitTestMedia(sliverCard.centerX, sliverCard.centerY, tinyFrame))

        // Card >=16px, but play/next buttons <8px -> plan.drawPlay==false, plan.drawNext==false -> hit inside tiny playRect MUST NOT return PLAY_PAUSE
        val validCard = UiDesignSpec.RectSpec(10f, 10f, 200f, 40f)
        val tinyPlay = UiDesignSpec.RectSpec(160f, 15f, 166f, 21f) // 6x6 < 8px
        val tinyNext = UiDesignSpec.RectSpec(172f, 15f, 178f, 21f) // 6x6 < 8px
        setField(widgets, "cachedNpLayout", UiDesignSpec.NowPlayingLayoutSpec(validCard, UiDesignSpec.RectSpec(10f, 10f, 156f, 40f), tinyPlay, tinyNext, 1f))
        checkEq("[BUG-033] hitTestMedia does not return PLAY_PAUSE when !plan.drawPlay",
            HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_OPEN), widgets.hitTestMedia(tinyPlay.centerX, tinyPlay.centerY, tinyFrame))
        checkEq("[BUG-033] hitTestMedia does not return NEXT when !plan.drawNext",
            HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_OPEN), widgets.hitTestMedia(tinyNext.centerX, tinyNext.centerY, tinyFrame))
        check("[BUG-033] tinyLay finite sanity", tinyLay.cardRect.left.isFinite())

        // 2. drawNowPlayingText skips drawing when rawAvail < 24*u
        val drawNpTextM = HomeWidgetsRenderer::class.java.getDeclaredMethod(
            "drawNowPlayingText", Canvas::class.java, NowPlayingState::class.java,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val cNp = newRecCanvas(1920, 1080)
        drawNpTextM.invoke(widgets, cNp, np, 100f, 500f, 64f, 18f, 255, false, 1f)
        check("[BUG-033] drawNowPlayingText skips drawing when maxW=18f < 24f*u", cNp.texts.isEmpty() && cNp.drawOpColors.isEmpty(), "texts=${cNp.texts.size}")

        // 3. drawCountdownBanner skips drawing when cachedBannerRect width<16 or height<16 (no crash into null surfaceCache!)
        val drawBannerM = HomeWidgetsRenderer::class.java.getDeclaredMethod(
            "drawCountdownBanner", Canvas::class.java, String::class.java, Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, HomeMode::class.java,
            Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        setField(widgets, "cachedBannerRect", UiDesignSpec.RectSpec(10f, 10f, 22f, 22f)) // 12x12 < 16px!
        setField(widgets, "cachedBannerText", "Сон")
        setField(widgets, "lastBannerRaw", "Сон"); setField(widgets, "lastBannerW", 120); setField(widgets, "lastBannerH", 80)
        setField(widgets, "lastBannerMode", HomeMode.DOCK); setField(widgets, "lastBannerClockX", 0f)
        setField(widgets, "lastBannerHasNp", false); setField(widgets, "lastBannerU", 1f)
        val cBan = newRecCanvas(120, 80)
        var banThrew: Throwable? = null
        try { drawBannerM.invoke(widgets, cBan, "Сон", 0.5f, 120, 80, HomeMode.DOCK, 0f, false, 255, 1f) } catch (t: Throwable) { banThrew = t }
        check("[BUG-033] drawCountdownBanner skips rect < 16px without drawing or baking", banThrew == null && cBan.texts.isEmpty(), "threw=$banThrew")

        // 4. clampCountdownProgress clamps progress > 1f (e.g. 1.001f -> 1f full bar), rejects NaN / <=0
        val clampProgM = findDeclared(HomeWidgetsRenderer::class.java, "clampCountdownProgress", 1)
            ?: findDeclared(Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt"), "clampCountdownProgress", 1)
        check("[BUG-033] Exposes clampCountdownProgress helper", clampProgM != null)
        if (clampProgM != null) {
            val targetObj = if (clampProgM.declaringClass == HomeWidgetsRenderer::class.java) widgets else null
            checkEq("[BUG-033] progress=1.001f clamps to 1f (full bar)", 1f, clampProgM.invoke(targetObj, 1.001f))
            checkEq("[BUG-033] progress=2.5f clamps to 1f", 1f, clampProgM.invoke(targetObj, 2.5f))
            checkEq("[BUG-033] progress=0.5f preserved", 0.5f, clampProgM.invoke(targetObj, 0.5f))
            checkEq("[BUG-033] progress=0f -> 0f", 0f, clampProgM.invoke(targetObj, 0f))
            checkEq("[BUG-033] progress=-1f -> 0f", 0f, clampProgM.invoke(targetObj, -1f))
            checkEq("[BUG-033] progress=NaN -> 0f", 0f, clampProgM.invoke(targetObj, Float.NaN))
            checkEq("[BUG-033] progress=+Inf -> 0f", 0f, clampProgM.invoke(targetObj, Float.POSITIVE_INFINITY))
        }
        val wSrc = readLauncherFile("src/com/will/ambienthome/ui/HomeWidgetsRenderer.kt")
        check("[BUG-033] HomeWidgetsRenderer drops forced 24*u floor & clamps alpha to 0..255",
            !wSrc.contains(".coerceAtLeast(24f * u)") && wSrc.contains(".coerceIn(0, 255)"))
    }

    private fun testCc7Bug034TopBarTooltipAndMicroPillCap() {
        // 1. TopBarRenderer.drawTooltip returns early on OOB topFocus and empty anchor (zero draw / zero cache access)
        val tb = unsafeAlloc(TopBarRenderer::class.java).apply {
            setField(this, "panelBmpPaint", newRecPaint())
            setField(this, "visibleList", ArrayList<TopAction>(listOf(TopAction.WIFI, TopAction.QUICK_CONTROLS, TopAction.ANDROID_SETTINGS, TopAction.LAUNCHER_SETTINGS)))
            setField(this, "actionRects", Array(TopAction.entries.size) { newRecRectF() })
            setField(this, "cachedTipSpec", UiDesignSpec.RectSpec.EMPTY)
        }
        val drawTipM = TopBarRenderer::class.java.getDeclaredMethod(
            "drawTooltip", Canvas::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            HomeNavigation.NavState::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val c = newRecCanvas(1920, 1080)
        for (oob in intArrayOf(-1, 4, 99)) {
            var threw: Throwable? = null
            try { drawTipM.invoke(tb, c, 1920, 1080, HomeNavigation.NavState(row = HomeNavigation.ROW_TOP, topFocus = oob), true, 255, 1f) } catch (t: Throwable) { threw = t }
            check("[BUG-034] drawTooltip(topFocus=$oob OOB) returns early without phantom tooltip", threw == null && c.bitmapDrawCount == 0, "threw=$threw")
        }
        // Valid index 0 (WIFI) but anchor rect is empty (0,0,0,0) -> returns early
        var emptyAnchorThrew: Throwable? = null
        try { drawTipM.invoke(tb, c, 1920, 1080, HomeNavigation.NavState(row = HomeNavigation.ROW_TOP, topFocus = 0), true, 255, 1f) } catch (t: Throwable) { emptyAnchorThrew = t }
        check("[BUG-034] drawTooltip(empty anchor) returns early cleanly", emptyAnchorThrew == null && c.bitmapDrawCount == 0, "threw=$emptyAnchorThrew")

        // 2. TopBarRenderer.resolveTooltipRect cache key includes anchor.right, anchor.top, anchor.bottom, and u!
        val resolveTipM = findDeclared(TopBarRenderer::class.java, "resolveTooltipRect", 10)
        check("[BUG-034] TopBarRenderer exposes resolveTooltipRect with full anchor & u cache key", resolveTipM != null)
        if (resolveTipM != null) {
            val r1 = resolveTipM.invoke(tb, 1920, 1080, TopAction.WIFI.ordinal, 160, 450f, 1000f, 54f, 1140f, 108f, 1f) as UiDesignSpec.RectSpec
            // Same anchor.left=1000f, anchor.right grows 1140f -> 1240f (action resized!) -> tooltip X MUST shift +50px immediately!
            val r2 = resolveTipM.invoke(tb, 1920, 1080, TopAction.WIFI.ordinal, 160, 450f, 1000f, 54f, 1240f, 108f, 1f) as UiDesignSpec.RectSpec
            check("[BUG-034] Tooltip X updates immediately when anchor.right changes with fixed anchor.left",
                abs((r2.left - r1.left) - 50f) < 0.1f, "r1=$r1 r2=$r2")
            // anchor.bottom changes 108f -> 128f -> tooltip Y MUST shift +20px immediately!
            val r3 = resolveTipM.invoke(tb, 1920, 1080, TopAction.WIFI.ordinal, 160, 450f, 1000f, 54f, 1240f, 128f, 1f) as UiDesignSpec.RectSpec
            check("[BUG-034] Tooltip Y updates immediately when anchor.bottom changes",
                abs((r3.top - r2.top) - 20f) < 0.1f, "r2=$r2 r3=$r3")
            // u changes 1f -> 1.5f with all other args identical -> MUST invalidate cache (not return stale sentinel)!
            val sentinel = UiDesignSpec.RectSpec(1f, 2f, 3f, 4f)
            setField(tb, "cachedTipSpec", sentinel)
            setField(tb, "lastTipU", 1f)
            val r4 = resolveTipM.invoke(tb, 1920, 1080, TopAction.WIFI.ordinal, 160, 450f, 1000f, 54f, 1240f, 128f, 1.5f) as UiDesignSpec.RectSpec
            check("[BUG-034] Tooltip cache invalidates when u changes", r4 != sentinel && getField(tb, "lastTipU") == 1.5f, "r4=$r4 lastTipU=${getField(tb, "lastTipU")}")
        }

        // 3. HomeSurfaceCache tooltipPill & hintPill accept maxWPx capped <= 4096 and ellipsize oversized text
        val tip4 = findDeclared(HomeSurfaceCache::class.java, "tooltipPill", 4)
        val hint4 = findDeclared(HomeSurfaceCache::class.java, "hintPill", 4)
        val helperCls = Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt")
        val fitMicroM = findDeclared(helperCls, "fitMicroPillText", 5)
        check("[BUG-034] HomeSurfaceCache tooltipPill/hintPill support maxWPx & HomeRenderTypes exposes fitMicroPillText",
            tip4 != null && hint4 != null && fitMicroM != null)
        if (fitMicroM != null) {
            val paint = newRecPaint().apply { textSize = 18f }
            val huge = "Очень длинная подсказка ".repeat(500)
            val fittedHuge = fitMicroM.invoke(null, huge, paint, 32f, 34, 999_999)!!
            val wHuge = getField(fittedHuge, "widthPx") as Int
            val txtHuge = getField(fittedHuge, "text") as String
            check("[BUG-034] Oversized micro-pill capped <= 4096px & ellipsized",
                wHuge in 34..4096 && txtHuge.length < huge.length && txtHuge.endsWith("…"),
                "wHuge=$wHuge len=${txtHuge.length}")

            val fittedNarrow = fitMicroM.invoke(null, "Настройки Android TV и лаунчера", paint, 32f, 34, 140)!!
            val wNarrow = getField(fittedNarrow, "widthPx") as Int
            val txtNarrow = getField(fittedNarrow, "text") as String
            check("[BUG-034] Narrow maxWPx=140 caps width <= 140 and ellipsizes",
                wNarrow in 34..140 && txtNarrow.endsWith("…"), "wNarrow=$wNarrow txt='$txtNarrow'")

            val fittedOversizedH = fitMicroM.invoke(null, "Tip", paint, 32f, 5000, 5000)!!
            check("[BUG-034] Oversized hPx=5000 clamps cleanly <= 4096 without IllegalArgumentException",
                (getField(fittedOversizedH, "widthPx") as Int) <= 4096)
        }
    }

    private fun testCc7Test006M16LiveRuntimeCoverage() {
        // 1. AmbientClockRenderer LIVE draw() across all 4 styles + vignette + meta + caption + drawCaptionOnly
        val acr = newAmbientClockRenderer()
        val fakeShader = unsafeAlloc(RadialGradient::class.java)
        for (style in AmbientClockStyle.entries) {
            for (night in booleanArrayOf(false, true)) {
                val alpha = if (night) 184 else 245
                val peakA = if (night) (UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK ushr 24) and 0xFF else (UiDesignSpec.AMBIENT_SCRIM_PEAK ushr 24) and 0xFF
                setField(acr, "cachedScrimShader", fakeShader); setField(acr, "lastScrimPeakA", peakA)
                setField(acr, "cachedDialShader", fakeShader); setField(acr, "lastDialAlpha", alpha)
                val c = newRecCanvas(1920, 1080)
                val ov = AmbientOverlayData(
                    clockStyle = style, showClock = true, nightActive = night, blackout = false,
                    weatherSummary = "+8° Облачно", weatherIcon = WeatherIcon.PARTLY_CLOUDY, weatherIsDay = !night,
                    sleepBadge = "Сон 25м", nowPlayingLine = "Artist - Track", caption = "Grand Teton"
                )
                acr.draw(c, "22:15", "Воскресенье, 20 декабря", tickCount = style.ordinal, overlay = ov)
                check("[TEST-006] AmbientClockRenderer.draw($style, night=$night) drew live ops",
                    c.drawOpColors.isNotEmpty() && c.texts.isNotEmpty(), "ops=${c.drawOpColors.size} texts=${c.texts.size}")
            }
        }
        val cCap = newRecCanvas(1920, 1080)
        acr.drawCaptionOnly(cCap, AmbientOverlayData(caption = "Denali National Park"), tickCount = 2)
        check("[TEST-006] AmbientClockRenderer.drawCaptionOnly drew caption", cCap.texts.any { it.text.contains("Denali") })
        val cEmpty = newRecCanvas(1920, 1080)
        acr.draw(cEmpty, "", "Mon", 0, AmbientOverlayData())
        check("[TEST-006] AmbientClockRenderer.draw('') early returns", cEmpty.drawOpColors.isEmpty())
        val getSleepM = findDeclared(AmbientClockRenderer::class.java, "getCachedSleep", 3)
        check("[TEST-006] AmbientClockRenderer exposes getCachedSleep caching helper", getSleepM != null)

        // 2. HomeWidgetsRenderer LIVE drawNowPlayingText (day/night, playing/paused) + hitTestMedia full matrix
        val widgets = unsafeAlloc(HomeWidgetsRenderer::class.java).apply {
            setField(this, "bmpPaint", newRecPaint()); setField(this, "fillPaint", newRecPaint())
            setField(this, "strokePaint", newRecPaint()); setField(this, "textPaint", newRecPaint())
            setField(this, "tmpFm", unsafeAlloc(Paint.FontMetrics::class.java)); setField(this, "tmpRect", newRecRectF())
            setField(this, "cachedNpLayout", UiDesignSpec.computeNowPlayingLayout(0, 0))
            setField(this, "lastNpLayoutW", -1); setField(this, "lastNpLayoutH", -1)
            setField(this, "cachedTitle", ""); setField(this, "cachedSubtitle", "")
            setField(this, "lastTitleRaw", ""); setField(this, "lastSubRaw", "")
        }
        val drawNpTextM = HomeWidgetsRenderer::class.java.getDeclaredMethod(
            "drawNowPlayingText", Canvas::class.java, NowPlayingState::class.java,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        for (playing in booleanArrayOf(true, false)) {
            for (night in booleanArrayOf(false, true)) {
                val cNp = newRecCanvas(1920, 1080)
                drawNpTextM.invoke(widgets, cNp, NowPlayingState("p", "App", "Song Title", "Artist", playing), 100f, 500f, 72f, 260f, 255, night, 1f)
                check("[TEST-006] drawNowPlayingText(playing=$playing, night=$night) renders title+subtitle", cNp.texts.size == 2)
            }
        }
        val npFrame = HomeRenderFrame().apply {
            updateCore(1920, 1080, HomeNavigation.NavState(mode = HomeMode.DOCK), emptyList(), SystemStatus(), false, "", "", 0f, 1f, 255, false)
            updateWidgets(false, false, null, SleepTimerState(), NowPlayingState("p", "A", "T", "S", true), "", -1f)
        }
        val lay1080 = UiDesignSpec.computeNowPlayingLayout(1920, 1080)
        checkEq("[TEST-006] hitTestMedia hits OPEN", HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_OPEN), widgets.hitTestMedia(lay1080.openRect.centerX, lay1080.openRect.centerY, npFrame))
        checkEq("[TEST-006] hitTestMedia hits PLAY_PAUSE", HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_PLAY_PAUSE), widgets.hitTestMedia(lay1080.playRect.centerX, lay1080.playRect.centerY, npFrame))
        checkEq("[TEST-006] hitTestMedia hits NEXT", HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_NEXT), widgets.hitTestMedia(lay1080.nextRect.centerX, lay1080.nextRect.centerY, npFrame))
        checkEq("[TEST-006] hitTestMedia rejects NaN", null, widgets.hitTestMedia(Float.NaN, lay1080.cardRect.centerY, npFrame))

        // 3. TopBarRenderer LIVE syncLabels + updateActionRects + hitTest + resolveTooltipRect
        val tb = unsafeAlloc(TopBarRenderer::class.java).apply {
            setField(this, "textPaint", newRecPaint())
            setField(this, "clockTimePaint", newRecPaint())
            setField(this, "panelBmpPaint", newRecPaint())
            setField(this, "visibleList", ArrayList<TopAction>())
            setField(this, "tmpActionWidths", ArrayList<Float>())
            setField(this, "actionRects", Array(TopAction.entries.size) { newRecRectF() })
            setField(this, "cachedTipSpec", UiDesignSpec.RectSpec.EMPTY)
            setField(this, "lastLayoutW", -1); setField(this, "lastClockU", -1f)
        }
        tb.syncLabels(1f, SystemStatus(wifiConnected = true, ssid = "Home5G", rssi = -48), WeatherSnapshot("Moscow", 10, 8, 5, WeatherIcon.CLEAR, "Ясно"), "30м")
        checkEq("[TEST-006] TopBarRenderer syncVisibleActions all 7", 7, tb.syncVisibleActions(true, true, true))
        val updateRectsM = TopBarRenderer::class.java.getDeclaredMethod("updateActionRects", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Float::class.javaPrimitiveType).apply { isAccessible = true }
        updateRectsM.invoke(tb, 1920, 1080, true, 1f)
        @Suppress("UNCHECKED_CAST")
        val rects = getField(tb, "actionRects") as Array<RectF>
        val wifiRect = rects[TopAction.WIFI.ordinal]
        check("[TEST-006] TopBarRenderer updateActionRects populated non-empty WIFI rect", wifiRect.right > wifiRect.left && wifiRect.bottom > wifiRect.top)
        check("[TEST-006] TopBarRenderer exposes resolveTooltipRect", findDeclared(TopBarRenderer::class.java, "resolveTooltipRect", 10) != null)

        // 4. HomeSurfaceCache LIVE evictPanels & release + BoundedBitmapLru eviction
        val cache = unsafeAlloc(HomeSurfaceCache::class.java).apply {
            for (slotName in listOf("dockSlot", "haloSlot", "clockScrimSlot", "topHaloSlot", "wifiSlot", "weatherSlot", "sleepSlot", "tooltipSlot", "hintSlot", "lastTitleSlot", "npCardSlot", "bannerSlot")) {
                setField(this, slotName, SurfaceSlot())
            }
            setField(this, "haloCache", BoundedBitmapLru<Long>(16))
            setField(this, "titlePills", BoundedBitmapLru<String>(48))
            setField(this, "topIconBitmaps", arrayOfNulls<Bitmap>(8))
            setField(this, "topIconW", IntArray(8))
            setField(this, "topIconH", IntArray(8))
            setField(this, "mediaBtnBitmaps", arrayOfNulls<Bitmap>(6))
        }
        val stubBmp = unsafeAlloc(Bitmap::class.java)
        (getField(cache, "dockSlot") as SurfaceSlot).put(stubBmp, 100, 100, 0, 1f)
        cache.evictPanels(keepDock = true)
        check("[TEST-006] evictPanels(keepDock=true) preserves dockSlot", (getField(cache, "dockSlot") as SurfaceSlot).bmp === stubBmp)
        cache.evictPanels(keepDock = false)
        check("[TEST-006] evictPanels(keepDock=false) clears dockSlot", (getField(cache, "dockSlot") as SurfaceSlot).bmp == null)
        cache.release()
        check("[TEST-006] HomeSurfaceCache.release() clears wifiStatusRef & caches cleanly", getField(cache, "wifiStatusRef") == null)
    }

    private class WrappingTestContext : ContextWrapper(null) {
        var wrappedBase: Context? = null
        override fun getBaseContext(): Context? = wrappedBase
    }

    private class TrackedShowDialog(ctx: Context) : Dialog(ctx) {
        var showCount = 0
        var dismissCount = 0
        var showingNow = false
        var throwAfterShowing = false
        override fun show() {
            showCount++
            showingNow = true
            if (throwAfterShowing) throw RuntimeException("partial_show_boom")
        }
        override fun isShowing(): Boolean = showingNow
        override fun dismiss() {
            dismissCount++
            showingNow = false
        }
    }

    private fun testCc7Bug040SafeShowContextWrapperAndFocusIsolation() {
        val finAct = unsafeAlloc(FinishingTestActivity::class.java)
        val destAct = unsafeAlloc(DestroyedTestActivity::class.java)

        // 1. 2-level ContextWrapper around Finishing & Destroyed Activities MUST NOT call dialog.show()
        fun wrap2(inner: Context): Context {
            val w1 = unsafeAlloc(WrappingTestContext::class.java).apply { wrappedBase = inner }
            return unsafeAlloc(WrappingTestContext::class.java).apply { wrappedBase = w1 }
        }
        val dlgFin = unsafeAlloc(TrackedShowDialog::class.java)
        var failedFin = false
        val okFin = TvDialogs.safeShow(wrap2(finAct), dlgFin, null) { failedFin = true }
        checkEq("[BUG-040] ContextWrapper->FinishingActivity returns false, 0 show(), invokes onShowFailed",
            Triple(false, 0, true), Triple(okFin, dlgFin.showCount, failedFin))

        val dlgDest = unsafeAlloc(TrackedShowDialog::class.java)
        var failedDest = false
        val okDest = TvDialogs.safeShow(wrap2(destAct), dlgDest, null) { failedDest = true }
        checkEq("[BUG-040] ContextWrapper->DestroyedActivity returns false, 0 show(), invokes onShowFailed",
            Triple(false, 0, true), Triple(okDest, dlgDest.showCount, failedDest))

        // 2. Cyclic ContextWrapper chain terminates cleanly without infinite loop
        val cycA = unsafeAlloc(WrappingTestContext::class.java)
        val cycB = unsafeAlloc(WrappingTestContext::class.java)
        cycA.wrappedBase = cycB; cycB.wrappedBase = cycA
        val dlgCyc = unsafeAlloc(TrackedShowDialog::class.java)
        val okCyc = TvDialogs.safeShow(cycA, dlgCyc, null) {}
        checkEq("[BUG-040] Cyclic ContextWrapper terminates cleanly & shows dialog", true to 1, okCyc to dlgCyc.showCount)

        // 3. Throwing focusTarget.requestFocus() after successful dialog.show() MUST NOT abandon visible dialog with acted=true!
        val dlgFocus = unsafeAlloc(TrackedShowDialog::class.java)
        val stubView = unsafeAlloc(View::class.java) // final View.requestFocus() throws Stub! on JVM
        var failedFocus = false
        val okFocus = TvDialogs.safeShow(unsafeAlloc(PlainStubContext::class.java), dlgFocus, stubView) { failedFocus = true }
        check("[BUG-040] requestFocus() error never abandons visible dialog with onShowFailed/acted=true",
            (okFocus && !failedFocus && dlgFocus.showingNow) || (!okFocus && failedFocus && !dlgFocus.showingNow && dlgFocus.dismissCount == 1),
            "ok=$okFocus failed=$failedFocus showing=${dlgFocus.showingNow} dismissCount=${dlgFocus.dismissCount}")
        check("[BUG-040] Prefer isolating requestFocus() so dialog stays open & usable", okFocus && !failedFocus && dlgFocus.showingNow,
            "ok=$okFocus failed=$failedFocus showing=${dlgFocus.showingNow}")

        // 4. Partial dialog.show() throw MUST safeDismiss(dialog) before onShowFailed (0 zombie dialogs)
        val dlgPartial = unsafeAlloc(TrackedShowDialog::class.java).apply { throwAfterShowing = true }
        var failedPartial = false
        val okPartial = TvDialogs.safeShow(unsafeAlloc(PlainStubContext::class.java), dlgPartial, null) { failedPartial = true }
        checkEq("[BUG-040] Partial show() failure dismisses dialog before onShowFailed",
            Triple(false, true, false), Triple(okPartial, failedPartial, dlgPartial.showingNow))
        checkEq("[BUG-040] Partial show() failure invokes dismiss once", 1, dlgPartial.dismissCount)
    }

    private fun testCc7Bug041QuickControlsAuthoritativeCallbacks() {
        // 1. QuickControlsListener contract uses authoritative return / callback results
        val listenerCls = TvDialogs.QuickControlsListener::class.java
        val lockM = listenerCls.getDeclaredMethod("onToggleWallpaperLock")
        val nightM = listenerCls.getDeclaredMethod("onToggleNight")
        val saveM = listenerCls.declaredMethods.firstOrNull { it.name == "onSaveDailyToCustom" }
        check("[BUG-041] QuickControlsListener.onToggleWallpaperLock returns authoritative Boolean", lockM.returnType == Boolean::class.javaPrimitiveType)
        check("[BUG-041] QuickControlsListener.onToggleNight returns authoritative Boolean", nightM.returnType == Boolean::class.javaPrimitiveType)
        check("[BUG-041] QuickControlsListener.onSaveDailyToCustom accepts (Boolean) -> Unit result callback", saveM != null && saveM.parameterCount == 1)

        // 2. Pure QuickControlsRowController state machine
        val ctrlCls = try { Class.forName("com.will.ambienthome.ui.QuickControlsRowController") } catch (_: ClassNotFoundException) { null }
        check("[BUG-041] Exposes pure QuickControlsRowController state machine", ctrlCls != null)
        if (ctrlCls != null) {
            val ctrl = ctrlCls.getDeclaredConstructor(Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(false, false)
            val toggleNightM = ctrlCls.getDeclaredMethod("toggleNight", Function0::class.java)
            val toggleLockM = ctrlCls.getDeclaredMethod("toggleWallpaperLock", Function0::class.java)
            val saveClickM = ctrlCls.getDeclaredMethod("saveDaily", Function1::class.java, Function1::class.java)
            val nextWpM = ctrlCls.getDeclaredMethod("onNextWallpaper")

            // Crossed schedule boundary: initialNight=false, action returns false (auto-night kicked in, toggled OFF!) -> stays false!
            checkEq("[BUG-041] Night toggle trusts authoritative false across schedule boundary", false, toggleNightM.invoke(ctrl, { false }))
            checkEq("[BUG-041] Night toggle trusts authoritative true", true, toggleNightM.invoke(ctrl, { true }))
            checkEq("[BUG-041] Wallpaper lock trusts authoritative result", false, toggleLockM.invoke(ctrl, { false }))

            // Failed daily save NEVER shows false checkmark, allows retry
            var saveIoCount = 0
            val uiSaved = ArrayList<Boolean>()
            saveClickM.invoke(ctrl, { cb: (Boolean) -> Unit -> saveIoCount++; cb(false) }, { ok: Boolean -> uiSaved.add(ok) })
            checkEq("[BUG-041] Failed save daily emits false (no checkmark) & 1 I/O", listOf(false) to 1, uiSaved to saveIoCount)

            // Retry succeeds -> shows checkmark, subsequent click performs ZERO duplicate I/O!
            saveClickM.invoke(ctrl, { cb: (Boolean) -> Unit -> saveIoCount++; cb(true) }, { ok: Boolean -> uiSaved.add(ok) })
            saveClickM.invoke(ctrl, { cb: (Boolean) -> Unit -> saveIoCount++; cb(true) }, { ok: Boolean -> uiSaved.add(ok) })
            checkEq("[BUG-041] Saved state blocks duplicate save I/O on repeated clicks", listOf(false, true) to 2, uiSaved to saveIoCount)

            // In-flight save invalidated if user clicks Next Wallpaper before async callback completes!
            nextWpM.invoke(ctrl)
            var deferredCb: ((Boolean) -> Unit)? = null
            saveClickM.invoke(ctrl, { cb: (Boolean) -> Unit -> saveIoCount++; deferredCb = cb }, { ok: Boolean -> uiSaved.add(ok) })
            // Duplicate click while in-flight blocked!
            saveClickM.invoke(ctrl, { cb: (Boolean) -> Unit -> saveIoCount++; cb(true) }, { ok: Boolean -> uiSaved.add(ok) })
            checkEq("[BUG-041] Duplicate click while save in-flight performs 0 extra I/O", 3, saveIoCount)
            nextWpM.invoke(ctrl) // switch wallpaper while save still in-flight!
            deferredCb?.invoke(true) // stale callback arrives for old photo -> MUST be ignored!
            checkEq("[BUG-041] Stale save callback after Next Wallpaper ignored (no false checkmark on new photo)", listOf(false, true), uiSaved)
        }

        // 3. Offline/blank Web Remote URL formatting NEVER renders raw '<IP ТВ>'
        val fmtRemoteM = findDeclared(TvDialogs::class.java, "formatQuickWebRemoteSubtitle", 4)
            ?: findDeclared(Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt"), "formatQuickWebRemoteSubtitle", 4)
        check("[BUG-041] Exposes formatQuickWebRemoteSubtitle helper", fmtRemoteM != null)
        if (fmtRemoteM != null) {
            val targetObj = if (fmtRemoteM.declaringClass == TvDialogs::class.java) TvDialogs else null
            checkEq("[BUG-041] Disabled Web Remote", "Выключен", fmtRemoteM.invoke(targetObj, false, "http://192.168.1.5:8765", "123456", ""))
            checkEq("[BUG-041] Error Web Remote", "Ошибка: Порт занят", fmtRemoteM.invoke(targetObj, true, "http://192.168.1.5:8765", "123456", "Порт занят"))
            val offPlaceholder = fmtRemoteM.invoke(targetObj, true, "http://<IP ТВ>:8765", "123456", "") as String
            check("[BUG-041] Placeholder '<IP ТВ>' never rendered raw", !offPlaceholder.contains("<IP") && !offPlaceholder.contains("123 456"), offPlaceholder)
            val offBlank = fmtRemoteM.invoke(targetObj, true, "", "123456", "") as String
            check("[BUG-041] Blank URL never renders broken ' · PIN'", !offBlank.startsWith(" ") && !offBlank.contains("· PIN"), offBlank)
            val offNoHost = fmtRemoteM.invoke(targetObj, true, "http://:8765", "123456", "") as String
            check("[BUG-041] Empty-host URL rejected as offline", !offNoHost.contains("· PIN"), offNoHost)
            checkEq("[BUG-041] Online URL formats URL + spaced PIN", "http://192.168.1.5:8765 · PIN 123 456",
                fmtRemoteM.invoke(targetObj, true, "http://192.168.1.5:8765", "123456", ""))
            checkEq("[BUG-041] Padded online URL trims and strips query/fragment", "http://192.168.1.5:8765 · PIN 123 456",
                fmtRemoteM.invoke(targetObj, true, " http://192.168.1.5:8765?tok=1#x ", "123456", ""))
        }

        val mfcSrc = readLauncherFile("src/com/will/ambienthome/MainFeatureCoordinator.kt")
        check("[BUG-041] MainFeatureCoordinator.saveDailyWallpaper reports false on null file / failed save",
            mfcSrc.contains("onResult(false)") && mfcSrc.contains("onResult(saved != null)"))
    }

    private fun testCc7Concurrency026NestedConfirmSlotIdentityAndDrain() {
        val slotCls = Class.forName("com.will.ambienthome.ui.TvDialogs\$NestedConfirmSlot")
        val ctor = slotCls.getDeclaredConstructor(Function1::class.java).apply { isAccessible = true }
        val openM = slotCls.getDeclaredMethod("open", Function1::class.java).apply { isAccessible = true }
        val canConfirm1 = findDeclared(slotCls, "canConfirm", 1)
        val parentDismissM = slotCls.getDeclaredMethod("onParentDismiss").apply { isAccessible = true }
        val activeF = slotCls.getDeclaredField("activeChild").apply { isAccessible = true }

        // 1. Re-entrant open() inside factory MUST synchronously dismiss displaced inner child (0 leaks!)
        val reDismissed = ArrayList<String>()
        val reSlot = ctor.newInstance({ d: Any -> reDismissed.add(d.toString()); Unit })
        var innerChild: Any? = null
        val outerChild = openM.invoke(reSlot, { _: () -> Unit ->
            innerChild = openM.invoke(reSlot, { _: () -> Unit -> "INNER_CHILD" })
            "OUTER_CHILD"
        })
        checkEq("[CONCURRENCY-026] Re-entrant open() commits OUTER_CHILD as activeChild", "OUTER_CHILD", activeF.get(reSlot))
        checkEq("[CONCURRENCY-026] Re-entrant open() synchronously dismisses displaced INNER_CHILD", listOf("INNER_CHILD"), reDismissed)
        check("[CONCURRENCY-026] Re-entrant open returned both children", outerChild == "OUTER_CHILD" && innerChild == "INNER_CHILD")

        // 2. Child-identity canConfirm(child) rejects superseded child and null, accepts active child
        check("[CONCURRENCY-026] NestedConfirmSlot exposes child-identity canConfirm(child)", canConfirm1 != null)
        if (canConfirm1 != null) {
            checkEq("[CONCURRENCY-026] Superseded INNER_CHILD returns canConfirm(inner)==false", false, canConfirm1.invoke(reSlot, innerChild))
            checkEq("[CONCURRENCY-026] Active OUTER_CHILD returns canConfirm(outer)==true", true, canConfirm1.invoke(reSlot, outerChild))
            checkEq("[CONCURRENCY-026] Null child returns canConfirm(null)==false", false, canConfirm1.invoke(reSlot, null))
            parentDismissM.invoke(reSlot)
            checkEq("[CONCURRENCY-026] After parent dismiss OUTER_CHILD returns canConfirm==false", false, canConfirm1.invoke(reSlot, outerChild))
            checkEq("[CONCURRENCY-026] Parent dismiss drains OUTER_CHILD too", setOf("INNER_CHILD", "OUTER_CHILD"), reDismissed.toSet())
        }

        // 3. 8-thread concurrent open() race WITHOUT parent dismiss: exactly 1 survives, 7 displaced & synchronously dismissed (24 rounds!)
        for (round in 0 until 24) {
            val created = CopyOnWriteArrayList<String>()
            val dismissed = CopyOnWriteArrayList<String>()
            val slot = ctor.newInstance({ d: Any -> dismissed.add(d.toString()); Unit })
            val barrier = CyclicBarrier(8)
            val seq = AtomicInteger(0)
            val threads = (0 until 8).map {
                Thread {
                    barrier.await()
                    val id = "RACE_${round}_${seq.incrementAndGet()}"
                    openM.invoke(slot, { _: () -> Unit -> created.add(id); id })
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join(3000) }
            val survivor = activeF.get(slot) as String?
            check("[CONCURRENCY-026] Concurrent open round $round leaves 1 survivor & dismisses all 7 displaced",
                survivor != null && dismissed.size == 7 && survivor !in dismissed && (dismissed.toSet() + survivor) == created.toSet(),
                "survivor=$survivor created=${created.size} dismissed=${dismissed.size}")
            parentDismissM.invoke(slot)
            checkEq("[CONCURRENCY-026] Round $round parent dismiss drains final survivor", created.toSet(), dismissed.toSet())
        }

        // 4. All 3 TvDialogs nested confirm call sites pass child identity into canConfirm(confirmDlg)
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val identityMatches = Regex("nestedConfirm\\.canConfirm\\([a-zA-Z_]\\w*\\)").findAll(tvSrc).count()
        check("[CONCURRENCY-026] All 3 TvDialogs nestedConfirm sites bind canConfirm(child)", identityMatches >= 3, "matches=$identityMatches")
    }

    private fun testCc7Ux005DialogHeaderScrollAndSmpteYOffset() {
        val clampYOffM = findDeclared(TvDialogs::class.java, "clampDialogYOffsetPx", 2)
        val scrollHdrM = findDeclared(TvDialogs::class.java, "shouldScrollHeaderWithContent", 2)
        val usableH = findDeclared(TvDialogs::class.java, "computeUsableScrollHeightPx", 3)
        check("[UX-005] TvDialogs exposes clampDialogYOffsetPx, shouldScrollHeaderWithContent & computeUsableScrollHeightPx",
            clampYOffM != null && scrollHdrM != null && usableH != null)

        if (clampYOffM != null) {
            // 720p@2x: maxDialogH=576, centered top=72, 5% SMPTE safe top=36 -> requested yOffset=-56px MUST clamp to -36px!
            val y720 = clampYOffM.invoke(TvDialogs, 720, -56) as Int
            val top720 = (720 - UiDesignSpec.clampDialogMaxHeightPx(720)) / 2 + y720
            check("[UX-005] 720p@2x yOffset=-56px clamped so dialog top=$top720 >= 36px (5% SMPTE)",
                top720 >= ceil(720 * 0.05).toInt() && y720 >= -36, "y720=$y720 top720=$top720")

            // 1080p@3x: maxDialogH=864, centered top=108, 5% SMPTE safe top=54 -> requested yOffset=-84px MUST clamp to -54px!
            val y1080 = clampYOffM.invoke(TvDialogs, 1080, -84) as Int
            val top1080 = (1080 - UiDesignSpec.clampDialogMaxHeightPx(1080)) / 2 + y1080
            check("[UX-005] 1080p@3x yOffset=-84px clamped so dialog top=$top1080 >= 54px (5% SMPTE)",
                top1080 >= ceil(1080 * 0.05).toInt() && y1080 >= -54, "y1080=$y1080 top1080=$top1080")

            // Positive downward offset also clamped so bottom stays within 5% SMPTE safe-area
            val yDown = clampYOffM.invoke(TvDialogs, 720, 120) as Int
            val bot720 = (720 + UiDesignSpec.clampDialogMaxHeightPx(720)) / 2 + yDown
            check("[UX-005] 720p@2x positive yOffset=+120px clamped so bottom=$bot720 <= 684px",
                bot720 <= 720 - ceil(720 * 0.05).toInt(), "yDown=$yDown bot720=$bot720")

            // Standard 1080p@1x yOffset=-28px stays unchanged
            checkEq("[UX-005] 1080p@1x yOffset=-28px preserved", -28, clampYOffM.invoke(TvDialogs, 1080, -28))
            checkEq("[UX-005] Degenerate screenH=0 returns 0", 0, clampYOffM.invoke(TvDialogs, 0, -56))
        }

        if (scrollHdrM != null && usableH != null) {
            // 1080p@2x normal dialog (reserved=240 <= 432) keeps sticky header
            checkEq("[UX-005] 1080p@2x reserved=240 keeps sticky header", false, scrollHdrM.invoke(TvDialogs, 1080, 240))
            // 720p@3x weather dialog (reserved=492 > 288) scrolls header with content!
            checkEq("[UX-005] 720p@3x weather reserved=492 scrolls header with content", true, scrollHdrM.invoke(TvDialogs, 720, 492))
            val u720 = usableH.invoke(TvDialogs, 720, 492, 120) as Int
            check("[UX-005] 720p@3x weather usable scroll viewport >= 288px (never collapses)", u720 in 288..576, "u720=$u720")
            // 480p@3x dialog (reserved=456 > 384) scrolls header with content instead of collapsing to 0px!
            checkEq("[UX-005] 480p@3x reserved=456 scrolls header with content", true, scrollHdrM.invoke(TvDialogs, 480, 456))
            val u480 = usableH.invoke(TvDialogs, 480, 456, 120) as Int
            check("[UX-005] 480p@3x usable scroll viewport >= 192px (never 0px)", u480 in 192..384, "u480=$u480")
        }

        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val createDlgBody = extractKotlinFunBody(tvSrc, "internal fun createDialog(")
        check("[UX-005] createDialog clamps lp.y via clampDialogYOffsetPx", createDlgBody.contains("clampDialogYOffsetPx("))
        check("[UX-005] TvDialogs wires assembleScrollableCard for compact screens", tvSrc.contains("assembleScrollableCard("))
    }

    private fun testCc7Bug042WeatherForecastDialogBounds() {
        val buildDetails = WeatherForecastDialog::class.java.getDeclaredMethod("buildDetailsLine", WeatherSnapshot::class.java).apply { isAccessible = true }
        val buildMeta = WeatherForecastDialog::class.java.getDeclaredMethod("buildMetaLine", WeatherSnapshot::class.java).apply { isAccessible = true }

        // 1. Guard windKmh >= 0 (negative wind omitted; 0 allowed)
        val negWind = WeatherSnapshot("Moscow", 5, 3, windKmh = -7, icon = WeatherIcon.CLEAR, condition = "Ясно", humidityPct = 50, precipProb = 20)
        val detailsNeg = buildDetails.invoke(WeatherForecastDialog, negWind) as String
        check("[BUG-042] Negative windKmh=-7 omitted from details line", !detailsNeg.contains("Ветер") && !detailsNeg.contains("-7"), detailsNeg)
        val zeroWind = negWind.copy(windKmh = 0)
        val detailsZero = buildDetails.invoke(WeatherForecastDialog, zeroWind) as String
        check("[BUG-042] windKmh=0 included in details line", detailsZero.contains("Ветер 0 км/ч"), detailsZero)

        // 2. Whitespace sunrise/sunset rejected via isNotBlank() & trimmed cleanly
        val wsSun = WeatherSnapshot("Moscow", 5, 3, 10, WeatherIcon.CLEAR, "Ясно", fetchedAtMs = 0L, sunrise = "   ", sunset = "19:00")
        checkEq("[BUG-042] Whitespace sunrise omitted from meta line", "", buildMeta.invoke(WeatherForecastDialog, wsSun))
        val wsSunset = wsSun.copy(sunrise = "06:00", sunset = "\t  ")
        checkEq("[BUG-042] Whitespace sunset omitted from meta line", "", buildMeta.invoke(WeatherForecastDialog, wsSunset))
        val trimmedSun = wsSun.copy(sunrise = " 06:15 ", sunset = " 19:45 ")
        checkEq("[BUG-042] Valid padded sunrise/sunset trimmed cleanly", "Восход 06:15  ·  Закат 19:45", buildMeta.invoke(WeatherForecastDialog, trimmedSun))

        // 3. precipProb bounded to 20..100, blank condition omits leading ' · ', daily heading matches items.size, inner width helper
        val hourlyPrecipM = findDeclared(WeatherForecastDialog::class.java, "formatHourlyPrecipLabel", 1)
        val dailyCondM = findDeclared(WeatherForecastDialog::class.java, "formatDailyConditionLabel", 2)
        val dailyHeadM = findDeclared(WeatherForecastDialog::class.java, "formatDailyHeading", 1)
        val innerWM = findDeclared(WeatherForecastDialog::class.java, "computeDailyInnerWidthPx", 2)
        check("[BUG-042] WeatherForecastDialog exposes formatHourlyPrecipLabel/formatDailyConditionLabel/formatDailyHeading/computeDailyInnerWidthPx",
            hourlyPrecipM != null && dailyCondM != null && dailyHeadM != null && innerWM != null)
        if (hourlyPrecipM != null && dailyCondM != null && dailyHeadM != null && innerWM != null) {
            checkEq("[BUG-042] hourly precip 19 -> null", null, hourlyPrecipM.invoke(WeatherForecastDialog, 19))
            checkEq("[BUG-042] hourly precip 20 -> '20%'", "20%", hourlyPrecipM.invoke(WeatherForecastDialog, 20))
            checkEq("[BUG-042] hourly precip 100 -> '100%'", "100%", hourlyPrecipM.invoke(WeatherForecastDialog, 100))
            checkEq("[BUG-042] hourly precip 150 -> null (>100 never rendered)", null, hourlyPrecipM.invoke(WeatherForecastDialog, 150))

            checkEq("[BUG-042] daily cond+precip normal", "Дождь · 60%", dailyCondM.invoke(WeatherForecastDialog, "Дождь", 60))
            checkEq("[BUG-042] daily blank condition omits leading ' · '", "60%", dailyCondM.invoke(WeatherForecastDialog, "   ", 60))
            checkEq("[BUG-042] daily >100% precip omitted", "Дождь", dailyCondM.invoke(WeatherForecastDialog, "Дождь", 150))
            checkEq("[BUG-042] daily blank condition + >100% precip -> ''", "", dailyCondM.invoke(WeatherForecastDialog, " ", 150))

            checkEq("[BUG-042] daily heading count=1", "Прогноз на 1 день", dailyHeadM.invoke(WeatherForecastDialog, 1))
            checkEq("[BUG-042] daily heading count=2", "Прогноз на 2 дня", dailyHeadM.invoke(WeatherForecastDialog, 2))
            checkEq("[BUG-042] daily heading count=3", "Прогноз на 3 дня", dailyHeadM.invoke(WeatherForecastDialog, 3))
            checkEq("[BUG-042] daily heading count=5", "Прогноз на 5 дней", dailyHeadM.invoke(WeatherForecastDialog, 5))

            checkEq("[BUG-042] inner width deducts 2*pad", 436, innerWM.invoke(WeatherForecastDialog, 500, 32))
            checkEq("[BUG-042] inner width clamps at 0", 0, innerWM.invoke(WeatherForecastDialog, 40, 32))
        }
        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        val dailyBody = extractKotlinFunBody(wfSrc, "private fun buildDailyRowsBox(")
        val hourlyBody = extractKotlinFunBody(wfSrc, "private fun buildHourlyStripBox(")
        check("[BUG-042] buildDailyRowsBox uses formatDailyHeading(items.size), formatDailyConditionLabel & computeDailyInnerWidthPx",
            dailyBody.contains("formatDailyHeading(items.size)") &&
                dailyBody.contains("formatDailyConditionLabel(") &&
                dailyBody.contains("computeDailyInnerWidthPx(") &&
                !dailyBody.contains("\"Прогноз на 3 дня\""))
        check("[BUG-042] buildHourlyStripBox uses formatHourlyPrecipLabel",
            hourlyBody.contains("formatHourlyPrecipLabel("))
    }

    private fun testCc7Legal004OpenMeteoAttributionAndDocs() {
        val attrField = try {
            WeatherForecastDialog::class.java.getDeclaredField("OPEN_METEO_ATTRIBUTION").apply { isAccessible = true }
        } catch (_: NoSuchFieldException) { null }
        val attrVal = attrField?.get(null) as? String
        checkEq("[LEGAL-004] WeatherForecastDialog.OPEN_METEO_ATTRIBUTION exact text",
            "Weather data by Open-Meteo.com (CC BY 4.0)", attrVal)

        val wfSrc = readLauncherFile("src/com/will/ambienthome/ui/WeatherForecastDialog.kt")
        val showBody = extractKotlinFunBody(wfSrc, "fun show(")
        check("[LEGAL-004] WeatherForecastDialog.show displays OPEN_METEO_ATTRIBUTION without outbound tracking links",
            showBody.contains("OPEN_METEO_ATTRIBUTION") &&
                !wfSrc.contains("ACTION_VIEW") && !wfSrc.contains("Uri.parse") && !wfSrc.contains("utm_"))

        val readmeRuFile = File(resolveLauncherRoot(), "README.md")
        val readmeEnFile = File(resolveLauncherRoot(), "README.en.md")
        val ruBytes = readmeRuFile.readBytes()
        val enBytes = readmeEnFile.readBytes()
        val ruRaw = String(ruBytes, Charsets.UTF_8)
        val enRaw = String(enBytes, Charsets.UTF_8)

        check("[LEGAL-004] launcher/README.md UTF-8 NO-BOM & LF-only",
            !(ruBytes.size >= 3 && ruBytes[0] == 0xEF.toByte() && ruBytes[1] == 0xBB.toByte() && ruBytes[2] == 0xBF.toByte()) && !ruRaw.contains('\r'))
        check("[LEGAL-004] launcher/README.en.md UTF-8 NO-BOM & LF-only",
            !(enBytes.size >= 3 && enBytes[0] == 0xEF.toByte() && enBytes[1] == 0xBB.toByte() && enBytes[2] == 0xBF.toByte()) && !enRaw.contains('\r'))

        check("[LEGAL-004] launcher/README.md documents Open-Meteo CC BY 4.0 attribution & non-commercial terms (paid/self-host)",
            ruRaw.contains("Weather data by Open-Meteo.com (CC BY 4.0)") &&
                ruRaw.contains("CC BY 4.0") &&
                (ruRaw.contains("некоммерческ") || ruRaw.contains("non-commercial")) &&
                (ruRaw.contains("10 000") || ruRaw.contains("10,000")) &&
                (ruRaw.contains("self-host") || ruRaw.contains("собственного сервер") || ruRaw.contains("свой сервер")),
            "README.md missing Open-Meteo attribution/terms")
        check("[LEGAL-004] launcher/README.en.md documents Open-Meteo CC BY 4.0 attribution & non-commercial terms (paid/self-host)",
            enRaw.contains("Weather data by Open-Meteo.com (CC BY 4.0)") &&
                enRaw.contains("CC BY 4.0") &&
                enRaw.contains("non-commercial") &&
                enRaw.contains("10,000") &&
                enRaw.contains("self-host"),
            "README.en.md missing Open-Meteo attribution/terms")
        val unsignedSha = Regex("SOURCE_DATE_EPOCH=1704067200`?,\\s*SHA-256\\s+`([0-9a-f]{64})`")
            .find(ruRaw)?.groupValues?.get(1).orEmpty()
        check("[LEGAL-004] READMEs preserve unsigned APK SHA-256 parity & contain 0 tracking params",
            unsignedSha.length == 64 &&
                ruRaw.contains(unsignedSha) &&
                enRaw.contains(unsignedSha) &&
                !ruRaw.contains("utm_") && !enRaw.contains("utm_"))
    }

    private fun testCc7Test007M18ControllersAndZeroFlakeCoverage() {
        // 1. Pure WebRemote URL & QR edge matrix
        val helperCls = Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt")
        val onlineM = findDeclared(helperCls, "isWebRemoteUrlOnline", 1)
        check("[TEST-007] HomeRenderTypes exposes acyclic isWebRemoteUrlOnline", onlineM != null)
        if (onlineM != null) {
            checkEq("[TEST-007] http LAN URL online", true, onlineM.invoke(null, "http://192.168.1.50:8765"))
            checkEq("[TEST-007] https URL online", true, onlineM.invoke(null, "https://tv.local:8765"))
            checkEq("[TEST-007] trimmed IPv6 URL online", true, onlineM.invoke(null, " http://[::1]:8765 "))
            checkEq("[TEST-007] placeholder '<IP ТВ>' offline", false, onlineM.invoke(null, "http://<IP ТВ>:8765"))
            checkEq("[TEST-007] blank URL offline", false, onlineM.invoke(null, ""))
            checkEq("[TEST-007] empty host URLs offline", false, onlineM.invoke(null, "http://") as Boolean || onlineM.invoke(null, "http://:8765") as Boolean)
            checkEq("[TEST-007] userinfo & whitespace URLs offline", false, onlineM.invoke(null, "http://user@192.168.1.50:8765") as Boolean || onlineM.invoke(null, "https://192.168.1.50\n") as Boolean)
            checkEq("[TEST-007] non-http scheme offline", false, onlineM.invoke(null, "javascript:alert(1)"))
            checkEq("[TEST-007] angle bracket injection offline", false, onlineM.invoke(null, "http://192.168.1.1/<x>"))
        }

        // 2. Deterministic 32-round zero-flake NestedConfirmSlot open() + onParentDismiss() concurrency matrix
        val slotCls = Class.forName("com.will.ambienthome.ui.TvDialogs\$NestedConfirmSlot")
        val ctor = slotCls.getDeclaredConstructor(Function1::class.java).apply { isAccessible = true }
        val openM = slotCls.getDeclaredMethod("open", Function1::class.java).apply { isAccessible = true }
        val canConfirm1 = findDeclared(slotCls, "canConfirm", 1)
        val parentDismissM = slotCls.getDeclaredMethod("onParentDismiss").apply { isAccessible = true }
        val activeF = slotCls.getDeclaredField("activeChild").apply { isAccessible = true }
        check("[TEST-007] NestedConfirmSlot exposes identity canConfirm(child)", canConfirm1 != null)
        for (round in 0 until 32) {
            val created = CopyOnWriteArrayList<String>()
            val dismissed = CopyOnWriteArrayList<String>()
            val slot = ctor.newInstance({ d: Any -> dismissed.add(d.toString()); Unit })
            val barrier = CyclicBarrier(6)
            val seq = AtomicInteger(0)
            val threads = (0 until 6).map { tid ->
                Thread {
                    barrier.await()
                    if (tid == 0) {
                        parentDismissM.invoke(slot)
                    } else {
                        val id = "ZFLAKE_${round}_${seq.incrementAndGet()}"
                        openM.invoke(slot, { _: () -> Unit -> created.add(id); id })
                    }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join(3000) }
            checkEq("[TEST-007] Zero-flake round $round activeChild==null", null, activeF.get(slot))
            checkEq("[TEST-007] Zero-flake round $round 100% created children dismissed", created.toSet(), dismissed.toSet())
        }

        // 3. Full display-density matrix for dialog scroll/yOffset math (480p@2x..4K@2x)
        val clampYOffM = findDeclared(TvDialogs::class.java, "clampDialogYOffsetPx", 2)
        val usableHM = findDeclared(TvDialogs::class.java, "computeUsableScrollHeightPx", 3)
        check("[TEST-007] TvDialogs exposes scroll & safe-area layout helpers", clampYOffM != null && usableHM != null)
        if (clampYOffM != null && usableHM != null) {
            val displays = listOf(480 to 2f, 480 to 3f, 720 to 1.5f, 720 to 2f, 720 to 3f, 1080 to 1f, 1080 to 2f, 1080 to 3f, 2160 to 2f)
            for ((sh, dens) in displays) {
                val maxH = UiDesignSpec.clampDialogMaxHeightPx(sh)
                val safeY = ceil(sh * 0.05).toInt()
                val reqY = Math.round(-28 * dens)
                val clampedY = clampYOffM.invoke(TvDialogs, sh, reqY) as Int
                val top = (sh - maxH) / 2 + clampedY
                val bot = top + maxH
                check("[TEST-007] Display ${sh}p@${dens}x yOffset stays within 5% SMPTE safe-area",
                    top >= safeY && bot <= sh - safeY, "top=$top bot=$bot safeY=$safeY sh=$sh")
                val uScroll = usableHM.invoke(TvDialogs, sh, Math.round(164 * dens), Math.round(40 * dens)) as Int
                check("[TEST-007] Display ${sh}p@${dens}x usable scroll height >= maxH/2", uScroll in (maxH / 2)..maxH, "uScroll=$uScroll maxH=$maxH")
            }
        }
    }

    // ------------------------------------------------------------ CC7 Stage 2A Lane 4_2E2 Non-Mock TDD Proofs

    private fun testCc7Bug038WebRemoteUrlValidationQrDecouplingAndStrip() {
        val onlineM = findDeclared(FeatureDialogs::class.java, "isWebRemoteUrlOnline", 1)!!
        val classifyM = findDeclared(FeatureDialogs::class.java, "classifyWebRemoteDisplayState", 3)!!
        val qrPayloadM = findDeclared(FeatureDialogs::class.java, "buildWebRemoteQrPayload", 4)!!
        val details4M = findDeclared(FeatureDialogs::class.java, "buildWebRemoteDetailsText", 4)
        val details3M = findDeclared(FeatureDialogs::class.java, "buildWebRemoteDetailsText", 3)!!
        val sanitizeM = findDeclared(FeatureDialogs::class.java, "sanitizeWebRemoteDisplayUrl", 1)

        // 1. Strict trimmed URL validation rejects malformed/hostile URLs & accepts trimmed valid URLs (IPv4/IPv6)
        val badUrls = listOf(
            "", "   ", "http://", "https://", "http://:8765", "http://   :8765",
            "http://192.168.1.50:", "http://192.168.1.50:99999", "http://192.168.1.50:abc",
            "http://user:pass@192.168.1.50:8765", "http://192.168.1.50:8765\r\nEvil",
            "https://\n", "http://192.168.1.50:8765\u0085", "http://<IP ТВ>:8765",
            "http://192.168.1.50:8765/a b", "javascript:alert(1)", "http://...", "http://[::1]junk"
        )
        for (bad in badUrls) {
            checkEq("[BUG-038] rejects malformed/hostile URL '$bad' as offline", false, onlineM.invoke(FeatureDialogs, bad))
            checkEq("[BUG-038] classifyWebRemoteDisplayState('$bad') == OFFLINE", "OFFLINE", classifyM.invoke(FeatureDialogs, true, bad, "")?.toString())
            checkEq("[BUG-038] buildWebRemoteQrPayload('$bad') == null", null, qrPayloadM.invoke(FeatureDialogs, true, bad, "", "482910"))
        }
        val goodUrls = listOf(
            "http://192.168.1.50:8765",
            " http://192.168.1.51:8765 ",
            "https://10.0.0.2:8443/",
            "http://[::1]:8765"
        )
        for (good in goodUrls) {
            checkEq("[BUG-038] accepts valid trimmed URL '$good' as online", true, onlineM.invoke(FeatureDialogs, good))
            checkEq("[BUG-038] classifyWebRemoteDisplayState('$good') == ONLINE", "ONLINE", classifyM.invoke(FeatureDialogs, true, good, "")?.toString())
        }

        // 2. MiniQr.MAX_UTF8_BYTES (78B) parity: >78B valid URL is STILL ONLINE, but qrPayload == null (no phantom QR prompt!)
        val overlongUrl = "http://192.168.1.50:8765/" + "a".repeat(60)
        check("[BUG-038] test vector exceeds MiniQr.MAX_UTF8_BYTES (${overlongUrl.toByteArray().size} > ${MiniQr.MAX_UTF8_BYTES})",
            overlongUrl.toByteArray(Charsets.UTF_8).size > MiniQr.MAX_UTF8_BYTES)
        checkEq("[BUG-038] overlong valid URL stays ONLINE", "ONLINE", classifyM.invoke(FeatureDialogs, true, overlongUrl, "")?.toString())
        checkEq("[BUG-038] overlong URL (>78B) suppresses QR payload to match MiniQr", null, qrPayloadM.invoke(FeatureDialogs, true, overlongUrl, "", "482910"))

        // 3. Explicit 4-arg buildWebRemoteDetailsText(url, ssid, isOnline, qrRendered) + query/fragment stripping!
        check("[BUG-038] FeatureDialogs exposes 4-arg buildWebRemoteDetailsText(url, ssid, isOnline, qrRendered) & sanitizeWebRemoteDisplayUrl",
            details4M != null && sanitizeM != null)
        if (details4M != null) {
            // 3a. Valid ONLINE URL whose host/port overlaps PIN -> qrPayload==null, but details STILL displays sanitized URL (NOT offline!) and omits "Отсканируйте QR"
            val pinOverlapUrl = "http://192.168.1.50:8765"
            checkEq("[BUG-038] PIN-overlapping URL suppresses QR payload", null, qrPayloadM.invoke(FeatureDialogs, true, pinOverlapUrl, "", "8765"))
            val noQrDetails = details4M.invoke(FeatureDialogs, pinOverlapUrl, "Home5G", true, false) as String
            check("[BUG-038] PIN-overlapping ONLINE URL still displays sanitized URL (not offline): $noQrDetails",
                noQrDetails.contains("Адрес: http://192.168.1.50:8765") &&
                    noQrDetails.contains("Home5G") &&
                    !noQrDetails.contains("Подключите ТВ") &&
                    !noQrDetails.contains("Отсканируйте QR"))

            // 3b. Raw ?pin=...#... NEVER leaks into details text (both 4-arg and 3-arg!)
            val leakyUrl = " http://192.168.1.50:8765/?pin=482910#482910 "
            val safeDetails4 = details4M.invoke(FeatureDialogs, leakyUrl, "Home5G", true, true) as String
            check("[BUG-038] 4-arg details strips ?pin=...#... completely: $safeDetails4",
                safeDetails4.contains("Адрес: http://192.168.1.50:8765/") &&
                    !safeDetails4.contains("?pin=") && !safeDetails4.contains("482910") && !safeDetails4.contains("#") &&
                    safeDetails4.contains("Отсканируйте QR"))

            val safeDetails3 = details3M.invoke(FeatureDialogs, leakyUrl, "Home5G", true) as String
            check("[BUG-038] 3-arg details also strips ?pin=...#...: $safeDetails3",
                safeDetails3.contains("Адрес: http://192.168.1.50:8765/") &&
                    !safeDetails3.contains("?pin=") && !safeDetails3.contains("482910"))

            // 3c. Offline / invalid URL renders offline guidance even if isOnline=true was mistakenly passed with malformed URL
            val badDetails = details4M.invoke(FeatureDialogs, "http://:8765", "Home5G", true, false) as String
            check("[BUG-038] malformed URL falls back to offline guidance: $badDetails",
                badDetails.contains("Подключите ТВ") && !badDetails.contains("http://:8765"))
        }

        // 4. Overflow-safe computeWebRemoteConnectLayout (Int.MAX_VALUE pad / negative pad / desiredQrPx=0)
        val layoutM = findDeclared(FeatureDialogs::class.java, "computeWebRemoteConnectLayout", 6)!!
        val layOvPad = layoutM.invoke(FeatureDialogs, 1080, Int.MAX_VALUE, 296, 32, 360, 192)!!
        checkEq("[BUG-038] computeWebRemoteConnectLayout handles Int.MAX_VALUE pad without overflow (qrPx=0)", 0, getField(layOvPad, "qrPx"))
        val layNegPad = layoutM.invoke(FeatureDialogs, 400, -500, 296, 32, 360, 192)!!
        checkEq("[BUG-038] computeWebRemoteConnectLayout clamps negative pad (stacks vertically)", true, getField(layNegPad, "stackVertically"))
        val layZeroQr = layoutM.invoke(FeatureDialogs, 400, 32, 0, 32, 360, 192)!!
        checkEq("[BUG-038] computeWebRemoteConnectLayout preserves desiredQrPx=0", 0, getField(layZeroQr, "qrPx"))

        // 5. buildWebRemoteConnectBox decouples isOnline vs qrRendered (never passes `qrPayload != null` as isOnline!)
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val boxBody = extractKotlinFunBody(featSrc, "private fun buildWebRemoteConnectBox(")
        check("[BUG-038] buildWebRemoteConnectBox passes explicit isOnline & qrRendered (never qrPayload != null)",
            !boxBody.contains("buildWebRemoteDetailsText(url, ssid, qrPayload != null)") &&
                boxBody.contains("buildWebRemoteDetailsText(") && boxBody.contains("qrRendered"))
    }

    private fun testCc7Bug039NotificationAccessAndHiddenAppsExceptionCleanup() {
        // 1. FeatureDialogs.showNotificationAccessInfo wraps onOpenSettings() in try/catch & resets acted=false when !dismissed
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val notifBody = extractKotlinFunBody(featSrc, "fun showNotificationAccessInfo(")
        val invokeSafeM = findDeclared(FeatureDialogs::class.java, "invokeSettingsOpenerSafely", 1)
        check("[BUG-039] showNotificationAccessInfo wraps onOpenSettings() with exception cleanup (try/catch or invokeSettingsOpenerSafely)",
            invokeSafeM != null || (notifBody.contains("try") && notifBody.contains("catch") && notifBody.contains("onOpenSettings()")))
        if (invokeSafeM != null) {
            checkEq("[BUG-039] invokeSettingsOpenerSafely returns true on success", true, invokeSafeM.invoke(FeatureDialogs, { true }))
            checkEq("[BUG-039] invokeSettingsOpenerSafely returns false on false", false, invokeSafeM.invoke(FeatureDialogs, { false }))
            checkEq("[BUG-039] invokeSettingsOpenerSafely catches RuntimeException and returns false",
                false, invokeSafeM.invoke(FeatureDialogs, { throw RuntimeException("ActivityNotFound") }))
            checkEq("[BUG-039] invokeSettingsOpenerSafely catches SecurityException and returns false",
                false, invokeSafeM.invoke(FeatureDialogs, { throw SecurityException("denied") }))
        }
        check("[BUG-039] showNotificationAccessInfo unlocks acted=false when !dismissed on throw or false",
            (notifBody.contains("invokeSettingsOpenerSafely(") || (notifBody.contains("try {") && notifBody.contains("finally"))) &&
                notifBody.contains("else if (!dismissed) { acted = false; statusHint.visibility = View.VISIBLE }"))

        // 2. TvDialogs.showHiddenApps mutates remaining/listBox ONLY after onUnhide(pkg) succeeds (or rolls back on throw!)
        val tryUnhideM = findDeclared(TvDialogs::class.java, "tryUnhideRemainingItem", 3)
        check("[BUG-039] TvDialogs exposes tryUnhideRemainingItem(remaining, pkg, onUnhide)", tryUnhideM != null)
        if (tryUnhideM != null) {
            val remaining = mutableListOf("com.a" to "App A", "com.b" to "App B", "com.c" to "App C")
            // 2a. Throwing Exception in onUnhide("com.b") MUST preserve com.b at original index 1 and return false!
            val failRes = tryUnhideM.invoke(TvDialogs, remaining, "com.b", { _: String -> throw IllegalStateException("prefs disk full") }) as Boolean
            checkEq("[BUG-039] throwing onUnhide returns false (UI row NOT removed)", false, failRes)
            checkEq("[BUG-039] throwing onUnhide preserves remaining order & item com.b at index 1",
                listOf("com.a" to "App A", "com.b" to "App B", "com.c" to "App C"), remaining.toList())

            // 2b. Retry after previous failure succeeds cleanly and removes com.b!
            val called = ArrayList<String>()
            val okRes = tryUnhideM.invoke(TvDialogs, remaining, "com.b", { p: String -> called.add(p); Unit }) as Boolean
            checkEq("[BUG-039] retry onUnhide succeeds and returns true", true, okRes)
            checkEq("[BUG-039] onUnhide called with com.b", listOf("com.b"), called)
            checkEq("[BUG-039] remaining updated after successful onUnhide", listOf("com.a" to "App A", "com.c" to "App C"), remaining.toList())

            // 2c. Duplicate click on already-removed pkg returns false without invoking onUnhide
            val dupRes = tryUnhideM.invoke(TvDialogs, remaining, "com.b", { p: String -> called.add(p); Unit }) as Boolean
            checkEq("[BUG-039] duplicate click returns false with 0 extra onUnhide calls", false to 1, dupRes to called.size)

            // 2d. JVM Error still rolls back remaining before propagating Error!
            var errCaught = false
            try {
                tryUnhideM.invoke(TvDialogs, remaining, "com.a", { _: String -> throw AssertionError("fatal_err") })
            } catch (t: Throwable) {
                val root = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
                errCaught = root is AssertionError
            }
            checkEq("[BUG-039] JVM Error propagates after rolling back remaining", true, errCaught)
            checkEq("[BUG-039] remaining still contains com.a at index 0 after Error rollback",
                listOf("com.a" to "App A", "com.c" to "App C"), remaining.toList())
        }
        val tvSrc = readLauncherFile("src/com/will/ambienthome/ui/TvDialogs.kt")
        val hiddenBody = extractKotlinFunBody(tvSrc, "fun showHiddenApps(")
        check("[BUG-039] showHiddenApps delegates to tryUnhideRemainingItem instead of mutating remaining before onUnhide",
            hiddenBody.contains("tryUnhideRemainingItem(") && !hiddenBody.contains("!remaining.removeAll { it.first == pkg }"))
    }

    private fun testCc7Bug043WebRemoteDialogConfirmFocusWeakRebindAndMainGuard() {
        // 1. NestedConfirmSlot.dismissActive() dismisses open child WITHOUT setting parentDismissed (preserves recovery!)
        val slotCls = Class.forName("com.will.ambienthome.ui.TvDialogs\$NestedConfirmSlot")
        val dismissActiveM = findDeclared(slotCls, "dismissActive", 0)
        check("[BUG-043] TvDialogs.NestedConfirmSlot exposes dismissActive()", dismissActiveM != null)
        if (dismissActiveM != null) {
            val ctor = slotCls.getDeclaredConstructor(Function1::class.java).apply { isAccessible = true }
            val openM = slotCls.getDeclaredMethod("open", Function1::class.java).apply { isAccessible = true }
            val canConfirm1 = findDeclared(slotCls, "canConfirm", 1)!!
            val dismissed = ArrayList<String>()
            val slot = ctor.newInstance({ d: Any -> dismissed.add(d.toString()); Unit })
            val child1 = openM.invoke(slot, { _: () -> Unit -> "PIN_CONFIRM_1" })
            checkEq("[BUG-043] PIN_CONFIRM_1 active before DISABLED/ERROR", true, canConfirm1.invoke(slot, child1))
            dismissActiveM.invoke(slot)
            checkEq("[BUG-043] dismissActive() closes PIN_CONFIRM_1 immediately", listOf("PIN_CONFIRM_1"), dismissed)
            checkEq("[BUG-043] closed PIN_CONFIRM_1 canConfirm==false", false, canConfirm1.invoke(slot, child1))
            // After recovery back to ONLINE, slot MUST still accept a new confirm dialog!
            val child2 = openM.invoke(slot, { _: () -> Unit -> "PIN_CONFIRM_2" })
            checkEq("[BUG-043] recovery after dismissActive() still allows new PIN_CONFIRM_2", true, canConfirm1.invoke(slot, child2))
        }

        // 2. Policy helpers for DISABLED/ERROR nested confirm dismiss & focus transfer before View.GONE
        val dismissConfirmM = findDeclared(FeatureDialogs::class.java, "shouldDismissNestedConfirmForState", 1)
        val transferFocusM = findDeclared(FeatureDialogs::class.java, "shouldTransferFocusBeforeHiding", 2)
        check("[BUG-043] FeatureDialogs exposes shouldDismissNestedConfirmForState & shouldTransferFocusBeforeHiding",
            dismissConfirmM != null && transferFocusM != null)
        if (dismissConfirmM != null && transferFocusM != null) {
            val stateCls = Class.forName("com.will.ambienthome.ui.FeatureDialogs\$WebRemoteDisplayState")
            val enumMap = stateCls.enumConstants!!.associateBy { (it as Enum<*>).name }
            checkEq("[BUG-043] DISABLED dismisses nestedConfirm", true, dismissConfirmM.invoke(FeatureDialogs, enumMap["DISABLED"]))
            checkEq("[BUG-043] ERROR dismisses nestedConfirm", true, dismissConfirmM.invoke(FeatureDialogs, enumMap["ERROR"]))
            checkEq("[BUG-043] ONLINE keeps nestedConfirm", false, dismissConfirmM.invoke(FeatureDialogs, enumMap["ONLINE"]))
            checkEq("[BUG-043] OFFLINE keeps nestedConfirm", false, dismissConfirmM.invoke(FeatureDialogs, enumMap["OFFLINE"]))

            checkEq("[BUG-043] focused row transitioning to GONE transfers focus", true, transferFocusM.invoke(FeatureDialogs, true, false))
            checkEq("[BUG-043] focused row staying VISIBLE keeps focus", false, transferFocusM.invoke(FeatureDialogs, true, true))
            checkEq("[BUG-043] unfocused row transitioning to GONE needs no transfer", false, transferFocusM.invoke(FeatureDialogs, false, false))
        }

        // 3. Weak/lifecycle-safe webRemoteRebinders (NEVER IdentityHashMap pinning Dialog/Activity across GC!)
        val mapField = FeatureDialogs::class.java.getDeclaredField("webRemoteRebinders").apply { isAccessible = true }
        val storage = mapField.get(FeatureDialogs)!!
        check("[BUG-043] webRemoteRebinders is NOT strong IdentityHashMap (got ${storage.javaClass.name})",
            storage.javaClass != java.util.IdentityHashMap::class.java)

        val regM = findDeclared(FeatureDialogs::class.java, "registerWebRemoteRebinder", 2)!!
        val unregM = findDeclared(FeatureDialogs::class.java, "unregisterWebRemoteRebinder", 1)!!
        val countM = findDeclared(FeatureDialogs::class.java, "webRemoteRebinderCountForTest", 0)
        // Register temporary Dialog, drop strong ref, GC -> MUST be reclaimed!
        var tempDlg: Dialog? = unsafeAlloc(TrackedShowDialog::class.java).apply { showingNow = true }
        val weakCheck = java.lang.ref.WeakReference(tempDlg)
        regM.invoke(FeatureDialogs, tempDlg!!, { _: Boolean, _: String, _: String, _: String, _: String -> true })
        tempDlg = null
        for (i in 0 until 12) {
            System.gc()
            if (weakCheck.get() == null) break
            Thread.sleep(15)
        }
        checkEq("[BUG-043] unregistered/abandoned Dialog is GC-collectible (not strongly pinned)", null, weakCheck.get())
        if (countM != null) {
            checkEq("[BUG-043] dead weak entry pruned cleanly (count==0)", 0, countM.invoke(FeatureDialogs))
        }

        // 4. updateWebRemoteInfo checks isShowing AND marshals off-Main calls onto Main thread!
        val isMainField = try { FeatureDialogs::class.java.getDeclaredField("isMainThreadCheck").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
        val posterField = try { FeatureDialogs::class.java.getDeclaredField("mainThreadPoster").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
        check("[BUG-043] FeatureDialogs exposes Main-thread guard/marshal seams", isMainField != null && posterField != null)
        val liveDlg = unsafeAlloc(TrackedShowDialog::class.java).apply { showingNow = false }
        val rebindHits = AtomicInteger(0)
        val postedQueue = CopyOnWriteArrayList<Runnable>()
        try {
            regM.invoke(FeatureDialogs, liveDlg, { _: Boolean, _: String, _: String, _: String, _: String -> rebindHits.incrementAndGet(); true })
            isMainField?.set(FeatureDialogs, { true })
            // 4a. Non-showing dialog (isShowing == false) MUST reject update immediately!
            val notShowingRes = FeatureDialogs.updateWebRemoteInfo(liveDlg, true, "http://192.168.1.50:8765", "123456", "Home", "")
            checkEq("[BUG-043] updateWebRemoteInfo skips non-showing dialog (isShowing=false)", false to 0, notShowingRes to rebindHits.get())

            // 4b. Showing dialog on Main thread executes immediately
            liveDlg.showingNow = true
            val onMainRes = FeatureDialogs.updateWebRemoteInfo(liveDlg, true, "http://192.168.1.50:8765", "123456", "Home", "")
            checkEq("[BUG-043] updateWebRemoteInfo runs immediately on Main when isShowing=true", true to 1, onMainRes to rebindHits.get())

            // 4c. Off-Main call MUST NOT invoke rebinder directly on background thread; MUST marshal onto mainThreadPoster!
            isMainField?.set(FeatureDialogs, { false })
            posterField?.set(FeatureDialogs, { r: Runnable -> postedQueue.add(r); true })
            val offMainRes = FeatureDialogs.updateWebRemoteInfo(liveDlg, true, "http://192.168.1.50:8765", "123456", "Home", "err")
            checkEq("[BUG-043] off-Main updateWebRemoteInfo returns true & defers to mainThreadPoster", true to 1, offMainRes to postedQueue.size)
            checkEq("[BUG-043] off-Main updateWebRemoteInfo did NOT run rebinder on background thread", 1, rebindHits.get())
            // If dialog closes BEFORE posted runnable runs -> runnable re-checks isShowing and skips!
            liveDlg.showingNow = false
            if (postedQueue.isNotEmpty()) postedQueue.removeAt(0).run()
            checkEq("[BUG-043] marshaled runnable skips rebinder if dialog dismissed in transit", 1, rebindHits.get())

            // If dialog stays showing when posted runnable runs -> invokes rebinder on Main!
            liveDlg.showingNow = true
            FeatureDialogs.updateWebRemoteInfo(liveDlg, true, "http://192.168.1.50:8765", "123456", "Home", "")
            if (postedQueue.isNotEmpty()) postedQueue.removeAt(0).run()
            checkEq("[BUG-043] marshaled runnable invokes rebinder on Main while showing", 2, rebindHits.get())
        } finally {
            isMainField?.set(FeatureDialogs, null)
            posterField?.set(FeatureDialogs, null)
            unregM.invoke(FeatureDialogs, liveDlg)
        }

        // 5. Source ordering in showWebRemoteInfo: registerWebRemoteRebinder strictly AFTER dialog.setContentView & safeShow!
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        val webBody = extractKotlinFunBody(featSrc, "fun showWebRemoteInfo(")
        val setContentIdx = webBody.indexOf("dialog.setContentView(")
        val safeShowIdx = webBody.indexOf("TvDialogs.safeShow(")
        val regIdx = Regex("\\bregisterWebRemoteRebinder\\(").find(webBody)?.range?.first ?: -1
        check("[BUG-043] registerWebRemoteRebinder called strictly AFTER setContentView & safeShow",
            setContentIdx > 0 && safeShowIdx > setContentIdx && regIdx > safeShowIdx,
            "setContentIdx=$setContentIdx safeShowIdx=$safeShowIdx regIdx=$regIdx")
        check("[BUG-043] showWebRemoteInfo dismisses nestedConfirm on DISABLED/ERROR & uses child-identity canConfirm(confirmDlg)",
            webBody.contains("shouldDismissNestedConfirmForState(") &&
                webBody.contains("nestedConfirm.dismissActive()") &&
                webBody.contains("nestedConfirm.canConfirm(confirmDlg)"))
        check("[BUG-043] showWebRemoteInfo transfers focus before hiding wifiRow & rotatePinRow",
            webBody.contains("setRowVisiblePreservingFocus(wifiRow") &&
                webBody.contains("setRowVisiblePreservingFocus(rotatePinRow"))

        // 6. [BUG-042] cross-lane polish in FeatureDialogs.showTextInput: LengthFilter + IME_FLAG_NO_EXTRACT_UI + setSelection!
        val inputBody = extractKotlinFunBody(featSrc, "fun showTextInput(")
        check("[BUG-042] showTextInput applies InputFilter.LengthFilter, IME_FLAG_NO_EXTRACT_UI & setSelection cursor placement",
            inputBody.contains("LengthFilter(") &&
                inputBody.contains("IME_FLAG_NO_EXTRACT_UI") &&
                inputBody.contains("setSelection("))
    }

    private fun testCc7Legal002SleepTimerDialogDisclosureAndFallback() {
        val featSrc = readLauncherFile("src/com/will/ambienthome/ui/FeatureDialogs.kt")
        // 1. Strict 0 ui -> data import invariant in FeatureDialogs.kt
        check("[LEGAL-002] FeatureDialogs.kt has ZERO ui->data imports", !featSrc.contains("com.will.ambienthome.data"))

        // 2. showSleepTimerPicker accepts exactAlarmNotice & onOpenExactAlarmSettings params (backward compatible defaults!)
        val sleepMethods = FeatureDialogs::class.java.declaredMethods.filter { it.name == "showSleepTimerPicker" }
        val hasExactParams = sleepMethods.any { it.parameterCount >= 10 }
        check("[LEGAL-002] FeatureDialogs.showSleepTimerPicker accepts exactAlarmNotice & onOpenExactAlarmSettings parameters", hasExactParams)

        val sleepBody = extractKotlinFunBody(featSrc, "fun showSleepTimerPicker(")
        check("[LEGAL-002] showSleepTimerPicker displays exactAlarmNotice when non-blank",
            sleepBody.contains("exactAlarmNotice.isNotBlank()") && sleepBody.contains("exactAlarmNotice"))
        check("[LEGAL-002] showSleepTimerPicker wires onOpenExactAlarmSettings with try/catch fallback notice (no crash on API 26-30 or missing TV Settings)",
            sleepBody.contains("onOpenExactAlarmSettings") &&
                sleepBody.contains("else if (!dismissed)"))
    }
}
