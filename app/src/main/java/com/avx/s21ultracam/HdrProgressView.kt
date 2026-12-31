package com.avx.s21ultracam

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

/**
 * Pixel-inspired glowing circular progress ring shown during burst capture & processing.
 */
class HdrProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var progress = 0f
    private var stageText = ""

    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x880C0A0D.toInt()
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6328D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55E6328D
        style = Paint.Style.STROKE
        strokeWidth = 30f
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE8DCE2.toInt()
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }
    private val oval = RectF()

    fun update(percent: Int, label: String) {
        progress = percent.coerceIn(0, 100) / 100f
        stageText = label
        visibility = VISIBLE
        postInvalidate()
    }

    fun hide() {
        visibility = GONE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, dimPaint)

        val cx = w / 2f
        val cy = h / 2f
        val r = (minOf(w, h) * 0.34f).coerceAtLeast(110f)
        oval.set(cx - r, cy - r, cx + r, cy + r)

        canvas.drawArc(oval, 0f, 360f, false, trackPaint)
        val sweep = 360f * progress
        canvas.drawArc(oval, -90f, sweep, false, glowPaint)
        canvas.drawArc(oval, -90f, sweep, false, arcPaint)

        canvas.drawText("${(progress * 100).toInt()}%", cx, cy - 6f, textPaint)
        canvas.drawText(stageText, cx, cy + 38f, subPaint)
    }
}
