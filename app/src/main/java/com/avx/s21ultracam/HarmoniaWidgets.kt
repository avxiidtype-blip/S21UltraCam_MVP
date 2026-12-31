package com.avx.s21ultracam

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Exact Harmonia-style plump vertical bar slider ("WaveformSlider") with double-tap reset!
 */
class WaveformSlider(
    context: Context,
    initialValue: Int,
    private val defaultValue: Int,
    private val minVal: Int = 0,
    private val maxVal: Int = 100,
    private var accentColor: Int = 0xFFE6328D.toInt(),
    private val onValueChanged: (Int) -> Unit
) : View(context) {

    var value: Int = initialValue.coerceIn(minVal, maxVal)
        set(v) { field = v.coerceIn(minVal, maxVal); invalidate() }

    private val barHeights = floatArrayOf(
        0.55f, 0.80f, 0.65f, 0.92f, 0.58f, 0.78f, 0.95f, 0.62f, 0.85f, 0.50f,
        0.74f, 0.98f, 0.68f, 0.86f, 0.56f, 0.90f, 0.72f, 0.60f, 0.88f, 0.54f,
        0.82f, 0.94f, 0.64f, 0.76f, 0.52f, 0.86f, 0.70f, 0.92f, 0.60f, 0.78f
    )
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; color = accentColor }
    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; color = (accentColor and 0x00FFFFFF) or 0x38000000 }
    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            value = defaultValue
            onValueChanged(value)
            return true
        }
    })

    fun setAccent(color: Int) {
        accentColor = color
        activePaint.color = color
        inactivePaint.color = (color and 0x00FFFFFF) or 0x38000000
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        detector.onTouchEvent(event)
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val ratio = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val nv = minVal + (ratio * (maxVal - minVal)).toInt()
                if (nv != value) { value = nv; onValueChanged(nv) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val count = barHeights.size
        val slot = w / count
        val barW = slot * 0.60f
        activePaint.strokeWidth = barW
        inactivePaint.strokeWidth = barW
        val cy = h / 2f
        val norm = (value - minVal).toFloat() / (maxVal - minVal).coerceAtLeast(1)
        val activeIdx = (norm * count).toInt()
        for (i in 0 until count) {
            val x = i * slot + slot * 0.5f
            val half = barHeights[i] * (h * 0.42f)
            canvas.drawLine(x, cy - half, x, cy + half, if (i < activeIdx) activePaint else inactivePaint)
        }
    }
}

/**
 * Exact Harmonia-style plump rounded pill toggle switch!
 */
class HarmoniaToggle(
    context: Context,
    initialChecked: Boolean,
    private var accentColor: Int = 0xFFE6328D.toInt(),
    private val onToggle: (Boolean) -> Unit
) : View(context) {

    var isChecked: Boolean = initialChecked
        set(v) { field = v; invalidate() }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    init {
        setOnClickListener {
            isChecked = !isChecked
            onToggle(isChecked)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = h / 2f
        rect.set(0f, 0f, w, h)
        trackPaint.color = if (isChecked) accentColor else 0x336B5D65
        canvas.drawRoundRect(rect, r, r, trackPaint)
        val pad = h * 0.14f
        val tr = (h - pad * 2f) / 2f
        val cx = if (isChecked) w - pad - tr else pad + tr
        canvas.drawCircle(cx, h / 2f, tr, thumbPaint)
    }
}

/**
 * Live Harmonia-style tone curve preview card (updates live with Contrast / Style sliders!).
 */
class ToneCurvePreviewView(context: Context) : View(context) {
    private var accent = 0xFFE6328D.toInt()
    private var contrast = 55
    private var warmth = 50
    private var styleOrd = 0
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x226B5D65; strokeWidth = 2f }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND }
    private val path = Path()
    private val rect = RectF()

    fun update(accentColor: Int, contrastPct: Int, warmthPct: Int, styleOrdinal: Int) {
        accent = accentColor; contrast = contrastPct; warmth = warmthPct; styleOrd = styleOrdinal
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        bgPaint.color = (accent and 0x00FFFFFF) or 0x16000000
        canvas.drawRoundRect(rect, 36f, 36f, bgPaint)
        canvas.drawLine(0f, h * 0.5f, w, h * 0.5f, gridPaint)
        canvas.drawLine(w * 0.33f, 0f, w * 0.33f, h, gridPaint)
        canvas.drawLine(w * 0.66f, 0f, w * 0.66f, h, gridPaint)

        val str = (0.75f + (contrast / 100f) * 0.65f) * when (styleOrd) { 0 -> 1.32f; 1 -> 1.08f; 2 -> 1.16f; 4 -> 1.48f; else -> 1.0f }
        path.reset()
        for (i in 0..40) {
            val t = i / 40f
            val c = (t - 0.5f) * str
            var y = (0.5f + c / (1f + abs(c) * 0.65f)).coerceIn(0f, 1f)
            if (styleOrd == 1) y = 0.06f + 0.88f * y
            val px = t * w
            val py = h - (y * (h - 24f) + 12f)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        curvePaint.color = accent
        canvas.drawPath(path, curvePaint)
    }
}
