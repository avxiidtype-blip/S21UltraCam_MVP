package com.avx.s21ultracam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    private var currentLens: CameraLensInfo? = null
    private var currentChars: CameraCharacteristics? = null
    private var activeRaw = false
    private var ispMode: IspMode = IspMode.NAT
    private var evOffsetSteps = 0
    private var evRange: Range<Int> = Range(0, 0)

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

    fun setIspMode(mode: IspMode) {
        ispMode = mode
    }

    fun getEvRange(): Range<Int> = evRange

    fun setEvSteps(steps: Int) {
        evOffsetSteps = steps.coerceIn(evRange.lower, evRange.upper)
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        try {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evOffsetSteps)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {
        }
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
            } catch (e: Exception) {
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

            // Cap preview at 1440x1080 4:3 for stable aux telephoto stream config on SD888
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
                ?: arrayOf(Size(1280, 960))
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
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val buffer = img.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    img.close()

                    val processed = ImageProcessor.processJpeg(bytes, ispMode)
                    val uri = saveJpeg(processed, currentLens?.id ?: "x", ispMode.label)
                    if (uri != null) {
                        onPhotoSaved(uri, "SAVED")
                    } else {
                        onStatus("SAVE ERR")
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
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evOffsetSteps)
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
        } catch (e: Exception) {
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
                onStatus("CAP...")
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val jpegOrientation = (sensorOrientation - displayRotationDegrees + 360) % 360

                val captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jpegSurface)
                    if (activeRaw && rawReader != null) {
                        addTarget(rawReader!!.surface)
                    }
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evOffsetSteps)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                }

                session.capture(captureBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (activeRaw) {
                            pendingRawResult = result
                            tryFlushDng()
                        }
                    }
                }, handler)
            } catch (_: Exception) {
                onStatus("CAP ERR")
            }
        }
    }

    fun triggerFocus(normX: Float, normY: Float) {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentChars ?: return
        val handler = bgHandler ?: return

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
