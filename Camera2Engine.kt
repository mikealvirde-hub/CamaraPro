package com.mike.camara

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageFormat
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.location.Location
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import androidx.exifinterface.media.ExifInterface
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Size as CvSize
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Camera2Engine(
    private val context: Context,
    private val onStatusUpdate: (String) -> Unit,
    private val onMediaSaved: (String, Bitmap?, Uri?, Boolean) -> Unit,
    private val onRecordingState: (Boolean) -> Unit,
    private val onFacesDetected: (List<RectF>) -> Unit,
    private val onPanoramaProgress: (Float, Float, Boolean, Bitmap?) -> Unit,
    private val isExternalCaptureMode: Boolean = false,
    private val externalOutputUri: Uri? = null,
    private val onExternalCaptureComplete: ((Bitmap?, Uri?) -> Unit)? = null
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoFile: File? = null
    private var activeTextureView: TextureView? = null
    private var currentBufferSize: Size = Size(1920, 1080)

    private var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var currentCameraId: String = "0"
    private var characteristics: CameraCharacteristics? = null
    private var retryCount = 0
    private var openCvReady: Boolean = false
    private var deviceOrientationDeg: Int = 0

    // Máquina de estados para disparo fiable de Flash (precaptura AE + fallback LED sincronizado)
    private var waitingForAePrecapture = false
    private var aePrecaptureSeen = false
    private var aeFlashRequiredSeen = false
    private var aePrecaptureTimeoutRunnable: Runnable? = null
    private var torchFlashFallbackActive = false

    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            deviceOrientationDeg = when {
                orientation in 45..134 -> 90
                orientation in 135..224 -> 180
                orientation in 225..314 -> 270
                else -> 0
            }
        }
    }

    init {
        openCvReady = try {
            OpenCVLoader.initLocal()
        } catch (_: Throwable) {
            false
        }
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
    }

    var hdrPlusEnabled: Boolean = true
    var beautyLevel: Float = 0.0f
    var nightModeEnabled: Boolean = false
    var flashMode: String = "AUTO"
    var scenePreset: String = "AUTO"
    var watermarkEnabled: Boolean = false
    var dateTimeWatermarkEnabled: Boolean = false
    var locationTagEnabled: Boolean = false
    var shutterSoundEnabled: Boolean = true
    var unlockHalLimits: Boolean = true
    var zoomRatio: Float = 1.0f
    var exposureCompensation: Int = 0
    var proModeEnabled: Boolean = false
    var manualIso: Int? = null
    var manualExposureNs: Long? = null
    var manualFocusDistance: Float? = null
    var wbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO

    private var isCapturingPanorama = false
    private val panoramaKeyframes = mutableListOf<Bitmap>()
    private var panoDirection: Int = 1
    private var panoAccumulatedAngleRad = 0f
    private var panoNextCaptureAngleRad = 0f
    private var panoPitchOffset = 0f
    private var lastGyroTimestampNs = 0L
    private val panoTargetTotalAngleRad = Math.toRadians(65.0).toFloat()
    private val panoFrameStepRad = Math.toRadians(13.0).toFloat()

    private var nightBurstRemaining = 0
    private val nightBurstBitmaps = mutableListOf<Bitmap>()

    var isRecording: Boolean = false
        private set

    private val actionSound = MediaActionSound()

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!isCapturingPanorama) return
            if (lastGyroTimestampNs == 0L) {
                lastGyroTimestampNs = event.timestamp
                return
            }
            val dt = (event.timestamp - lastGyroTimestampNs) * 1e-9f
            lastGyroTimestampNs = event.timestamp
            if (dt <= 0f || dt > 0.25f) return

            val yawRate = event.values[1]
            val pitchRate = event.values[0]
            val directionalDelta = -yawRate * dt * panoDirection
            if (directionalDelta > 0f) {
                panoAccumulatedAngleRad += directionalDelta
            }
            panoPitchOffset = (panoPitchOffset + pitchRate * dt).coerceIn(-0.40f, 0.40f)
            val progress = (panoAccumulatedAngleRad / panoTargetTotalAngleRad).coerceIn(0f, 1f)

            if (panoAccumulatedAngleRad >= panoNextCaptureAngleRad && panoramaKeyframes.size < 6) {
                panoNextCaptureAngleRad += panoFrameStepRad
                capturePanoramaKeyframe()
                val liveThumbStrip = buildLivePreviewStrip()
                onPanoramaProgress(progress, panoPitchOffset, true, liveThumbStrip)
            } else {
                onPanoramaProgress(progress, panoPitchOffset, true, null)
            }

            if (progress >= 1.0f || panoramaKeyframes.size >= 6) {
                finishPanoramaCapture()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun startBackgroundThread() {
        if (backgroundThread != null) return
        // Prioridad URGENT_DISPLAY beneficia tanto a Modo Shizuku como a Modo Estándar
        backgroundThread = HandlerThread(
            "MT6878V_CameraThread_v2_4_0",
            Process.THREAD_PRIORITY_URGENT_DISPLAY
        ).also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (_: InterruptedException) {
        }
    }

    fun isFrontCamera(): Boolean = lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    private fun hasHardwareFlash(): Boolean {
        return !isFrontCamera() && (characteristics?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
    }

    fun getMaxZoom(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) return min(4.0f, range.upper)
        }
        val maxDigital = characteristics?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
        return min(4.0f, max(1.0f, maxDigital))
    }

    fun getMinFocusDistance(): Float {
        return characteristics?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
    }

    fun configureTextureTransform(viewWidth: Int = 0, viewHeight: Int = 0) {
        val tv = activeTextureView ?: return
        val vw = if (viewWidth > 0) viewWidth else tv.width
        val vh = if (viewHeight > 0) viewHeight else tv.height
        if (vw <= 0 || vh <= 0) return

        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        val bufW = if (swapped) currentBufferSize.height.toFloat() else currentBufferSize.width.toFloat()
        val bufH = if (swapped) currentBufferSize.width.toFloat() else currentBufferSize.height.toFloat()
        if (bufW <= 0f || bufH <= 0f) return

        tv.post {
            val matrix = Matrix()
            val centerX = vw / 2f
            val centerY = vh / 2f
            val viewAspect = vw.toFloat() / vh.toFloat()
            val bufAspect = bufW / bufH
            val scaleX: Float
            val scaleY: Float
            if (viewAspect > bufAspect) {
                scaleX = 1.0f
                scaleY = viewAspect / bufAspect
            } else {
                scaleX = bufAspect / viewAspect
                scaleY = 1.0f
            }
            matrix.setScale(scaleX, scaleY, centerX, centerY)
            tv.setTransform(matrix)
        }
    }

    private fun getJpegOrientation(): Int {
        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return if (isFrontCamera()) {
            (sensorOrientation - deviceOrientationDeg + 360) % 360
        } else {
            (sensorOrientation + deviceOrientationDeg) % 360
        }
    }

    fun switchCamera(textureView: TextureView) {
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        zoomRatio = 1.0f
        exposureCompensation = 0
        retryCount = 0
        openCamera(textureView)
    }

    @SuppressLint("MissingPermission")
    fun openCamera(textureView: TextureView) {
        activeTextureView = textureView
        startBackgroundThread()
        closeCamera(keepThread = true)
        try {
            val selectedId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == lensFacing
            } ?: cameraManager.cameraIdList.first()

            currentCameraId = selectedId
            characteristics = cameraManager.getCameraCharacteristics(selectedId)
            val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(1920, 1080))
            val largestSize = jpegSizes.maxByOrNull { it.width * it.height } ?: Size(4160, 3120)

            imageReader = ImageReader.newInstance(
                largestSize.width,
                largestSize.height,
                ImageFormat.JPEG,
                4
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()
                    if (nightBurstRemaining > 0) {
                        handleNightBurstFrame(bytes)
                    } else {
                        processAndSaveJpeg(bytes)
                    }
                }, backgroundHandler)
            }

            cameraManager.openCamera(selectedId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    retryCount = 0
                    cameraDevice = camera
                    createCameraPreviewSession()
                    val mp = (largestSize.width * largestSize.height) / 1_000_000.0
                    val sensorLabel = if (isFrontCamera()) {
                        "5MP"
                    } else {
                        "13MP f/2.0 (${String.format(Locale.US, "%.1f", mp)}MP)"
                    }
                    val modeTag = if (unlockHalLimits && ShizukuHalBooster.hasPermission()) {
                        "Shizuku HAL+ • $sensorLabel"
                    } else if (unlockHalLimits) {
                        "HAL Boost • $sensorLabel"
                    } else {
                        "Stock • $sensorLabel"
                    }
                    onStatusUpdate(modeTag)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    onFacesDetected(emptyList())
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onFacesDetected(emptyList())
                    if (retryCount < 3) {
                        retryCount++
                        onStatusUpdate("Reconectando sensor ($retryCount/3)...")
                        backgroundHandler?.postDelayed({
                            activeTextureView?.let { if (it.isAvailable) openCamera(it) }
                        }, 380L)
                    } else {
                        onStatusUpdate("Sensor ocupado • Toca HAL/STOCK para reiniciar")
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onStatusUpdate("Error abriendo sensor: ${e.message}")
        }
    }

    fun closeCamera(keepThread: Boolean = false) {
        try {
            cancelPendingFlashPrecapture()
            if (isRecording) stopVideoRecording(reopenPreview = false)
            if (isCapturingPanorama) {
                isCapturingPanorama = false
                unregisterGyro()
            }
            nightBurstRemaining = 0
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
            onFacesDetected(emptyList())
            if (!keepThread) {
                orientationListener.disable()
                stopBackgroundThread()
            }
        } catch (_: Exception) {
        }
    }

    private fun cancelPendingFlashPrecapture() {
        waitingForAePrecapture = false
        aePrecaptureSeen = false
        aeFlashRequiredSeen = false
        torchFlashFallbackActive = false
        aePrecaptureTimeoutRunnable?.let { backgroundHandler?.removeCallbacks(it) }
        aePrecaptureTimeoutRunnable = null
    }

    private fun createCameraPreviewSession() {
        val device = cameraDevice ?: return
        val textureView = activeTextureView ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return
        val readerSurface = imageReader?.surface ?: return

        val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1920, 1080))
        val optimalPreview = chooseOptimalSize(previewSizes, textureView.width, textureView.height)
        currentBufferSize = optimalPreview
        surfaceTexture.setDefaultBufferSize(optimalPreview.width, optimalPreview.height)
        configureTextureTransform()

        val previewSurface = Surface(surfaceTexture)
        try {
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyImagiqQualityParameters(this, isStillCapture = false)
            }
            device.createCaptureSession(
                listOf(previewSurface, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        updatePreview()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onStatusUpdate("Fallo al configurar sesión ISP")
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            onStatusUpdate("Error sesión: ${e.message}")
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult
        ) {
            processFlashPrecaptureResult(partialResult)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            processFlashPrecaptureResult(result)

            val faces = result.get(CaptureResult.STATISTICS_FACES)
            val sensorRect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (faces != null && sensorRect != null && faces.isNotEmpty()) {
                val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val mapped = faces.mapNotNull { face ->
                    val b = face.bounds
                    val nx1 = b.left.toFloat() / sensorRect.width()
                    val ny1 = b.top.toFloat() / sensorRect.height()
                    val nx2 = b.right.toFloat() / sensorRect.width()
                    val ny2 = b.bottom.toFloat() / sensorRect.height()
                    when (sensorOrientation) {
                        90 -> RectF(1f - ny2, nx1, 1f - ny1, nx2)
                        270 -> {
                            val left = ny1
                            val right = ny2
                            val top = 1f - nx2
                            val bottom = 1f - nx1
                            if (isFrontCamera()) RectF(1f - right, top, 1f - left, bottom)
                            else RectF(left, top, right, bottom)
                        }
                        else -> RectF(nx1, ny1, nx2, ny2)
                    }
                }
                onFacesDetected(mapped)
            } else {
                onFacesDetected(emptyList())
            }
        }
    }

    private fun processFlashPrecaptureResult(result: CaptureResult) {
        if (!waitingForAePrecapture) return
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
            aePrecaptureSeen = true
            return
        }
        if (aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED) {
            aeFlashRequiredSeen = true
        }
        val ready = aeState == null ||
            aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED

        if (ready && aePrecaptureSeen) {
            finishPrecaptureAndFireStill(useTorchFallback = false)
        }
    }

    fun updatePreview() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            applyImagiqQualityParameters(builder, isStillCapture = false)
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
        } catch (_: Exception) {
        }
    }

    private fun applyImagiqQualityParameters(
        builder: CaptureRequest.Builder,
        isStillCapture: Boolean,
        forceTorchPulse: Boolean = false
    ) {
        val faceModes = characteristics?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        if (faceModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)) {
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }

        builder.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            if (unlockHalLimits || hdrPlusEnabled || nightModeEnabled || beautyLevel > 0.05f || isStillCapture)
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            else
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
        )

        builder.set(
            CaptureRequest.EDGE_MODE,
            when {
                beautyLevel > 0.25f -> CaptureRequest.EDGE_MODE_OFF
                isStillCapture -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                else -> CaptureRequest.EDGE_MODE_FAST
            }
        )

        builder.set(
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
        )
        builder.set(
            CaptureRequest.TONEMAP_MODE,
            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
        )
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zoomRange = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zoomRange != null) {
                val clamped = zoomRatio.coerceIn(zoomRange.lower, min(4.0f, zoomRange.upper))
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
            }
        }

        val aeRange = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val minAe = aeRange?.lower ?: -4
        val maxAe = aeRange?.upper ?: 4

        if (proModeEnabled && (manualIso != null || manualExposureNs != null)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            manualIso?.let { builder.set(CaptureRequest.SENSOR_SENSITIVITY, it) }
            manualExposureNs?.let { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
            if (forceTorchPulse && hasHardwareFlash()) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            } else if (!isFrontCamera() && flashMode == "TORCH") {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            } else {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
        } else if (scenePreset == "ACCION") {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 60))
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (!isFrontCamera() && (flashMode == "TORCH" || forceTorchPulse)) CaptureRequest.FLASH_MODE_TORCH
                else CaptureRequest.FLASH_MODE_OFF
            )
        } else {
            when {
                isFrontCamera() -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
                forceTorchPulse || flashMode == "TORCH" -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
                flashMode == "ON" -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    builder.set(
                        CaptureRequest.FLASH_MODE,
                        if (isStillCapture) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF
                    )
                }
                flashMode == "AUTO" -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
                else -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }

            val autoLift = if ((isFrontCamera() || beautyLevel > 0.1f) && exposureCompensation == 0) 1 else 0
            val targetEv = (exposureCompensation + autoLift).coerceIn(minAe, maxAe)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, targetEv)
        }

        val effectiveWb = if (!proModeEnabled) {
            when (scenePreset) {
                "ATARDECER" -> CaptureRequest.CONTROL_AWB_MODE_SHADE
                "RETRATO" -> CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT
                else -> wbMode
            }
        } else {
            wbMode
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, effectiveWb)

        if (proModeEnabled && manualFocusDistance != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDistance)
        } else {
            val afModes = characteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val bestAf = when {
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) -> CaptureRequest.CONTROL_AF_MODE_AUTO
                else -> CaptureRequest.CONTROL_AF_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, bestAf)
        }
    }

    fun triggerTouchFocus(normX: Float, normY: Float, autoCaptureAfter: Boolean = false) {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val sensorRect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxAfRegions = characteristics?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = characteristics?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

        val adjustedX = if (isFrontCamera()) 1f - normX else normX
        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val (rotX, rotY) = when (sensorOrientation) {
            90 -> Pair(normY, 1f - adjustedX)
            270 -> Pair(1f - normY, adjustedX)
            180 -> Pair(1f - adjustedX, 1f - normY)
            else -> Pair(adjustedX, normY)
        }

        val centerX = (rotX.coerceIn(0f, 1f) * sensorRect.width()).toInt()
        val centerY = (rotY.coerceIn(0f, 1f) * sensorRect.height()).toInt()
        val halfSize = (min(sensorRect.width(), sensorRect.height()) * 0.09f).toInt()
        val focusArea = Rect(
            max(0, centerX - halfSize),
            max(0, centerY - halfSize),
            min(sensorRect.width(), centerX + halfSize),
            min(sensorRect.height(), centerY + halfSize)
        )
        val meteringRect = MeteringRectangle(focusArea, MeteringRectangle.METERING_WEIGHT_MAX)

        try {
            if (maxAfRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            }
            if (maxAeRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)

            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    try {
                        session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
                    } catch (_: Exception) {
                    }
                    if (autoCaptureAfter) {
                        backgroundHandler?.postDelayed({ capturePhoto() }, 180L)
                    }
                }
            }, backgroundHandler)
        } catch (_: Exception) {
        }
    }

    fun capturePhoto() {
        if (nightModeEnabled && !isCapturingPanorama) {
            startNightBurstCapture()
            return
        }
        if (hasHardwareFlash() && (flashMode == "ON" || flashMode == "AUTO")) {
            startFlashPrecaptureSequence()
            return
        }
        executeSingleStillCapture(useTorchFallback = false)
    }

    private fun startFlashPrecaptureSequence() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        if (waitingForAePrecapture) return

        cancelPendingFlashPrecapture()
        waitingForAePrecapture = true
        aePrecaptureSeen = false
        aeFlashRequiredSeen = false

        try {
            applyImagiqQualityParameters(builder, isStillCapture = false)
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
            )
            session.capture(builder.build(), previewCaptureCallback, backgroundHandler)
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
            )

            // Si el HAL MediaTek omite PRECAPTURE tras 480ms en FLASH ON (o en AUTO con baja luz),
            // activamos pulso LED sincronizado de 220ms para garantizar el destello.
            val timeout = Runnable {
                if (waitingForAePrecapture) {
                    val needFallback = (!aePrecaptureSeen) &&
                        (flashMode == "ON" || (flashMode == "AUTO" && aeFlashRequiredSeen))
                    finishPrecaptureAndFireStill(useTorchFallback = needFallback)
                }
            }
            aePrecaptureTimeoutRunnable = timeout
            backgroundHandler?.postDelayed(timeout, 480L)
        } catch (_: Exception) {
            cancelPendingFlashPrecapture()
            executeSingleStillCapture(useTorchFallback = flashMode == "ON")
        }
    }

    private fun finishPrecaptureAndFireStill(useTorchFallback: Boolean) {
        if (!waitingForAePrecapture) return
        waitingForAePrecapture = false
        aePrecaptureTimeoutRunnable?.let { backgroundHandler?.removeCallbacks(it) }
        aePrecaptureTimeoutRunnable = null

        if (useTorchFallback && hasHardwareFlash()) {
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            torchFlashFallbackActive = true
            try {
                applyImagiqQualityParameters(builder, isStillCapture = false, forceTorchPulse = true)
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, backgroundHandler)
                backgroundHandler?.postDelayed({
                    executeSingleStillCapture(useTorchFallback = true)
                }, 220L)
            } catch (_: Exception) {
                torchFlashFallbackActive = false
                executeSingleStillCapture(useTorchFallback = false)
            }
        } else {
            executeSingleStillCapture(useTorchFallback = false)
        }
    }

    private fun startNightBurstCapture() {
        if (nightBurstRemaining > 0) return
        nightBurstBitmaps.clear()
        nightBurstRemaining = 3
        onStatusUpdate("Modo Noche • Fusionando 3 fotogramas sin ruido...")
        executeSingleStillCapture(useTorchFallback = false)
    }

    private fun executeSingleStillCapture(useTorchFallback: Boolean) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val readerSurface = imageReader?.surface ?: return

        if (shutterSoundEnabled && nightBurstRemaining <= 1) {
            actionSound.play(MediaActionSound.SHUTTER_CLICK)
        }

        try {
            val flashRequested = hasHardwareFlash() && (flashMode == "ON" || flashMode == "AUTO" || useTorchFallback)
            // Nunca usar ZSL cuando se solicita flash, ya que ZSL toma un cuadro antiguo sin destello
            val template = if (hdrPlusEnabled && !nightModeEnabled && !flashRequested) {
                CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
            } else {
                CameraDevice.TEMPLATE_STILL_CAPTURE
            }

            val captureBuilder = device.createCaptureRequest(template).apply {
                addTarget(readerSurface)
                applyImagiqQualityParameters(
                    this,
                    isStillCapture = true,
                    forceTorchPulse = useTorchFallback
                )
                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, getJpegOrientation())
            }

            session.capture(captureBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (torchFlashFallbackActive) {
                        torchFlashFallbackActive = false
                    }
                    if (nightBurstRemaining <= 1) {
                        updatePreview()
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            nightBurstRemaining = 0
            torchFlashFallbackActive = false
            onStatusUpdate("Error al capturar: ${e.message}")
            updatePreview()
        }
    }

    private fun decodeUprightBitmap(rawBytes: ByteArray): Bitmap? {
        val exifOrientation = try {
            val exif = ExifInterface(ByteArrayInputStream(rawBytes))
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val rawBmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts) ?: return null
        val matrix = Matrix()
        var needsTransform = false
        when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> { matrix.postRotate(90f); needsTransform = true }
            ExifInterface.ORIENTATION_ROTATE_180 -> { matrix.postRotate(180f); needsTransform = true }
            ExifInterface.ORIENTATION_ROTATE_270 -> { matrix.postRotate(270f); needsTransform = true }
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> { matrix.preScale(-1f, 1f); needsTransform = true }
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.preScale(-1f, 1f); needsTransform = true }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.preScale(-1f, 1f); needsTransform = true }
        }
        if (isFrontCamera()) {
            matrix.postScale(-1f, 1f)
            needsTransform = true
        }
        return if (needsTransform) {
            val transformed = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
            if (transformed !== rawBmp) rawBmp.recycle()
            transformed
        } else {
            rawBmp
        }
    }

    private fun handleNightBurstFrame(rawBytes: ByteArray) {
        val bmp = decodeUprightBitmap(rawBytes)
        if (bmp != null) {
            val scaled = if (bmp.width > 2560) {
                val ratio = 2560f / bmp.width
                val s = Bitmap.createScaledBitmap(bmp, 2560, (bmp.height * ratio).toInt(), true)
                bmp.recycle()
                s
            } else {
                bmp
            }
            nightBurstBitmaps.add(scaled)
        }
        nightBurstRemaining--
        if (nightBurstRemaining > 0) {
            backgroundHandler?.postDelayed({ executeSingleStillCapture(useTorchFallback = false) }, 90L)
        } else {
            if (nightBurstBitmaps.isNotEmpty()) {
                val merged = fuseNightBitmaps(nightBurstBitmaps)
                nightBurstBitmaps.forEach { if (it !== merged) it.recycle() }
                nightBurstBitmaps.clear()
                finalizeAndSaveBitmap(merged, "IMG_NOCHE_")
            }
            updatePreview()
        }
    }

    private fun fuseNightBitmaps(frames: List<Bitmap>): Bitmap {
        val base = frames.first().copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(base)
        val blendPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 1 until frames.size) {
            blendPaint.alpha = (255f / (i + 1)).toInt()
            canvas.drawBitmap(frames[i], 0f, 0f, blendPaint)
        }
        val cm = ColorMatrix(
            floatArrayOf(
                1.08f, 0f, 0f, 0f, 8f,
                0f, 1.08f, 0f, 0f, 8f,
                0f, 0f, 1.08f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val tonePaint = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
        canvas.drawBitmap(base, 0f, 0f, tonePaint)
        return base
    }

    fun togglePanoramaCapture(direction: Int = 1) {
        if (isCapturingPanorama) {
            finishPanoramaCapture()
            return
        }
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (gyro == null) {
            onStatusUpdate("Giroscopio no disponible en este sensor")
            return
        }
        panoDirection = direction
        panoramaKeyframes.forEach { it.recycle() }
        panoramaKeyframes.clear()
        panoAccumulatedAngleRad = 0f
        panoNextCaptureAngleRad = panoFrameStepRad
        panoPitchOffset = 0f
        lastGyroTimestampNs = 0L
        isCapturingPanorama = true
        try {
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_LOCK, true)
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            captureSession?.setRepeatingRequest(previewRequestBuilder!!.build(), previewCaptureCallback, backgroundHandler)
        } catch (_: Exception) {
        }
        if (shutterSoundEnabled) {
            actionSound.play(MediaActionSound.START_VIDEO_RECORDING)
        }
        capturePanoramaKeyframe()
        val initialStrip = buildLivePreviewStrip()
        onPanoramaProgress(0.05f, 0f, true, initialStrip)
        onStatusUpdate("Panorámica • Gira suavemente siguiendo la flecha")
        sensorManager.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun unregisterGyro() {
        try {
            sensorManager.unregisterListener(gyroListener)
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_LOCK, false)
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            updatePreview()
        } catch (_: Exception) {
        }
    }

    private fun capturePanoramaKeyframe() {
        val tv = activeTextureView ?: return
        val fullFrame = tv.bitmap ?: return
        val targetH = min(960, fullFrame.height)
        val scale = targetH.toFloat() / fullFrame.height.toFloat()
        val targetW = max(1, (fullFrame.width * scale).toInt())
        val frame = if (scale < 0.99f) {
            val s = Bitmap.createScaledBitmap(fullFrame, targetW, targetH, true)
            fullFrame.recycle()
            s
        } else {
            fullFrame
        }
        panoramaKeyframes.add(frame)
    }

    private fun buildLivePreviewStrip(): Bitmap? {
        if (panoramaKeyframes.isEmpty()) return null
        val ordered = if (panoDirection >= 0) panoramaKeyframes else panoramaKeyframes.reversed()
        val stripH = 140
        val stripW = 84
        val totalW = stripW * ordered.size
        val out = Bitmap.createBitmap(totalW, stripH, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        ordered.forEachIndexed { idx, bmp ->
            val scaled = Bitmap.createScaledBitmap(bmp, stripW, stripH, true)
            c.drawBitmap(scaled, (idx * stripW).toFloat(), 0f, null)
            scaled.recycle()
        }
        return out
    }

    private fun finishPanoramaCapture() {
        if (!isCapturingPanorama) return
        if (panoramaKeyframes.size < 6) {
            capturePanoramaKeyframe()
        }
        isCapturingPanorama = false
        unregisterGyro()
        onPanoramaProgress(0f, 0f, false, null)
        if (shutterSoundEnabled) {
            actionSound.play(MediaActionSound.STOP_VIDEO_RECORDING)
        }
        if (panoramaKeyframes.size < 2) {
            panoramaKeyframes.forEach { it.recycle() }
            panoramaKeyframes.clear()
            onStatusUpdate("Panorámica cancelada (gira un poco más)")
            return
        }
        onStatusUpdate("Ensamblando panorámica (${panoramaKeyframes.size} tomas)...")
        val framesSnapshot = if (panoDirection >= 0) {
            panoramaKeyframes.toList()
        } else {
            panoramaKeyframes.reversed()
        }
        panoramaKeyframes.clear()
        backgroundHandler?.post {
            val stitched = stitchRigidPanorama(framesSnapshot)
            framesSnapshot.forEach { it.recycle() }
            if (stitched != null) {
                finalizeAndSaveBitmap(stitched, "IMG_PANO_")
            } else {
                onStatusUpdate("Error ensamblando panorámica • Intenta girar más despacio")
            }
        }
    }

    private fun stitchRigidPanorama(frames: List<Bitmap>): Bitmap? {
        if (frames.size < 2) return null
        val w = frames.first().width
        val h = frames.first().height
        val defaultStepX = (w * 0.42f).toInt()
        val minStepX = (w * 0.18f).toInt()
        val maxStepX = (w * 0.68f).toInt()
        val maxStepY = (h * 0.06f).toInt()
        val stepOffsets = mutableListOf<Pair<Int, Int>>()
        stepOffsets.add(Pair(0, 0))

        if (openCvReady) {
            try {
                val orb = ORB.create(850)
                val matcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING)
                var prevGray = Mat()
                var prevKp = MatOfKeyPoint()
                var prevDesc = Mat()

                for (idx in frames.indices) {
                    val rgba = Mat()
                    Utils.bitmapToMat(frames[idx], rgba)
                    val gray = Mat()
                    Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                    rgba.release()

                    val kp = MatOfKeyPoint()
                    val desc = Mat()
                    orb.detectAndCompute(gray, Mat(), kp, desc)

                    if (idx > 0) {
                        var chosenDx = defaultStepX
                        var chosenDy = 0
                        if (!prevDesc.empty() && !desc.empty()) {
                            val matches = MatOfDMatch()
                            matcher.match(desc, prevDesc, matches)
                            val sorted = matches.toArray().sortedBy { it.distance }.take(75)
                            matches.release()

                            val kpArr = kp.toArray()
                            val prevKpArr = prevKp.toArray()
                            val dxList = mutableListOf<Float>()
                            val dyList = mutableListOf<Float>()
                            for (m in sorted) {
                                val currPt = kpArr[m.queryIdx].pt
                                val prevPt = prevKpArr[m.trainIdx].pt
                                val dx = (prevPt.x - currPt.x).toFloat()
                                val dy = (prevPt.y - currPt.y).toFloat()
                                if (dx in minStepX.toFloat()..maxStepX.toFloat() && abs(dy) <= maxStepY) {
                                    dxList.add(dx)
                                    dyList.add(dy)
                                }
                            }
                            if (dxList.size >= 5) {
                                dxList.sort()
                                dyList.sort()
                                chosenDx = dxList[dxList.size / 2].toInt().coerceIn(minStepX, maxStepX)
                                chosenDy = dyList[dyList.size / 2].toInt().coerceIn(-maxStepY, maxStepY)
                            }
                        }
                        stepOffsets.add(Pair(chosenDx, chosenDy))
                    }
                    prevGray.release()
                    prevKp.release()
                    prevDesc.release()
                    prevGray = gray
                    prevKp = kp
                    prevDesc = desc
                }
                prevGray.release()
                prevKp.release()
                prevDesc.release()
            } catch (_: Throwable) {
                while (stepOffsets.size < frames.size) {
                    stepOffsets.add(Pair(defaultStepX, 0))
                }
            }
        } else {
            while (stepOffsets.size < frames.size) {
                stepOffsets.add(Pair(defaultStepX, 0))
            }
        }

        val posX = IntArray(frames.size)
        val posY = IntArray(frames.size)
        var curX = 0
        var curY = 0
        var minY = 0
        var maxY = h
        for (i in frames.indices) {
            curX += stepOffsets[i].first
            curY += stepOffsets[i].second
            posX[i] = curX
            posY[i] = curY
            if (curY < minY) minY = curY
            if (curY + h > maxY) maxY = curY + h
        }
        val totalW = posX.last() + w
        val rawH = maxY - minY
        if (totalW <= w || rawH <= 100) return null

        val canvasBmp = Bitmap.createBitmap(totalW, rawH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        for (i in frames.indices) {
            val drawX = posX[i].toFloat()
            val drawY = (posY[i] - minY).toFloat()
            val frame = frames[i]
            if (i == 0) {
                canvas.drawBitmap(frame, drawX, drawY, null)
            } else {
                val overlapW = (posX[i - 1] + w - posX[i]).coerceIn(28, w / 2)
                val seamBand = 28
                val trimLeft = ((overlapW - seamBand) / 2).coerceAtLeast(0)
                val effectiveW = (w - trimLeft).coerceAtLeast(32)
                val trimmed = Bitmap.createBitmap(frame, trimLeft, 0, effectiveW, h)
                val feathered = createNarrowSeamFeatherBitmap(trimmed, min(seamBand, effectiveW / 2))
                if (trimmed !== feathered) trimmed.recycle()
                canvas.drawBitmap(feathered, drawX + trimLeft, drawY, null)
                feathered.recycle()
            }
        }
        val topCrop = posY.maxOf { it - minY }.coerceIn(0, rawH / 4)
        val bottomCrop = posY.minOf { (it - minY) + h }.coerceIn(topCrop + 100, rawH)
        val finalPano = Bitmap.createBitmap(canvasBmp, 0, topCrop, totalW, bottomCrop - topCrop)
        if (finalPano !== canvasBmp) canvasBmp.recycle()
        return finalPano
    }

    private fun createNarrowSeamFeatherBitmap(src: Bitmap, featherWidth: Int): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(src, 0f, 0f, null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(
                0f, 0f, featherWidth.toFloat(), 0f,
                Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, featherWidth.toFloat(), src.height.toFloat(), maskPaint)
        return out
    }

    private fun processAndSaveJpeg(rawBytes: ByteArray) {
        val upright = decodeUprightBitmap(rawBytes) ?: return
        val prefix = if (isFrontCamera()) "IMG_5MP_" else "IMG_13MP_"
        finalizeAndSaveBitmap(upright, prefix)
    }

    private fun finalizeAndSaveBitmap(sourceBmp: Bitmap, prefix: String) {
        try {
            var bmp = sourceBmp
            val frontShot = isFrontCamera()

            // Capa 1 (100% Offline, funciona igual en Shizuku HAL+ y Modo Estándar):
            // OpenCV YCrCb (elimina puntos rojos/verdes) + Bilateral en Y (alisa grano oscuro sin saturar)
            bmp = if (openCvReady) {
                applyOpenCvHybridDenoise(bmp, isFront = frontShot, strongMode = unlockHalLimits || nightModeEnabled)
            } else {
                applyShadowLumaDenoiseFallback(bmp, if (unlockHalLimits) 0.72f else 0.45f)
            }

            if (beautyLevel > 0.03f) {
                bmp = applyVisibleSkinBeauty(bmp, beautyLevel)
            }
            if (watermarkEnabled || dateTimeWatermarkEnabled) {
                bmp = drawSubtleOpticalWatermark(bmp)
            }

            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
            val finalBytes = out.toByteArray()

            if (isExternalCaptureMode) {
                var savedToTarget = false
                if (externalOutputUri != null) {
                    try {
                        context.contentResolver.openOutputStream(externalOutputUri)?.use { os ->
                            os.write(finalBytes)
                            os.flush()
                            savedToTarget = true
                        }
                    } catch (_: Throwable) {
                    }
                }
                val savedUri = saveJpegToMediaStore(finalBytes, prefix)
                val inlineThumb = if (!savedToTarget) {
                    val scale = 512f / max(bmp.width, bmp.height).toFloat()
                    if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            bmp,
                            max(1, (bmp.width * scale).toInt()),
                            max(1, (bmp.height * scale).toInt()),
                            true
                        )
                    } else {
                        bmp.copy(Bitmap.Config.ARGB_8888, false)
                    }
                } else {
                    null
                }
                bmp.recycle()
                onExternalCaptureComplete?.invoke(inlineThumb, savedUri ?: externalOutputUri)
                return
            }

            bmp.recycle()
            val uri = saveJpegToMediaStore(finalBytes, prefix)
            if (uri != null) {
                val thumb = BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.size)?.let { full ->
                    val t = Bitmap.createScaledBitmap(full, 128, 128, true)
                    full.recycle()
                    t
                }
                val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                onMediaSaved("Limpia OpenCV ($timestamp)", thumb, uri, frontShot)
            }
        } catch (e: Exception) {
            onStatusUpdate("Error guardando foto: ${e.message}")
        }
    }

    private fun applyOpenCvHybridDenoise(src: Bitmap, isFront: Boolean, strongMode: Boolean): Bitmap {
        val rgba = Mat()
        val bgr = Mat()
        val ycrcb = Mat()
        val channels = ArrayList<Mat>(3)
        val ySmooth = Mat()
        val yBlur = Mat()
        val ySharp = Mat()
        val crTemp = Mat()
        val cbTemp = Mat()
        val crClean = Mat()
        val cbClean = Mat()
        val mergedYcrcb = Mat()
        val outBgr = Mat()
        val outRgba = Mat()

        return try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, ycrcb, Imgproc.COLOR_BGR2YCrCb)
            Core.split(ycrcb, channels)

            val y = channels[0]
            val cr = channels[1]
            val cb = channels[2]

            // 1. Limpieza agresiva solo en croma (Cr/Cb): borra puntos rojos y manchas sin perder nitidez
            val medianK = if (isFront) 5 else 3
            val chromaSigma = if (isFront) 3.4 else if (strongMode) 2.2 else 1.6
            Imgproc.medianBlur(cr, crTemp, medianK)
            Imgproc.medianBlur(cb, cbTemp, medianK)
            Imgproc.GaussianBlur(crTemp, crClean, CvSize(0.0, 0.0), chromaSigma)
            Imgproc.GaussianBlur(cbTemp, cbClean, CvSize(0.0, 0.0), chromaSigma)

            // 2. Filtro bilateral en luminancia (Y): alisa grano oscuro respetando bordes (ojos, cejas, tela)
            val bilateralD = if (isFront) 7 else 5
            val sigmaVal = when {
                isFront -> 28.0
                strongMode -> 18.0
                else -> 13.0
            }
            Imgproc.bilateralFilter(y, ySmooth, bilateralD, sigmaVal, sigmaVal)

            // 3. Micro-enfoque sutil solo en luminancia (cero saturación)
            Imgproc.GaussianBlur(ySmooth, yBlur, CvSize(0.0, 0.0), 1.2)
            val sharpWeight = if (isFront) 1.14 else 1.10
            Core.addWeighted(ySmooth, sharpWeight, yBlur, 1.0 - sharpWeight, 0.0, ySharp)

            Core.merge(listOf(ySharp, crClean, cbClean), mergedYcrcb)
            Imgproc.cvtColor(mergedYcrcb, outBgr, Imgproc.COLOR_YCrCb2BGR)
            Imgproc.cvtColor(outBgr, outRgba, Imgproc.COLOR_BGR2RGBA)

            val result = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, result)
            src.recycle()
            result
        } catch (_: Throwable) {
            src
        } finally {
            rgba.release()
            bgr.release()
            ycrcb.release()
            channels.forEach { it.release() }
            ySmooth.release()
            yBlur.release()
            ySharp.release()
            crTemp.release()
            cbTemp.release()
            crClean.release()
            cbClean.release()
            mergedYcrcb.release()
            outBgr.release()
            outRgba.release()
        }
    }

    private fun saveJpegToMediaStore(finalBytes: ByteArray, prefix: String): Uri? {
        return try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val fileName = "$prefix$timestamp.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camara")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { it.write(finalBytes) }
                if (locationTagEnabled) {
                    writeLocationExifIfAvailable(uri)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeLocationExifIfAvailable(uri: Uri) {
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc: Location? = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (loc != null) {
                context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    val exif = ExifInterface(pfd.fileDescriptor)
                    exif.setGpsInfo(loc)
                    exif.saveAttributes()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyShadowLumaDenoiseFallback(src: Bitmap, strength: Float): Bitmap {
        val w = src.width
        val h = src.height
        val scale = if (w > 2000) 0.25f else 0.32f
        val downW = max(1, (w * scale).toInt())
        val downH = max(1, (h * scale).toInt())
        val down = Bitmap.createScaledBitmap(src, downW, downH, true)
        val smooth = Bitmap.createScaledBitmap(down, w, h, true)
        down.recycle()

        val origPixels = IntArray(w * h)
        val smoothPixels = IntArray(w * h)
        src.getPixels(origPixels, 0, w, 0, 0, w, h)
        smooth.getPixels(smoothPixels, 0, w, 0, 0, w, h)
        smooth.recycle()

        val maxShadowBlend = strength.coerceIn(0f, 1f) * 0.85f
        for (i in origPixels.indices) {
            val c = origPixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val luma = (r * 77 + g * 150 + b * 29) shr 8
            if (luma < 120) {
                val sc = smoothPixels[i]
                val sr = (sc shr 16) and 0xFF
                val sg = (sc shr 8) and 0xFF
                val sb = sc and 0xFF
                val edgeDiff = (abs(r - sr) + abs(g - sg) + abs(b - sb)) / 3
                if (edgeDiff < 28) {
                    val darknessWeight = (120f - luma) / 120f
                    val edgeAttenuation = (28f - edgeDiff) / 28f
                    val blend = (darknessWeight * edgeAttenuation * maxShadowBlend).coerceIn(0f, 0.88f)
                    val nr = (r + (sr - r) * blend).toInt().coerceIn(0, 255)
                    val ng = (g + (sg - g) * blend).toInt().coerceIn(0, 255)
                    val nb = (b + (sb - b) * blend).toInt().coerceIn(0, 255)
                    origPixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(origPixels, 0, w, 0, 0, w, h)
        src.recycle()
        return result
    }

    private fun applyVisibleSkinBeauty(src: Bitmap, strength: Float): Bitmap {
        val w = src.width
        val h = src.height
        val pass1W = max(1, (w * 0.12f).toInt())
        val pass1H = max(1, (h * 0.12f).toInt())
        val down1 = Bitmap.createScaledBitmap(src, pass1W, pass1H, true)
        val smooth1 = Bitmap.createScaledBitmap(down1, w, h, true)
        down1.recycle()

        val origPixels = IntArray(w * h)
        val smoothPixels = IntArray(w * h)
        src.getPixels(origPixels, 0, w, 0, 0, w, h)
        smooth1.getPixels(smoothPixels, 0, w, 0, 0, w, h)
        smooth1.recycle()

        val alpha = (strength.coerceIn(0f, 1f) * 0.82f)
        val skinGlow = (strength * 10f).toInt()
        for (i in origPixels.indices) {
            val c = origPixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val isSkinTone = r > 55 && g > 32 && b > 18 &&
                r >= g - 4 && r > b &&
                (max(r, max(g, b)) - min(r, min(g, b))) > 8
            if (isSkinTone) {
                val sc = smoothPixels[i]
                val sr = (sc shr 16) and 0xFF
                val sg = (sc shr 8) and 0xFF
                val sb = sc and 0xFF
                val edgeContrast = (abs(r - sr) + abs(g - sg) + abs(b - sb)) / 3
                val wBlend = if (edgeContrast > 36) alpha * 0.20f else alpha
                val nr = (r + (sr - r) * wBlend + skinGlow).toInt().coerceIn(0, 255)
                val ng = (g + (sg - g) * wBlend + skinGlow).toInt().coerceIn(0, 255)
                val nb = (b + (sb - b) * wBlend + (skinGlow * 0.85f)).toInt().coerceIn(0, 255)
                origPixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(origPixels, 0, w, 0, 0, w, h)
        src.recycle()
        return result
    }

    private fun drawSubtleOpticalWatermark(src: Bitmap): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val margin = max(24f, out.width * 0.028f)
        val baseSize = max(22f, out.height * 0.018f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = baseSize
            isFakeBoldText = true
            setShadowLayer(4f, 1.5f, 1.5f, Color.argb(200, 0, 0, 0))
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 235, 238, 245)
            textSize = baseSize * 0.82f
            setShadowLayer(4f, 1.5f, 1.5f, Color.argb(200, 0, 0, 0))
        }
        var cursorY = out.height - margin
        if (dateTimeWatermarkEnabled) {
            val dateStr = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())
            canvas.drawText(dateStr, margin, cursorY, subPaint)
            cursorY -= baseSize * 1.25f
        }
        if (watermarkEnabled) {
            val label = if (isFrontCamera()) {
                "ALLDOCUBE 80 MINI TURBO | 5MP"
            } else {
                "ALLDOCUBE 80 MINI TURBO | 13MP f/2.0"
            }
            canvas.drawText(label, margin, cursorY, textPaint)
        }
        src.recycle()
        return out
    }

    fun toggleVideoRecording(
        highBitratePro: Boolean = false,
        customBitrateMbps: Int? = null,
        timelapseIntervalSec: Int = 0
    ) {
        if (isRecording) {
            stopVideoRecording(reopenPreview = true)
            return
        }
        val device = cameraDevice ?: return
        val textureView = activeTextureView ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return
        try {
            captureSession?.close()
            captureSession = null

            val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val videoSizes = map?.getOutputSizes(MediaRecorder::class.java) ?: arrayOf(Size(1920, 1080))
            val maxPixels = if (unlockHalLimits || highBitratePro) 2560 * 1440 else if (isFrontCamera()) 1280 * 720 else 1920 * 1080
            val targetVideoSize = videoSizes
                .filter { it.width * it.height <= maxPixels && it.width <= 2560 }
                .maxByOrNull { it.width * it.height } ?: Size(1920, 1080)

            val fpsRanges = characteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            val supports60 = (unlockHalLimits || highBitratePro) && timelapseIntervalSec == 0 && fpsRanges.any { it.upper >= 60 }
            val chosenFps = if (supports60) 60 else 30
            val bitrateBps = when {
                customBitrateMbps != null -> customBitrateMbps * 1_000_000
                highBitratePro -> 50_000_000
                unlockHalLimits -> 36_000_000
                else -> 18_000_000
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val tag = if (timelapseIntervalSec > 0) "TLAPSE" else if (highBitratePro) "VIDPRO" else "VID"
            val outFile = File(context.cacheDir, "${tag}_MT6878V_$timestamp.mp4")
            currentVideoFile = outFile

            mediaRecorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }).apply {
                if (timelapseIntervalSec == 0) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(outFile.absolutePath)
                setVideoEncodingBitRate(bitrateBps)
                setVideoFrameRate(chosenFps)
                if (timelapseIntervalSec > 0) {
                    setCaptureRate(1.0 / timelapseIntervalSec.toDouble())
                }
                setVideoSize(targetVideoSize.width, targetVideoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                if (timelapseIntervalSec == 0) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                }
                setOrientationHint(getJpegOrientation())
                prepare()
            }

            currentBufferSize = targetVideoSize
            surfaceTexture.setDefaultBufferSize(targetVideoSize.width, targetVideoSize.height)
            configureTextureTransform()

            val previewSurface = Surface(surfaceTexture)
            val recorderSurface = mediaRecorder!!.surface

            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recorderSurface)
                applyImagiqQualityParameters(this, isStillCapture = false)
                if (supports60) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 60))
                }
            }

            device.createCaptureSession(
                listOf(previewSurface, recorderSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        session.setRepeatingRequest(previewRequestBuilder!!.build(), previewCaptureCallback, backgroundHandler)
                        mediaRecorder?.start()
                        isRecording = true
                        onRecordingState(true)
                        val info = if (timelapseIntervalSec > 0) {
                            "INTERVALOS (${timelapseIntervalSec}s) • ${targetVideoSize.width}x${targetVideoSize.height}"
                        } else {
                            "REC HEVC ${targetVideoSize.width}x${targetVideoSize.height} @ ${chosenFps}fps"
                        }
                        onStatusUpdate(info)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onStatusUpdate("Error al iniciar grabación HEVC")
                        createCameraPreviewSession()
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            onStatusUpdate("Error video: ${e.message}")
            isRecording = false
            onRecordingState(false)
            createCameraPreviewSession()
        }
    }

    private fun stopVideoRecording(reopenPreview: Boolean = true) {
        try {
            mediaRecorder?.stop()
            mediaRecorder?.reset()
            mediaRecorder?.release()
            mediaRecorder = null
            isRecording = false
            onRecordingState(false)

            currentVideoFile?.let { file ->
                if (file.exists() && file.length() > 0) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camara")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out) }
                        }
                    }
                    file.delete()

                    if (isExternalCaptureMode) {
                        if (externalOutputUri != null && uri != null) {
                            try {
                                context.contentResolver.openInputStream(uri)?.use { ins ->
                                    context.contentResolver.openOutputStream(externalOutputUri)?.use { os ->
                                        ins.copyTo(os)
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                        onExternalCaptureComplete?.invoke(null, externalOutputUri ?: uri)
                        return
                    }
                    onMediaSaved("Video guardado: ${file.name}", null, uri, isFrontCamera())
                }
            }
        } catch (_: Exception) {
            isRecording = false
            onRecordingState(false)
        } finally {
            if (reopenPreview && cameraDevice != null) {
                createCameraPreviewSession()
            }
        }
    }

    private fun chooseOptimalSize(choices: Array<Size>, width: Int, height: Int): Size {
        val targetW = if (width > 0) width else 1920
        val targetH = if (height > 0) height else 1080
        return choices.filter { it.width <= 1920 && it.height <= 1440 }
            .minByOrNull { abs(it.width * it.height - targetW * targetH) }
            ?: choices.first()
    }
}
