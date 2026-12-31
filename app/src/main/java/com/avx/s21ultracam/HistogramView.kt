package com.avx.s21ultracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bins = IntArray(64)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88141418.toInt()
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCF5C542.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val path = Path()

    fun updateFromBitmap(bmp: Bitmap) {
        bins.fill(0)
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val y = (r * 77 + g * 150 + b * 29) shr 8
            val idx = (y shr 2).coerceIn(0, 63)
            bins[idx]++
        }
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 10f, 10f, bgPaint)
        canvas.drawRoundRect(0f, 0f, w, h, 10f, 10f, borderPaint)

        val maxVal = (bins.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        path.reset()
        path.moveTo(0f, h)
        val step = w / 63f
        for (i in 0 until 64) {
            val norm = (bins[i] / maxVal).coerceIn(0f, 1f)
            val x = i * step
            val y = h - norm * (h - 6f) - 2f
            path.lineTo(x, y)
        }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, linePaint)
    }
}
