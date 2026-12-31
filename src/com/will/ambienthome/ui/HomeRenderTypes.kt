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
    var reorderIndex: Int = -1; private set
    var reorderCanLeft: Boolean = false; private set
    var reorderCanRight: Boolean = false; private set

    internal fun updateReorder(index: Int = -1, canLeft: Boolean = false, canRight: Boolean = false) {
        reorderIndex = index; reorderCanLeft = canLeft; reorderCanRight = canRight
    }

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

internal class TopButtonDrawSpec(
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

internal class NowPlayingDrawPlan(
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
    internal var uriProvider: (() -> android.net.Uri?)? = null

    fun attach(resolver: ContentResolver?, handler: Handler?) {
        val r = resolver ?: return
        if (observer != null && registeredResolver === r) {
            refresh()
            return
        }
        detach()
        refresh()
        val obs = object : ContentObserver(handler ?: Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (observer !== this) return
                refresh()
            }
        }
        try {
            val uri = uriProvider?.invoke() ?: Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
            if (uri != null) {
                observer = obs
                registeredResolver = r
                r.registerContentObserver(uri, false, obs)
            }
        } catch (e: Exception) {
            if (observer === obs) {
                observer = null
                registeredResolver = null
            }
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

internal class MicroPillLayout(val text: String, val widthPx: Int)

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

internal class WifiPillGlyphLayout(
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

internal class PillIconLayout(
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
    for (i in 0 until url.length) {
        val c = url[i].code
        if (c < 0x20 || c > 0x7E) return false
    }
    val s = url.trim()
    val schemeEnd = when {
        s.startsWith("http://") -> 7
        s.startsWith("https://") -> 8
        else -> return false
    }
    var authEnd = s.length
    for (i in 0 until s.length) {
        val c = s[i]
        if (c.code < 0x21 || c.code > 0x7E || c == '<' || c == '>') return false
        if (i >= schemeEnd && authEnd == s.length && (c == '/' || c == '?' || c == '#')) authEnd = i
    }
    if (authEnd <= schemeEnd) return false
    var pStart = -1
    if (s[schemeEnd] == '[') {
        val close = s.indexOf(']', schemeEnd + 1)
        if (close <= schemeEnd + 1 || close >= authEnd) return false
        if (!isValidIpv6AuthorityHost(s, schemeEnd + 1, close)) return false
        if (close + 1 < authEnd) {
            if (s[close + 1] != ':') return false
            pStart = close + 2
        }
    } else {
        var hEnd = authEnd
        for (i in schemeEnd until authEnd) {
            val c = s[i]
            if (c == '@' || c == '[' || c == ']') return false
            if (c == ':' && hEnd == authEnd) { hEnd = i; pStart = i + 1 }
        }
        if (!isValidAsciiHostOrIpv4(s, schemeEnd, hEnd)) return false
    }
    if (pStart >= 0) {
        val pLen = authEnd - pStart
        if (pLen !in 1..5) return false
        var port = 0
        for (i in pStart until authEnd) {
            val d = s[i] - '0'
            if (d !in 0..9) return false
            port = port * 10 + d
        }
        if (port !in 1..65535) return false
    }
    return true
}

private fun isValidAsciiHostOrIpv4(s: String, start: Int, end: Int): Boolean {
    val len = end - start
    if (len !in 1..253 || s[start] == '.' || s[end - 1] == '.' || s[start] == '-' || s[end - 1] == '-') return false
    var labelLen = 0
    var labelStart = start
    var allDigitsOrDots = true
    for (i in start until end) {
        val c = s[i]
        if (c == '.') {
            if (labelLen !in 1..63 || s[labelStart] == '-' || s[i - 1] == '-') return false
            labelLen = 0; labelStart = i + 1
        } else {
            if (c !in '0'..'9') allDigitsOrDots = false
            if (!(c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '-')) return false
            labelLen++
        }
    }
    if (labelLen !in 1..63 || s[labelStart] == '-' || s[end - 1] == '-') return false
    if (allDigitsOrDots) return isValidIpv4Slice(s, start, end)
    return true
}

private fun isValidIpv4Slice(s: String, start: Int, end: Int): Boolean {
    var octets = 0; var acc = 0; var digits = 0; var nonZero = false
    for (i in start..end) {
        if (i == end || s[i] == '.') {
            if (digits !in 1..3 || (digits > 1 && s[i - digits] == '0') || acc !in 0..255) return false
            if (acc > 0) nonZero = true
            octets++; acc = 0; digits = 0
        } else {
            val d = s[i] - '0'
            if (d !in 0..9) return false
            acc = acc * 10 + d; digits++
        }
    }
    return octets == 4 && nonZero
}

private fun isValidIpv6AuthorityHost(s: String, start: Int, end: Int): Boolean {
    val host = s.substring(start, end)
    if (host.length !in 2..45 || !host.contains(':')) return false
    val dc = host.indexOf("::")
    if (dc >= 0 && host.indexOf("::", dc + 2) >= 0) return false
    if (dc < 0 && (host.startsWith(':') || host.endsWith(':'))) return false
    if (dc > 0 && host.startsWith(':')) return false
    if (dc >= 0 && dc + 2 < host.length && host.endsWith(':')) return false
    var groups = 0; var nonZero = false
    val parts = if (dc >= 0) {
        val left = if (dc == 0) emptyList() else host.substring(0, dc).split(':')
        val right = if (dc + 2 == host.length) emptyList() else host.substring(dc + 2).split(':')
        left + right
    } else host.split(':')
    for (idx in parts.indices) {
        val p = parts[idx]
        if (p.isEmpty()) return false
        if (p.contains('.')) {
            if (idx != parts.lastIndex || !isValidIpv4Slice(p, 0, p.length)) return false
            groups += 2; nonZero = true
        } else {
            if (p.length !in 1..4) return false
            for (ch in p) {
                if (!(ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F')) return false
                if (ch != '0') nonZero = true
            }
            groups++
        }
    }
    return nonZero && (if (dc >= 0) groups in 1..7 else groups == 8)
}

internal fun formatQuickWebRemoteSubtitle(enabled: Boolean, url: String, pin: String, startError: String): String = when {
    !enabled -> "Выключен"
    startError.isNotBlank() -> "Ошибка: $startError"
    !isWebRemoteUrlOnline(url) -> "Нет сети (подключите Wi-Fi)"
    else -> {
        val s = url.trim()
        val cut = s.indexOfAny(charArrayOf('?', '#'))
        val cleanUrl = if (cut >= 0) s.substring(0, cut) else s
        val cleanPin = pin.trim()
        val pFmt = if (cleanPin.length == 6 && cleanPin.all { it in '0'..'9' }) "${cleanPin.substring(0, 3)} ${cleanPin.substring(3)}" else cleanPin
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

    fun cancelSave(): Boolean {
        if (dailySaveState != 1) return false
        dailyGen++; dailySaveState = 0
        return true
    }

    fun saveDaily(invokeSave: ((Boolean) -> Unit) -> Unit, onUiUpdate: (Boolean) -> Unit): Boolean {
        if (dailySaveState != 0) return false
        dailySaveState = 1
        val gen = ++dailyGen
        var callbackDelivered = false
        try {
            invokeSave { ok ->
                if (gen != dailyGen || dailySaveState != 1) return@invokeSave
                callbackDelivered = true
                dailySaveState = if (ok) 2 else 0
                onUiUpdate(ok)
            }
        } catch (t: Throwable) {
            if (!callbackDelivered && gen == dailyGen && dailySaveState == 1) dailySaveState = 0
            throw t
        }
        return true
    }
}
