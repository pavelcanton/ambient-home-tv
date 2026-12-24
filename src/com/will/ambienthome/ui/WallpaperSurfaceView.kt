package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.will.ambienthome.model.AmbientOverlayData
import kotlin.math.roundToInt

/**
 * Dedicated HWC SurfaceView for static wallpapers and 1x/min Ambient clock ticks (0% GPU in idle).
 * Lifecycle-clean callback registration, single startup render (no surfaceCreated+surfaceChanged duplicate),
 * and aspect-preserving center-crop blit with pre-allocated Rects.
 */
class WallpaperSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    private companion object {
        const val TAG = "AmbientHome"
        const val MAX_LOCK_RETRIES = 3
        const val LOCK_RETRY_DELAY_MS = 32L
    }

    private val blitPaint = Paint()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val clockRenderer = AmbientClockRenderer()

    private var currentBitmap: Bitmap? = null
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

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        setZOrderOnTop(false)
        holder.setFormat(PixelFormat.RGBX_8888)
        registerCallback()
    }

    fun setWallpaper(bmp: Bitmap) {
        if (bmp.isRecycled) return
        val prev = currentBitmap
        currentBitmap = bmp
        contentDirty = true
        lockRetryCount = 0
        if (surfaceReady && (surfaceSized || (lastRenderedW > 0 && lastRenderedH > 0))) {
            renderNow()
        }
        if (prev != null && prev !== bmp && !prev.isRecycled) {
            prev.recycle()
        }
    }

    fun release() {
        cancelLockRetry()
        unregisterCallback()
        surfaceReady = false
        surfaceSized = false
        lastRenderedW = 0
        lastRenderedH = 0
        contentDirty = true
        val prev = currentBitmap
        currentBitmap = null
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
    }

    fun setAmbientClock(
        active: Boolean,
        time: String,
        date: String,
        tickCount: Int,
        overlayData: AmbientOverlayData = overlay
    ) {
        val clockVisible = overlayData.showClock || overlayData.blackout
        val captionVisible = !overlayData.blackout && overlayData.caption.isNotBlank()
        val changed = ambientActive != active ||
            (active && overlay != overlayData) ||
            (active && clockVisible && (ambientTime != time || ambientDate != date || ambientTick != tickCount)) ||
            (active && !clockVisible && captionVisible && ambientTick != tickCount)
        ambientActive = active
        ambientTime = time
        ambientDate = date
        ambientTick = tickCount
        overlay = overlayData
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
        lastRenderedW = 0
        lastRenderedH = 0
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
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
        val hw = try {
            holder.lockHardwareCanvas()
        } catch (e: Exception) {
            logWarn("WallpaperSurfaceView.lockHardwareCanvas failed, falling back to software", e)
            null
        }
        if (hw != null) return hw
        return try {
            holder.lockCanvas()
        } catch (e: Exception) {
            logWarn("WallpaperSurfaceView.lockCanvas failed", e)
            null
        }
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
            if (ambientActive) {
                if ((overlay.showClock || overlay.blackout) && ambientTime.isNotEmpty()) {
                    clockRenderer.draw(canvas, ambientTime, ambientDate, ambientTick, overlay)
                } else if (!overlay.blackout && overlay.caption.isNotBlank()) {
                    clockRenderer.drawCaptionOnly(canvas, overlay, ambientTick)
                }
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
