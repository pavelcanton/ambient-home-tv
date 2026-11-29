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
    }

    private val blitPaint = Paint()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val clockRenderer = AmbientClockRenderer()

    private var currentBitmap: Bitmap? = null
    private var surfaceReady: Boolean = false
    private var callbackRegistered: Boolean = false
    private var lastRenderedW: Int = 0
    private var lastRenderedH: Int = 0
    private var contentDirty: Boolean = true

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
        val prev = currentBitmap
        currentBitmap = bmp
        contentDirty = true
        if (surfaceReady && lastRenderedW > 0 && lastRenderedH > 0) {
            renderNow()
        }
        if (prev != null && prev !== bmp && !prev.isRecycled) {
            prev.recycle()
        }
    }

    fun release() {
        unregisterCallback()
        surfaceReady = false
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
        val changed = ambientActive != active ||
            overlay != overlayData ||
            (active && overlayData.showClock && (ambientTime != time || ambientDate != date || ambientTick != tickCount))
        ambientActive = active
        ambientTime = time
        ambientDate = date
        ambientTick = tickCount
        overlay = overlayData
        if (changed) {
            contentDirty = true
            if (surfaceReady && lastRenderedW > 0 && lastRenderedH > 0) {
                renderNow()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerCallback()
    }

    override fun onDetachedFromWindow() {
        unregisterCallback()
        surfaceReady = false
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        contentDirty = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        if (contentDirty || width != lastRenderedW || height != lastRenderedH) {
            lastRenderedW = width
            lastRenderedH = height
            renderNow()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        lastRenderedW = 0
        lastRenderedH = 0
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

    private fun renderNow() {
        val h = holder
        if (!surfaceReady || !h.surface.isValid) return
        val canvas = try {
            h.lockCanvas()
        } catch (t: Throwable) {
            Log.w(TAG, "WallpaperSurfaceView.lockCanvas failed", t)
            null
        } ?: return
        try {
            contentDirty = false
            lastRenderedW = canvas.width
            lastRenderedH = canvas.height
            drawBackground(canvas)
            if (ambientActive && overlay.showClock && ambientTime.isNotEmpty()) {
                clockRenderer.draw(canvas, ambientTime, ambientDate, ambientTick, overlay)
            }
        } finally {
            try {
                h.unlockCanvasAndPost(canvas)
            } catch (t: Throwable) {
                Log.w(TAG, "WallpaperSurfaceView.unlockCanvasAndPost failed", t)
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
        if (bmp != null && !bmp.isRecycled && cw > 0 && ch > 0) {
            val bw = bmp.width
            val bh = bmp.height
            if (bw == cw && bh == ch) {
                canvas.drawBitmap(bmp, 0f, 0f, blitPaint)
            } else if (bw > 0 && bh > 0) {
                computeCenterCrop(bw, bh, cw, ch, srcRect)
                dstRect.set(0, 0, cw, ch)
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
            out.set(left, 0, left + cropW, srcH)
        } else {
            val cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
            val top = (srcH - cropH) / 2
            out.set(0, top, srcW, top + cropH)
        }
    }
}
