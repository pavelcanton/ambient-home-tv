package com.will.ambienthome.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Leaf render/hit-test types and pure UI policy helpers shared by HomeRenderer, TopBarRenderer,
 * HomeWidgetsRenderer, HomeSurfaceCache, and HomeCanvasView.
 * Guarantees acyclic ui/ dependencies and zero per-frame GC allocations on Mali-450.
 */
internal class HomeRenderFrame {
    var width: Int = 0; private set
    var height: Int = 0; private set
    var nav: HomeNavigation.NavState = HomeNavigation.NavState(); private set
    var apps: List<AppEntry> = emptyList(); private set
    var dockApps: List<AppEntry> = emptyList(); private set
    var status: SystemStatus = SystemStatus(); private set
    var showClock: Boolean = true; private set
    var timeText: String = ""; private set
    var dateText: String = ""; private set
    var dockScroll: Float = 0f; private set
    var focusScale: Float = 1f; private set
    var prevFocusIndex: Int = -1; private set
    var prevFocusScale: Float = 1f; private set
    var pressScale: Float = 1f; private set
    var chromeAlpha: Int = 255; private set
    var showHint: Boolean = false; private set
    var nightActive: Boolean = false; private set
    var btConnected: Boolean = false; private set
    var weather: WeatherSnapshot? = null; private set
    var sleepTimer: SleepTimerState = SleepTimerState(); private set
    var nowPlaying: NowPlayingState? = null; private set
    var countdownBanner: String = ""; private set
    var countdownProgress: Float = -1f; private set

    internal fun updateCore(
        width: Int, height: Int, nav: HomeNavigation.NavState, apps: List<AppEntry>,
        status: SystemStatus, showClock: Boolean, timeText: String, dateText: String,
        dockScroll: Float, focusScale: Float, chromeAlpha: Int, showHint: Boolean,
        prevFocusIndex: Int = -1, prevFocusScale: Float = 1f, pressScale: Float = 1f,
        dockApps: List<AppEntry> = apps
    ) {
        this.width = width; this.height = height; this.nav = nav; this.apps = apps; this.dockApps = dockApps
        this.status = status; this.showClock = showClock; this.timeText = timeText; this.dateText = dateText
        this.dockScroll = dockScroll; this.focusScale = focusScale; this.chromeAlpha = chromeAlpha; this.showHint = showHint
        this.prevFocusIndex = prevFocusIndex; this.prevFocusScale = prevFocusScale; this.pressScale = pressScale
    }

    internal fun updateWidgets(
        nightActive: Boolean,
        btConnected: Boolean,
        weather: WeatherSnapshot?,
        sleepTimer: SleepTimerState,
        nowPlaying: NowPlayingState?,
        countdownBanner: String,
        countdownProgress: Float = -1f
    ) {
        this.nightActive = nightActive
        this.btConnected = btConnected
        this.weather = weather
        this.sleepTimer = sleepTimer
        this.nowPlaying = nowPlaying
        this.countdownBanner = countdownBanner
        this.countdownProgress = countdownProgress
    }
}

internal sealed class HomeHitTarget {
    data class TopButton(val index: Int, val action: TopAction) : HomeHitTarget()
    data class MediaControl(val button: Int) : HomeHitTarget()
    data class DockChevron(val dir: Int) : HomeHitTarget()
    data class AppTile(val index: Int) : HomeHitTarget()
    data class GridPageDot(val page: Int) : HomeHitTarget()
    object None : HomeHitTarget()
}

/** Single pre-baked bitmap cache slot checking cheap key fields before JNI Bitmap.isRecycled. */
internal class SurfaceSlot {
    var bmp: Bitmap? = null
    var k1: Int = 0
    var k2: Int = 0
    var k3: Int = 0
    var u: Float = 0f
    var tag: String = ""

    fun get(a: Int, b: Int, c: Int, curU: Float, curTag: String = ""): Bitmap? {
        val e = bmp
        return if (e != null && k1 == a && k2 == b && k3 == c && u == curU && tag == curTag && !e.isRecycled) e else null
    }

