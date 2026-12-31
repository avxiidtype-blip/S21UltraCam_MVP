package com.avx.s21ultracam

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.animation.ValueAnimator
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/** Pixel/Samsung-inspired reconstruction queue. Progress is fed by real camera callbacks. */
class ProcessingGalleryDialog(
    private val activity: Activity,
    private val theme: AppTheme,
    private val accent: Int,
    private val onAiEnhance: ((GalleryJob) -> Unit)? = null
) {
    private val dialog = Dialog(activity)
    private lateinit var listContainer: LinearLayout
    private lateinit var summary: TextView
    private lateinit var emptyState: TextView
    private val cards = linkedMapOf<Long, GalleryTaskCard>()
    private var renderedIds: List<Long> = emptyList()

    fun show() {
        if (dialog.isShowing) {
            refresh()
            return
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(18))
            setBackgroundColor(theme.bg)
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(TextView(activity).apply {
            text = "Галерея"
            textSize = 25f
            setTextColor(theme.text)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })
        titleColumn.addView(TextView(activity).apply {
            text = "Вычислительная обработка снимков"
            textSize = 12f
            setTextColor(theme.sub)
        })
        header.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(theme.text)
            background = rounded(theme.card, 18f)
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        root.addView(header)

        summary = TextView(activity).apply {
            textSize = 12f
            setTextColor(accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(2), dp(18), dp(2), dp(12))
        }
        root.addView(summary)

        val scroll = ScrollView(activity).apply {
            clipToPadding = false
            isFillViewport = true
        }
        listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        emptyState = TextView(activity).apply {
            text = "Здесь появятся снимки после съёмки.\n\nПока камера снимает, галерея будет показывать реальные этапы RAW/HDR-обработки и ход реконструкции."
            textSize = 14f
            setTextColor(theme.sub)
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(50), dp(28), dp(50))
            setLineSpacing(dp(3).toFloat(), 1.2f)
        }
        listContainer.addView(emptyState, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(listContainer)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(TextView(activity).apply {
            text = "Оригинал сохраняется отдельно. AI-реконструкция будет отображаться здесь после подключения реальной модели."
            textSize = 10f
            setTextColor(theme.sub)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(14), dp(8), dp(2))
        })

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dialog.window?.setDimAmount(0.42f)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        refresh()
    }

    fun refresh() {
        if (!dialog.isShowing) return
        val jobs = ProcessingGalleryStore.snapshot()
        val ids = jobs.map { it.id }
        val active = jobs.count { it.state == GalleryJobState.PROCESSING }
        val completed = jobs.count { it.state == GalleryJobState.COMPLETED }
        summary.text = when {
            jobs.isEmpty() -> "НЕДАВНИЕ СНИМКИ"
            else -> "$active В ОБРАБОТКЕ  ·  $completed ГОТОВО"
        }

        if (ids != renderedIds) {
            listContainer.removeAllViews()
            cards.clear()
            if (jobs.isEmpty()) {
                listContainer.addView(emptyState)
            } else {
                jobs.forEach { job ->
                    val card = GalleryTaskCard(activity, theme, accent)
                    card.bind(job)
                    cards[job.id] = card
                    listContainer.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = dp(10)
                    })
                }
            }
            renderedIds = ids
        } else {
            jobs.forEach { job -> cards[job.id]?.bind(job) }
        }
    }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0x18000000): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setStroke(dp(1), strokeColor)
        }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private inner class GalleryTaskCard(
        context: Activity,
        private val colors: AppTheme,
        private val highlight: Int
    ) : LinearLayout(context) {
        private val thumb = ReconstructionThumbnailView(context, highlight)
        private val title = TextView(context)
        private val stage = TextView(context)
        private val stateLabel = TextView(context)
        private val percent = TextView(context)
        private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        private var boundJob: GalleryJob? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(11), dp(11), dp(11))
            background = rounded(colors.card, 19f)
            addView(thumb, LinearLayout.LayoutParams(dp(78), dp(78)))

            val content = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            val top = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            title.textSize = 14f
            title.setTextColor(colors.text)
            title.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            title.maxLines = 1
            title.ellipsize = android.text.TextUtils.TruncateAt.END
            top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            stateLabel.textSize = 9f
            stateLabel.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            stateLabel.gravity = Gravity.CENTER
            stateLabel.setPadding(dp(7), dp(4), dp(7), dp(4))
            top.addView(stateLabel, LinearLayout.LayoutParams(-2, -2))
            content.addView(top)

            stage.textSize = 11f
            stage.setTextColor(colors.sub)
            stage.maxLines = 1
            stage.ellipsize = android.text.TextUtils.TruncateAt.END
            val stageParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) }
            content.addView(stage, stageParams)

            progress.max = 100
            progress.progressTintList = android.content.res.ColorStateList.valueOf(highlight)
            progress.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x22777777)
            content.addView(progress, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(9) })

            val bottom = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            percent.textSize = 10f
            percent.setTextColor(colors.sub)
            bottom.addView(percent, LinearLayout.LayoutParams(0, -2, 1f))
            val time = TextView(context).apply {
                textSize = 10f
                setTextColor(colors.sub)
                tag = "time"
            }
            bottom.addView(time)
            if (onAiEnhance != null) {
                val aiBtn = TextView(context).apply {
                    text = "  ✨ AI"
                    textSize = 11f
                    setTextColor(accent)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setOnClickListener {
                        val j = boundJob ?: return@setOnClickListener
                        if (j.state == GalleryJobState.COMPLETED && j.photoUri != null) {
                            onAiEnhance.invoke(j)
                        }
                    }
                }
                bottom.addView(aiBtn)
            }
            content.addView(bottom, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })

            addView(content, LinearLayout.LayoutParams(0, -2, 1f))
            setOnClickListener {
                val uri = boundJob?.photoUri ?: return@setOnClickListener
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "image/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                }
            }
        }

        fun bind(job: GalleryJob) {
            boundJob = job
            title.text = "${job.lensLabel} · ${job.modeLabel}"
            stage.text = job.resultLabel ?: job.stage
            progress.progress = job.progress
            percent.text = when (job.state) {
                GalleryJobState.PROCESSING -> "${job.progress}% · ${job.stage}"
                GalleryJobState.COMPLETED -> "100% · Сохранено"
                GalleryJobState.FAILED -> "Прервано"
            }
            stateLabel.text = when (job.state) {
                GalleryJobState.PROCESSING -> "ОБРАБОТКА"
                GalleryJobState.COMPLETED -> "ГОТОВО"
                GalleryJobState.FAILED -> "ОШИБКА"
            }
            stateLabel.setTextColor(when (job.state) {
                GalleryJobState.PROCESSING -> highlight
                GalleryJobState.COMPLETED -> 0xFF25A55B.toInt()
                GalleryJobState.FAILED -> 0xFFE05252.toInt()
            })
            stateLabel.background = rounded(
                when (job.state) {
                    GalleryJobState.PROCESSING -> (highlight and 0x00FFFFFF) or 0x22000000
                    GalleryJobState.COMPLETED -> 0x2225A55B
                    GalleryJobState.FAILED -> 0x22E05252
                }, 9f, Color.TRANSPARENT
            )
            (getChildAt(1) as? LinearLayout)?.let { body ->
                val bottom = body.getChildAt(3) as? LinearLayout
                val time = bottom?.getChildAt(1) as? TextView
                time?.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(job.createdAtMillis))
            }
            thumb.bind(job.thumbnail, job.progress, job.state)
            progress.visibility = if (job.state == GalleryJobState.FAILED) View.INVISIBLE else View.VISIBLE
        }
    }

    private class ReconstructionThumbnailView(
        context: Activity,
        private val accent: Int
    ) : View(context) {
        private var bitmap: Bitmap? = null
        private var progress = 0
        private var state = GalleryJobState.PROCESSING
        private var scanPosition = 0f
        private var animator: ValueAnimator? = null
        private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33000000 }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private val clipPath = Path()
        private val rect = RectF()

        fun bind(source: Bitmap?, pct: Int, jobState: GalleryJobState) {
            bitmap = source
            progress = pct.coerceIn(0, 100)
            state = jobState
            if (state == GalleryJobState.PROCESSING) startScan() else stopScan()
            invalidate()
        }

        private fun startScan() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(-0.25f, 1.25f).apply {
                duration = 1650L
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    scanPosition = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopScan() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = dp(3).toFloat()
            rect.set(inset, inset, width - inset, height - inset)
            clipPath.reset()
            clipPath.addRoundRect(rect, dp(13).toFloat(), dp(13).toFloat(), Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            val image = bitmap
            if (image != null && !image.isRecycled) {
                val scale = max(rect.width() / image.width, rect.height() / image.height)
                val drawW = image.width * scale
                val drawH = image.height * scale
                val dst = RectF(
                    rect.centerX() - drawW / 2f,
                    rect.centerY() - drawH / 2f,
                    rect.centerX() + drawW / 2f,
                    rect.centerY() + drawH / 2f
                )
                canvas.drawBitmap(image, null, dst, imagePaint)
            } else {
                canvas.drawColor(0xFF22232B.toInt())
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFCAC7D2.toInt()
                    textSize = dp(15).toFloat()
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                canvas.drawText("RAW", rect.centerX(), rect.centerY() + dp(5), textPaint)
            }

            if (state == GalleryJobState.PROCESSING) {
                canvas.drawRect(rect, shadePaint)
                val y = rect.top + rect.height() * scanPosition
                val beam = max(dp(3).toFloat(), rect.height() * 0.10f)
                linePaint.shader = LinearGradient(
                    rect.left, y - beam, rect.left, y + beam,
                    intArrayOf(0x00FFFFFF, (accent and 0x00FFFFFF) or 0xCC000000.toInt(), 0x00FFFFFF),
                    null, Shader.TileMode.CLAMP
                )
                canvas.drawRect(rect.left, y - beam, rect.right, y + beam, linePaint)
                linePaint.shader = null
            }
            canvas.restore()

            ringPaint.color = 0x44777777
            canvas.drawRoundRect(rect, dp(13).toFloat(), dp(13).toFloat(), ringPaint)
            ringPaint.color = when (state) {
                GalleryJobState.PROCESSING -> accent
                GalleryJobState.COMPLETED -> 0xFF25A55B.toInt()
                GalleryJobState.FAILED -> 0xFFE05252.toInt()
            }
            canvas.drawArc(rect, -90f, 360f * progress / 100f, false, ringPaint)
        }

        override fun onDetachedFromWindow() {
            stopScan()
            super.onDetachedFromWindow()
        }

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    }
}
