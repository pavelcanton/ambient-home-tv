package com.will.ambienthome.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.NowPlayingState
import kotlin.math.roundToInt

/**
 * Renders Home widgets with pre-baked obsidian glass frames (0 per-frame HWUI SDF shaders, 0 steady-state allocs):
 * 1) Now Playing card (Open / Play-Pause / Next, Canvas vector glyphs, left accent bar, 7.04:1 subtitle);
 * 2) Collision-free ellipsized Countdown Banner (sleep warning / cold-boot auto-launch).
 * Geometry is computed via UiDesignSpec in both draw() and hitTestMedia().
 */
internal class HomeWidgetsRenderer(
    private val surfaceCache: HomeSurfaceCache,
    private val tfLight: Typeface,
    private val tfMedium: Typeface
) {

    private val bmpPaint = Paint()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val tmpFm = Paint.FontMetrics()
    private val tmpRect = RectF()

    private var cachedNpLayout: UiDesignSpec.NowPlayingLayoutSpec = UiDesignSpec.computeNowPlayingLayout(0, 0)
    private var lastNpLayoutW: Int = -1
    private var lastNpLayoutH: Int = -1

    private var cachedTitle: String = ""
    private var cachedSubtitle: String = ""
    private var lastTitleRaw: String = ""
    private var lastSubRaw: String = ""
    private var lastNpU: Float = 0f
    private var lastNpMaxW: Float = 0f

    private var cachedBannerRect: UiDesignSpec.RectSpec = UiDesignSpec.RectSpec.EMPTY
    private var cachedBannerText: String = ""
    private var lastBannerRaw: String = ""
    private var lastBannerW: Int = -1
    private var lastBannerH: Int = -1
    private var lastBannerMode: HomeMode? = null
    private var lastBannerClockX: Float = -1f
    private var lastBannerHasNp: Boolean = false
    private var lastBannerU: Float = 0f

    fun draw(canvas: Canvas, frame: HomeRenderFrame, u: Float, clockRightX: Float) {
        if (frame.width <= 0 || frame.height <= 0 || !u.isFinite() || u <= 0f) return
        val safeClockRightX = if (clockRightX.isFinite() && clockRightX >= 0f) clockRightX else 0f
        val np = if (frame.nav.mode == HomeMode.DOCK) frame.nowPlaying else null
        if (np != null) {
            drawNowPlayingCard(canvas, frame.width, frame.height, np, frame.nav, frame.chromeAlpha, frame.nightActive, u)
        }
        val banner = frame.countdownBanner
        if (banner.isNotEmpty()) {
            drawCountdownBanner(canvas, banner, frame.countdownProgress, frame.width, frame.height, frame.nav.mode, safeClockRightX, np != null, frame.chromeAlpha, u)
        }
    }

    fun hitTestMedia(x: Float, y: Float, frame: HomeRenderFrame): HomeHitTarget? {
        if (frame.nowPlaying == null || frame.nav.mode != HomeMode.DOCK) return null
        if (!x.isFinite() || !y.isFinite()) return null
        val layout = getNowPlayingLayout(frame.width, frame.height)
        val plan = planNowPlayingDraw(layout, inMedia = false, mediaFocus = -1)
        if (!plan.drawCard || !layout.cardRect.contains(x, y)) return null
        return when {
            plan.drawNext && layout.nextRect.contains(x, y) -> HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_NEXT)
            plan.drawPlay && layout.playRect.contains(x, y) -> HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_PLAY_PAUSE)
            else -> HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_OPEN)
        }
    }

    private fun getNowPlayingLayout(w: Int, h: Int): UiDesignSpec.NowPlayingLayoutSpec {
        if (lastNpLayoutW != w || lastNpLayoutH != h) {
            cachedNpLayout = UiDesignSpec.computeNowPlayingLayout(w, h)
            lastNpLayoutW = w
            lastNpLayoutH = h
        }
        return cachedNpLayout
    }

    private fun drawNowPlayingCard(
        c: Canvas,
        w: Int,
        h: Int,
        np: NowPlayingState,
        nav: HomeNavigation.NavState,
        alpha: Int,
        nightActive: Boolean,
        u: Float
    ) {
        val layout = getNowPlayingLayout(w, h)
        val inMedia = nav.row == HomeNavigation.ROW_MEDIA
        val plan = planNowPlayingDraw(layout, inMedia, nav.mediaFocus)
        if (!plan.drawCard) return
        val openFocused = inMedia && nav.mediaFocus == HomeNavigation.MEDIA_BTN_OPEN

        val cardBmp = surfaceCache.nowPlayingCard(
            layout.cardRect.width.roundToInt(),
            layout.cardRect.height.roundToInt(),
            openFocused,
            np.isPlaying,
            u,
            nightActive
        )
        val safeAlpha = alpha.coerceIn(0, 255)
        bmpPaint.alpha = safeAlpha
        c.drawBitmap(cardBmp, layout.cardRect.left, layout.cardRect.top, bmpPaint)

        val textLeft = layout.cardRect.left + 24f * u
        val rawAvail = layout.openRect.right - textLeft - 10f * u
        if (!layout.openRect.isEmpty && layout.cardRect.height >= 24f * u && rawAvail >= 24f * u) {
            drawNowPlayingText(c, np, textLeft, layout.cardRect.top, layout.cardRect.height, rawAvail, safeAlpha, nightActive, u)
        }

        val playKind = if (np.isPlaying) 1 else 0
        val playFocused = inMedia && nav.mediaFocus == HomeNavigation.MEDIA_BTN_PLAY_PAUSE
        val nextFocused = inMedia && nav.mediaFocus == HomeNavigation.MEDIA_BTN_NEXT
        if (plan.drawHaloFor == HomeNavigation.MEDIA_BTN_PLAY_PAUSE || plan.drawHaloFor == HomeNavigation.MEDIA_BTN_NEXT) {
            val targetRect = if (plan.drawHaloFor == HomeNavigation.MEDIA_BTN_PLAY_PAUSE) layout.playRect else layout.nextRect
            val haloPx = targetRect.width.roundToInt().coerceAtLeast(8)
            val halo = surfaceCache.topButtonFocusHalo(haloPx, haloPx, u)
            val pad = surfaceCache.topHaloPadPx
            c.drawBitmap(halo, targetRect.left - pad, targetRect.top - pad, bmpPaint)
        }
        if (plan.drawPlay) {
            val playPx = layout.playRect.width.roundToInt().coerceAtLeast(8)
            val playBmp = surfaceCache.mediaButton(playKind, playFocused, playPx, u)
            c.drawBitmap(playBmp, layout.playRect.left, layout.playRect.top, bmpPaint)
        }
        if (plan.drawNext) {
            val nextPx = layout.nextRect.width.roundToInt().coerceAtLeast(8)
            val nextBmp = surfaceCache.mediaButton(2, nextFocused, nextPx, u)
            c.drawBitmap(nextBmp, layout.nextRect.left, layout.nextRect.top, bmpPaint)
        }
        bmpPaint.alpha = 255
    }

    private fun drawNowPlayingText(
        c: Canvas,
        np: NowPlayingState,
        x: Float,
        cardTop: Float,
        cardH: Float,
        maxW: Float,
        alpha: Int,
        nightActive: Boolean,
        u: Float
    ) {
        if (!maxW.isFinite() || maxW < 24f * u) return
        val safeAlpha = alpha.coerceIn(0, 255)
        val noteSlotW = 18f * u
        val subMaxW = (maxW - noteSlotW).coerceAtLeast(0f)
        textPaint.fontFeatureSettings = null
        if (lastTitleRaw != np.displayTitle || lastSubRaw != np.displaySubtitle || lastNpU != u || lastNpMaxW != maxW) {
            textPaint.typeface = tfMedium
            textPaint.textSize = 20.5f * u
            cachedTitle = UiVectorIcons.ellipsize(np.displayTitle, textPaint, maxW)
            textPaint.typeface = tfLight
            textPaint.textSize = 16f * u
            cachedSubtitle = if (subMaxW > 0f) UiVectorIcons.ellipsize(np.displaySubtitle, textPaint, subMaxW) else ""
            lastTitleRaw = np.displayTitle
            lastSubRaw = np.displaySubtitle
            lastNpU = u
            lastNpMaxW = maxW
        }

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = tfMedium
        textPaint.textSize = 20.5f * u
        val titleBaseCol = when {
            np.isPlaying && nightActive -> UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT
            np.isPlaying -> UiDesignSpec.NOW_PLAYING_TITLE
            nightActive -> 0xDCECDDC8.toInt()
            else -> 0xDCE2E8F0.toInt()
        }
        textPaint.color = UiVectorIcons.scaleAlpha(titleBaseCol, safeAlpha)
        textPaint.getFontMetrics(tmpFm)
        val titleCy = cardTop + cardH * 0.34f
        c.drawText(cachedTitle, x, titleCy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)

        val subCy = cardTop + cardH * 0.70f
        val subBaseCol = when {
            np.isPlaying && nightActive -> UiDesignSpec.NOW_PLAYING_SUB_NIGHT
            np.isPlaying -> UiDesignSpec.NOW_PLAYING_SUB
            nightActive -> 0xD8E2D2BC.toInt()
            else -> 0xD8CBD5E1.toInt()
        }
        val subCol = UiVectorIcons.scaleAlpha(subBaseCol, safeAlpha)
        UiVectorIcons.drawMusicNote(c, x + 5.5f * u, subCy, 6.2f * u, subCol, fillPaint, strokePaint)
        if (cachedSubtitle.isNotEmpty()) {
            textPaint.typeface = tfLight
            textPaint.textSize = 16f * u
            textPaint.color = subCol
            textPaint.getFontMetrics(tmpFm)
            c.drawText(cachedSubtitle, x + noteSlotW, subCy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
        }
    }

    private fun drawCountdownBanner(
        c: Canvas,
        rawText: String,
        progress: Float,
        w: Int,
        h: Int,
        mode: HomeMode,
        clockRightX: Float,
        hasNowPlaying: Boolean,
        alpha: Int,
        u: Float
    ) {
        if (lastBannerRaw != rawText || lastBannerW != w || lastBannerH != h ||
            lastBannerMode != mode || lastBannerClockX != clockRightX ||
            lastBannerHasNp != hasNowPlaying || lastBannerU != u
        ) {
            textPaint.typeface = tfMedium
            textPaint.textSize = 20.5f * u
            try {
                textPaint.fontFeatureSettings = "tnum"
                val rawW = textPaint.measureText(rawText)
                val rect = UiDesignSpec.computeCountdownBannerRect(w, h, mode, rawW, clockRightX, hasNowPlaying)
                val maxTextW = (rect.width - 40f * u).coerceAtLeast(minOf(16f * u, rect.width)).coerceIn(0f, rect.width)
                cachedBannerRect = rect
                cachedBannerText = if (rect.isEmpty || maxTextW <= 0f) "" else {
                    val fit = UiVectorIcons.ellipsize(rawText, textPaint, maxTextW)
                    if (textPaint.measureText(fit) <= rect.width + 0.01f) fit else ""
                }
            } finally {
                textPaint.fontFeatureSettings = null
            }
            lastBannerRaw = rawText; lastBannerW = w; lastBannerH = h
            lastBannerMode = mode; lastBannerClockX = clockRightX; lastBannerHasNp = hasNowPlaying; lastBannerU = u
        }
        val rect = cachedBannerRect
        if (rect.isEmpty || rect.width < 16f || rect.height < 16f) return
        val safeAlpha = alpha.coerceIn(0, 255)
        val glass = surfaceCache.countdownBannerGlass(rect.width.roundToInt(), rect.height.roundToInt(), u)
        bmpPaint.alpha = safeAlpha
        c.drawBitmap(glass, rect.left, rect.top, bmpPaint)
        bmpPaint.alpha = 255

        val clampedProgress = clampCountdownProgress(progress)
        if (clampedProgress > 0f) {
            val barPad = rect.height * 0.48f
            val barW = (rect.width - barPad * 2f).coerceAtLeast(0f) * clampedProgress
            if (barW > 1f) {
                fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.COUNTDOWN_STROKE, safeAlpha)
                tmpRect.set(rect.left + barPad, rect.bottom - 5.5f * u, rect.left + barPad + barW, rect.bottom - 2.5f * u)
                c.drawRoundRect(tmpRect, 1.5f * u, 1.5f * u, fillPaint)
            }
        }
        if (cachedBannerText.isEmpty()) return
        textPaint.typeface = tfMedium
        textPaint.textSize = 20.5f * u
        try {
            textPaint.fontFeatureSettings = "tnum"
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.COUNTDOWN_TEXT, safeAlpha)
            textPaint.getFontMetrics(tmpFm)
            c.drawText(cachedBannerText, rect.centerX, rect.centerY - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
        } finally {
            textPaint.fontFeatureSettings = null
        }
    }
}
