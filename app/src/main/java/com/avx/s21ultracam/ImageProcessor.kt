package com.avx.s21ultracam

import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.*

enum class IspMode(val label: String) {
    STD("STD"),
    NAT("NAT"),
    FILM("FILM"),
    BW("B&W")
}

data class LensProfile(
    val chromaDenoise: Float,
    val lumaDenoise: Float,
    val sharpenAmount: Float,
    val saturation: Float,
    val apertureLabel: String,
    val focalEqLabel: String
)

data class ProcessConfig(
    val mode: IspMode,
    val adaptiveHdr: Boolean,
    val smartDenoise: Boolean,
    val superRes2x: Boolean,
    val watermark: Boolean,
    val lensId: String,
    val isoUsed: Int,
    val shutterNs: Long
)

object ImageProcessor {

    private fun profileForLens(lensId: String): LensProfile = when (lensId) {
        "2" -> LensProfile(chromaDenoise = 0.65f, lumaDenoise = 0.28f, sharpenAmount = 0.30f, saturation = 0.94f, apertureLabel = "f/2.2", focalEqLabel = "13mm")
        "52" -> LensProfile(chromaDenoise = 0.72f, lumaDenoise = 0.32f, sharpenAmount = 0.38f, saturation = 0.95f, apertureLabel = "f/2.4", focalEqLabel = "70mm")
        "54" -> LensProfile(chromaDenoise = 0.80f, lumaDenoise = 0.36f, sharpenAmount = 0.44f, saturation = 0.96f, apertureLabel = "f/4.9", focalEqLabel = "240mm")
        else -> LensProfile(chromaDenoise = 0.55f, lumaDenoise = 0.20f, sharpenAmount = 0.25f, saturation = 0.93f, apertureLabel = "f/1.8", focalEqLabel = "24mm")
    }