    fun put(next: Bitmap, a: Int, b: Int, c: Int, curU: Float, curTag: String = ""): Bitmap {
        bmp = next; k1 = a; k2 = b; k3 = c; u = curU; tag = curTag
        return next
    }

    fun clear() { bmp = null; k1 = 0; k2 = 0; k3 = 0; u = 0f; tag = "" }
}

/** Bounded access-order LRU map for pre-baked UI bitmaps (zero unbounded growth). */
internal class BoundedBitmapLru<K>(private val maxEntries: Int) :
    LinkedHashMap<K, Bitmap>((maxEntries.coerceAtLeast(1) * 4) / 3 + 2, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Bitmap>?): Boolean = size > maxEntries.coerceAtLeast(1)
}

internal data class TopButtonDrawSpec(
    val wPx: Int,
    val hPx: Int,
    val iconDiameterPx: Float,
    val textAvailPx: Float
)

internal fun computeTopButtonDrawSpec(
    rectW: Float,
    rectH: Float,
    textStartPx: Float,
    rightPadPx: Float
): TopButtonDrawSpec {
    val wPx = floor((rectW + 0.01f).toDouble()).toInt().coerceAtLeast(1)
    val hPx = floor((rectH + 0.01f).toDouble()).toInt().coerceAtLeast(1)
    val iconD = minOf(wPx, hPx).toFloat()
    val textAvail = (wPx.toFloat() - textStartPx - rightPadPx).coerceAtLeast(0f)
    return TopButtonDrawSpec(wPx, hPx, iconD, textAvail)
}

internal data class NowPlayingDrawPlan(
    val drawCard: Boolean,
    val drawPlay: Boolean,
    val drawNext: Boolean,
    val drawHaloFor: Int
)

internal fun planNowPlayingDraw(
    layout: UiDesignSpec.NowPlayingLayoutSpec,
    inMedia: Boolean,
    mediaFocus: Int
): NowPlayingDrawPlan {
    val card = layout.cardRect
    if (card.isEmpty || card.width < 16f || card.height < 16f) {
        return NowPlayingDrawPlan(drawCard = false, drawPlay = false, drawNext = false, drawHaloFor = -1)
    }
    val canPlay = !layout.playRect.isEmpty && layout.playRect.containedIn(card, eps = 0.05f) &&
        layout.playRect.width >= 8f && layout.playRect.height >= 8f
    val canNext = !layout.nextRect.isEmpty && layout.nextRect.containedIn(card, eps = 0.05f) &&
        layout.nextRect.width >= 8f && layout.nextRect.height >= 8f
    val haloTarget = when {
        inMedia && mediaFocus == HomeNavigation.MEDIA_BTN_PLAY_PAUSE && canPlay -> HomeNavigation.MEDIA_BTN_PLAY_PAUSE
        inMedia && mediaFocus == HomeNavigation.MEDIA_BTN_NEXT && canNext -> HomeNavigation.MEDIA_BTN_NEXT
        else -> -1
    }
    return NowPlayingDrawPlan(drawCard = true, drawPlay = canPlay, drawNext = canNext, drawHaloFor = haloTarget)
}

internal fun formatMediaFocusAnnouncement(mediaFocus: Int, nowPlaying: NowPlayingState?): String {
    val title = nowPlaying?.displayTitle?.trim().orEmpty()
    val suffix = if (title.isNotEmpty()) ": $title" else ""
    return when (mediaFocus) {
        HomeNavigation.MEDIA_BTN_OPEN -> "Открыть плеер$suffix"
        HomeNavigation.MEDIA_BTN_PLAY_PAUSE -> if (nowPlaying?.isPlaying == true) "Пауза$suffix" else "Воспроизвести$suffix"
        HomeNavigation.MEDIA_BTN_NEXT -> "Следующий трек$suffix"
        else -> "Медиаплеер$suffix"
    }
}

