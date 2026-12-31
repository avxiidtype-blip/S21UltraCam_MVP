package com.avx.s21ultracam

import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

enum class IspMode(val label: String, val desc: String) {
    LEICA("Leica", "Глубокий чёрный, плотный контраст и виньетка"),
    KODAK("Kodak", "Тёплая плёнка, мягкий чёрный и зерно"),
    FUJI("Fuji", "Чистое небо, спокойная зелень и кинотон"),
    NAT("Натур.", "Чистая картинка без перешарпа"),
    BW("Ч/Б", "Контрастный репортажный монохром")
}

enum class WatermarkStyle(val label: String) {
    CLASSIC("Классика (белая)"),
    DARK("Dark Gallery (тёмная)"),
    MINIMAL("Минимал (поверх фото)"),
    OFF("Выкл")
}

data class LensProfile(
    val chromaDenoise: Float,
    val lumaDenoise: Float,
    val dehazeStrength: Float,
    val sharpenBase: Float,
    val apertureLabel: String,
    val focalEqLabel: String
)

data class ProcessConfig(
    val mode: IspMode,
    val adaptiveHdr: Boolean,
    val nightMode: Boolean,
    val dehaze: Boolean,
    val smartDenoise: Boolean,
    val halationOn: Boolean,
    val focusDiopters: Float,
    val watermarkStyle: WatermarkStyle,
    val watermarkSignature: String,
    val lensId: String,
    val isoUsed: Int,
    val shutterNs: Long,
    val accentColor: Int,
    val warmth: Int = 50,
    val contrast: Int = 55,
    val saturation: Int = 50,
    val dehazeLevel: Int = 55,
    val denoiseLevel: Int = 55,
    val sharpenLevel: Int = 35,
    val vignetteLevel: Int = 28,
    val grainLevel: Int = 18
)

object ImageProcessor {

    fun profileForLens(lensId: String): LensProfile = when (lensId) {
        "2" -> LensProfile(0.65f, 0.25f, 0.14f, 0.20f, "f/2.2", "13mm")
        "52" -> LensProfile(0.76f, 0.30f, 0.28f, 0.24f, "f/2.4", "70mm")
        "54" -> LensProfile(0.84f, 0.35f, 0.36f, 0.26f, "f/4.9", "240mm")
        else -> LensProfile(0.58f, 0.18f, 0.12f, 0.18f, "f/1.8", "24mm")
    }

