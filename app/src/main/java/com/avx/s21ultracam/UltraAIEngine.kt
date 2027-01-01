package com.avx.s21ultracam

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

data class AiResult(val uri: Uri?, val error: String? = null)

object UltraAIEngine {

    private const val MODEL_PREF = "avx_ai_model_path"
    private const val DEFAULT_TILE = 256
    private const val PAD = 16
    private const val MAX_INPUT_SIDE = 768

    @Volatile private var cancelRequested = false

    // Session cache: avoids re-parsing & re-optimizing the ONNX graph on every tap!
    private val sessionLock = Any()
    private var cachedPath: String? = null
    private var cachedSession: OrtSession? = null
    private var cachedInputName: String = ""
    private var cachedIsNchw: Boolean = true
    private var cachedTileW: Int = DEFAULT_TILE
    private var cachedTileH: Int = DEFAULT_TILE
    private var cachedInputType: OnnxJavaType = OnnxJavaType.FLOAT

    fun cancel() {
        cancelRequested = true
    }

    private fun releaseSessionLocked() {
        runCatching { cachedSession?.close() }
        cachedSession = null
        cachedPath = null
    }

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
            selectModelFile(context, dst)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun listBundledAssets(context: Context): List<String> {
        return try {
            context.assets.list("models")?.filter { it.endsWith(".onnx", ignoreCase = true) } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun importBundledAsset(context: Context, assetName: String): Boolean {
        return try {
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val dst = File(dir, assetName)
            context.assets.open("models/$assetName").use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out) }
            }
            selectModelFile(context, dst)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun listDownloadedModels(context: Context): List<File> {
        val dir = File(context.filesDir, "models")
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    fun selectModelFile(context: Context, file: File) {
        synchronized(sessionLock) {
            if (cachedPath != file.absolutePath) releaseSessionLocked()
        }
        context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE)
            .edit().putString(MODEL_PREF, file.absolutePath).apply()
    }

    fun downloadModelFromUrl(context: Context, urlStr: String, onProgress: (Int) -> Unit): Boolean {
        return try {
            val cleanUrl = urlStr.trim()
            if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return false
            val conn = URL(cleanUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 12000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode !in 200..299) return false
            val rawName = cleanUrl.substringBefore('?').substringAfterLast('/').ifBlank { "downloaded_model.onnx" }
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
            if (dst.length() < 1024) {
                dst.delete()
                return false
            }
            selectModelFile(context, dst)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clearModel(context: Context) {
        synchronized(sessionLock) { releaseSessionLocked() }
        getSavedModelFile(context)?.delete()
        context.getSharedPreferences("avx_ultracam_v6", Context.MODE_PRIVATE).edit().remove(MODEL_PREF).apply()
    }

    /** Fast cached tiled ONNX inference using BASIC_OPT (avoids 5-minute ALL_OPT hang on phone CPU). */
    fun enhanceUri(context: Context, sourceUri: Uri, onProgress: (Int, String) -> Unit): AiResult {
        val modelFile = getSavedModelFile(context) ?: return AiResult(null, "Модель не выбрана")
        cancelRequested = false

        return try {
            val env = OrtEnvironment.getEnvironment()
            val session: OrtSession
            val inputName: String
            val isNchw: Boolean
            val tileW: Int
            val tileH: Int
            val inputType: OnnxJavaType

            synchronized(sessionLock) {
                if (cachedSession == null || cachedPath != modelFile.absolutePath) {
                    releaseSessionLocked()
                    onProgress(8, "Быстрая загрузка модели (BASIC_OPT)...")
                    val opts = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(4)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    }
                    val created = env.createSession(modelFile.absolutePath, opts)
                    val inName = created.inputNames.first()
                    val inInfo = created.inputInfo[inName]?.info as? TensorInfo
                        ?: run {
                            runCatching { created.close() }
                            return AiResult(null, "Неизвестный формат входа ONNX")
                        }
                    val shape = inInfo.shape
                    if (shape.size != 4) {
                        runCatching { created.close() }
                        return AiResult(null, "Ожидается 4D тензор, получено ${shape.size}D")
                    }
                    cachedInputType = inInfo.type
                    if (cachedInputType != OnnxJavaType.FLOAT) {
                        runCatching { created.close() }
                        return AiResult(null, "Неподдерживаемый тип ${cachedInputType} (нужна FP32 .onnx)")
                    }
                    cachedIsNchw = (shape[1] == 3L) || (shape[3] != 3L)
                    val modelH = (if (cachedIsNchw) shape[2] else shape[1]).toInt()
                    val modelW = (if (cachedIsNchw) shape[3] else shape[2]).toInt()
                    cachedTileH = if (modelH > 0) modelH else DEFAULT_TILE
                    cachedTileW = if (modelW > 0) modelW else DEFAULT_TILE
                    cachedInputName = inName
                    cachedPath = modelFile.absolutePath
                    cachedSession = created
                } else {
                    onProgress(12, "Модель из кэша...")
                }
                session = cachedSession!!
                inputName = cachedInputName
                isNchw = cachedIsNchw
                tileW = cachedTileW
                tileH = cachedTileH
                inputType = cachedInputType
            }

            if (inputType != OnnxJavaType.FLOAT) {
                return AiResult(null, "Неподдерживаемый тип $inputType (нужна FP32 .onnx)")
            }
            if (cancelRequested) return AiResult(null, "Отменено")

            val pad = minOf(PAD, minOf(tileW, tileH) / 8)
            val rawBmp = context.contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) }
                ?: return AiResult(null, "Не удалось прочитать фото")

            val maxSide = maxOf(rawBmp.width, rawBmp.height)
            val scaleIn = if (maxSide > MAX_INPUT_SIDE) MAX_INPUT_SIDE.toFloat() / maxSide.toFloat() else 1f
            val src = if (scaleIn < 0.99f) {
                Bitmap.createScaledBitmap(
                    rawBmp,
                    (rawBmp.width * scaleIn).toInt().coerceAtLeast(64),
                    (rawBmp.height * scaleIn).toInt().coerceAtLeast(64),
                    true
                ).also { rawBmp.recycle() }
            } else {
                rawBmp
            }

            val sw = src.width
            val sh = src.height
            val stepX = (tileW - pad * 2).coerceAtLeast(16)
            val stepY = (tileH - pad * 2).coerceAtLeast(16)
            val cols = (sw + stepX - 1) / stepX
            val rows = (sh + stepY - 1) / stepY
            val totalTiles = cols * rows

            val srcPx = IntArray(sw * sh)
            src.getPixels(srcPx, 0, sw, 0, 0, sw, sh)
            src.recycle()

            var outScale = 1
            var outBmp: Bitmap? = null
            var outPx: IntArray? = null
            var done = 0
            val plane = tileW * tileH
            val inShape = if (isNchw) longArrayOf(1L, 3L, tileH.toLong(), tileW.toLong())
            else longArrayOf(1L, tileH.toLong(), tileW.toLong(), 3L)

            onProgress(16, "Старт AI: $totalTiles тайлов (${tileW}×${tileH})")

            for (ry in 0 until rows) {
                for (rx in 0 until cols) {
                    if (cancelRequested) {
                        outBmp?.recycle()
                        return AiResult(null, "Отменено")
                    }
                    val x0 = rx * stepX
                    val y0 = ry * stepY
                    val buf = FloatBuffer.allocate(3 * plane)
                    for (y in 0 until tileH) {
                        val sy = (y0 - pad + y).coerceIn(0, sh - 1)
                        val rOff = sy * sw
                        for (x in 0 until tileW) {
                            val sx = (x0 - pad + x).coerceIn(0, sw - 1)
                            val p = srcPx[rOff + sx]
                            val rf = ((p shr 16) and 0xFF) / 255f
                            val gf = ((p shr 8) and 0xFF) / 255f
                            val bf = (p and 0xFF) / 255f
                            val idx = y * tileW + x
                            if (isNchw) {
                                buf.put(idx, rf)
                                buf.put(plane + idx, gf)
                                buf.put(plane * 2 + idx, bf)
                            } else {
                                buf.put(idx * 3, rf)
                                buf.put(idx * 3 + 1, gf)
                                buf.put(idx * 3 + 2, bf)
                            }
                        }
                    }

                    OnnxTensor.createTensor(env, buf, inShape).use { tensor ->
                        session.run(Collections.singletonMap(inputName, tensor)).use { result ->
                            val outT = result[0] as OnnxTensor
                            val os = outT.info.shape
                            val oh = (if (isNchw) os[2] else os[1]).toInt()
                            val ow = (if (isNchw) os[3] else os[2]).toInt()
                            if (outBmp == null) {
                                outScale = (ow / tileW).coerceIn(1, 4)
                                outBmp = Bitmap.createBitmap(sw * outScale, sh * outScale, Bitmap.Config.ARGB_8888)
                                outPx = IntArray(sw * outScale * sh * outScale)
                            }
                            val outBuf = outT.floatBuffer
                            val outPlane = ow * oh
                            val fullW = sw * outScale
                            val fullH = sh * outScale
                            val vPad = pad * outScale
                            for (y in vPad until (oh - vPad)) {
                                val dy = y0 * outScale + (y - vPad)
                                if (dy !in 0 until fullH) continue
                                for (x in vPad until (ow - vPad)) {
                                    val dx = x0 * outScale + (x - vPad)
                                    if (dx !in 0 until fullW) continue
                                    val ti = y * ow + x
                                    val r = (if (isNchw) outBuf.get(ti) else outBuf.get(ti * 3)).coerceIn(0f, 1f)
                                    val g = (if (isNchw) outBuf.get(outPlane + ti) else outBuf.get(ti * 3 + 1)).coerceIn(0f, 1f)
                                    val b = (if (isNchw) outBuf.get(outPlane * 2 + ti) else outBuf.get(ti * 3 + 2)).coerceIn(0f, 1f)
                                    outPx!![dy * fullW + dx] = (0xFF shl 24) or
                                        ((r * 255f).toInt() shl 16) or
                                        ((g * 255f).toInt() shl 8) or
                                        (b * 255f).toInt()
                                }
                            }
                        }
                    }
                    done++
                    onProgress(18 + ((done.toFloat() / totalTiles) * 74f).toInt(), "AI тайл $done/$totalTiles (${outScale}×)")
                }
            }

            val finalBmp = outBmp ?: return AiResult(null, "Пустой выход модели")
            finalBmp.setPixels(outPx!!, 0, finalBmp.width, 0, 0, finalBmp.width, finalBmp.height)

            onProgress(95, "Сохранение AI-копии...")
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ULTRACAM_AI_${outScale}x_${ts}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return AiResult(null, "Ошибка MediaStore")
            context.contentResolver.openOutputStream(uri)?.use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
            }
            finalBmp.recycle()
            AiResult(uri, null)
        } catch (e: Throwable) {
            AiResult(null, "${e.javaClass.simpleName}: ${e.message?.take(110) ?: "unknown"}")
        }
    }
}