/** Observes Settings.Global.ANIMATOR_DURATION_SCALE asynchronously to avoid UI-thread Binder IPC on wake. */
internal class AnimScaleObserver(
    private val readScale: () -> Float,
    private val onScaleChanged: (Boolean) -> Unit
) {
    private var observer: ContentObserver? = null
    private var registeredResolver: ContentResolver? = null

    fun attach(resolver: ContentResolver?, handler: Handler?) {
        val r = resolver ?: return
        if (observer != null && registeredResolver === r) {
            refresh()
            return
        }
        detach()
        refresh()
        val obs = object : ContentObserver(handler ?: Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { refresh() }
        }
        try {
            val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
            if (uri != null) {
                r.registerContentObserver(uri, false, obs)
                observer = obs
                registeredResolver = r
            }
        } catch (e: Exception) {
            logAnimWarn("AnimScaleObserver.attach failed", e)
        }
    }

    fun detach() {
        val obs = observer ?: return
        val r = registeredResolver
        observer = null
        registeredResolver = null
        if (r != null) {
            try { r.unregisterContentObserver(obs) } catch (e: Exception) {
                logAnimWarn("AnimScaleObserver.detach failed", e)
            }
        }
    }

    fun refresh(): Boolean {
        val enabled = try {
            val scale = readScale()
            !scale.isFinite() || scale > 0f
        } catch (e: Exception) {
            logAnimWarn("AnimScaleObserver.refresh failed", e)
            true
        }
        onScaleChanged(enabled)
        return enabled
    }

    private fun logAnimWarn(msg: String, e: Exception) {
        try { Log.w("AmbientHome", msg, e) } catch (_: Exception) {}
    }
}

/** Pure locale-aware HH:mm + capitalized Russian date formatter (reuses SimpleDateFormat + Date). */
internal class HomeClockFormatter {
    private val localeRu: Locale = Locale.forLanguageTag("ru")
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
    private val dateFmt = SimpleDateFormat("EEEE, d MMMM", localeRu)
    private val tmpDate = Date()

    var timeText: String = ""; private set
    var dateText: String = ""; private set

    fun updateNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        val tz = TimeZone.getDefault()
        timeFmt.timeZone = tz
        dateFmt.timeZone = tz
        tmpDate.time = nowMs
        val nextTime = timeFmt.format(tmpDate)
        val rawDate = dateFmt.format(tmpDate)
        val nextDate = if (rawDate.isNotEmpty()) rawDate.substring(0, 1).uppercase(localeRu) + rawDate.substring(1) else rawDate
        val changed = nextTime != timeText || nextDate != dateText
        timeText = nextTime
        dateText = nextDate
        return changed
    }
}

internal fun preserveFocusOnList(
    nav: HomeNavigation.NavState,
    list: List<AppEntry>,
    prevPkg: String?,
    visibleTopCount: Int,
    hasMedia: Boolean,
    fallbackZero: Boolean = false,
    oldDockSize: Int = -1
): HomeNavigation.NavState {
    val mapped = if (prevPkg != null) list.indexOfFirst { it.packageName == prevPkg } else -1
    val adjusted = when {
        mapped >= 0 -> nav.copy(focusIndex = mapped)
        nav.mode == HomeMode.DOCK && nav.row == HomeNavigation.ROW_CONTENT &&
            oldDockSize >= 0 && nav.focusIndex == oldDockSize -> nav.copy(focusIndex = list.size)
        fallbackZero -> nav.copy(focusIndex = 0)
        else -> nav
    }
    return HomeNavigation.clamp(adjusted, list.size, visibleTopCount, hasMedia)
}

internal fun hasWidgetsVisualChange(
    curNight: Boolean, nextNight: Boolean,
    curBt: Boolean, nextBt: Boolean,
    curWeather: WeatherSnapshot?, nextWeather: WeatherSnapshot?,
    curSleep: SleepTimerState, nextSleep: SleepTimerState,
    curNp: NowPlayingState?, nextNp: NowPlayingState?,
    curBanner: String, nextBanner: String
): Boolean {
    val sleepChanged = curSleep.active != nextSleep.active ||
        curSleep.badgeText != nextSleep.badgeText ||
        curSleep.warningActive != nextSleep.warningActive ||
        (nextSleep.warningActive && curSleep.remainingSec != nextSleep.remainingSec)
    return curNight != nextNight || curBt != nextBt || curWeather != nextWeather ||
        sleepChanged || curNp != nextNp || curBanner != nextBanner
}

