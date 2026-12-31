package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.will.ambienthome.model.AmbientOverlayData
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dedicated HWC SurfaceView for static wallpapers and 1x/min Ambient clock ticks (0% GPU in idle).
 * Lifecycle-clean callback registration, single startup render (no surfaceCreated+surfaceChanged duplicate),
 * and aspect-preserving center-crop blit with pre-allocated Rects.
 */
class WallpaperSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    internal companion object {
        const val TAG = "AmbientHome"
        const val MAX_LOCK_RETRIES = 3
        const val LOCK_RETRY_DELAY_MS = 32L
        const val CC_BY_40_URI = "https://creativecommons.org/licenses/by/4.0/"
        const val CC_BY_SA_40_URI = "https://creativecommons.org/licenses/by-sa/4.0/"
        const val CC_MOD_NOTICE = "Cropped to 16:9 & dimmed for TV"

        private val CC_VERSION_RE = Regex("\\bcc[-\\s]+(by(?:-sa|-nc-sa|-nc-nd|-nc|-nd)?|0)(?:[-\\s/]+(1\\.0|2\\.0|2\\.5|3\\.0|4\\.0))?(?![0-9.])")

        internal fun isCreativeCommonsCaption(caption: String): Boolean {
            if (caption.isBlank()) return false
            val lc = caption.lowercase(Locale.ROOT)
            return lc.contains("cc by") || lc.contains("cc-by") || lc.contains("cc0") ||
                lc.contains("creativecommons.org") || lc.contains("wikimedia.org")
        }

        internal fun resolveCreativeCommonsLicenseUri(caption: String): String {
            val lc = caption.lowercase(Locale.ROOT)
            if (lc.contains("https://creativecommons.org/") || lc.contains("http://creativecommons.org/")) return ""
            if (lc.contains("cc0")) {
                return if (lc.contains("1.0") || !Regex("\\bcc0[-\\s/]+[0-9]").containsMatchIn(lc)) "https://creativecommons.org/publicdomain/zero/1.0/" else ""
            }
            val m = CC_VERSION_RE.find(lc) ?: return ""
            val kind = m.groupValues[1]
            if (kind == "0") return "https://creativecommons.org/publicdomain/zero/1.0/"
            val ver = m.groupValues[2]
            if (ver.isEmpty()) return ""
            return "https://creativecommons.org/licenses/$kind/$ver/"
        }

        internal fun formatCreativeCommonsAttribution(caption: String): String {
            val clean = caption.trim()
            if (!isCreativeCommonsCaption(clean)) return ""
            val uri = resolveCreativeCommonsLicenseUri(clean)
            val lc = clean.lowercase(Locale.ROOT)
            val hasMod = lc.contains("cropped") || lc.contains("modified") || lc.contains("dimmed")
            return buildString(clean.length + 96) {
                append(clean)
                if (uri.isNotEmpty()) { append(" · "); append(uri) }
                if (!hasMod) { append(" · Modified: "); append(CC_MOD_NOTICE) }
            }
        }

        internal fun splitAttributionLines(notice: String): Pair<String, String> {
            val modIdx = notice.indexOf(" · https://creativecommons.org/").takeIf { it > 0 }
                ?: notice.indexOf(" (https://creativecommons.org/").takeIf { it > 0 }
                ?: notice.indexOf(" · CC BY", ignoreCase = true).takeIf { it > 0 }
                ?: notice.indexOf(" (CC BY", ignoreCase = true).takeIf { it > 0 }
            if (modIdx == null) return notice to ""
            val line1 = notice.substring(0, modIdx).trim()
            val line2 = notice.substring(modIdx).removePrefix(" ·").trim()
            return line1 to line2
        }

