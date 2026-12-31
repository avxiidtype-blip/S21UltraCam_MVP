package com.avx.s21ultracam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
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
    private var activeRaw = false
    private var evOffsetSteps = 0
    private var evRange: Range<Int> = Range(0, 0)
    private var isoRange: Range<Int> = Range(50, 3200)
    private var shutterRange: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var minFocusDist: Float = 0f

    // Runtime controls
    var ispMode: IspMode = IspMode.NAT
    var adaptiveHdr: Boolean = true
    var smartDenoise: Boolean = true
    var superRes2x: Boolean = false
    var watermark: Boolean = false
    var digitalZoom: Float = 1.0f
    var manualIso: Int? = null
    var manualShutterNs: Long? = null
    var manualFocusDist: Float? = null
    var isShaking: Boolean = false

    // Burst collector
    private val burstLock = Any()
    private val burstFrames = mutableListOf<Bitmap>()
    private var expectedBurstCount = 1
    private var lastIsoUsed = 0
    private var lastShutterUsed = 0L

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
        try {
            bgThread?.join(500)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    fun getEvRange(): Range<Int> = evRange
    fun getIsoRange(): Range<Int> = isoRange
    fun getShutterRange(): Range<Long> = shutterRange
    fun getMinFocusDist(): Float = minFocusDist

    fun applyPreviewSettings() {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        try {
            applyExposureAndFocus(builder, chars)
            applyZoomCrop(builder, chars)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {
        }
    }

    fun setEvSteps(steps: Int) {
        evOffsetSteps = steps.coerceIn(evRange.lower, evRange.upper)
        applyPreviewSettings()
    }

    @SuppressLint("MissingPermission")
    fun openLens(lens: CameraLensInfo, enableRaw: Boolean) {
        startBackground()
        val handler = bgHandler ?: return

        handler.post {
            closeCameraInternal()
            if (!textureView.isAvailable) return@post

            currentLens = lens
            activeRaw = enableRaw && lens.supportsRaw && !lens.isFront
            digitalZoom = 1.0f

            var acquired = false
            try {
                acquired = openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)
                if (!acquired) {
                    onStatus("BUSY")
                    return@post
                }

                val chars = manager.getCameraCharacteristics(lens.id)
                currentChars = chars
                evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
                isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
                shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
                minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                evOffsetSteps = 0

                onStatus("OPEN ${lens.id}")
                manager.openCamera(lens.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        openCloseLock.release()
                        cameraDevice = camera
                        createCaptureSession()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        openCloseLock.release()
                        camera.close()
                        cameraDevice = null
                        onStatus("DISC")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        openCloseLock.release()
                        camera.close()
                        cameraDevice = null
                        onStatus("ERR $error")
                    }
                }, handler)
            } catch (_: Exception) {
                if (acquired) openCloseLock.release()
                onStatus("OPEN ERR")
            }
        }
    }

    private fun createCaptureSession() {
        val camera = cameraDevice ?: return
        val chars = currentChars ?: return
        val handler = bgHandler ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return

        try {
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run {
                onStatus("NO MAP")
                return
            }

            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 960))
            val previewSize = previewSizes
                .filter { it.width <= 1440 && it.height <= 1080 && abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.1f }
                .maxByOrNull { it.width * it.height }
                ?: previewSizes.first()

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(surfaceTexture)

            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(4000, 3000))
            val jpegSize = jpegSizes
                .filter { abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.1f }
                .maxByOrNull { it.width * it.height }
                ?: jpegSizes.maxByOrNull { it.width * it.height }
                ?: Size(4000, 3000)

            jpegReader?.close()
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 6).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buffer = img.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    img.close()

                    // Honor EXIF rotation immediately so telephoto frames are never upside down
                    val bmp = ImageProcessor.decodeUpright(bytes) ?: return@setOnImageAvailableListener
                    val toProcess: List<Bitmap>?
                    synchronized(burstLock) {
                        burstFrames.add(bmp)
                        if (burstFrames.size >= expectedBurstCount) {
                            toProcess = burstFrames.toList()
                            burstFrames.clear()
                        } else {
                            onStatus("STK ${burstFrames.size}/$expectedBurstCount")
                            toProcess = null
                        }
                    }

                    if (toProcess != null) {
                        val lensId = currentLens?.id ?: "0"
                        val cfg = ProcessConfig(
                            mode = ispMode,
                            adaptiveHdr = adaptiveHdr,
                            smartDenoise = smartDenoise,
                            superRes2x = superRes2x,
                            watermark = watermark,
                            lensId = lensId,
                            isoUsed = lastIsoUsed,
                            shutterNs = lastShutterUsed
                        )
                        processingExecutor.execute {
                            onStatus("ISP...")
                            val resultBytes = ImageProcessor.processFrames(toProcess, cfg)
                            toProcess.forEach { if (!it.isRecycled) it.recycle() }
                            val tag = buildString {
                                append(cfg.mode.label.replace("&", ""))
                                if (cfg.adaptiveHdr) append("_HDR")
                                if (cfg.superRes2x) append("_SR")
                            }
                            val uri = saveJpeg(resultBytes, lensId, tag)
                            if (uri != null) {
                                onPhotoSaved(uri, "SAVED")
                            } else {
                                onStatus("SAVE ERR")
                            }
                        }
                    }
                }, handler)
            }

            val outputs = mutableListOf<Surface>(previewSurface, jpegReader!!.surface)

            rawReader?.close()
            rawReader = null
            if (activeRaw) {
                val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
                if (!rawSizes.isNullOrEmpty()) {
                    val rawSize = rawSizes.maxByOrNull { it.width * it.height }
                    if (rawSize != null) {
                        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                            setOnImageAvailableListener({ reader ->
                                pendingRawImage?.close()
                                pendingRawImage = reader.acquireLatestImage()
                                tryFlushDng()
                            }, handler)
                        }
                        outputs.add(rawReader!!.surface)
                    } else {
                        activeRaw = false
                    }
                } else {
                    activeRaw = false
                }
            }

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                applyExposureAndFocus(this, chars)
                applyZoomCrop(this, chars)
            }
            previewRequestBuilder = builder

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), null, handler)
                        onStatus("READY")
                    } catch (_: Exception) {
                        onStatus("PREV ERR")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onStatus("CFG FAIL")
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = outputs.map { OutputConfiguration(it) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    sessionExecutor,
                    callback
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(outputs, callback, handler)
            }
        } catch (_: Exception) {
            onStatus("CFG ERR")
        }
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
                val jpegOrientation = (sensorOrientation - displayRotationDegrees + 360) % 360

                val useBurst = adaptiveHdr || superRes2x
                val burstCount = when {
                    !useBurst -> 1
                    isShaking -> 3
                    else -> 4
                }

                synchronized(burstLock) {
                    burstFrames.forEach { if (!it.isRecycled) it.recycle() }
                    burstFrames.clear()
                    expectedBurstCount = burstCount
                }

                val requests = mutableListOf<CaptureRequest>()
                val evOffsets = if (adaptiveHdr && manualIso == null && manualShutterNs == null && burstCount >= 3) {
                    listOf(0, -2, -1, 1).take(burstCount)
                } else {
                    List(burstCount) { 0 }
                }

                for (idx in 0 until burstCount) {
                    val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegSurface)
                        if (idx == 0 && activeRaw && rawReader != null) {
                            addTarget(rawReader!!.surface)
                        }
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        applyExposureAndFocus(this, chars, evDelta = evOffsets[idx])
                        applyZoomCrop(this, chars)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                    }
                    requests.add(b.build())
                }

                onStatus(if (burstCount > 1) "BURST $burstCount..." else "CAP...")
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        lastIsoUsed = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                        lastShutterUsed = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        if (activeRaw && pendingRawResult == null) {
                            pendingRawResult = result
                            tryFlushDng()
                        }
                    }
                }

                if (requests.size == 1) {
                    session.capture(requests[0], cb, handler)
                } else {
                    session.captureBurst(requests, cb, handler)
                }
            } catch (_: Exception) {
                onStatus("CAP ERR")
            }
        }
    }

    private fun applyExposureAndFocus(builder: CaptureRequest.Builder, chars: CameraCharacteristics, evDelta: Int = 0) {
        val mIso = manualIso
        val mShutter = manualShutterNs
        if (mIso != null || mShutter != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(
                CaptureRequest.SENSOR_SENSITIVITY,
                (mIso ?: 200).coerceIn(isoRange.lower, isoRange.upper)
            )
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                (mShutter ?: 8_000_000L).coerceIn(shutterRange.lower, shutterRange.upper)
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val totalEv = (evOffsetSteps + evDelta).coerceIn(evRange.lower, evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, totalEv)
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
        if (z <= 1.01f) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, active)
            return
        }
        val cropW = (active.width() / z).toInt()
        val cropH = (active.height() / z).toInt()
        val left = (active.width() - cropW) / 2
        val top = (active.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    fun triggerFocus(normX: Float, normY: Float) {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        val handler = bgHandler ?: return
        if (manualFocusDist != null) return

        val rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cx = (normY * rect.width()).toInt().coerceIn(0, rect.width() - 1)
        val cy = ((1f - normX) * rect.height()).toInt().coerceIn(0, rect.height() - 1)
        val half = 150
        val left = (cx - half).coerceAtLeast(rect.left)
        val top = (cy - half).coerceAtLeast(rect.top)
        val right = (cx + half).coerceAtMost(rect.right)
        val bottom = (cy + half).coerceAtMost(rect.bottom)
        val metering = arrayOf(MeteringRectangle(left, top, right - left, bottom - top, 1000))

        try {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    private fun tryFlushDng() {
        val img = pendingRawImage ?: return
        val result = pendingRawResult ?: return
        val chars = currentChars ?: return

        pendingRawImage = null
        pendingRawResult = null

        try {
            val dngName = "ULTRACAM_${timestamp()}_ID${currentLens?.id ?: "x"}.dng"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, dngName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    DngCreator(chars, result).use { creator ->
                        creator.writeImage(out, img)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    private fun saveJpeg(bytes: ByteArray, lensId: String, mode: String): Uri? {
        return try {
            val name = "ULTRACAM_${timestamp()}_ID${lensId}_${mode}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun closeCamera() {
        val handler = bgHandler
        if (handler != null) {
            handler.post { closeCameraInternal() }
        } else {
            closeCameraInternal()
        }
    }

    private fun closeCameraInternal() {
        try {
            openCloseLock.acquire()
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            jpegReader?.close()
            jpegReader = null
            rawReader?.close()
            rawReader = null
            pendingRawImage?.close()
            pendingRawImage = null
            pendingRawResult = null
        } catch (_: Exception) {
        } finally {
            openCloseLock.release()
        }
    }
}