internal const val MAX_MICRO_PILL_W: Int = 4096

internal fun isBootCountdownBanner(banner: String): Boolean = banner.trimStart().startsWith("Автозапуск")

internal fun clampCountdownProgress(progress: Float): Float =
    if (!progress.isFinite() || progress < 0.001f) 0f else progress.coerceAtMost(1f)

internal data class MicroPillLayout(val text: String, val widthPx: Int)

internal fun fitMicroPillText(
    text: String, paint: Paint, padW: Float, hPx: Int, maxWPx: Int = MAX_MICRO_PILL_W
): MicroPillLayout {
    val h = hPx.coerceIn(1, MAX_MICRO_PILL_W)
    val safeCap = maxWPx.coerceIn(h, MAX_MICRO_PILL_W)
    val safePad = if (padW.isFinite()) padW.coerceAtLeast(0f) else 0f
    val rawW = paint.measureText(text) + safePad
    val fitted = if (rawW > safeCap.toFloat()) {
        UiVectorIcons.ellipsize(text, paint, (safeCap.toFloat() - safePad).coerceAtLeast(0f))
    } else text
    val w = (paint.measureText(fitted) + safePad).roundToInt().coerceIn(h, safeCap)
    return MicroPillLayout(fitted, w)
}

internal data class WifiPillGlyphLayout(
    val showDot: Boolean, val dotCx: Float, val dotOuterR: Float, val dotInnerR: Float,
    val iconCx: Float, val iconCy: Float, val wifiR: Float, val lanHalfW: Float,
    val textX: Float, val effU: Float
)

internal fun computeWifiPillGlyphLayout(wPx: Int, hPx: Int, u: Float): WifiPillGlyphLayout {
    val fw = wPx.coerceAtLeast(1).toFloat(); val fh = hPx.coerceAtLeast(1).toFloat()
    val safeU = if (u.isFinite() && u > 0f) u else 1f
    val cy = fh * 0.5f
    val inset = minOf(1.5f * safeU, minOf(fw, fh) * 0.25f)
    val innerW = (fw - inset * 2f).coerceAtLeast(1f)
    val innerH = (fh - inset * 2f).coerceAtLeast(1f)
    val showDot = fw >= 64f * safeU
    if (!showDot) {
        val wifiR = minOf(16f * safeU, innerW * 0.42f, innerH * 0.48f)
        val lanHalfW = minOf(12f * safeU, innerW * 0.40f, innerH * 0.40f)
        val effU = (safeU * minOf(1f, wifiR / (16f * safeU).coerceAtLeast(0.01f))).coerceAtLeast(0.1f)
        return WifiPillGlyphLayout(false, 0f, 0f, 0f, fw * 0.5f, cy + wifiR * 0.40f, wifiR, lanHalfW, fw, effU)
    }
    val s = minOf(1f, fw / (96f * safeU), fh / (54f * safeU)).coerceAtLeast(0.1f)
    val dotOuterR = 8.2f * safeU * s
    val dotInnerR = 4.3f * safeU * s
    val wifiR = minOf(16f * safeU * s, innerH * 0.48f)
    val lanHalfW = minOf(12f * safeU * s, innerH * 0.40f)
    var dotCx = 22f * safeU * s
    var iconCx = 46f * safeU * s
    val textX = 68f * safeU * s
    if (fw - textX - 12f * safeU < 24f * safeU) {
        val clusterL = dotCx - dotOuterR
        val clusterR = iconCx + maxOf(wifiR * 0.86f, lanHalfW)
        val shift = fw * 0.5f - (clusterL + clusterR) * 0.5f
        dotCx += shift; iconCx += shift
    }
    val effU = (safeU * s).coerceAtLeast(0.1f)
    return WifiPillGlyphLayout(true, dotCx, dotOuterR, dotInnerR, iconCx, cy + wifiR * 0.4375f, wifiR, lanHalfW, textX, effU)
}

internal data class PillIconLayout(
    val iconCx: Float, val iconCy: Float, val iconR: Float, val textX: Float, val effU: Float
)