        internal fun fitAttributionTitlePreservingAuthor(line1: String, paint: Paint, maxWidthPx: Float): String {
            if (!maxWidthPx.isFinite() || maxWidthPx <= 0f || paint.measureText(line1) <= maxWidthPx) return line1
            val authorSep = line1.indexOf(" · ©").takeIf { it > 0 } ?: line1.indexOf(" (©").takeIf { it > 0 }
            if (authorSep != null) {
                val authorTail = line1.substring(authorSep)
                val tailW = paint.measureText(authorTail)
                if (tailW < maxWidthPx) {
                    val shortTitle = UiVectorIcons.ellipsize(line1.substring(0, authorSep).trim(), paint, (maxWidthPx - tailW).coerceAtLeast(16f))
                    return shortTitle + authorTail
                }
                return authorTail.removePrefix(" · ").trim()
            }
            return line1
        }
    }

    private val blitPaint = Paint()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val attrBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val attrTextPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val attrRect = RectF()
    private val attrFm = Paint.FontMetrics()
    private val clockRenderer = AmbientClockRenderer()

    private var currentBitmap: Bitmap? = null
    private var wallpaperAttributionCaption: String = ""
    private var hasExplicitWallpaperCaption: Boolean = false
    private var softwareBoundTarget: Any? = null
    private var surfaceReady: Boolean = false
    private var surfaceSized: Boolean = false
    private var callbackRegistered: Boolean = false
    private var lastRenderedW: Int = 0
    private var lastRenderedH: Int = 0
    private var contentDirty: Boolean = true
    private var lockRetryCount: Int = 0
    private var lockRetryScheduled: Boolean = false
    internal var holderOverride: SurfaceHolder? = null
    internal var retryPoster: ((Runnable, Long) -> Boolean)? = null
    private val lockRetryTask = Runnable {
        lockRetryScheduled = false
        if (surfaceReady && contentDirty) renderNow()
    }

    private var ambientActive: Boolean = false
    private var ambientTime: String = ""
    private var ambientDate: String = ""
    private var ambientTick: Int = 0
    private var overlay: AmbientOverlayData = AmbientOverlayData()
    var blackoutBrightnessPreset: Int = AmbientClockRenderer.BLACKOUT_BRIGHTNESS_DIM
        private set

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        setZOrderOnTop(false)
        holder.setFormat(PixelFormat.RGBX_8888)
        registerCallback()
    }

    fun setWallpaper(bmp: Bitmap) = setWallpaper(bmp, null)

    fun setWallpaper(bmp: Bitmap, attributionCaption: String?) {
        if (bmp.isRecycled) return
        applyWallpaperState(bmp, attributionCaption)
    }

    internal fun applyWallpaperState(bmp: Bitmap?, attributionCaption: String?) {
        currentBitmap = bmp
        if (attributionCaption != null) {
            wallpaperAttributionCaption = attributionCaption
            hasExplicitWallpaperCaption = true
            val curOv = (overlay as AmbientOverlayData?) ?: AmbientOverlayData()
            overlay = curOv.copy(caption = attributionCaption)
        }
        contentDirty = true
        lockRetryCount = 0
        if (surfaceReady && (surfaceSized || (lastRenderedW > 0 && lastRenderedH > 0))) {
            renderNow()
        }
    }

    fun release() {
        cancelLockRetry()
        unregisterCallback()
        surfaceReady = false
        surfaceSized = false
        softwareBoundTarget = null
        lastRenderedW = 0
        lastRenderedH = 0
        contentDirty = true
        currentBitmap = null
        wallpaperAttributionCaption = ""
        hasExplicitWallpaperCaption = false
    }

    private fun effectiveCaption(ov: AmbientOverlayData? = overlay, active: Boolean = ambientActive): String {
        val wpCap = (wallpaperAttributionCaption as String?).orEmpty()
        val ovCap = ov?.caption.orEmpty()
        return if (!active) wpCap.ifBlank { if (hasExplicitWallpaperCaption) "" else ovCap }
        else ovCap.ifBlank { wpCap }
    }

    fun setAmbientClock(
        active: Boolean,
        time: String,
        date: String,
        tickCount: Int,
        overlayData: AmbientOverlayData = overlay
    ) = setAmbientClock(active, time, date, tickCount, overlayData, blackoutBrightnessPreset)

    fun setAmbientClock(
        active: Boolean,
        time: String,
        date: String,
        tickCount: Int,
        overlayData: AmbientOverlayData,
        blackoutPreset: Int
    ) {
        val nextPreset = blackoutPreset.coerceIn(0, 2)
        val presetChanged = blackoutBrightnessPreset != nextPreset
        val trueBlackNow = overlayData.blackout && nextPreset == AmbientClockRenderer.BLACKOUT_BRIGHTNESS_TRUE_BLACK
        val clockVisible = (overlayData.showClock || overlayData.blackout) && !trueBlackNow
        val effCap = effectiveCaption(overlayData, active)
        val captionVisible = !overlayData.blackout && effCap.isNotBlank()
        val prevHomeAttr = if (!ambientActive) formatCreativeCommonsAttribution(effectiveCaption(overlay, ambientActive)) else ""
        val nextHomeAttr = if (!active) formatCreativeCommonsAttribution(effCap) else ""
        val changed = ambientActive != active ||
            (!active && prevHomeAttr != nextHomeAttr) ||
            (active && (overlay != overlayData || (overlayData.blackout && presetChanged))) ||
            (active && clockVisible && (ambientTime != time || ambientDate != date || ambientTick != tickCount)) ||
            (active && !clockVisible && captionVisible && ambientTick != tickCount)
        ambientActive = active
        ambientTime = time
        ambientDate = date
        ambientTick = tickCount
        overlay = overlayData
        blackoutBrightnessPreset = nextPreset
        if (changed) {
            contentDirty = true
            lockRetryCount = 0
            if (surfaceReady && (surfaceSized || (lastRenderedW > 0 && lastRenderedH > 0))) {
                renderNow()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerCallback()
    }

    override fun onDetachedFromWindow() {
        cancelLockRetry()
        unregisterCallback()
        surfaceReady = false
        surfaceSized = false
        softwareBoundTarget = null
        lastRenderedW = 0
        lastRenderedH = 0
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        softwareBoundTarget = null
        contentDirty = true
        lockRetryCount = 0
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surfaceReady = true
        surfaceSized = true
        if (contentDirty || width != lastRenderedW || height != lastRenderedH) {
            contentDirty = true
            lockRetryCount = 0
            renderNow()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelLockRetry()
        surfaceReady = false
        surfaceSized = false
        softwareBoundTarget = null
        lastRenderedW = 0
        lastRenderedH = 0
    }

    internal fun shouldScheduleLockRetry(ready: Boolean, dirty: Boolean, retries: Int, scheduled: Boolean): Boolean =
        ready && dirty && !scheduled && retries in 0 until MAX_LOCK_RETRIES

    private fun scheduleLockRetry() {
        if (!shouldScheduleLockRetry(surfaceReady, contentDirty, lockRetryCount, lockRetryScheduled)) return
        lockRetryCount++
        lockRetryScheduled = true
        val posted = retryPoster?.invoke(lockRetryTask, LOCK_RETRY_DELAY_MS) ?: postDelayed(lockRetryTask, LOCK_RETRY_DELAY_MS)
        if (!posted) {
            lockRetryScheduled = false
        }
    }

    private fun cancelLockRetry() {
        if (lockRetryScheduled) {
            try { removeCallbacks(lockRetryTask) } catch (_: Exception) {}
            lockRetryScheduled = false
        }
        lockRetryCount = 0
    }

    private fun registerCallback() {
        if (!callbackRegistered) {
            holder.addCallback(this)
            callbackRegistered = true
        }
    }

    private fun unregisterCallback() {
        if (callbackRegistered) {
            holder.removeCallback(this)
            callbackRegistered = false
        }
    }

    internal fun lockSurfaceCanvas(holder: SurfaceHolder): Canvas? {
        val target: Any = (try { holder.surface } catch (_: Exception) { null }) ?: holder
        if (softwareBoundTarget !== target) {
            val hw = try {
                holder.lockHardwareCanvas()
            } catch (e: Exception) {
                logWarn("WallpaperSurfaceView.lockHardwareCanvas failed, falling back to software", e)
                null
            }
            if (hw != null) return hw
        }
        val sw = try {
            holder.lockCanvas()
        } catch (e: Exception) {
            logWarn("WallpaperSurfaceView.lockCanvas failed", e)
            null
        }
        if (sw != null) softwareBoundTarget = target
        return sw
    }

    private fun logWarn(msg: String, t: Throwable) {
        try { Log.w(TAG, msg, t) } catch (_: Exception) {}
    }

    private fun renderNow() {
        if (!surfaceReady) return
        val h = holderOverride ?: holder
        val surface = try { h.surface } catch (e: Exception) { logWarn("WallpaperSurfaceView.getSurface failed", e); null }
        if (surface == null || !surface.isValid) {
            scheduleLockRetry()
            return
        }
        val canvas = lockSurfaceCanvas(h)
        if (canvas == null) {
            scheduleLockRetry()
            return
        }
        var drawnW = 0
        var drawnH = 0
        var drawOk = false
        try {
            drawnW = canvas.width
            drawnH = canvas.height
            drawBackground(canvas)
            val rawCap = effectiveCaption(overlay)
            val ccNotice = formatCreativeCommonsAttribution(rawCap)
            if (ambientActive) {
                val ambOverlay = if (ccNotice.isNotEmpty()) overlay.copy(caption = "") else overlay
                if ((ambOverlay.showClock || ambOverlay.blackout) && ambientTime.isNotEmpty()) {
                    clockRenderer.draw(canvas, ambientTime, ambientDate, ambientTick, ambOverlay, blackoutBrightnessPreset)
                } else if (!ambOverlay.blackout && ambOverlay.caption.isNotBlank()) {
                    clockRenderer.drawCaptionOnly(canvas, ambOverlay, ambientTick)
                }
                if (!overlay.blackout && ccNotice.isNotEmpty()) {
                    val corner = ((ambientTick.coerceAtLeast(0)) / 15) % 4
                    drawCcAttributionBadge(canvas, ccNotice, corner, isHome = false)
                }
            } else if (ccNotice.isNotEmpty()) {
                drawCcAttributionBadge(canvas, ccNotice, clockCorner = 0, isHome = true)
            }
            drawOk = true
        } catch (e: Exception) {
            logWarn("WallpaperSurfaceView.renderNow draw failed", e)
            try {
                canvas.drawColor(if (ambientActive && overlay.blackout) 0xFF000000.toInt() else 0xFF0A1018.toInt())
            } catch (_: Exception) {}
        } finally {
            var posted = false
            try {
                h.unlockCanvasAndPost(canvas)
                posted = true
            } catch (e: Exception) {
                logWarn("WallpaperSurfaceView.unlockCanvasAndPost failed", e)
            }
            if (drawOk && posted) {
                contentDirty = false
                lastRenderedW = drawnW
                lastRenderedH = drawnH
                cancelLockRetry()
            } else if (surfaceReady) {
                contentDirty = true
                scheduleLockRetry()
            }
        }
    }

    private fun drawBackground(canvas: Canvas) {
        if (ambientActive && overlay.blackout) {
            canvas.drawColor(0xFF000000.toInt())
            return
        }
        val bmp = currentBitmap
        val cw = canvas.width
        val ch = canvas.height
        if (bmp != null && !bmp.isRecycled && cw > 0 && ch > 0 && bmp.width > 0 && bmp.height > 0) {
            val bw = bmp.width
            val bh = bmp.height
            if (bw == cw && bh == ch) {
                canvas.drawBitmap(bmp, 0f, 0f, blitPaint)
            } else {
                computeCenterCrop(bw, bh, cw, ch, srcRect)
                dstRect.left = 0; dstRect.top = 0; dstRect.right = cw; dstRect.bottom = ch
                canvas.drawBitmap(bmp, srcRect, dstRect, scalePaint)
            }
        } else {
            canvas.drawColor(0xFF0A1018.toInt())
        }
    }

    private fun drawCcAttributionBadge(canvas: Canvas, notice: String, clockCorner: Int, isHome: Boolean) {
        val cw = canvas.width; val ch = canvas.height
        if (cw <= 0 || ch <= 0) return
        val safe = UiDesignSpec.safeRect(cw, ch)
        if (safe.isEmpty) return
        val u = min(ch / 1080f, cw / 1280f).coerceAtLeast(0.5f)
        attrTextPaint.textSize = (if (isHome) 13.5f else 15f) * u
        attrTextPaint.textAlign = Paint.Align.LEFT
        val padX = 14f * u; val padY = 6f * u
        val maxBoxW = (safe.width * (if (isHome) 0.56f else 0.62f)).coerceAtLeast(80f * u)
        val maxTextW = (maxBoxW - padX * 2f).coerceAtLeast(40f * u)
        val (rawL1, rawL2) = splitAttributionLines(notice)
        val l1 = fitAttributionTitlePreservingAuthor(rawL1, attrTextPaint, maxTextW)
        val l2 = rawL2
        val w1 = attrTextPaint.measureText(l1)
        val w2 = if (l2.isNotEmpty()) attrTextPaint.measureText(l2) else 0f
        if (maxOf(w1, w2) > maxTextW) {
            val scale = (maxTextW / maxOf(w1, w2).coerceAtLeast(1f)).coerceIn(0.55f, 1f)
            attrTextPaint.textSize = attrTextPaint.textSize * scale
        }
        val fm1 = attrTextPaint.measureText(l1)
        val fm2 = if (l2.isNotEmpty()) attrTextPaint.measureText(l2) else 0f
        attrTextPaint.getFontMetrics(attrFm)
        val lineH = (attrFm.descent - attrFm.ascent).coerceAtLeast(12f * u)
        val lines = if (l2.isNotEmpty()) 2 else 1
        val boxW = (maxOf(fm1, fm2) + padX * 2f).coerceAtMost(safe.width)
        val boxH = (lineH * lines + padY * 2f + (if (lines == 2) 2f * u else 0f)).coerceAtMost(safe.height)
        val rightSide = isHome || clockCorner != 3
        val left = if (rightSide) safe.right - boxW else safe.left
        val top = if (isHome) (safe.top + 68f * u).coerceAtMost((safe.bottom - boxH).coerceAtLeast(safe.top))
        else (safe.bottom - boxH).coerceAtLeast(safe.top)
        attrRect.set(left, top, left + boxW, top + boxH)
        attrBgPaint.color = if (isHome) 0xA8080C12.toInt() else UiDesignSpec.AMBIENT_CAPTION_BG
        canvas.drawRoundRect(attrRect, 10f * u, 10f * u, attrBgPaint)
        attrTextPaint.color = if (isHome) 0xD4FFFFFF.toInt() else UiDesignSpec.AMBIENT_CAPTION_TEXT
        val base1 = top + padY - attrFm.ascent
        canvas.drawText(l1, left + padX, base1, attrTextPaint)
        if (l2.isNotEmpty()) canvas.drawText(l2, left + padX, base1 + lineH + 2f * u, attrTextPaint)
    }

    private fun computeCenterCrop(srcW: Int, srcH: Int, dstW: Int, dstH: Int, out: Rect) {
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()
        if (srcAspect > dstAspect) {
            val cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
            val left = (srcW - cropW) / 2
            out.left = left; out.top = 0; out.right = left + cropW; out.bottom = srcH
        } else {
            val cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
            val top = (srcH - cropH) / 2
            out.left = 0; out.top = top; out.right = srcW; out.bottom = top + cropH
        }
    }
}
