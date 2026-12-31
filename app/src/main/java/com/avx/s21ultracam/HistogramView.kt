package com.avx.s21ultracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bins = IntArray(28)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6328D.toInt()
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 5f
    }
    private val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55E6328D
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 5f
    }

    fun setAccent(color: Int) {
        barPaint.color = color
        mutedPaint.color = (color and 0x00FFFFFF) or 0x55000000
        postInvalidate()
    }

    fun updateFromBitmap(bmp: Bitmap) {
        bins.fill(0)
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (p in px) {
            val y = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            bins[((y * 27) / 255).coerceIn(0, 27)]++
        }
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val maxVal = (bins.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        val step = w / 28f; val cy = h / 2f
        for (i in 0 until 28) {
            val norm = (bins[i] / maxVal).coerceIn(0.08f, 1f)
            val halfH = norm * (h * 0.44f)
            val x = i * step + step * 0.5f
            canvas.drawLine(x, cy - halfH, x, cy + halfH, if (i < 16) barPaint else mutedPaint)
        }
    }
}
