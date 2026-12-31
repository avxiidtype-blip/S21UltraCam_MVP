package com.avx.s21ultracam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class Camera2Controller(
    private val context: Context,
    private val textureView: TextureView,
    private val prefs: CameraPrefs,
    private val onProgress: (Int, String) -> Unit,
    private val onProgressDone: () -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPhotoSaved: (Uri, String) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val openCloseLock = Semaphore(1)

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val sessionExecutor = Executors.newSingleThreadExecutor()
    private val processingExecutor = Executors.newSingleThreadExecutor()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    private var currentLens: CameraLensInfo? = null
    private var currentChars: CameraCharacteristics? = null
    private var currentPreviewSize: Size = Size(1440, 1080)
    private var evOffsetSteps = 0
    private var evRange: Range<Int> = Range(0, 0)
    private var isoRange: Range<Int> = Range(50, 3200)
    private var shutterRange: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var minFocusDist: Float = 0f
    private var supportsOis: Boolean = false
    private var openToken = 0

    var nightMode: Boolean = false
    var digitalZoom: Float = 1.0f
    var manualIso: Int? = null
    var manualShutterNs: Long? = null
    var manualFocusDist: Float? = null
    var stabilityLevel: StabilityLevel = StabilityLevel.STABLE

    private val burstLock = Any()
    private val burstFrames = mutableListOf<Bitmap>()
    private var expectedBurstCount = 1
    private var lastIsoUsed = 0
    private var lastShutterUsed = 0L
    private var lastOrientation = 90

    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null

    fun startBackground() {
        if (bgThread != null) return
        bgThread = HandlerThread("S21Camera2Bg").also {
            it.start()
            bgHandler = Handler(it.looper)
        }
    }

    fun stopBackground() {
        closeCamera()
        bgThread?.quitSafely()
        try { bgThread?.join(500) } catch (_: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    fun getEvRange(): Range<Int> = evRange
    fun getIsoRange(): Range<Int> = isoRange
    fun getShutterRange(): Range<Long> = shutterRange
    fun getMinFocusDist(): Float = minFocusDist
    fun hasOis(): Boolean = supportsOis

    fun applyPreviewSettings() {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        try {
            applyExposureAndFocus(builder)
            applyZoomCrop(builder, chars)
            applyStabilization(builder)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    fun setEvSteps(steps: Int) {
        evOffsetSteps = steps.coerceIn(evRange.lower, evRange.upper)
        applyPreviewSettings()
    }

    fun updatePreviewTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        val bufW = currentPreviewSize.height.toFloat()
        val bufH = currentPreviewSize.width.toFloat()
        val viewRatio = viewW.toFloat() / viewH.toFloat()
        val bufRatio = bufW / bufH
        val matrix = Matrix()
        var scaleX = 1f; var scaleY = 1f
        if (bufRatio > viewRatio) scaleX = bufRatio / viewRatio else scaleY = viewRatio / bufRatio
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        textureView.post { textureView.setTransform(matrix) }
    }

    @SuppressLint("MissingPermission")
    fun openLens(lens: CameraLensInfo) {
        startBackground()
        val handler = bgHandler ?: return
        val myToken = ++openToken

        handler.post {
            if (myToken != openToken) return@post
            closeCameraInternal()
            if (!textureView.isAvailable) return@post

            currentLens = lens
            digitalZoom = 1.0f

            var acquired = false
            try {
                acquired = openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)
                if (!acquired || myToken != openToken) {
                    if (acquired) openCloseLock.release()
                    return@post
                }

                val chars = manager.getCameraCharacteristics(lens.id)
                currentChars = chars
                evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
                isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
                shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
                minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                supportsOis = oisModes?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                evOffsetSteps = 0

                onStatus("Открытие ID ${lens.id}...")
                manager.openCamera(lens.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        openCloseLock.release()
                        if (myToken != openToken) { camera.close(); return }
                        cameraDevice = camera
                        createCaptureSession(myToken)
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        openCloseLock.release(); camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        onStatus("Отключено")
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        openCloseLock.release(); camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        onStatus("Ошибка $error")
                    }
                }, handler)
            } catch (_: Exception) {
                if (acquired) openCloseLock.release()
                onStatus("Ошибка открытия")
            }
        }
    }

    private fun createCaptureSession(myToken: Int) {
        if (myToken != openToken) return
        val camera = cameraDevice ?: return
        val chars = currentChars ?: return
        val handler = bgHandler ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return
        val lens = currentLens ?: return

        try {
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 960))
            val previewSize = previewSizes
                .filter { it.width <= 1440 && it.height <= 1080 && abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.1f }
                .maxByOrNull { it.width * it.height }
                ?: previewSizes.first()

            currentPreviewSize = previewSize
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            updatePreviewTransform(textureView.width, textureView.height)
            val previewSurface = Surface(surfaceTexture)

            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(4000, 3000))
            val jpegSize = jpegSizes
                .filter { abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.1f }
                .maxByOrNull { it.width * it.height }
                ?: jpegSizes.maxByOrNull { it.width * it.height }
                ?: Size(4000, 3000)

            jpegReader?.close()
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 8).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes); img.close()

                    if (prefs.rawOnlyMode) return@setOnImageAvailableListener
                    val bmp = ImageProcessor.decodeUpright(bytes) ?: return@setOnImageAvailableListener
                    val toProcess: List<Bitmap>?
                    val got: Int; val exp: Int
                    synchronized(burstLock) {
                        burstFrames.add(bmp)
                        got = burstFrames.size; exp = expectedBurstCount
                        if (got >= exp) {
                            toProcess = burstFrames.toList(); burstFrames.clear()
                        } else toProcess = null
                    }

                    if (toProcess == null) {
                        onProgress(5 + ((got.toFloat() / exp) * 25f).toInt(), "Кадр $got / $exp")
                    } else {
                        val lensId = lens.id
                        val style = IspMode.entries[prefs.styleIndex]
                        val cfg = ProcessConfig(
                            mode = style,
                            adaptiveHdr = prefs.adaptiveHdr,
                            nightMode = nightMode,
                            dehaze = prefs.dehazeOn,
                            smartDenoise = prefs.smartDenoise,
                            watermarkStyle = WatermarkStyle.entries[prefs.watermarkIndex],
                            watermarkSignature = prefs.watermarkSignature,
                            lensId = lensId,
                            isoUsed = lastIsoUsed,
                            shutterNs = lastShutterUsed,
                            accentColor = prefs.accentColor,
                            warmth = prefs.warmth,
                            contrast = prefs.contrast,
                            saturation = prefs.saturation,
                            dehazeLevel = prefs.dehazeLevel,
                            denoiseLevel = prefs.denoiseLevel,
                            sharpenLevel = prefs.sharpenLevel,
                            vignetteLevel = prefs.vignetteLevel,
                            grainLevel = prefs.grainLevel
                        )
                        processingExecutor.execute {
                            val resultBytes = ImageProcessor.processFrames(toProcess, cfg) { pct, lbl -> onProgress(pct, lbl) }
                            toProcess.forEach { if (!it.isRecycled) it.recycle() }
                            val tag = cfg.mode.label.replace("/", "") + if (cfg.nightMode) "_NIGHT" else ""
                            val uri = saveJpeg(resultBytes, lensId, tag)
                            onProgressDone()
                            if (uri != null) onPhotoSaved(uri, "Готово") else onStatus("Ошибка сохр.")
                        }
                    }
                }, handler)
            }

            val outputs = mutableListOf<Surface>(previewSurface, jpegReader!!.surface)
            rawReader?.close(); rawReader = null
            if (lens.supportsRaw && !lens.isFront) {
                val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                if (rawSize != null) {
                    rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                        setOnImageAvailableListener({ reader ->
                            pendingRawImage?.close()
                            pendingRawImage = reader.acquireLatestImage()
                            tryFlushDng()
                        }, handler)
                    }
                    outputs.add(rawReader!!.surface)
                }
            }

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                applyExposureAndFocus(this)
                applyZoomCrop(this, chars)
                applyStabilization(this)
            }
            previewRequestBuilder = builder

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null || myToken != openToken) return
                    captureSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), null, handler)
                        onStatus(if (supportsOis) "OIS ВКЛ · Готово" else "Готово")
                    } catch (_: Exception) { onStatus("PREV ERR") }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) { onStatus("CFG FAIL") }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                camera.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs.map { OutputConfiguration(it) }, sessionExecutor, callback)
                )
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(outputs, callback, handler)
            }
        } catch (_: Exception) { onStatus("CFG ERR") }
    }

    fun takePhoto(displayRotationDegrees: Int) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        val jpegSurface = jpegReader?.surface ?: return
        val handler = bgHandler ?: return

        handler.post {
            try {
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                lastOrientation = (sensorOrientation - displayRotationDegrees + 360) % 360

                if (prefs.rawOnlyMode && rawReader != null) {
                    onProgress(40, "Съёмка RAW DNG")
                    val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawReader!!.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyExposureAndFocus(this)
                        applyStabilization(this)
                    }
                    session.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                            lastIsoUsed = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                            lastShutterUsed = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                            pendingRawResult = res; tryFlushDng(); onProgressDone(); onStatus("DNG сохранён")
                        }
                    }, handler)
                    return@post
                }

                val targetFrames = prefs.burstFrames
                val burstCount = when {
                    nightMode && stabilityLevel == StabilityLevel.STABLE -> maxOf(targetFrames, 6)
                    nightMode -> minOf(targetFrames, 4)
                    prefs.adaptiveHdr && stabilityLevel == StabilityLevel.SHAKE -> minOf(targetFrames, 3)
                    prefs.adaptiveHdr -> targetFrames
                    else -> 1
                }

                synchronized(burstLock) {
                    burstFrames.forEach { if (!it.isRecycled) it.recycle() }
                    burstFrames.clear()
                    expectedBurstCount = burstCount
                }

                val evOffsets = when {
                    manualIso != null || manualShutterNs != null -> List(burstCount) { 0 }
                    nightMode -> List(burstCount) { if (it == 0) 0 else 1 }
                    prefs.adaptiveHdr && burstCount >= 3 -> listOf(0, -2, -1, 1, 0, -1).take(burstCount)
                    else -> List(burstCount) { 0 }
                }

                val requests = mutableListOf<CaptureRequest>()
                for (idx in 0 until burstCount) {
                    requests.add(camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegSurface)
                        if (idx == 0 && prefs.saveRawToo && rawReader != null) addTarget(rawReader!!.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyExposureAndFocus(this, evDelta = evOffsets[idx])
                        applyZoomCrop(this, chars)
                        applyStabilization(this)
                        set(CaptureRequest.JPEG_ORIENTATION, lastOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                    }.build())
                }

                onProgress(5, "Кадр 0 / $burstCount")
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        lastIsoUsed = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                        lastShutterUsed = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        if (prefs.saveRawToo && pendingRawResult == null) { pendingRawResult = res; tryFlushDng() }
                    }
                }
                if (requests.size == 1) session.capture(requests[0], cb, handler)
                else session.captureBurst(requests, cb, handler)
            } catch (_: Exception) {
                onProgressDone(); onStatus("CAP ERR")
            }
        }
    }

    private fun applyStabilization(builder: CaptureRequest.Builder) {
        if (supportsOis) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
    }

    private fun applyExposureAndFocus(builder: CaptureRequest.Builder, evDelta: Int = 0) {
        val mIso = manualIso; val mShutter = manualShutterNs
        if (mIso != null || mShutter != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, (mIso ?: 200).coerceIn(isoRange.lower, isoRange.upper))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, (mShutter ?: 8_000_000L).coerceIn(shutterRange.lower, shutterRange.upper))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (evOffsetSteps + evDelta).coerceIn(evRange.lower, evRange.upper))
        }
        val mf = manualFocusDist
        if (mf != null && minFocusDist > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf.coerceIn(0f, minFocusDist))
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    private fun applyZoomCrop(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
        val z = digitalZoom.coerceIn(1f, maxZoom)
        if (z <= 1.01f) { builder.set(CaptureRequest.SCALER_CROP_REGION, active); return }
        val cw = (active.width() / z).toInt(); val ch = (active.height() / z).toInt()
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect((active.width() - cw) / 2, (active.height() - ch) / 2, (active.width() + cw) / 2, (active.height() + ch) / 2))
    }

    fun triggerFocus(normX: Float, normY: Float) {
        val builder = previewRequestBuilder ?: return; val session = captureSession ?: return
        val chars = currentChars ?: return; val handler = bgHandler ?: return
        if (manualFocusDist != null) return
        val rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cx = (normY * rect.width()).toInt().coerceIn(0, rect.width() - 1)
        val cy = ((1f - normX) * rect.height()).toInt().coerceIn(0, rect.height() - 1)
        val half = 150
        val metering = arrayOf(MeteringRectangle((cx - half).coerceAtLeast(rect.left), (cy - half).coerceAtLeast(rect.top), (half * 2).coerceAtMost(rect.width()), (half * 2).coerceAtMost(rect.height()), 1000))
        try {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (_: Exception) {}
    }

    private fun tryFlushDng() {
        val img = pendingRawImage ?: return; val res = pendingRawResult ?: return; val chars = currentChars ?: return
        pendingRawImage = null; pendingRawResult = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ULTRACAM_${timestamp()}_ID${currentLens?.id ?: "x"}.dng")
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam/RAW")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    DngCreator(chars, res).use { creator ->
                        val exifOri = when (lastOrientation) {
                            90 -> ExifInterface.ORIENTATION_ROTATE_90
                            180 -> ExifInterface.ORIENTATION_ROTATE_180
                            270 -> ExifInterface.ORIENTATION_ROTATE_270
                            else -> ExifInterface.ORIENTATION_NORMAL
                        }
                        creator.setOrientation(exifOri)
                        creator.writeImage(out, img)
                    }
                }
            }
        } catch (_: Exception) {} finally { img.close() }
    }

    private fun saveJpeg(bytes: ByteArray, lensId: String, mode: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ULTRACAM_${timestamp()}_ID${lensId}_${mode}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            uri
        } catch (_: Exception) { null }
    }

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun closeCamera() {
        val handler = bgHandler
        if (handler != null) handler.post { closeCameraInternal() } else closeCameraInternal()
    }

    private fun closeCameraInternal() {
        try {
            openCloseLock.acquire()
            captureSession?.close(); captureSession = null
            cameraDevice?.close(); cameraDevice = null
            jpegReader?.close(); jpegReader = null
            rawReader?.close(); rawReader = null
            pendingRawImage?.close(); pendingRawImage = null
            pendingRawResult = null
        } catch (_: Exception) {} finally { openCloseLock.release() }
    }
}
