package com.avx.s21ultracam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import java.io.ByteArrayOutputStream

enum class IspMode(val label: String) {
    STD("STD"),
    NAT("NAT")
}

/**
 * Custom processing hook.
 * MVP provides a clean non-destructive Natural color/contrast pass on top of capture output.
 * Next phase: plug NDK C++ / Vulkan demosaic + multi-frame RAW stacking here.
 */
object ImageProcessor {

    fun processJpeg(jpegBytes: ByteArray, mode: IspMode): ByteArray {
        if (mode == IspMode.STD) return jpegBytes

        val src = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // Subtle S21 Ultra Natural look: slightly lower over-saturation, gentle shadow lift
        val sat = ColorMatrix().apply { setSaturation(0.92f) }
        val contrast = 1.03f
        val lift = 2.0f
        val tone = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, lift,
                0f, contrast, 0f, 0f, lift,
                0f, 0f, contrast, 0f, lift,
                0f, 0f, 0f, 1f, 0f
            )
        )
        sat.postConcat(tone)
        paint.colorFilter = ColorMatrixColorFilter(sat)
        canvas.drawBitmap(src, 0f, 0f, paint)
        src.recycle()

        val baos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        out.recycle()
        return baos.toByteArray()
    }
}
