package com.avx.s21ultracam

import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.*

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
    val watermarkStyle: WatermarkStyle,
    val watermarkSignature: String,
    val lensId: String,
    val isoUsed: Int,
    val shutterNs: Long,
    val accentColor: Int,
    // Tunable user sliders (0..100)
    val warmth: Int = 50,
    val contrast: Int = 55,
    val saturation: Int = 50,
    val dehazeLevel: Int = 55,
    val denoiseLevel: Int = 55,
    val sharpenLevel: Int = 35,
    val vignetteLevel: Int = 30,
    val grainLevel: Int = 20
)

object ImageProcessor {

    private val workerPool = Executors.newFixedThreadPool(4)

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

    private fun sharpnessScore(bmp: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bmp, 160, 120, false)
        val w = small.width; val h = small.height
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        small.recycle()
        var score = 0L
        for (y in 1 until h - 1) {
            val r = y * w
            for (x in 1 until w - 1) {
                val c = (px[r + x] shr 8) and 0xFF
                val l = (px[r + x - 1] shr 8) and 0xFF
                val ri = (px[r + x + 1] shr 8) and 0xFF
                val u = (px[r - w + x] shr 8) and 0xFF
                val d = (px[r + w + x] shr 8) and 0xFF
                val lap = abs(4 * c - l - ri - u - d)
                score += lap * lap
            }
        }
        return score
    }

    fun processFrames(frames: List<Bitmap>, config: ProcessConfig, onProgress: (Int, String) -> Unit): ByteArray {
        val profile = profileForLens(config.lensId)

        val working: Bitmap = if (frames.size > 1) {
            onProgress(32, "Выбор резкого кадра")
            val sorted = frames.sortedByDescending { sharpnessScore(it) }
            val chosen = sorted.take((sorted.size - 1).coerceAtLeast(2))
            onProgress(46, "Выравнивание ${chosen.size} кадров")
            mergeFramesAligned(chosen)
        } else {
            onProgress(45, "Подготовка")
            frames.first().copy(Bitmap.Config.ARGB_8888, true)
        }

        val w = working.width; val h = working.height
        val px = IntArray(w * h)
        working.getPixels(px, 0, w, 0, 0, w, h)

        if (config.dehaze || config.adaptiveHdr || config.nightMode) {
            onProgress(60, if (config.dehaze) "Антидымка и HDR" else "Адаптивный HDR")
            applyDehazeAndTone(px, w, h, profile, config)
        }

        if (config.smartDenoise && config.denoiseLevel > 0) {
            onProgress(74, "Умный шумодав")
            applySplitDenoiseMt(px, w, h, profile, config)
        }

        onProgress(86, "Стиль ${config.mode.label}")
        applyDistinctStyleMt(px, w, h, config)

        // Thresholded / Coring Unsharp Mask — zero bright white halo on 10x edges!
        val sharpAmt = profile.sharpenBase * (config.sharpenLevel / 35f)
        if (sharpAmt > 0.04f) {
            onProgress(91, "Микроконтраст")
            applyCoringSharpenMt(px, w, h, sharpAmt.coerceAtMost(0.55f))
        }

        working.setPixels(px, 0, w, 0, 0, w, h)

        var finalBmp = working
        if (config.watermarkStyle != WatermarkStyle.OFF) {
            onProgress(95, "Водяной знак")
            finalBmp = drawWatermark(finalBmp, profile, config)
        }

        onProgress(99, "Сохранение")
        val baos = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        finalBmp.recycle()
        return baos.toByteArray()
    }

    private fun mergeFramesAligned(frames: List<Bitmap>): Bitmap {
        val ref = frames[0]
        val w = ref.width; val h = ref.height; val count = w * h
        val refPx = IntArray(count)
        ref.getPixels(refPx, 0, w, 0, 0, w, h)

        val accR = FloatArray(count); val accG = FloatArray(count)
        val accB = FloatArray(count); val accW = FloatArray(count)
        for (i in 0 until count) {
            val p = refPx[i]
            accR[i] = ((p shr 16) and 0xFF).toFloat()
            accG[i] = ((p shr 8) and 0xFF).toFloat()
            accB[i] = (p and 0xFF).toFloat()
            accW[i] = 1f
        }

        val sw = (w / 10).coerceAtLeast(32); val sh = (h / 10).coerceAtLeast(32)
        val refS = Bitmap.createScaledBitmap(ref, sw, sh, false)
        val refLuma = toLuma(refS); refS.recycle()

        val secPx = IntArray(count)
        for (fi in 1 until frames.size) {
            val sec = frames[fi]
            if (sec.width != w || sec.height != h) continue
            val secS = Bitmap.createScaledBitmap(sec, sw, sh, false)
            val secLuma = toLuma(secS); secS.recycle()
            val (sdx, sdy) = estimateShift(refLuma, secLuma, sw, sh, 4)
            val dx = sdx * (w / sw); val dy = sdy * (h / sh)
            sec.getPixels(secPx, 0, w, 0, 0, w, h)

            runStrips(h) { y0, y1 ->
                for (y in y0 until y1) {
                    val sy = y + dy
                    if (sy < 0 || sy >= h) continue
                    val row = y * w; val srow = sy * w
                    for (x in 0 until w) {
                        val sx = x + dx
                        if (sx < 0 || sx >= w) continue
                        val di = row + x
                        val rp = refPx[di]; val sp = secPx[srow + sx]
                        val rr = (rp shr 16) and 0xFF; val rg = (rp shr 8) and 0xFF; val rb = rp and 0xFF
                        val sr = (sp shr 16) and 0xFF; val sg = (sp shr 8) and 0xFF; val sb = sp and 0xFF
                        val diff = abs(sr - rr) + abs(sg - rg) + abs(sb - rb)
                        val wt = when { diff < 24 -> 1.0f; diff < 60 -> 0.4f; diff < 100 -> 0.1f; else -> 0f }
                        if (wt > 0f) { accR[di] += sr * wt; accG[di] += sg * wt; accB[di] += sb * wt; accW[di] += wt }
                    }
                }
            }
        }

        val outPx = IntArray(count)
        runStrips(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val inv = 1f / accW[i]
                outPx[i] = (0xFF shl 24) or
                    ((accR[i] * inv).toInt().coerceIn(0, 255) shl 16) or
                    ((accG[i] * inv).toInt().coerceIn(0, 255) shl 8) or
                    (accB[i] * inv).toInt().coerceIn(0, 255)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(outPx, 0, w, 0, 0, w, h) }
    }

    private fun toLuma(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return IntArray(px.size) { i ->
            val p = px[i]
            (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }
    }

    private fun estimateShift(ref: IntArray, sec: IntArray, w: Int, h: Int, maxShift: Int): Pair<Int, Int> {
        var bdx = 0; var bdy = 0; var best = Long.MAX_VALUE
        val m = maxShift + 3
        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sad = 0L; var y = m
                while (y < h - m) {
                    val r = y * w; val sr = (y + dy) * w; var x = m
                    while (x < w - m) { sad += abs(ref[r + x] - sec[sr + x + dx]); x += 2 }
                    y += 2
                }
                if (sad < best) { best = sad; bdx = dx; bdy = dy }
            }
        }
        return bdx to bdy
    }

    private fun applyDehazeAndTone(px: IntArray, w: Int, h: Int, profile: LensProfile, config: ProcessConfig) {
        val hist = IntArray(256)
        val count = w * h
        for (i in 0 until count step 6) {
            val p = px[i]
            val y = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            hist[y]++
        }
        val sampled = (count / 6).coerceAtLeast(1)
        var p3 = 0; var acc = 0
        for (i in 0..255) { acc += hist[i]; if (acc >= sampled * 0.03) { p3 = i; break } }
        var p97 = 255; acc = 0
        for (i in 255 downTo 0) { acc += hist[i]; if (acc >= sampled * 0.03) { p97 = i; break } }

        val dhzMul = (config.dehazeLevel / 55f)
        val hazeVeil = if (config.dehaze) (p3 * profile.dehazeStrength * dhzMul).coerceIn(0f, 44f) else 0f
        val span = (p97 - hazeVeil).coerceAtLeast(120f)
        // Deeper black point for Leica — zero milky grey shadows!
        val shadowLift = when {
            config.nightMode -> 0.22f
            config.mode == IspMode.LEICA -> 0.0f
            config.adaptiveHdr -> ((34 - p3).coerceIn(0, 26) / 145f)
            else -> 0f
        }

        val lut = IntArray(256)
        for (i in 0..255) {
            val v = if (config.dehaze) ((i - hazeVeil) / span * 255f) else i.toFloat()
            var vn = (v / 255f).coerceIn(0f, 1f)
            if (shadowLift > 0f) {
                vn += shadowLift * (1f - vn) * (1f - vn) * vn * 2.2f
            }
            if ((config.adaptiveHdr || config.nightMode) && vn > 0.74f) {
                val t = (vn - 0.74f) / 0.26f
                vn -= t * t * if (config.nightMode) 0.14f else 0.09f
            }
            lut[i] = (vn.coerceIn(0f, 1f) * 255f).toInt()
        }

        runStrips(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val p = px[i]
                px[i] = (0xFF shl 24) or (lut[(p shr 16) and 0xFF] shl 16) or (lut[(p shr 8) and 0xFF] shl 8) or lut[p and 0xFF]
            }
        }
    }

    private fun applySplitDenoiseMt(px: IntArray, w: Int, h: Int, profile: LensProfile, config: ProcessConfig) {
        val src = px.copyOf()
        val mul = (config.denoiseLevel / 55f) * if (config.nightMode) 1.3f else 1.0f
        val cBase = (profile.chromaDenoise * mul).coerceAtMost(1.0f)
        val lBase = (profile.lumaDenoise * mul).coerceAtMost(0.6f)
        val edgeBase = if (config.nightMode) 26f else 18f

        runStrips(h) { y0, y1 ->
            val ys = y0.coerceAtLeast(1); val ye = y1.coerceAtMost(h - 1)
            for (y in ys until ye) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x; val c = src[idx]
                    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
                    val cy = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    val shadowBoost = 1f + (1f - cy / 255f) * 0.9f
                    val edge = edgeBase * shadowBoost
                    val cStr = cBase * shadowBoost; val lStr = lBase * shadowBoost

                    var sY = cy; var sCb = cb - cy; var sCr = cr - cy; var wY = 1f; var wC = 1f
                    for (k in 0..3) {
                        val ni = when (k) { 0 -> idx - 1; 1 -> idx + 1; 2 -> idx - w; else -> idx + w }
                        val np = src[ni]
                        val nr = (np shr 16) and 0xFF; val ng = (np shr 8) and 0xFF; val nb = np and 0xFF
                        val ny = 0.299f * nr + 0.587f * ng + 0.114f * nb
                        val dY = abs(ny - cy)
                        if (dY < edge) { val wy = (1f - dY / edge) * lStr; sY += ny * wy; wY += wy }
                        if (dY < edge * 1.8f) { val wc = (1f - dY / (edge * 1.8f)) * cStr; sCb += (nb - ny) * wc; sCr += (nr - ny) * wc; wC += wc }
                    }
                    val fy = sY / wY; val fcb = sCb / wC; val fcr = sCr / wC
                    val fr = (fy + fcr).toInt().coerceIn(0, 255)
                    val fb = (fy + fcb).toInt().coerceIn(0, 255)
                    val fg = ((fy - 0.299f * fr - 0.114f * fb) / 0.587f).toInt().coerceIn(0, 255)
                    px[idx] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                }
            }
        }
    }

    private fun applyDistinctStyleMt(px: IntArray, w: Int, h: Int, config: ProcessConfig) {
        val cx = w * 0.5f; val cy = h * 0.5f
        val maxDist2 = cx * cx + cy * cy
        val warmShift = (config.warmth - 50) / 50f * 0.09f // -0.09..+0.09
        val contrastMul = 0.75f + (config.contrast / 100f) * 0.65f
        val satUser = 0.5f + (config.saturation / 100f) * 1.0f
        val vigUser = config.vignetteLevel / 100f
        val grainUser = (config.grainLevel / 100f) * 0.06f

        runStrips(h) { y0, y1 ->
            val rng = Random((y0 * 1337 + config.mode.ordinal * 91).toLong())
            for (y in y0 until y1) {
                val dy = y - cy; val dy2 = dy * dy; val row = y * w
                for (x in 0 until w) {
                    val i = row + x; val p = px[i]
                    var r = ((p shr 16) and 0xFF) / 255f
                    var g = ((p shr 8) and 0xFF) / 255f
                    var b = (p and 0xFF) / 255f
                    val dx = x - cx
                    val r2 = (dx * dx + dy2) / maxDist2

                    when (config.mode) {
                        IspMode.LEICA -> {
                            // Deep true Leica blacks (toe crush) + punchy contrast + gentle warm/cool balance
                            r = sCurve((r - 0.03f).coerceAtLeast(0f) / 0.97f, 1.32f * contrastMul)
                            g = sCurve((g - 0.03f).coerceAtLeast(0f) / 0.97f, 1.30f * contrastMul)
                            b = sCurve((b - 0.03f).coerceAtLeast(0f) / 0.97f, 1.28f * contrastMul)
                            val lum = 0.299f * r + 0.587f * g + 0.114f * b
                            r = lum + (r - lum) * (1.10f * satUser)
                            g = lum + (g - lum) * (1.04f * satUser)
                            b = lum + (b - lum) * (1.00f * satUser)
                            r += (lum - 0.35f) * 0.035f
                            b += (0.35f - lum) * 0.028f
                            val vig = 1f - r2 * (0.28f + vigUser * 0.24f)
                            r *= vig; g *= vig; b *= vig
                        }
                        IspMode.KODAK -> {
                            r = 0.050f + 0.91f * sCurve(r, 1.08f * contrastMul)
                            g = 0.042f + 0.90f * sCurve(g, 1.06f * contrastMul)
                            b = 0.046f + 0.84f * sCurve(b, 1.04f * contrastMul)
                            val lum = 0.299f * r + 0.587f * g + 0.114f * b
                            r = (lum + (r - lum) * (1.14f * satUser)) * 1.055f
                            g = (lum + (g - lum) * (1.03f * satUser)) * 1.01f
                            b = (lum + (b - lum) * (0.88f * satUser)) * 0.92f
                            val vig = 1f - r2 * (0.14f + vigUser * 0.18f)
                            r *= vig; g *= vig; b *= vig
                        }
                        IspMode.FUJI -> {
                            r = sCurve(r, 1.15f * contrastMul)
                            g = sCurve(g, 1.18f * contrastMul)
                            b = sCurve(b, 1.20f * contrastMul)
                            val lum = 0.299f * r + 0.587f * g + 0.114f * b
                            r = (lum + (r - lum) * (0.86f * satUser)) * 0.96f
                            g = (lum + (g - lum) * (1.08f * satUser)) * 1.02f
                            b = (lum + (b - lum) * (1.16f * satUser)) * 1.07f
                            val vig = 1f - r2 * (0.12f + vigUser * 0.16f)
                            r *= vig; g *= vig; b *= vig
                        }
                        IspMode.BW -> {
                            var yMono = 0.52f * r + 0.36f * g + 0.12f * b
                            yMono = sCurve((yMono - 0.025f).coerceAtLeast(0f) / 0.975f, 1.48f * contrastMul)
                            val vig = 1f - r2 * (0.24f + vigUser * 0.25f)
                            r = yMono * vig; g = r; b = r
                        }
                        IspMode.NAT -> {
                            val lum = 0.299f * r + 0.587f * g + 0.114f * b
                            r = lum + (r - lum) * (0.94f * satUser)
                            g = lum + (g - lum) * (0.94f * satUser)
                            b = lum + (b - lum) * (0.94f * satUser)
                        }
                    }

                    // User warmth slider
                    r += warmShift
                    b -= warmShift

                    // User film grain
                    if (grainUser > 0.002f && config.mode != IspMode.NAT) {
                        val gr = (rng.nextFloat() - 0.5f) * grainUser
                        r += gr; g += gr; b += gr
                    }

                    val ir = (r.coerceIn(0f, 1f) * 255f).toInt()
                    val ig = (g.coerceIn(0f, 1f) * 255f).toInt()
                    val ib = (b.coerceIn(0f, 1f) * 255f).toInt()
                    px[i] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
                }
            }
        }
    }

    private fun sCurve(x: Float, strength: Float): Float {
        val c = (x - 0.5f) * strength
        return (0.5f + c / (1f + abs(c) * 0.65f)).coerceIn(0f, 1f)
    }

    /** Thresholded / coring unsharp mask that clamps extreme overshoots (no bright white halos on 10x). */
    private fun applyCoringSharpenMt(px: IntArray, w: Int, h: Int, amt: Float) {
        val src = px.copyOf()
        val coring = 10f
        val maxDelta = 22f
        runStrips(h) { y0, y1 ->
            val ys = y0.coerceAtLeast(1); val ye = y1.coerceAtMost(h - 1)
            for (y in ys until ye) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    val c = src[i]; val l = src[i - 1]; val r = src[i + 1]; val u = src[i - w]; val d = src[i + w]
                    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
                    val ar = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF)) * 0.25f
                    val ag = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF)) * 0.25f
                    val ab = ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF)) * 0.25f

                    val dr = cr - ar; val dg = cg - ag; val db = cb - ab
                    val edgeMag = abs(0.299f * dr + 0.587f * dg + 0.114f * db)
                    if (edgeMag < coring) continue

                    val nr = (cr + (dr * amt).coerceIn(-maxDelta, maxDelta)).toInt().coerceIn(0, 255)
                    val ng = (cg + (dg * amt).coerceIn(-maxDelta, maxDelta)).toInt().coerceIn(0, 255)
                    val nb = (cb + (db * amt).coerceIn(-maxDelta, maxDelta)).toInt().coerceIn(0, 255)
                    px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
    }

    private fun runStrips(h: Int, block: (Int, Int) -> Unit) {
        val threads = 4
        val step = (h + threads - 1) / threads
        val futures = mutableListOf<Future<*>>()
        for (t in 0 until threads) {
            val y0 = t * step; val y1 = minOf(h, y0 + step)
            if (y0 >= y1) break
            futures.add(workerPool.submit { block(y0, y1) })
        }
        for (f in futures) f.get()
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
            val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; textSize = out.width * 0.030f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setShadowLayer(8f, 0f, 2f, 0xAA000000.toInt())
            }
            val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xEEFFFFFF.toInt(); textSize = out.width * 0.020f
                setShadowLayer(6f, 0f, 2f, 0xAA000000.toInt())
            }
            canvas.drawText("Galaxy S21 Ultra", pad, out.height - pad * 1.65f, p1)
            canvas.drawText("$sig  ·  $exifLine", pad, out.height - pad * 0.85f, p2)
            return out
        }

        val isDark = config.watermarkStyle == WatermarkStyle.DARK
        val barH = (src.height * 0.072f).toInt().coerceAtLeast(130)
        val out = Bitmap.createBitmap(src.width, src.height + barH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(if (isDark) 0xFF101014.toInt() else Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null)
        src.recycle()

        val pad = src.width * 0.042f
        val mainColor = if (isDark) Color.WHITE else 0xFF141414.toInt()
        val subColor = if (isDark) 0xFFB0A8B0.toInt() else 0xFF666666.toInt()
        val cy = src.height + barH * 0.50f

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
            config.mode.label + if (config.nightMode) " · NIGHT" else if (config.adaptiveHdr) " · HDR+" else "",
            src.width - pad, cy + barH * 0.22f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = config.accentColor; textSize = barH * 0.15f; textAlign = Paint.Align.RIGHT
            }
        )
        return out
    }
}
