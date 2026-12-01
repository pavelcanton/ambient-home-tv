package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.will.ambienthome.model.MiniQr

/**
 * Zero-Bitmap Canvas View для отображения QR-кода LAN-адреса Web-пульта.
 * 0% idle GPU, 0 аллокаций Bitmap, строгая граница ui ⇸ data (использует только model.MiniQr).
 */
class QrCodeView(ctx: Context) : View(ctx) {

    private var matrix: MiniQr.Matrix? = null
    private val bgRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val modulePaint = Paint().apply {
        color = 0xFF0A0E15.toInt()
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    fun setPayload(text: String): Boolean {
        val encoded = MiniQr.encodeOrNull(text)
        matrix = encoded
        invalidate()
        return encoded != null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultPx = (DEFAULT_DP * resources.displayMetrics.density + 0.5f).toInt()
        val w = resolveSize(defaultPx, widthMeasureSpec)
        val h = resolveSize(defaultPx, heightMeasureSpec)
        val side = minOf(w, h).coerceAtLeast(1)
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        val m = matrix ?: return
        val innerW = width - paddingLeft - paddingRight
        val innerH = height - paddingTop - paddingBottom
        val avail = minOf(innerW, innerH)
        if (avail <= 0) return

        val totalModules = m.size + QUIET_ZONE_MODULES * 2
        val cell = (avail / totalModules).coerceAtLeast(1)
        val qrPx = cell * totalModules
        val originX = paddingLeft + (innerW - qrPx) / 2f
        val originY = paddingTop + (innerH - qrPx) / 2f
        val radius = (CORNER_RADIUS_DP * resources.displayMetrics.density).coerceAtMost(qrPx * 0.08f)

        bgRect.set(originX, originY, originX + qrPx, originY + qrPx)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

        val modOriginX = originX + QUIET_ZONE_MODULES * cell
        val modOriginY = originY + QUIET_ZONE_MODULES * cell
        for (y in 0 until m.size) {
            val top = modOriginY + y * cell
            val bottom = top + cell
            for (x in 0 until m.size) {
                if (m.get(x, y)) {
                    val left = modOriginX + x * cell
                    canvas.drawRect(left, top, left + cell, bottom, modulePaint)
                }
            }
        }
    }

    companion object {
        const val QUIET_ZONE_MODULES: Int = 4
        private const val DEFAULT_DP = 152
        private const val CORNER_RADIUS_DP = 10f
    }
}
