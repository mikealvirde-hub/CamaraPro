package com.mike.camara

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    var onVolumeTrigger: (() -> Unit)? = null

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            ShizukuHalBooster.applyDimensity7400Boost(unlockLimits = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
        }

        val action = intent?.action
        val isExternalCapture = action == MediaStore.ACTION_IMAGE_CAPTURE ||
            action == MediaStore.ACTION_IMAGE_CAPTURE_SECURE ||
            action == MediaStore.ACTION_VIDEO_CAPTURE
        val startInVideoMode = action == MediaStore.ACTION_VIDEO_CAPTURE ||
            action == MediaStore.INTENT_ACTION_VIDEO_CAMERA

        val externalOutputUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF07080A),
                    surface = Color(0xFF10131A),
                    primary = Color(0xFFE5A93C),
                    secondary = Color(0xFF38BDF8)
                )
            ) {
                CamaraAppScreen(
                    isExternalCaptureMode = isExternalCapture,
                    externalOutputUri = externalOutputUri,
                    startInVideoMode = startInVideoMode,
                    onFinishExternal = { inlineThumb, resultUri ->
                        val resultIntent = Intent().apply {
                            if (resultUri != null) {
                                data = resultUri
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            if (inlineThumb != null) {
                                putExtra("data", inlineThumb)
                            }
                        }
                        setResult(Activity.RESULT_OK, resultIntent)
                        finish()
                    },
                    onCancelExternal = {
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    },
                    registerVolumeShutter = { callback ->
                        onVolumeTrigger = callback
                    }
                )
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            onVolumeTrigger?.invoke()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
        }
    }
}

