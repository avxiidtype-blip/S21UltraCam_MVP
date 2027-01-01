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
    private val onSceneDistance: (Float) -> Unit,
    private val onFocusResult: (Boolean) -> Unit,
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

    // Live AE & Focus readout from preview frames (powers TRUE manual HDR bracketing & Macro/Landscape badge!)
    @Volatile private var liveIso: Int = 200
    @Volatile private var liveShutterNs: Long = 16_000_000L
    @Volatile private var liveFocusDiopters: Float = 0f
    @Volatile private var liveWbR: Float = 1.9f
    @Volatile private var liveWbG: Float = 1.0f
    @Volatile private var liveWbB: Float = 1.6f
    private var lastScenePushMs = 0L
    @Volatile private var waitingForAfLock = false

    var nightMode: Boolean = false
    var digitalZoom: Float = 1.0f
    var stabilityLevel: StabilityLevel = StabilityLevel.STABLE

    private val burstLock = Any()
    private val burstFrames = mutableListOf<Bitmap>()
    private var expectedBurstCount = 1
    private var lastIsoUsed = 0
    private var lastShutterUsed = 0L
    private var lastOrientation = 90
    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null
    @Volatile private var indigoActive = false
    @Volatile private var indigoTargetFrames = 16
    @Volatile private var indigoCaptured = 0

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { liveIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { liveShutterNs = it }
            result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { gains ->
                liveWbR = gains.red.coerceIn(1.0f, 3.5f)
                liveWbG = ((gains.greenEven + gains.greenOdd) * 0.5f).coerceIn(0.8f, 1.5f)
                liveWbB = gains.blue.coerceIn(1.0f, 3.5f)
            }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { d ->
                liveFocusDiopters = d
                val now = System.currentTimeMillis()
                if (now - lastScenePushMs > 280) {
                    lastScenePushMs = now
                    onSceneDistance(d)
                }
            }

            if (waitingForAfLock) {
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                ) {
                    waitingForAfLock = false
                    onFocusResult(true)
                    scheduleAfReset()
                } else if (afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    waitingForAfLock = false
                    onFocusResult(false)
                    scheduleAfReset()
                }
            }
        }
    }

    private fun scheduleAfReset() {
        val h = bgHandler ?: return
        h.postDelayed({
            val b = previewRequestBuilder ?: return@postDelayed
            val s = captureSession ?: return@postDelayed
            try {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                s.setRepeatingRequest(b.build(), previewCallback, h)
            } catch (_: Exception) {}
        }, 3000L)
    }

    fun startBackground() {
        if (bgThread != null) return
        bgThread = HandlerThread("S21Camera2Bg").also { it.start(); bgHandler = Handler(it.looper) }
    }

    fun stopBackground() {
        closeCamera()
        bgThread?.quitSafely()
        try { bgThread?.join(500) } catch (_: InterruptedException) {}
        bgThread = null; bgHandler = null
    }

    fun hasOis(): Boolean = supportsOis

    fun applyPreviewSettings() {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        try {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evOffsetSteps)
            applyZoomCrop(builder, chars)
            if (supportsOis) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            session.setRepeatingRequest(builder.build(), previewCallback, bgHandler)
        } catch (_: Exception) {}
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
            currentLens = lens; digitalZoom = 1.0f; waitingForAfLock = false

            var acquired = false
            try {
                acquired = openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)
                if (!acquired || myToken != openToken) { if (acquired) openCloseLock.release(); return@post }

                val chars = manager.getCameraCharacteristics(lens.id)
                currentChars = chars
                evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
                isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
                shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
                minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                supportsOis = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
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
                .maxByOrNull { it.width * it.height } ?: previewSizes.first()

            currentPreviewSize = previewSize
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            updatePreviewTransform(textureView.width, textureView.height)
            val previewSurface = Surface(surfaceTexture)

            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(4000, 3000))
            val jpegSize = jpegSizes
                .filter { abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.1f }
                .maxByOrNull { it.width * it.height } ?: jpegSizes.maxByOrNull { it.width * it.height } ?: Size(4000, 3000)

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
                        if (got >= exp) { toProcess = burstFrames.toList(); burstFrames.clear() } else toProcess = null
                    }
                    if (toProcess == null) {
                        onProgress(5 + ((got.toFloat() / exp) * 28f).toInt(), "Кадр $got / $exp")
                    } else {
                        val cfg = ProcessConfig(
                            mode = IspMode.entries[prefs.styleIndex],
                            adaptiveHdr = prefs.adaptiveHdr,
                            nightMode = nightMode,
                            dehaze = prefs.dehazeOn,
                            smartDenoise = prefs.smartDenoise,
                            halationOn = prefs.halationOn,
                            focusDiopters = liveFocusDiopters,
                            watermarkStyle = WatermarkStyle.entries[prefs.watermarkIndex],
                            watermarkSignature = prefs.watermarkSignature,
                            lensId = lens.id,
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
                            val tag = cfg.mode.label.replace("/", "") + if (cfg.nightMode) "_NIGHT" else if (cfg.adaptiveHdr) "_HDR" else ""
                            val uri = saveJpeg(resultBytes, lens.id, tag)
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
                    rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 6).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                            if (indigoActive && NativeRawEngine.loaded) {
                                val plane = img.planes[0]
                                val added = NativeRawEngine.rawAddFrame(plane.buffer, plane.rowStride)
                                img.close()
                                indigoCaptured = added
                                val pct = 10 + ((added.toFloat() / indigoTargetFrames.coerceAtLeast(1)) * 55f).toInt()
                                onProgress(pct.coerceAtMost(65), "RAW стек $added / $indigoTargetFrames")
                                if (added >= indigoTargetFrames) {
                                    indigoActive = false
                                    finalizeIndigoStack(lens)
                                }
                            } else {
                                pendingRawImage?.close()
                                pendingRawImage = img
                                tryFlushDng()
                            }
                        }, handler)
                    }
                    outputs.add(rawReader!!.surface)
                }
            }

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                applyZoomCrop(this, chars)
                if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            previewRequestBuilder = builder

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null || myToken != openToken) return
                    captureSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), previewCallback, handler)
                        onStatus(if (NativeIsp.loaded) "C++ ISP · OIS ВКЛ" else "Готово")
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

    /** TRUE manual exposure bracketing burst (t/4, t, t*2.5) so HDR actually captures shadow & highlight detail! */
    fun takePhoto(displayRotationDegrees: Int): Boolean {
        val camera = cameraDevice ?: return false
        val session = captureSession ?: return false
        val chars = currentChars ?: return false
        val jpegSurface = jpegReader?.surface ?: return false
        val handler = bgHandler ?: return false

        return handler.post {
            try {
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                lastOrientation = (sensorOrientation - displayRotationDegrees + 360) % 360

                if (prefs.indigoRawEnabled && !prefs.rawOnlyMode && rawReader != null && NativeRawEngine.loaded) {
                    val rawSize = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                    if (rawSize != null) {
                        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
                        val bl = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                        val blArr = FloatArray(4) { i -> bl?.getOffsetForIndex(i % 2, i / 2)?.toFloat() ?: 64f }
                        val wl = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
                        val sr = (prefs.rawSuperResScale / 10f).coerceIn(1.0f, 2.0f)
                        NativeRawEngine.rawInit(
                            rawSize.width, rawSize.height, sr, cfa,
                            blArr[0], blArr[1], blArr[2], blArr[3], wl,
                            liveWbR, liveWbG, liveWbB
                        )
                        val nFrames = if (nightMode) maxOf(prefs.indigoFrameCount, 16) else prefs.indigoFrameCount
                        indigoTargetFrames = nFrames
                        indigoCaptured = 0
                        indigoActive = true
                        val reqs = mutableListOf<CaptureRequest>()
                        val baseIso = liveIso.coerceIn(isoRange.lower, isoRange.upper)
                        val baseNs = liveShutterNs.coerceIn(shutterRange.lower, shutterRange.upper)
                        val capNs = if (stabilityLevel == StabilityLevel.SHAKE) 40_000_000L else 120_000_000L
                        val underNs = (baseNs * (if (nightMode) 1.15f else 0.85f)).toLong().coerceIn(shutterRange.lower, minOf(shutterRange.upper, capNs))
                        repeat(nFrames) {
                            reqs.add(camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(rawReader!!.surface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                set(CaptureRequest.SENSOR_SENSITIVITY, baseIso)
                                set(CaptureRequest.SENSOR_EXPOSURE_TIME, underNs)
                                if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                            }.build())
                        }
                        onProgress(5, "RAW стек 0 / $nFrames")
                        session.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                                lastIsoUsed = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: baseIso
                                lastShutterUsed = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: underNs
                            }
                        }, handler)
                        return@post
                    }
                }

                if (prefs.rawOnlyMode && rawReader != null) {
                    onProgress(40, "Съёмка RAW DNG")
                    val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawReader!!.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                    session.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                            lastIsoUsed = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: liveIso
                            lastShutterUsed = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: liveShutterNs
                            pendingRawResult = res; tryFlushDng(); onProgressDone(); onStatus("DNG сохранён")
                        }
                    }, handler)
                    return@post
                }

                val useHdrBracket = prefs.adaptiveHdr || nightMode
                val burstCount = when {
                    nightMode && stabilityLevel == StabilityLevel.STABLE -> 5
                    nightMode -> 3
                    useHdrBracket -> prefs.burstFrames.coerceIn(3, 5)
                    else -> 1
                }

                synchronized(burstLock) {
                    burstFrames.forEach { if (!it.isRecycled) it.recycle() }
                    burstFrames.clear()
                    expectedBurstCount = burstCount
                }

                // Multipliers on live AE shutter time for TRUE HDR exposure bracketing
                val shutterMults = when {
                    nightMode -> floatArrayOf(0.5f, 1.0f, 1.8f, 2.4f, 1.0f)
                    useHdrBracket -> floatArrayOf(0.50f, 1.0f, 1.50f, 0.75f, 1.25f)
                    else -> floatArrayOf(1.0f)
                }

                val requests = mutableListOf<CaptureRequest>()
                val baseIso = liveIso.coerceIn(isoRange.lower, isoRange.upper)
                val baseNs = liveShutterNs.coerceIn(shutterRange.lower, shutterRange.upper)

                for (idx in 0 until burstCount) {
                    val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegSurface)
                        if (idx == 0 && prefs.saveRawToo && rawReader != null) addTarget(rawReader!!.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        if (useHdrBracket && burstCount >= 3) {
                            val mult = shutterMults[idx % shutterMults.size]
                            val maxHandNs = if (stabilityLevel == StabilityLevel.SHAKE) 40_000_000L else 180_000_000L
                            val targetNs = (baseNs * mult).toLong().coerceIn(shutterRange.lower, minOf(shutterRange.upper, maxHandNs))
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_SENSITIVITY, baseIso)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetNs)
                        } else {
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        applyZoomCrop(this, chars)
                        if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                        set(CaptureRequest.JPEG_ORIENTATION, lastOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                    }
                    requests.add(b.build())
                }

                onProgress(5, "Кадр 0 / $burstCount")
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        if (r == requests[0]) {
                            lastIsoUsed = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: baseIso
                            lastShutterUsed = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: baseNs
                        }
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

    private fun applyZoomCrop(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
        val z = digitalZoom.coerceIn(1f, maxZoom)
        if (z <= 1.01f) { builder.set(CaptureRequest.SCALER_CROP_REGION, active); return }
        val cw = (active.width() / z).toInt(); val ch = (active.height() / z).toInt()
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect((active.width() - cw) / 2, (active.height() - ch) / 2, (active.width() + cw) / 2, (active.height() + ch) / 2))
    }

    /** Fixed Tap-to-Focus: uses real crop region, switches to AUTO, waits for FOCUSED_LOCKED! */
    fun triggerFocus(normX: Float, normY: Float) {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        val handler = bgHandler ?: return

        val crop = builder.get(CaptureRequest.SCALER_CROP_REGION)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cx = crop.left + (normY * crop.width()).toInt().coerceIn(0, crop.width() - 1)
        val cy = crop.top + ((1f - normX) * crop.height()).toInt().coerceIn(0, crop.height() - 1)
        val half = (minOf(crop.width(), crop.height()) * 0.08f).toInt().coerceAtLeast(80)
        val left = (cx - half).coerceAtLeast(crop.left)
        val top = (cy - half).coerceAtLeast(crop.top)
        val right = (cx + half).coerceAtMost(crop.right)
        val bottom = (cy + half).coerceAtMost(crop.bottom)
        val metering = arrayOf(MeteringRectangle(left, top, right - left, bottom - top, 1000))

        handler.post {
            try {
                waitingForAfLock = true
                // Cancel any prior AF trigger
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), null, handler)

                // Set AUTO AF + metering region & fire START trigger WITHOUT cancelling immediately!
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), previewCallback, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), previewCallback, handler)
            } catch (_: Exception) {
                waitingForAfLock = false
            }
        }
    }

    private fun finalizeIndigoStack(lens: CameraLensInfo) {
        processingExecutor.execute {
            try {
                val ow = NativeRawEngine.rawGetOutWidth()
                val oh = NativeRawEngine.rawGetOutHeight()
                if (ow <= 0 || oh <= 0) { onProgressDone(); return@execute }

                val exifOri = when (lastOrientation) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }

                if (prefs.smartDenoise) {
                    onProgress(67, "Wavelet шумодав (RAW)")
                    NativeRawEngine.rawApplyVelvetDenoise(prefs.denoiseLevel.toFloat())
                }

                var dngMbText = ""
                if (prefs.saveLinearDng) {
                    onProgress(70, "Запись Linear DNG")
                    val tmpFile = java.io.File(context.cacheDir, "indigo_tmp.dng")
                    val cmNum = IntArray(9) { i -> if (i == 0 || i == 4 || i == 8) 1000 else 0 }
                    val cmDen = IntArray(9) { 1000 }
                    val ctm = currentChars?.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
                    if (ctm != null) {
                        for (r in 0..2) {
                            for (c in 0..2) {
                                val rat = ctm.getElement(c, r)
                                val idx = r * 3 + c
                                cmNum[idx] = rat.numerator
                                cmDen[idx] = if (rat.denominator == 0) 1 else rat.denominator
                            }
                        }
                    }
                    if (NativeRawEngine.rawWriteLinearDng(tmpFile.absolutePath, exifOri, cmNum, cmDen) && tmpFile.exists()) {
                        val sizeMb = tmpFile.length() / (1024f * 1024f)
                        dngMbText = String.format(" • DNG %.0fMB", sizeMb)
                        val dngName = "INDIGO_${timestamp()}_ID${lens.id}_${ow}x${oh}.dng"
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, dngName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/S21UltraCam/RAW")
                        }
                        val dngUri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        if (dngUri != null) {
                            context.contentResolver.openOutputStream(dngUri)?.use { out ->
                                tmpFile.inputStream().use { inp -> inp.copyTo(out) }
                            }
                        }
                        tmpFile.delete()
                    }
                }

                onProgress(80, "Стиль и финал")
                // Keep JVM heap well below Android 512MB limit:
                // Full 48MP (8000x6000) is already saved in Linear DNG via native C++ heap!
                val maxJpgPixels = 16_000_000L
                val totalPx = ow.toLong() * oh.toLong()
                val jW: Int
                val jH: Int
                if (totalPx > maxJpgPixels) {
                    val s = kotlin.math.sqrt(maxJpgPixels.toDouble() / totalPx.toDouble())
                    jW = (ow * s).toInt().coerceAtLeast(1000)
                    jH = (oh * s).toInt().coerceAtLeast(1000)
                } else {
                    jW = ow
                    jH = oh
                }
                val px = IntArray(jW * jH)
                NativeRawEngine.rawRenderSrgbScaled(px, jW, jH)
                NativeRawEngine.rawClear()

                var bmp = Bitmap.createBitmap(jW, jH, Bitmap.Config.ARGB_8888)
                bmp.setPixels(px, 0, jW, 0, 0, jW, jH)
                if (lastOrientation != 0) {
                    val m = Matrix().apply { postRotate(lastOrientation.toFloat()) }
                    val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    if (rot !== bmp) bmp.recycle()
                    bmp = rot
                }

                // v0.9.3 One-Owner Rule: RAW already ran Velvet Wavelet NR, Auto-Gain & CCM.
                // Never double-run Dehaze, Denoise, or Sharpen on top of Indigo RAW!
                val cfg = ProcessConfig(
                    mode = IspMode.entries[prefs.styleIndex],
                    adaptiveHdr = false,
                    nightMode = false,
                    dehaze = false,
                    smartDenoise = false,
                    halationOn = prefs.halationOn,
                    focusDiopters = liveFocusDiopters,
                    watermarkStyle = WatermarkStyle.entries[prefs.watermarkIndex],
                    watermarkSignature = prefs.watermarkSignature,
                    lensId = lens.id,
                    isoUsed = lastIsoUsed,
                    shutterNs = lastShutterUsed,
                    accentColor = prefs.accentColor,
                    warmth = prefs.warmth,
                    contrast = (prefs.contrast * 0.78f).toInt().coerceIn(20, 80),
                    saturation = (prefs.saturation * 0.85f).toInt().coerceIn(25, 80),
                    dehazeLevel = 0,
                    denoiseLevel = 0,
                    sharpenLevel = 0,
                    vignetteLevel = prefs.vignetteLevel,
                    grainLevel = prefs.grainLevel
                )
                val outBytes = ImageProcessor.processFrames(listOf(bmp), cfg) { pct, lbl -> onProgress(pct, lbl) }
                bmp.recycle()
                val uri = saveJpeg(outBytes, lens.id, "INDIGO_${indigoTargetFrames}x")
                onProgressDone()
                if (uri != null) onPhotoSaved(uri, "Готово (${ow}×${oh})$dngMbText") else onStatus("Ошибка сохр.")
            } catch (_: Exception) {
                NativeRawEngine.rawClear()
                onProgressDone()
                onStatus("RAW стек ERR")
            }
        }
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