internal fun computePillIconLayout(
    wPx: Int, hPx: Int, u: Float, baseCx: Float, baseR: Float, baseTextX: Float
): PillIconLayout {
    val fw = wPx.coerceAtLeast(1).toFloat(); val fh = hPx.coerceAtLeast(1).toFloat()
    val safeU = if (u.isFinite() && u > 0f) u else 1f
    val cy = fh * 0.5f
    val inset = minOf(1.5f * safeU, minOf(fw, fh) * 0.25f)
    val innerW = (fw - inset * 2f).coerceAtLeast(1f)
    val innerH = (fh - inset * 2f).coerceAtLeast(1f)
    val fitsClassic = (fw - baseTextX - 10f * safeU >= 16f * safeU) &&
        (baseCx - baseR * 1.25f >= inset) && (baseCx + baseR * 1.25f <= fw - inset) &&
        (baseR * 1.25f <= innerH * 0.5f)
    if (fitsClassic) return PillIconLayout(baseCx, cy, baseR, baseTextX, safeU)
    val iconR = minOf(baseR, innerW * 0.36f, innerH * 0.36f)
    val effU = (safeU * minOf(1f, iconR / baseR.coerceAtLeast(0.01f))).coerceAtLeast(0.1f)
    return PillIconLayout(fw * 0.5f, cy, iconR, fw, effU)
}

internal fun isWebRemoteUrlOnline(url: String): Boolean {
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return false
    val s = url.trim()
    val schemeEnd = when {
        s.startsWith("http://") -> 7
        s.startsWith("https://") -> 8
        else -> return false
    }
    if (s.any { it.isWhitespace() || it == '<' || it == '>' }) return false
    val authEnd = s.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd).let { if (it < 0) s.length else it }
    val authority = s.substring(schemeEnd, authEnd)
    if (authority.isEmpty() || authority.contains('@')) return false
    val host = if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close <= 1) return false
        authority.substring(1, close)
    } else {
        val colon = authority.indexOf(':')
        if (colon >= 0) authority.substring(0, colon) else authority
    }
    return host.isNotEmpty()
}

internal fun formatQuickWebRemoteSubtitle(enabled: Boolean, url: String, pin: String, startError: String): String = when {
    !enabled -> "Выключен"
    startError.isNotBlank() -> "Ошибка: $startError"
    !isWebRemoteUrlOnline(url) -> "Нет сети (подключите Wi-Fi)"
    else -> {
        val s = url.trim()
        val cut = s.indexOfAny(charArrayOf('?', '#'))
        val cleanUrl = if (cut >= 0) s.substring(0, cut) else s
        val pFmt = if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin
        "$cleanUrl · PIN $pFmt"
    }
}

/** Pure state controller for Quick Controls keep-open toggle rows (authoritative results, zero duplicate I/O). */
internal class QuickControlsRowController(initialWallpaperLocked: Boolean, initialNightActive: Boolean) {
    var wallpaperLocked: Boolean = initialWallpaperLocked; private set
    var nightActive: Boolean = initialNightActive; private set
    private var dailySaveState: Int = 0
    private var dailyGen: Int = 0

    val isDailySaved: Boolean get() = dailySaveState == 2

    fun toggleWallpaperLock(action: () -> Boolean): Boolean {
        wallpaperLocked = action(); return wallpaperLocked
    }

    fun toggleNight(action: () -> Boolean): Boolean {
        nightActive = action(); return nightActive
    }

    fun onNextWallpaper(): Boolean {
        val wasSaved = dailySaveState == 2
        dailyGen++; dailySaveState = 0
        return wasSaved
    }

    fun saveDaily(invokeSave: ((Boolean) -> Unit) -> Unit, onUiUpdate: (Boolean) -> Unit): Boolean {
        if (dailySaveState != 0) return false
        dailySaveState = 1
        val gen = dailyGen
        try {
            invokeSave { ok ->
                if (gen != dailyGen) return@invokeSave
                dailySaveState = if (ok) 2 else 0
                onUiUpdate(ok)
            }
        } catch (e: Exception) {
            if (gen == dailyGen) dailySaveState = 0
            throw e
        }
        return true
    }
}