    fun decodeUpright(jpegBytes: ByteArray): Bitmap? {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(jpegBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
        val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            else -> return raw
        }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    fun processFrames(frames: List<Bitmap>, config: ProcessConfig, onProgress: (Int, String) -> Unit): ByteArray {
        val profile = profileForLens(config.lensId)
        val w = frames[0].width
        val h = frames[0].height
        val validFrames = frames.filter { it.width == w && it.height == h }

        val outBmp: Bitmap
        if (NativeIsp.loaded) {
            onProgress(40, "C++ HDR / Выравнивание")
            val frameArrays = Array(validFrames.size) { i ->
                IntArray(w * h).also { validFrames[i].getPixels(it, 0, w, 0, 0, w, h) }
            }
            val outPx = IntArray(w * h)
            onProgress(68, "C++ Шумодав / Стиль ${config.mode.label}")
            NativeIsp.processMultiFrame(
                outPixels = outPx,
                frameArrays = frameArrays,
                w = w,
                h = h,
                styleOrdinal = config.mode.ordinal,
                adaptiveHdr = config.adaptiveHdr,
                nightMode = config.nightMode,
                dehazeOn = config.dehaze,
                smartDenoise = config.smartDenoise,
                halationOn = config.halationOn,
                focusDiopters = config.focusDiopters,
                warmth = config.warmth,
                contrastPct = config.contrast,
                satPct = config.saturation,
                dehazePct = config.dehazeLevel,
                denoisePct = config.denoiseLevel,
                sharpenPct = config.sharpenLevel,
                vignettePct = config.vignetteLevel,
                grainPct = config.grainLevel,
                lensChromaNr = profile.chromaDenoise,
                lensLumaNr = profile.lumaDenoise,
                lensDehaze = profile.dehazeStrength,
                lensSharpen = profile.sharpenBase
            )
            outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            outBmp.setPixels(outPx, 0, w, 0, 0, w, h)
        } else {
            onProgress(60, "Базовое сохранение")
            outBmp = validFrames[0].copy(Bitmap.Config.ARGB_8888, true)
        }

        var finalBmp = outBmp
        if (config.watermarkStyle != WatermarkStyle.OFF) {
            onProgress(94, "Водяной знак")
            finalBmp = drawWatermark(finalBmp, profile, config)
        }

        onProgress(98, "Сохранение")
        val baos = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        finalBmp.recycle()
        return baos.toByteArray()
    }

    private fun drawWatermark(src: Bitmap, profile: LensProfile, config: ProcessConfig): Bitmap {
        val shutterLabel = if (config.shutterNs > 0L) {
            val sec = config.shutterNs / 1_000_000_000.0
            if (sec >= 0.5) String.format("%.1fs", sec) else "1/${(1.0 / sec).roundToInt()}s"
        } else "AUTO"
        val isoLabel = if (config.isoUsed > 0) "ISO ${config.isoUsed}" else "ISO AUTO"
        val exifLine = "${profile.focalEqLabel}  ${profile.apertureLabel}  $shutterLabel  $isoLabel"
        val sig = config.watermarkSignature.ifBlank { "Shot on AvX" }

        if (config.watermarkStyle == WatermarkStyle.MINIMAL) {
            val out = src.copy(Bitmap.Config.ARGB_8888, true); src.recycle()
            val canvas = Canvas(out); val pad = out.width * 0.036f
            canvas.drawText("Galaxy S21 Ultra", pad, out.height - pad * 1.65f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; textSize = out.width * 0.030f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setShadowLayer(8f, 0f, 2f, 0xAA000000.toInt())
            })
            canvas.drawText("$sig  ·  $exifLine", pad, out.height - pad * 0.85f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xEEFFFFFF.toInt(); textSize = out.width * 0.020f
                setShadowLayer(6f, 0f, 2f, 0xAA000000.toInt())
            })
            return out
        }

        val isDark = config.watermarkStyle == WatermarkStyle.DARK
        val barH = (src.height * 0.072f).toInt().coerceAtLeast(130)
        val out = Bitmap.createBitmap(src.width, src.height + barH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(if (isDark) 0xFF101014.toInt() else Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null); src.recycle()

        val pad = src.width * 0.042f
        val mainColor = if (isDark) Color.WHITE else 0xFF141414.toInt()
        val subColor = if (isDark) 0xFFB0A8B0.toInt() else 0xFF666666.toInt()
        val cy = src.height + barH * 0.50f
        val sceneTag = when {
            config.focusDiopters > 2.5f -> " · MACRO"
            config.focusDiopters in 0.01f..0.49f -> " · ∞"
            else -> ""
        }

        canvas.drawText("Galaxy S21 Ultra", pad, cy - barH * 0.02f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mainColor; textSize = barH * 0.27f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        })
        canvas.drawText(sig, pad, cy + barH * 0.22f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subColor; textSize = barH * 0.16f
        })
        canvas.drawText(exifLine, src.width - pad, cy - barH * 0.02f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mainColor; textSize = barH * 0.20f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textAlign = Paint.Align.RIGHT
        })
        canvas.drawText(
            config.mode.label + (if (config.nightMode) " · NIGHT" else if (config.adaptiveHdr) " · HDR+" else "") + sceneTag,
            src.width - pad, cy + barH * 0.22f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = config.accentColor; textSize = barH * 0.15f; textAlign = Paint.Align.RIGHT
            }
        )
        return out
    }
}