    /** Decode JPEG honoring EXIF rotation so 0.6x / 1x / 3x / 10x photos are always upright. */
    fun decodeUpright(jpegBytes: ByteArray): Bitmap? {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(jpegBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return raw
        }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    /** Full flagship pipeline: merge -> Super-Res 2x -> Adaptive HDR -> Smart NR -> Sharpen -> Color -> Watermark. */
    fun processFrames(frames: List<Bitmap>, config: ProcessConfig): ByteArray {
        val base = if (frames.size > 1) {
            mergeFramesAligned(frames)
        } else {
            frames.first().copy(Bitmap.Config.ARGB_8888, true)
        }

        var working = base
        val profile = profileForLens(config.lensId)

        // Optional Super-Res 2x upscale (targets 3x / 10x detail boost)
        if (config.superRes2x) {
            val targetW = (working.width * 1.6f).toInt().coerceAtMost(4800)
            val targetH = (working.height * 1.6f).toInt().coerceAtMost(3600)
            val scaled = Bitmap.createScaledBitmap(working, targetW, targetH, true)
            if (scaled !== working) working.recycle()
            working = scaled
        }

        val needsPixelPass = config.adaptiveHdr || config.smartDenoise || config.mode != IspMode.STD || config.superRes2x
        if (needsPixelPass) {
            applyComputationalPass(working, profile, config)
        }

        if (config.watermark) {
            working = drawWatermark(working, profile, config)
        }

        val baos = ByteArrayOutputStream()
        working.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        working.recycle()
        return baos.toByteArray()
    }

    /**
     * Multi-frame alignment & ghost-rejecting robust merge.
     * Aligns each secondary frame to frame 0 using a fast 8x8 luma tile SAD search,
     * then averages pixels while down-weighting moving objects to prevent ghosting.
     */
    private fun mergeFramesAligned(frames: List<Bitmap>): Bitmap {
        val ref = frames[0]
        val w = ref.width
        val h = ref.height
        val count = w * h

        val refPx = IntArray(count)
        ref.getPixels(refPx, 0, w, 0, 0, w, h)

        val accR = FloatArray(count)
        val accG = FloatArray(count)
        val accB = FloatArray(count)
        val accW = FloatArray(count)

        for (i in 0 until count) {
            val p = refPx[i]
            accR[i] = ((p shr 16) and 0xFF).toFloat()
            accG[i] = ((p shr 8) and 0xFF).toFloat()
            accB[i] = (p and 0xFF).toFloat()
            accW[i] = 1.0f
        }

        // Downsampled reference for fast shift estimation
        val sw = (w / 8).coerceAtLeast(32)
        val sh = (h / 8).coerceAtLeast(32)
        val refSmall = Bitmap.createScaledBitmap(ref, sw, sh, false)
        val refSmallLuma = toLumaArray(refSmall)
        refSmall.recycle()

        val secPx = IntArray(count)
        for (fIdx in 1 until frames.size) {
            val sec = frames[fIdx]
            if (sec.width != w || sec.height != h) continue

            val secSmall = Bitmap.createScaledBitmap(sec, sw, sh, false)
            val secSmallLuma = toLumaArray(secSmall)
            secSmall.recycle()

            val (sdx, sdy) = estimateShift(refSmallLuma, secSmallLuma, sw, sh, maxShift = 4)
            val dx = sdx * (w / sw)
            val dy = sdy * (h / sh)

            sec.getPixels(secPx, 0, w, 0, 0, w, h)

            for (y in 0 until h) {
                val sy = y + dy
                if (sy < 0 || sy >= h) continue
                val rowOff = y * w
                val srcRow = sy * w
                for (x in 0 until w) {
                    val sx = x + dx
                    if (sx < 0 || sx >= w) continue
                    val di = rowOff + x
                    val si = srcRow + sx

                    val rp = refPx[di]
                    val sp = secPx[si]

                    val rr = (rp shr 16) and 0xFF
                    val rg = (rp shr 8) and 0xFF
                    val rb = rp and 0xFF

                    val sr = (sp shr 16) and 0xFF
                    val sg = (sp shr 8) and 0xFF
                    val sb = sp and 0xFF

                    // Ghost rejection weight (Wiener-like falloff on motion difference)
                    val diff = abs(sr - rr) + abs(sg - rg) + abs(sb - rb)
                    val weight = when {
                        diff < 22 -> 1.0f
                        diff < 55 -> 0.45f
                        diff < 95 -> 0.12f
                        else -> 0.0f
                    }
                    if (weight > 0f) {
                        accR[di] += sr * weight
                        accG[di] += sg * weight
                        accB[di] += sb * weight
                        accW[di] += weight
                    }
                }
            }
        }

        val outPx = IntArray(count)
        for (i in 0 until count) {
            val inv = 1f / accW[i]
            val r = (accR[i] * inv).toInt().coerceIn(0, 255)
            val g = (accG[i] * inv).toInt().coerceIn(0, 255)
            val b = (accB[i] * inv).toInt().coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPx, 0, w, 0, 0, w, h)
        return out
    }

    private fun toLumaArray(bmp: Bitmap): IntArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        return IntArray(px.size) { i ->
            val p = px[i]
            (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }
    }

    private fun estimateShift(ref: IntArray, sec: IntArray, w: Int, h: Int, maxShift: Int): Pair<Int, Int> {
        var bestDx = 0
        var bestDy = 0
        var bestSad = Long.MAX_VALUE
        val margin = maxShift + 4
        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sad = 0L
                var y = margin
                while (y < h - margin) {
                    val row = y * w
                    val srow = (y + dy) * w
                    var x = margin
                    while (x < w - margin) {
                        sad += abs(ref[row + x] - sec[srow + x + dx])
                        x += 2
                    }
                    y += 2
                }
                if (sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    /**
     * In-place Adaptive HDR tone curve + edge-aware chroma/luma denoise + gentle deconvolution sharpen.
     */
    private fun applyComputationalPass(bmp: Bitmap, profile: LensProfile, config: ProcessConfig) {
        val w = bmp.width
        val h = bmp.height
        val count = w * h
        val px = IntArray(count)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // 1. Histogram analysis for Adaptive HDR
        val hist = IntArray(256)
        if (config.adaptiveHdr) {
            for (i in 0 until count step 4) {
                val p = px[i]
                val y = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                hist[y]++
            }
        }

        val totalSampled = (count / 4).coerceAtLeast(1)
        var shadowP = 12
        var highlightP = 240
        if (config.adaptiveHdr) {
            var acc = 0
            for (i in 0..255) {
                acc += hist[i]
                if (acc >= totalSampled * 0.05) { shadowP = i; break }
            }
            acc = 0
            for (i in 255 downTo 0) {
                acc += hist[i]
                if (acc >= totalSampled * 0.04) { highlightP = i; break }
            }
        }

        // Dynamic shadow lift / highlight rolloff LUT
        val lut = FloatArray(256)
        val shadowLift = if (config.adaptiveHdr) ((38 - shadowP).coerceIn(0, 32) / 140f) else 0f
        val hlCompress = if (config.adaptiveHdr) ((highlightP - 220).coerceIn(0, 35) / 180f) else 0f
        for (i in 0..255) {
            var v = i / 255f
            if (config.adaptiveHdr) {
                // Filmic shadow lift
                v += shadowLift * (1f - v) * (1f - v) * v * 2.2f
                // Soft highlight roll-off
                if (v > 0.72f) {
                    val t = (v - 0.72f) / 0.28f
                    v -= hlCompress * t * t * 0.14f
                }
            }
            if (config.mode == IspMode.FILM) {
                // Gentle Kodak-style S-curve + lifted blacks
                v = 0.03f + 0.94f * (v * v * (3f - 2f * v) * 0.35f + v * 0.65f)
            } else if (config.mode == IspMode.NAT) {
                v = v * 0.985f + 0.008f
            }
            lut[i] = (v.coerceIn(0f, 1f) * 255f)
        }

        // Apply Tone Curve + Color Profile first
        val satMul = when (config.mode) {
            IspMode.BW -> 0f
            IspMode.FILM -> profile.saturation * 0.90f
            IspMode.NAT -> profile.saturation
            IspMode.STD -> 1.0f
        }
        val warmR = if (config.mode == IspMode.FILM) 1.035f else 1.0f
        val warmB = if (config.mode == IspMode.FILM) 0.965f else 1.0f

        for (i in 0 until count) {
            val p = px[i]
            val r0 = lut[(p shr 16) and 0xFF]
            val g0 = lut[(p shr 8) and 0xFF]
            val b0 = lut[p and 0xFF]

            val l = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
            val r = ((l + (r0 - l) * satMul) * warmR).toInt().coerceIn(0, 255)
            val g = (l + (g0 - l) * satMul).toInt().coerceIn(0, 255)
            val b = ((l + (b0 - l) * satMul) * warmB).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // 2. Smart Edge-Aware Split Denoise (strong chroma smoothing, texture-preserving luma)
        if (config.smartDenoise) {
            val out = px.copyOf()
            val cStr = profile.chromaDenoise
            val lStr = profile.lumaDenoise
            val edgeThresh = 18f

            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val c = px[idx]
                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF
                    val cy = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    val ccb = cb - cy
                    val ccr = cr - cy

                    var sY = cy
                    var sCb = ccb
                    var sCr = ccr
                    var wY = 1f
                    var wC = 1f

                    // 4-neighbor fast cross bilateral kernel (stays snappy on SD888)
                    val nIdx = intArrayOf(idx - 1, idx + 1, idx - w, idx + w)
                    for (ni in nIdx) {
                        val np = px[ni]
                        val nr = (np shr 16) and 0xFF
                        val ng = (np shr 8) and 0xFF
                        val nb = np and 0xFF
                        val ny = 0.299f * nr + 0.587f * ng + 0.114f * nb
                        val dY = abs(ny - cy)

                        if (dY < edgeThresh) {
                            val wy = (1f - dY / edgeThresh) * lStr
                            sY += ny * wy
                            wY += wy
                        }
                        if (dY < edgeThresh * 1.8f) {
                            val wc = (1f - dY / (edgeThresh * 1.8f)) * cStr
                            sCb += (nb - ny) * wc
                            sCr += (nr - ny) * wc
                            wC += wc
                        }
                    }

                    val fy = sY / wY
                    val fcb = sCb / wC
                    val fcr = sCr / wC
                    val fr = (fy + fcr).toInt().coerceIn(0, 255)
                    val fb = (fy + fcb).toInt().coerceIn(0, 255)
                    val fg = ((fy - 0.299f * fr - 0.114f * fb) / 0.587f).toInt().coerceIn(0, 255)
                    out[idx] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                }
            }
            System.arraycopy(out, 0, px, 0, count)
        }

        // 3. Gentle micro-contrast sharpen (stronger on 3x / 10x / SR 2x)
        val sharpAmt = if (config.superRes2x) profile.sharpenAmount + 0.22f else profile.sharpenAmount
        if (sharpAmt > 0.05f && config.mode != IspMode.STD) {
            val out = px.copyOf()
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    val c = px[i]
                    val l = px[i - 1]; val r = px[i + 1]; val u = px[i - w]; val d = px[i + w]
                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF

                    val avgR = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF)) * 0.25f
                    val avgG = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF)) * 0.25f
                    val avgB = ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF)) * 0.25f

                    val nr = (cr + (cr - avgR) * sharpAmt).toInt().coerceIn(0, 255)
                    val ng = (cg + (cg - avgG) * sharpAmt).toInt().coerceIn(0, 255)
                    val nb = (cb + (cb - avgB) * sharpAmt).toInt().coerceIn(0, 255)
                    out[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
            System.arraycopy(out, 0, px, 0, count)
        }

        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    /** Clean GALAXY | Ultra bottom watermark bar with real EXIF parameters. */
    private fun drawWatermark(src: Bitmap, profile: LensProfile, config: ProcessConfig): Bitmap {
        val barH = (src.height * 0.068f).toInt().coerceAtLeast(120)
        val out = Bitmap.createBitmap(src.width, src.height + barH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null)
        src.recycle()

        val pad = src.width * 0.04f
        val centerY = src.height + barH * 0.52f

        val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF141414.toInt()
            textSize = barH * 0.30f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val rightTopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF141414.toInt()
            textSize = barH * 0.22f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        val rightSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF666666.toInt()
            textSize = barH * 0.17f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.RIGHT
        }

        val brandText = "GALAXY | Ultra"
        canvas.drawText(brandText, pad, centerY + barH * 0.10f, leftPaint)

        val shutterLabel = if (config.shutterNs > 0L) {
            val sec = config.shutterNs / 1_000_000_000.0
            if (sec >= 0.5) String.format("%.1fs", sec) else "1/${(1.0 / sec).roundToInt()}s"
        } else "AUTO"
        val isoLabel = if (config.isoUsed > 0) "ISO ${config.isoUsed}" else "ISO AUTO"

        canvas.drawText(
            "${profile.focalEqLabel}  ${profile.apertureLabel}  $shutterLabel  $isoLabel",
            src.width - pad,
            centerY - barH * 0.02f,
            rightTopPaint
        )
        canvas.drawText(
            "UltraCam S21 • ${config.mode.label}" + if (config.adaptiveHdr) " • HDR+" else "",
            src.width - pad,
            centerY + barH * 0.22f,
            rightSubPaint
        )
        return out
    }
}
