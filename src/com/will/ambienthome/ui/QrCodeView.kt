package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.will.ambienthome.model.MiniQr

/**
 * Zero-Bitmap Canvas View для отображения QR-кода LAN-адреса Web-пульта.
 * 0% idle GPU, 0 аллокаций Bitmap, тёплый alabaster-фон и RLE-объединение модулей.
 */
class QrCodeView(ctx: Context) : View(ctx) {

    private var matrix: MiniQr.Matrix? = null
    private val bgRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2F5FA.toInt()
        style = Paint.Style.FILL
    }
    private val modulePaint = Paint().apply {
        color = 0xFF0A0E15.toInt()
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    fun setPayload(text: String): Boolean {
        val encoded = if (text.isBlank()) null else MiniQr.encodeOrNull(text)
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

        val totalModules = m.size.toLong() + QUIET_ZONE_MODULES.toLong() * 2L
        val cell = computeCellPx(m.size, avail)
        if (cell <= 0f || !cell.isFinite()) return
        val qrPx = (cell.toDouble() * totalModules.toDouble()).toFloat()
        val originX = paddingLeft + (innerW - qrPx) * 0.5f
        val originY = paddingTop + (innerH - qrPx) * 0.5f
        val radius = (CORNER_RADIUS_DP * resources.displayMetrics.density).coerceAtMost(qrPx * 0.08f)

        bgRect.set(originX, originY, originX + qrPx, originY + qrPx)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

        val modOriginX = originX + QUIET_ZONE_MODULES * cell
        val modOriginY = originY + QUIET_ZONE_MODULES * cell
        for (y in 0 until m.size) {
            val top = modOriginY + y * cell
            val bottom = top + cell
            var x = 0
            while (x < m.size) {
                if (!m.get(x, y)) {
                    x++
                    continue
                }
                val runStart = x
                while (x < m.size && m.get(x, y)) x++
                canvas.drawRect(modOriginX + runStart * cell, top, modOriginX + x * cell, bottom, modulePaint)
            }
        }
    }

    companion object {
        const val QUIET_ZONE_MODULES: Int = 4
        private const val DEFAULT_DP = 152
        private const val CORNER_RADIUS_DP = 10f

        internal fun computeCellPx(matrixSize: Int, availPx: Int): Float {
            if (matrixSize <= 0 || availPx <= 0) return 0f
            val totalModules = matrixSize.toLong() + QUIET_ZONE_MODULES.toLong() * 2L
            val availL = availPx.toLong()
            if (availL >= totalModules) return (availL / totalModules).toFloat()
            val raw = (availPx.toDouble() / totalModules.toDouble()).toFloat()
            val safe = if (raw > 0f && raw.toDouble() * totalModules.toDouble() > availPx.toDouble()) Math.nextDown(raw) else raw
            return if (safe > 0f && safe.isFinite()) safe else Float.MIN_VALUE
        }
    }
}
