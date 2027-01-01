package com.avx.s21ultracam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

/**
 * Local offline AI reconstruction / Super-Resolution engine powered by ONNX Runtime Mobile.
 * Supports any user-loaded NCHW FP32 .onnx SR or Denoise model (Real-ESRGAN lite, SPAN, SwinIR-lite, NAFNet).
 * Processes images in overlapping 256x256 tiles so Snapdragon 888 never OOMs and tile seams stay invisible.
 */
object UltraAIEngine {

    private const val MODEL_PREF = "avx_ai_model_path"
    private const val TILE = 256
    private const val PAD = 16

    fun getSavedModelFile(context: Context): File? {
        val path = context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
            .getString(MODEL_PREF, null) ?: return null
        val f = File(path)
        return if (f.exists() && f.length() > 1024) f else null
    }

    fun getModelName(context: Context): String? = getSavedModelFile(context)?.name

    fun importModelFromUri(context: Context, uri: Uri, displayName: String): Boolean {
        return try {
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .let { if (it.endsWith(".onnx", ignoreCase = true)) it else "$it.onnx" }
            val dst = File(dir, safeName)
            context.contentResolver.openInputStream(uri)?.use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            } ?: return false
            context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
                .edit().putString(MODEL_PREF, dst.absolutePath).apply()
            true
        } catch (_: Exception) {
            false
        }
    }


    fun listBundledAssets(context: Context): List<String> = try {
        context.assets.list("models")?.filter { it.endsWith(".onnx", ignoreCase = true) } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    fun importBundledAsset(context: Context, assetName: String): Boolean = try {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val dst = File(dir, assetName)
        context.assets.open("models/$assetName").use { inp ->
            dst.outputStream().use { out -> inp.copyTo(out) }
        }
        context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
            .edit().putString(MODEL_PREF, dst.absolutePath).apply()
        true
    } catch (_: Exception) { false }

    fun listDownloadedModels(context: Context): List<File> {
        val dir = File(context.filesDir, "models")
        return dir.listFiles()?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) }?.sortedBy { it.name } ?: emptyList()
    }

    fun selectModelFile(context: Context, file: File) {
        context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
            .edit().putString(MODEL_PREF, file.absolutePath).apply()
    }

    fun downloadModelFromUrl(
        context: Context,
        urlStr: String,
        onProgress: (Int) -> Unit
    ): Boolean {
        return try {
            val cleanUrl = urlStr.trim()
            if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return false
            val conn = java.net.URL(cleanUrl).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 12000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode !in 200..299) return false

            val rawName = cleanUrl.substringBefore('?').substringAfterLast('/')
                .ifBlank { "downloaded_model.onnx" }
            val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .let { if (it.endsWith(".onnx", ignoreCase = true)) it else "$it.onnx" }
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val dst = File(dir, safeName)
            val total = conn.contentLengthLong
            conn.inputStream.use { inp ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var readTotal = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) onProgress(((readTotal * 100L) / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            conn.disconnect()
            if (dst.length() < 1024) { dst.delete(); return false }
            selectModelFile(context, dst)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clearModel(context: Context) {
        getSavedModelFile(context)?.delete()
        context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
            .edit().remove(MODEL_PREF).apply()
    }

    /**
     * Runs tiled ONNX inference on [sourceUri], preserves the original image, and saves a new _AI.jpg copy.
     */
    fun enhanceUri(
        context: Context,
        sourceUri: Uri,
        onProgress: (Int, String) -> Unit
    ): Uri? {
        val modelFile = getSavedModelFile(context) ?: return null
        var env: OrtEnvironment? = null
        var session: OrtSession? = null
        return try {
            onProgress(10, "Загрузка AI-модели...")
            env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            session = env.createSession(modelFile.absolutePath, opts)
            val inputName = session.inputNames.first()

            onProgress(18, "Чтение кадра...")
            val rawBmp = context.contentResolver.openInputStream(sourceUri)?.use {
                BitmapFactory.decodeStream(it)
            } ?: return null

            // Cap input safely so 2x/4x output stays comfortably inside memory
            val maxIn = 1200
            val scaleIn = if (maxOf(rawBmp.width, rawBmp.height) > maxIn) {
                maxIn.toFloat() / maxOf(rawBmp.width, rawBmp.height).toFloat()
            } else 1f
            val src = if (scaleIn < 0.99f) {
                Bitmap.createScaledBitmap(
                    rawBmp,
                    (rawBmp.width * scaleIn).toInt().coerceAtLeast(64),
                    (rawBmp.height * scaleIn).toInt().coerceAtLeast(64),
                    true
                ).also { rawBmp.recycle() }
            } else rawBmp

            val sw = src.width
            val sh = src.height
            val step = TILE - PAD * 2
            val cols = (sw + step - 1) / step
            val rows = (sh + step - 1) / step
            val totalTiles = cols * rows

            var outScale = 1
            var outBmp: Bitmap? = null
            var outPx: IntArray? = null
            var done = 0

            val srcPx = IntArray(sw * sh)
            src.getPixels(srcPx, 0, sw, 0, 0, sw, sh)
            src.recycle()

            for (ry in 0 until rows) {
                for (rx in 0 until cols) {
                    val x0 = rx * step
                    val y0 = ry * step
                    val tw = minOf(TILE, sw - x0 + PAD * 2).coerceAtLeast(16)
                    val th = minOf(TILE, sh - y0 + PAD * 2).coerceAtLeast(16)

                    // Extract padded tile into NCHW FloatBuffer [1, 3, th, tw] in 0..1
                    val buf = FloatBuffer.allocate(3 * th * tw)
                    val plane = th * tw
                    for (y in 0 until th) {
                        val sy = (y0 - PAD + y).coerceIn(0, sh - 1)
                        val rowOff = sy * sw
                        for (x in 0 until tw) {
                            val sx = (x0 - PAD + x).coerceIn(0, sw - 1)
                            val p = srcPx[rowOff + sx]
                            val idx = y * tw + x
                            buf.put(idx, ((p shr 16) and 0xFF) / 255f)
                            buf.put(plane + idx, ((p shr 8) and 0xFF) / 255f)
                            buf.put(plane * 2 + idx, (p and 0xFF) / 255f)
                        }
                    }

                    val shape = longArrayOf(1L, 3L, th.toLong(), tw.toLong())
                    val tensor = OnnxTensor.createTensor(env, buf, shape)
                    tensor.use { t ->
                        session.run(Collections.singletonMap(inputName, t)).use { result ->
                            val outTensor = result[0] as OnnxTensor
                            val outShape = outTensor.info.shape
                            val oh = outShape[2].toInt()
                            val ow = outShape[3].toInt()
                            if (outBmp == null) {
                                outScale = (ow / tw).coerceIn(1, 4)
                                outBmp = Bitmap.createBitmap(sw * outScale, sh * outScale, Bitmap.Config.ARGB_8888)
                                outPx = IntArray(sw * outScale * sh * outScale)
                            }
                            val outBuf = outTensor.floatBuffer
                            val outPlane = ow * oh
                            val fullW = sw * outScale
                            val validPad = PAD * outScale

                            for (y in validPad until (oh - validPad)) {
                                val dy = y0 * outScale + (y - validPad)
                                if (dy < 0 || dy >= sh * outScale) continue
                                for (x in validPad until (ow - validPad)) {
                                    val dx = x0 * outScale + (x - validPad)
                                    if (dx < 0 || dx >= fullW) continue
                                    val ti = y * ow + x
                                    val r = (outBuf.get(ti).coerceIn(0f, 1f) * 255f).toInt()
                                    val g = (outBuf.get(outPlane + ti).coerceIn(0f, 1f) * 255f).toInt()
                                    val b = (outBuf.get(outPlane * 2 + ti).coerceIn(0f, 1f) * 255f).toInt()
                                    outPx!![dy * fullW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                                }
                            }
                        }
                    }

                    done++
                    val pct = 20 + ((done.toFloat() / totalTiles) * 70f).toInt()
                    onProgress(pct, "AI реконструкция $done/$totalTiles (${outScale}×)")
                }
            }

            val finalBmp = outBmp ?: return null
            val finalPx = outPx ?: return null
            finalBmp.setPixels(finalPx, 0, finalBmp.width, 0, 0, finalBmp.width, finalBmp.height)

            onProgress(95, "Сохранение AI-копии...")
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ULTRACAM_AI_${outScale}x_${ts}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            context.contentResolver.openOutputStream(uri)?.use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
            }
            finalBmp.recycle()
            onProgress(100, "AI готово (${outScale}×)")
            uri
        } catch (_: Exception) {
            null
        } finally {
            runCatching { session?.close() }
        }
    }
}