@Composable
fun CamaraAppScreen(
    isExternalCaptureMode: Boolean = false,
    externalOutputUri: Uri? = null,
    startInVideoMode: Boolean = false,
    onFinishExternal: (Bitmap?, Uri?) -> Unit = { _, _ -> },
    onCancelExternal: () -> Unit = {},
    registerVolumeShutter: (() -> Unit) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var hasPermissions by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        hasPermissions = perms[Manifest.permission.CAMERA] == true
    }

    LaunchedEffect(Unit) {
        if (!hasPermissions) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
        } else {
            ShizukuHalBooster.requestPermission()
            ShizukuHalBooster.applyDimensity7400Boost(unlockLimits = true)
        }
    }

    var statusBanner by remember { mutableStateOf("Shizuku HAL+ • 13MP f/2.0") }
    var isRecording by remember { mutableStateOf(false) }
    var isFrontCam by remember { mutableStateOf(false) }
    var activePrimaryMode by remember { mutableStateOf(if (startInVideoMode) "Video" else "Foto") }
    var activeSubMode by remember { mutableStateOf<String?>(null) }
    var showTopDrawer by remember { mutableStateOf(false) }
    var showMorePanel by remember { mutableStateOf(false) }
    var showHardwareSheet by remember { mutableStateOf(false) }

    var flashMode by remember { mutableStateOf("AUTO") }
    var aspectRatio by remember { mutableStateOf("4:3") }
    var hdrPlus by remember { mutableStateOf(true) }
    var scenePreset by remember { mutableStateOf("AUTO") }
    var timerSeconds by remember { mutableIntStateOf(0) }
    var countdownText by remember { mutableStateOf<String?>(null) }

    var watermarkOn by remember { mutableStateOf(false) }
    var dateTimeOn by remember { mutableStateOf(false) }
    var locationOn by remember { mutableStateOf(false) }
    var gridOn by remember { mutableStateOf(false) }
    var soundOn by remember { mutableStateOf(true) }
    var tapToShoot by remember { mutableStateOf(false) }
    var unlockHalLimits by remember { mutableStateOf(true) }

    var autoAiMode by remember { mutableStateOf(AiStudioEnhancer.getAutoMode(context)) }
    var apiKeyInput by remember { mutableStateOf(AiStudioEnhancer.getApiKey(context)) }
    var isAiProcessing by remember { mutableStateOf(false) }

    var beautyStrength by remember { mutableFloatStateOf(0.45f) }
    var zoomLevel by remember { mutableFloatStateOf(1.0f) }
    var showZoomIndicator by remember { mutableStateOf(false) }

    var selectedIso by remember { mutableStateOf("AUTO") }
    var selectedShutter by remember { mutableStateOf("AUTO") }
    var selectedWb by remember { mutableStateOf("AUTO") }
    var manualFocusSlider by remember { mutableFloatStateOf(0f) }
    var evOffset by remember { mutableIntStateOf(0) }

    var proBitrateMbps by remember { mutableIntStateOf(50) }
    var shortVideoLimitSec by remember { mutableIntStateOf(15) }
    var shortVideoProgress by remember { mutableFloatStateOf(0f) }
    var timelapseIntervalSec by remember { mutableIntStateOf(2) }

    var panoProgress by remember { mutableFloatStateOf(0f) }
    var panoPitchOffset by remember { mutableFloatStateOf(0f) }
    var panoRunning by remember { mutableStateOf(false) }
    var panoDirection by remember { mutableIntStateOf(1) }
    var panoLivePreview by remember { mutableStateOf<Bitmap?>(null) }

    var detectedFaces by remember { mutableStateOf<List<RectF>>(emptyList()) }
    var lastMediaThumb by remember { mutableStateOf<Bitmap?>(null) }
    var lastMediaUri by remember { mutableStateOf<Uri?>(null) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var showFocusRing by remember { mutableStateOf(false) }
    var showFrontSoftbox by remember { mutableStateOf(false) }

    val textureViewRef = remember { mutableStateOf<TextureView?>(null) }

    fun runStudioAiOnUri(targetUri: Uri, fromGallery: Boolean = false) {
        if (isAiProcessing) return
        scope.launch {
            isAiProcessing = true
            statusBanner = "Estudio IA limpiando foto..."
            Toast.makeText(context, "Estudio IA procesando...", Toast.LENGTH_SHORT).show()
            val res = AiStudioEnhancer.enhanceAndSave(
                context = context,
                imageUri = targetUri,
                tryOverwrite = !fromGallery
            )
            statusBanner = res.message
            Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
            if (res.missingKey) {
                showHardwareSheet = true
            }
            if (res.success) {
                if (res.thumbnail != null) lastMediaThumb = res.thumbnail
                val finalUri = res.resultUri ?: targetUri
                lastMediaUri = finalUri
                if (fromGallery) {
                    try {
                        val viewIntent = Intent(Intent.ACTION_VIEW, finalUri).apply {
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(viewIntent)
                    } catch (_: Exception) {
                    }
                }
            }
            isAiProcessing = false
        }
    }

    val galleryAiPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { pickedUri: Uri? ->
        if (pickedUri != null) {
            runStudioAiOnUri(pickedUri, fromGallery = true)
        }
    }

    val cameraEngine = remember {
        Camera2Engine(
            context = context,
            onStatusUpdate = { statusBanner = it },
            onMediaSaved = { msg, thumb, uri, wasFrontShot ->
                statusBanner = msg
                if (thumb != null) lastMediaThumb = thumb
                if (uri != null) {
                    lastMediaUri = uri
                    val currentAuto = AiStudioEnhancer.getAutoMode(context)
                    val shouldAutoAi = thumb != null &&
                        (currentAuto == "ALL" || (currentAuto == "FRONT" && wasFrontShot)) &&
                        AiStudioEnhancer.getApiKey(context).isNotBlank() &&
                        AiStudioEnhancer.isOnline(context)
                    if (shouldAutoAi) {
                        runStudioAiOnUri(uri)
                    }
                }
            },
            onRecordingState = { isRecording = it },
            onFacesDetected = { detectedFaces = it },
            onPanoramaProgress = { prog, pitch, running, previewBmp ->
                panoProgress = prog
                panoPitchOffset = pitch
                panoRunning = running
                if (previewBmp != null) {
                    panoLivePreview = previewBmp
                } else if (!running) {
                    panoLivePreview = null
                }
            },
            isExternalCaptureMode = isExternalCaptureMode,
            externalOutputUri = externalOutputUri,
            onExternalCaptureComplete = { thumb, uri ->
                onFinishExternal(thumb, uri)
            }
        )
    }

    LaunchedEffect(aspectRatio) {
        delay(40L)
        cameraEngine.configureTextureTransform()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> cameraEngine.closeCamera(keepThread = true)
                Lifecycle.Event.ON_RESUME -> {
                    if (hasPermissions) {
                        textureViewRef.value?.let { tv ->
                            if (tv.isAvailable) cameraEngine.openCamera(tv)
                        }
                    }
                }
                Lifecycle.Event.ON_DESTROY -> cameraEngine.closeCamera(keepThread = false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraEngine.closeCamera(keepThread = false)
        }
    }

    LaunchedEffect(isRecording, activeSubMode, shortVideoLimitSec) {
        if (isRecording && activeSubMode == "Videos cortos") {
            shortVideoProgress = 0f
            val totalSteps = shortVideoLimitSec * 10
            for (step in 1..totalSteps) {
                if (!isRecording) break
                delay(100L)
                shortVideoProgress = step.toFloat() / totalSteps
            }
            if (isRecording) {
                cameraEngine.toggleVideoRecording()
                shortVideoProgress = 0f
            }
        } else {
            shortVideoProgress = 0f
        }
    }

    if (!hasPermissions) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF07080A)),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text("Camara", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Concede permisos de Cámara y Micrófono para activar el sensor Dimensity 7400.",
                    color = Color(0xFF9CA3AF),
                    textAlign = TextAlign.Center,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.CAMERA,
                                Manifest.permission.RECORD_AUDIO,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE5A93C))
                ) {
                    Text("Conceder Permisos", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }
        }
        return
    }

    fun resetModeSpecificFlags() {
        cameraEngine.beautyLevel = 0f
        cameraEngine.nightModeEnabled = false
        cameraEngine.proModeEnabled = false
        cameraEngine.manualIso = null
        cameraEngine.manualExposureNs = null
        cameraEngine.manualFocusDistance = null
        selectedIso = "AUTO"
        selectedShutter = "AUTO"
        manualFocusSlider = 0f
    }

    fun executeMainShutterAction() {
        if (activePrimaryMode == "Panorámica") {
            cameraEngine.togglePanoramaCapture(panoDirection)
            return
        }
        when (activeSubMode) {
            "Videos cortos" -> {
                cameraEngine.toggleVideoRecording(highBitratePro = false, customBitrateMbps = 28)
                return
            }
            "Grabación en intervalos" -> {
                cameraEngine.toggleVideoRecording(
                    highBitratePro = false,
                    customBitrateMbps = 32,
                    timelapseIntervalSec = timelapseIntervalSec
                )
                return
            }
            "Video profesional" -> {
                cameraEngine.toggleVideoRecording(
                    highBitratePro = true,
                    customBitrateMbps = proBitrateMbps
                )
                return
            }
        }
        if (activePrimaryMode == "Video") {
            cameraEngine.toggleVideoRecording(highBitratePro = false)
            return
        }
        scope.launch {
            if (timerSeconds > 0) {
                val tone = try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75) } catch (_: Exception) { null }
                for (sec in timerSeconds downTo 1) {
                    countdownText = sec.toString()
                    if (soundOn) tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
                    delay(1000L)
                }
                tone?.release()
                countdownText = null
            }
            if (isFrontCam && (flashMode == "AUTO" || flashMode == "ON")) {
                showFrontSoftbox = true
                delay(180L)
                cameraEngine.capturePhoto()
                delay(160L)
                showFrontSoftbox = false
            } else {
                cameraEngine.capturePhoto()
            }
        }
    }

    LaunchedEffect(activePrimaryMode, activeSubMode, timerSeconds, flashMode, isFrontCam) {
        registerVolumeShutter { executeMainShutterAction() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. BARRA SUPERIOR RÁPIDA
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF07080A))
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TopActionChip(
                    icon = Icons.Outlined.FlashOn,
                    label = flashMode,
                    active = flashMode != "OFF"
                ) {
                    flashMode = when (flashMode) {
                        "AUTO" -> "ON"
                        "ON" -> "OFF"
                        "OFF" -> "TORCH"
                        else -> "AUTO"
                    }
                    cameraEngine.flashMode = flashMode
                    cameraEngine.updatePreview()
                }
                TopActionChip(
                    icon = Icons.Outlined.AspectRatio,
                    label = aspectRatio,
                    active = aspectRatio != "4:3"
                ) {
                    aspectRatio = when (aspectRatio) {
                        "4:3" -> "16:9"
                        "16:9" -> "FULL"
                        else -> "4:3"
                    }
                }
                TopActionChip(
                    icon = Icons.Outlined.HdrStrong,
                    label = "HDR+",
                    active = hdrPlus
                ) {
                    hdrPlus = !hdrPlus
                    cameraEngine.hdrPlusEnabled = hdrPlus
                    cameraEngine.updatePreview()
                    statusBanner = if (hdrPlus) "HDR+ activo (ZSL inteligente)" else "HDR+ desactivado"
                }
                TopActionChip(
                    icon = Icons.Outlined.AutoAwesome,
                    label = if (autoAiMode == "OFF") "IA:OFF" else "IA:$autoAiMode",
                    active = autoAiMode != "OFF"
                ) {
                    autoAiMode = when (autoAiMode) {
                        "OFF" -> "FRONT"
                        "FRONT" -> "ALL"
                        else -> "OFF"
                    }
                    AiStudioEnhancer.saveAutoMode(context, autoAiMode)
                    statusBanner = when (autoAiMode) {
                        "FRONT" -> "Auto Estudio IA: Solo cámara frontal"
                        "ALL" -> "Auto Estudio IA: Frontal y trasera"
                        else -> "Estudio IA manual (OpenCV local activo)"
                    }
                }
                TopActionChip(
                    icon = Icons.Outlined.Timer,
                    label = if (timerSeconds == 0) "OFF" else "${timerSeconds}S",
                    active = timerSeconds > 0
                ) {
                    timerSeconds = when (timerSeconds) {
                        0 -> 3
                        3 -> 5
                        5 -> 10
                        else -> 0
                    }
                }
                IconButton(
                    onClick = {
                        showHardwareSheet = false
                        showTopDrawer = !showTopDrawer
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        Icons.Outlined.MoreHoriz,
                        contentDescription = "Opciones",
                        tint = if (showTopDrawer) Color(0xFFE5A93C) else Color.White
                    )
                }
            }

            // 2. TELEMETRÍA HARDWARE & INTERRUPTOR HAL UNLOCKED / STOCK
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF07080A))
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (unlockHalLimits) Color(0xFF0E1B2B) else Color(0xFF11141D))
                        .border(
                            1.dp,
                            if (unlockHalLimits) Color(0x4438BDF8) else Color(0x22FFFFFF),
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isAiProcessing -> Color(0xFFE5A93C)
                                    unlockHalLimits -> Color(0xFF38BDF8)
                                    else -> Color(0xFF10B981)
                                }
                            )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isExternalCaptureMode) "Modo App Externa • $statusBanner" else statusBanner,
                        color = if (unlockHalLimits) Color(0xFFBAE6FD) else Color(0xFFE5E7EB),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (unlockHalLimits) Color(0xFF122338) else Color(0xFF161B26))
                        .border(
                            1.dp,
                            if (unlockHalLimits) Color(0xFF38BDF8) else Color(0x33FFFFFF),
                            RoundedCornerShape(8.dp)
                        )
                        .clickable {
                            unlockHalLimits = !unlockHalLimits
                            cameraEngine.unlockHalLimits = unlockHalLimits
                            val res = ShizukuHalBooster.applyDimensity7400Boost(unlockHalLimits)
                            statusBanner = res.message
                            textureViewRef.value?.let { cameraEngine.openCamera(it) }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (unlockHalLimits) "HAL UNLOCKED" else "STOCK",
                        color = if (unlockHalLimits) Color(0xFF38BDF8) else Color(0xFF9CA3AF),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            // 3. VISOR ÓPTICO
            val liveBeautyActive = activeSubMode == "Belleza" && beautyStrength > 0.03f
            val liveBeautyBlurRadius = if (liveBeautyActive) (beautyStrength * 2.4f).coerceAtLeast(0.5f) else 0f

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(
                        horizontal = if (aspectRatio == "FULL") 0.dp else 8.dp,
                        vertical = if (aspectRatio == "16:9") 24.dp else 4.dp
                    )
                    .clip(RoundedCornerShape(if (aspectRatio == "FULL") 0.dp else 18.dp))
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoomChange, _ ->
                            val maxZ = cameraEngine.getMaxZoom()
                            val updated = (zoomLevel * zoomChange).coerceIn(1.0f, maxZ)
                            if (updated != zoomLevel) {
                                zoomLevel = updated
                                cameraEngine.zoomRatio = updated
                                cameraEngine.updatePreview()
                                showZoomIndicator = true
                            }
                        }
                    }
                    .pointerInput(tapToShoot) {
                        detectTapGestures { offset ->
                            showTopDrawer = false
                            showHardwareSheet = false
                            focusPoint = offset
                            showFocusRing = true
                            val normX = offset.x / size.width.toFloat()
                            val normY = offset.y / size.height.toFloat()
                            cameraEngine.triggerTouchFocus(normX, normY, autoCaptureAfter = tapToShoot)
                            scope.launch {
                                delay(1600L)
                                showFocusRing = false
                            }
                        }
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            textureViewRef.value = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    cameraEngine.openCamera(this@apply)
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                    cameraEngine.configureTextureTransform(w, h)
                                }
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    cameraEngine.closeCamera(keepThread = true)
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && liveBeautyBlurRadius > 0f) {
                                renderEffect = android.graphics.RenderEffect
                                    .createBlurEffect(
                                        liveBeautyBlurRadius,
                                        liveBeautyBlurRadius,
                                        Shader.TileMode.CLAMP
                                    )
                                    .asComposeRenderEffect()
                            } else {
                                renderEffect = null
                            }
                        }
                )

                if (liveBeautyActive) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        Color(0xFFFFF4E8).copy(alpha = beautyStrength * 0.14f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                }

                if (activeSubMode == "Videos cortos" && isRecording) {
                    LinearProgressIndicator(
                        progress = { shortVideoProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .align(Alignment.TopCenter),
                        color = Color(0xFFD92B2B),
                        trackColor = Color(0x44FFFFFF)
                    )
                }

                if (gridOn) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = 1.dp.toPx()
                        val c = Color.White.copy(alpha = 0.24f)
                        drawLine(c, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), stroke)
                        drawLine(c, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), stroke)
                        drawLine(c, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), stroke)
                        drawLine(c, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), stroke)
                    }
                }

                if (detectedFaces.isNotEmpty()) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokeW = 1.4.dp.toPx()
                        detectedFaces.forEach { rect ->
                            val left = rect.left.coerceIn(0f, 1f) * size.width
                            val top = rect.top.coerceIn(0f, 1f) * size.height
                            val w = (rect.width().coerceIn(0.05f, 1f)) * size.width
                            val h = (rect.height().coerceIn(0.05f, 1f)) * size.height
                            drawRect(
                                color = Color(0xFFE5A93C).copy(alpha = 0.75f),
                                topLeft = Offset(left, top),
                                size = Size(w, h),
                                style = Stroke(width = strokeW)
                            )
                        }
                    }
                }

                if (activePrimaryMode == "Panorámica") {
                    val isLevel = abs(panoPitchOffset) < 0.08f
                    val levelColor = if (isLevel) Color(0xFF10B981) else Color(0xFFEF4444)
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x9907080A))
                            .border(1.5.dp, Color(0x77E5A93C), RoundedCornerShape(12.dp))
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (panoDirection >= 0) "PANORÁMICA IZQ ➔ DER" else "PANORÁMICA DER ➔ IZQ",
                                color = Color(0xFFE5A93C),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = if (isLevel) "NIVEL OK" else "ENDEREZA TABLET",
                                color = levelColor,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            if (!panoRunning) {
                                Text(
                                    text = "[Invertir]",
                                    color = Color(0xFF38BDF8),
                                    fontSize = 10.sp,
                                    modifier = Modifier.clickable { panoDirection *= -1 }
                                )
                            } else {
                                Text(
                                    text = "${(panoProgress * 100).toInt()}%",
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(68.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xCC0D1017))
                                .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(8.dp))
                        ) {
                            if (panoRunning && panoLivePreview != null) {
                                val fillFraction = panoProgress.coerceIn(0.12f, 1f)
                                Image(
                                    bitmap = panoLivePreview!!.asImageBitmap(),
                                    contentDescription = "Tomas panorámicas",
                                    contentScale = ContentScale.FillBounds,
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(fillFraction)
                                        .align(if (panoDirection >= 0) Alignment.CenterStart else Alignment.CenterEnd)
                                )
                            }
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val centerY = size.height / 2f
                                drawLine(
                                    color = Color.White.copy(alpha = 0.65f),
                                    start = Offset(0f, centerY),
                                    end = Offset(size.width, centerY),
                                    strokeWidth = 1.5.dp.toPx()
                                )
                                val normProg = if (panoRunning) panoProgress.coerceIn(0f, 1f) else 0f
                                val cursorX = if (panoDirection >= 0) normProg * size.width else (1f - normProg) * size.width
                                val cursorY = (centerY + panoPitchOffset * 55.dp.toPx())
                                    .coerceIn(8.dp.toPx(), size.height - 8.dp.toPx())
                                drawLine(
                                    color = Color(0xFFE5A93C),
                                    start = Offset(cursorX, 0f),
                                    end = Offset(cursorX, size.height),
                                    strokeWidth = 2.dp.toPx()
                                )
                                drawCircle(color = levelColor, radius = 7.dp.toPx(), center = Offset(cursorX, cursorY))
                                drawCircle(color = Color.White, radius = 2.5.dp.toPx(), center = Offset(cursorX, cursorY))
                            }
                        }
                    }
                }

                LaunchedEffect(zoomLevel) {
                    if (zoomLevel > 1.01f) {
                        showZoomIndicator = true
                        delay(1500L)
                        showZoomIndicator = false
                    }
                }

                if (showZoomIndicator || zoomLevel > 1.01f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC0A0C10))
                            .border(1.dp, Color(0x44E5A93C), CircleShape)
                            .clickable {
                                zoomLevel = 1.0f
                                cameraEngine.zoomRatio = 1.0f
                                cameraEngine.updatePreview()
                            }
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = String.format(java.util.Locale.US, "%.1fx", zoomLevel),
                            color = Color(0xFFE5A93C),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                val ringScale by animateFloatAsState(if (showFocusRing) 1f else 1.35f, label = "afScale")
                if (showFocusRing && focusPoint != null) {
                    val pt = focusPoint!!
                    Box(
                        modifier = Modifier
                            .offset { IntOffset((pt.x - 36.dp.toPx()).roundToInt(), (pt.y - 36.dp.toPx()).roundToInt()) }
                            .size((72 * ringScale).dp)
                            .border(1.5.dp, Color(0xFFE5A93C), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFE5A93C))
                        )
                    }
                }

                countdownText?.let { sec ->
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = sec,
                            color = Color(0xFFE5A93C),
                            fontSize = 84.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (!isExternalCaptureMode && lastMediaUri != null && !isRecording && !panoRunning) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 12.dp, bottom = 12.dp)
                            .clip(CircleShape)
                            .background(if (isAiProcessing) Color(0xEE1A1408) else Color(0xCC0D1420))
                            .border(
                                1.dp,
                                if (isAiProcessing) Color(0xFFE5A93C) else Color(0x9938BDF8),
                                CircleShape
                            )
                            .clickable(enabled = !isAiProcessing) {
                                lastMediaUri?.let { runStudioAiOnUri(it) }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (isAiProcessing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                color = Color(0xFFE5A93C),
                                strokeWidth = 1.8.dp
                            )
                            Text(
                                text = "Estudio IA...",
                                color = Color(0xFFE5A93C),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.AutoFixHigh,
                                contentDescription = "Estudio IA",
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "Estudio IA",
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (activeSubMode == "Belleza") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xE610131A))
                                .border(1.dp, Color(0x33E5A93C), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Belleza", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Slider(
                                value = beautyStrength,
                                onValueChange = {
                                    beautyStrength = it
                                    cameraEngine.beautyLevel = it
                                    cameraEngine.updatePreview()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 10.dp),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color(0xFFE5A93C),
                                    activeTrackColor = Color(0xFFE5A93C)
                                )
                            )
                            Text(
                                "${(beautyStrength * 100).toInt()}%",
                                color = Color(0xFFE5A93C),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            )
                        }
                    }

                    if (activeSubMode == "Profesional") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xEA10131A))
                                .border(1.dp, Color(0x33E5A93C), RoundedCornerShape(14.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                ProDialButton("ISO", selectedIso) {
                                    val options = listOf("AUTO", "100", "200", "400", "800", "1600", "3200")
                                    selectedIso = options[(options.indexOf(selectedIso) + 1) % options.size]
                                    cameraEngine.proModeEnabled = selectedIso != "AUTO" || selectedShutter != "AUTO" || manualFocusSlider > 0f
                                    cameraEngine.manualIso = selectedIso.toIntOrNull()
                                    cameraEngine.updatePreview()
                                }
                                ProDialButton("SHUTTER", selectedShutter) {
                                    val options = listOf("AUTO", "1/1000", "1/250", "1/60", "1/15", "1/4")
                                    selectedShutter = options[(options.indexOf(selectedShutter) + 1) % options.size]
                                    cameraEngine.proModeEnabled = selectedIso != "AUTO" || selectedShutter != "AUTO" || manualFocusSlider > 0f
                                    cameraEngine.manualExposureNs = when (selectedShutter) {
                                        "1/1000" -> 1_000_000L
                                        "1/250" -> 4_000_000L
                                        "1/60" -> 16_666_666L
                                        "1/15" -> 66_666_666L
                                        "1/4" -> 250_000_000L
                                        else -> null
                                    }
                                    cameraEngine.updatePreview()
                                }
                                ProDialButton("WB", selectedWb) {
                                    val options = listOf("AUTO", "SOL", "NUBE", "TUNGST", "FLUOR")
                                    selectedWb = options[(options.indexOf(selectedWb) + 1) % options.size]
                                    cameraEngine.wbMode = when (selectedWb) {
                                        "SOL" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                                        "NUBE" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                                        "TUNGST" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                                        "FLUOR" -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                                        else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
                                    }
                                    cameraEngine.updatePreview()
                                }
                                ProDialButton("EV", if (evOffset >= 0) "+$evOffset" else "$evOffset") {
                                    val steps = listOf(-3, -2, -1, 0, 1, 2, 3)
                                    evOffset = steps[(steps.indexOf(evOffset) + 1) % steps.size]
                                    cameraEngine.exposureCompensation = evOffset
                                    cameraEngine.updatePreview()
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            ) {
                                Text(
                                    text = if (manualFocusSlider <= 0.01f) "MF: AUTO" else "MF: MANUAL",
                                    color = Color(0xFFE5A93C),
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                                Slider(
                                    value = manualFocusSlider,
                                    onValueChange = { v ->
                                        manualFocusSlider = v
                                        if (v <= 0.01f) {
                                            cameraEngine.manualFocusDistance = null
                                        } else {
                                            cameraEngine.proModeEnabled = true
                                            cameraEngine.manualFocusDistance = v * cameraEngine.getMinFocusDistance()
                                        }
                                        cameraEngine.updatePreview()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = 8.dp),
                                    colors = SliderDefaults.colors(
                                        thumbColor = Color(0xFFE5A93C),
                                        activeTrackColor = Color(0xFFE5A93C)
                                    )
                                )
                            }
                        }
                    }

                    if (activeSubMode == "Video profesional") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xEA10131A))
                                .border(1.dp, Color(0x4438BDF8), RoundedCornerShape(14.dp))
                                .padding(8.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            ProDialButton("BITRATE", "${proBitrateMbps}M") {
                                proBitrateMbps = when (proBitrateMbps) {
                                    30 -> 50
                                    50 -> 70
                                    else -> 30
                                }
                            }
                            ProDialButton("CODEC", "H.265") {}
                            ProDialButton("WB", selectedWb) {
                                val options = listOf("AUTO", "SOL", "NUBE", "TUNGST")
                                selectedWb = options[(options.indexOf(selectedWb) + 1) % options.size]
                                cameraEngine.wbMode = when (selectedWb) {
                                    "SOL" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                                    "NUBE" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                                    "TUNGST" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                                    else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
                                }
                                cameraEngine.updatePreview()
                            }
                            ProDialButton("EV", if (evOffset >= 0) "+$evOffset" else "$evOffset") {
                                val steps = listOf(-2, -1, 0, 1, 2)
                                evOffset = steps[(steps.indexOf(evOffset) + 1) % steps.size]
                                cameraEngine.exposureCompensation = evOffset
                                cameraEngine.updatePreview()
                            }
                        }
                    }

                    if (activeSubMode == "Videos cortos") {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color(0xCC0A0C10))
                                .border(1.dp, Color(0x33D92B2B), CircleShape)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            listOf(15, 60).forEach { sec ->
                                val active = shortVideoLimitSec == sec
                                Text(
                                    text = "${sec}s",
                                    color = if (active) Color(0xFFE5A93C) else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { shortVideoLimitSec = sec }
                                )
                            }
                        }
                    }

                    if (activeSubMode == "Grabación en intervalos") {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color(0xCC0A0C10))
                                .border(1.dp, Color(0x3338BDF8), CircleShape)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            listOf(1, 2, 5).forEach { sec ->
                                val active = timelapseIntervalSec == sec
                                Text(
                                    text = "Cada ${sec}s",
                                    color = if (active) Color(0xFF38BDF8) else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { timelapseIntervalSec = sec }
                                )
                            }
                        }
                    }
                }
            }

            // 4. CARRUSEL INFERIOR Y OBTURADOR
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF050608))
                    .padding(vertical = 12.dp, horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    listOf("Panorámica", "Foto", "Video", "Más").forEach { mode ->
                        val selected = (mode == "Más" && showMorePanel) || (activePrimaryMode == mode && !showMorePanel)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.clickable {
                                if (mode == "Más") {
                                    showMorePanel = !showMorePanel
                                } else {
                                    showMorePanel = false
                                    activePrimaryMode = mode
                                    activeSubMode = null
                                    resetModeSpecificFlags()
                                    cameraEngine.updatePreview()
                                }
                            }
                        ) {
                            Text(
                                text = if (activeSubMode != null && mode == "Más") activeSubMode!! else mode,
                                color = if (selected) Color(0xFFE5A93C) else Color(0xFF9CA3AF),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (selected) {
                                Spacer(modifier = Modifier.height(3.dp))
                                Box(
                                    modifier = Modifier
                                        .width(18.dp)
                                        .height(2.dp)
                                        .background(Color(0xFFE5A93C), CircleShape)
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF141821))
                            .border(1.5.dp, Color(0x44FFFFFF), CircleShape)
                            .clickable {
                                if (isExternalCaptureMode) {
                                    onCancelExternal()
                                } else {
                                    try {
                                        val intent = if (lastMediaUri != null) {
                                            Intent(Intent.ACTION_VIEW, lastMediaUri).apply {
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                        } else {
                                            Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                                        }
                                        context.startActivity(intent)
                                    } catch (_: Exception) {
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (isExternalCaptureMode) {
                            Icon(Icons.Outlined.Close, contentDescription = "Cancelar", tint = Color(0xFFEF4444))
                        } else if (lastMediaThumb != null) {
                            Image(
                                bitmap = lastMediaThumb!!.asImageBitmap(),
                                contentDescription = "Última captura",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(Icons.Outlined.PhotoLibrary, contentDescription = "Galería", tint = Color.White)
                        }
                    }

                    val isVideo = activePrimaryMode == "Video" ||
                        activeSubMode == "Videos cortos" ||
                        activeSubMode == "Grabación en intervalos" ||
                        activeSubMode == "Video profesional"
                    val isBusy = isRecording || panoRunning

                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .border(3.5.dp, Color.White, CircleShape)
                            .clickable { executeMainShutterAction() },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isBusy) 28.dp else if (isVideo) 46.dp else 58.dp)
                                .clip(if (isBusy) RoundedCornerShape(8.dp) else CircleShape)
                                .background(
                                    when {
                                        activePrimaryMode == "Panorámica" -> Color(0xFFE5A93C)
                                        isVideo -> Color(0xFFD92B2B)
                                        else -> Color.White
                                    }
                                )
                        )
                    }

                    IconButton(
                        onClick = {
                            textureViewRef.value?.let { tv ->
                                cameraEngine.switchCamera(tv)
                                isFrontCam = cameraEngine.isFrontCamera()
                                zoomLevel = 1.0f
                            }
                        },
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF141821))
                            .border(1.dp, Color(0x28FFFFFF), CircleShape)
                    ) {
                        Icon(Icons.Outlined.Cameraswitch, contentDescription = "Cambiar cámara", tint = Color.White)
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showTopDrawer,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 54.dp, start = 6.dp, end = 6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xF510131A))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(18.dp))
                    .padding(vertical = 10.dp, horizontal = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                DrawerOptionItem(Icons.Outlined.BrandingWatermark, "Marca", watermarkOn) {
                    watermarkOn = !watermarkOn
                    cameraEngine.watermarkEnabled = watermarkOn
                }
                DrawerOptionItem(Icons.Outlined.Schedule, "Fecha", dateTimeOn) {
                    dateTimeOn = !dateTimeOn
                    cameraEngine.dateTimeWatermarkEnabled = dateTimeOn
                }
                DrawerOptionItem(Icons.Outlined.LocationOn, "GPS", locationOn) {
                    locationOn = !locationOn
                    cameraEngine.locationTagEnabled = locationOn
                }
                DrawerOptionItem(Icons.Outlined.GridOn, "Rejilla", gridOn) {
                    gridOn = !gridOn
                }
                DrawerOptionItem(Icons.Outlined.VolumeUp, "Sonido", soundOn) {
                    soundOn = !soundOn
                    cameraEngine.shutterSoundEnabled = soundOn
                }
                DrawerOptionItem(Icons.Outlined.TouchApp, "Tocar", tapToShoot) {
                    tapToShoot = !tapToShoot
                }
                DrawerOptionItem(Icons.Outlined.Memory, "Equipo", showHardwareSheet) {
                    showTopDrawer = false
                    showHardwareSheet = true
                }
            }
        }

        AnimatedVisibility(
            visible = showMorePanel,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 136.dp, start = 12.dp, end = 12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xF50B0D12))
                    .border(1.dp, Color(0x2AFFFFFF), RoundedCornerShape(22.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MoreModeTile(Icons.Outlined.Tune, "Profesional") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Foto"
                        activeSubMode = "Profesional"
                        showMorePanel = false
                    }
                    MoreModeTile(Icons.Outlined.FaceRetouchingNatural, "Belleza") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Foto"
                        activeSubMode = "Belleza"
                        cameraEngine.beautyLevel = beautyStrength
                        cameraEngine.updatePreview()
                        showMorePanel = false
                    }
                    MoreModeTile(Icons.Outlined.NightsStay, "Noche") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Foto"
                        activeSubMode = "Noche"
                        cameraEngine.nightModeEnabled = true
                        cameraEngine.updatePreview()
                        statusBanner = "Modo Noche • Fusión 3 cuadros activa"
                        showMorePanel = false
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MoreModeTile(Icons.Outlined.Movie, "Videos cortos") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Video"
                        activeSubMode = "Videos cortos"
                        showMorePanel = false
                    }
                    MoreModeTile(Icons.Outlined.Timelapse, "Intervalos") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Video"
                        activeSubMode = "Grabación en intervalos"
                        showMorePanel = false
                    }
                    MoreModeTile(Icons.Outlined.Videocam, "Video pro") {
                        resetModeSpecificFlags()
                        activePrimaryMode = "Video"
                        activeSubMode = "Video profesional"
                        showMorePanel = false
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MoreModeTile(Icons.Outlined.AutoFixHigh, "Estudio IA") {
                        showMorePanel = false
                        galleryAiPicker.launch("image/*")
                    }
                    MoreModeTile(Icons.Outlined.PhotoFilter, "Escena: $scenePreset") {
                        scenePreset = when (scenePreset) {
                            "AUTO" -> "ACCION"
                            "ACCION" -> "RETRATO"
                            "RETRATO" -> "ATARDECER"
                            else -> "AUTO"
                        }
                        cameraEngine.scenePreset = scenePreset
                        cameraEngine.updatePreview()
                        statusBanner = "Escena: $scenePreset"
                    }
                    MoreModeTile(Icons.Outlined.Edit, "Editar") {
                        showMorePanel = false
                        try {
                            val intent = if (lastMediaUri != null) {
                                Intent(Intent.ACTION_EDIT).apply {
                                    setDataAndType(lastMediaUri, "image/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                            } else {
                                Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                            }
                            context.startActivity(intent)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        if (showHardwareSheet) {
            AlertDialog(
                onDismissRequest = { showHardwareSheet = false },
                containerColor = Color(0xFF10131A),
                title = {
                    Text(
                        "Pipeline v2.4.1 • Híbrido IA",
                        color = Color(0xFF38BDF8),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("• SoC: MediaTek Dimensity 7400 (Hilo Urgente)", color = Color.White, fontSize = 11.5.sp)
                        Text("• Offline: OpenCV YCrCb + Bilateral (Cero saturación)", color = Color.White, fontSize = 11.5.sp)
                        Text("• Flash: Precaptura AE + Pulso LED sincronizado", color = Color(0xFF10B981), fontSize = 11.5.sp)
                        Text(
                            "• Shizuku: ${if (ShizukuHalBooster.hasPermission()) "Autorizado" else "Pendiente"}",
                            color = Color(0xFFE5A93C),
                            fontSize = 11.5.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "Gemini API Key (Estudio IA personal):",
                            color = Color(0xFFBAE6FD),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = { Text("AIzaSy...", color = Color(0xFF6B7280), fontSize = 11.sp) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = Color(0xFF38BDF8),
                                unfocusedBorderColor = Color(0x44FFFFFF)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            AiStudioEnhancer.saveApiKey(context, apiKeyInput)
                            statusBanner = if (apiKeyInput.isNotBlank()) "API Key guardada" else "API Key borrada"
                            showHardwareSheet = false
                        }) {
                            Text("Guardar Key", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                        }
                        TextButton(onClick = {
                            ShizukuHalBooster.requestPermission()
                            showHardwareSheet = false
                        }) {
                            Text("Shizuku", color = Color(0xFFE5A93C))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showHardwareSheet = false }) {
                        Text("Cerrar", color = Color(0xFF9CA3AF))
                    }
                }
            )
        }

        if (showFrontSoftbox) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x99FFF8EE))
                    .border(28.dp, Color(0xFFFFF4E4))
            )
        }
    }
}

@Composable
private fun TopActionChip(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color(0x22E5A93C) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) Color(0xFFE5A93C) else Color.White,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = label,
            color = if (active) Color(0xFFE5A93C) else Color.White,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun DrawerOptionItem(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color(0x22E5A93C) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) Color(0xFFE5A93C) else Color(0xFF9CA3AF),
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            color = if (active) Color(0xFFE5A93C) else Color(0xFF9CA3AF),
            fontSize = 9.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

@Composable
private fun MoreModeTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(86.dp)
            .clickable { onClick() }
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF181C26))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(22.dp))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(label, color = Color(0xFFE5E7EB), fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 1)
    }
}

@Composable
private fun ProDialButton(title: String, value: String, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF181C26))
            .border(1.dp, Color(0x3338BDF8), RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(title, color = Color(0xFF9CA3AF), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        Text(value, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}
