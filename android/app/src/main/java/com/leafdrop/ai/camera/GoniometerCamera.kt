package com.leafdrop.ai.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.leafdrop.ai.core.RgbImage
import com.leafdrop.ai.vision.decodeJpegToRgbImage
import com.leafdrop.ai.vision.decodeUriToRgbImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt

private const val INTERVAL_MS = 2_000L
private const val SEQUENCE_DURATION_MS = 30_000L
private const val FRAME_LIMIT = 16

private val captureExecutor = Dispatchers.IO.asExecutor()

@Composable
fun GoniometerCamera(
    onImageCaptured: (RgbImage, Double?) -> Unit,
    onSequenceCaptured: (List<RgbImage>, List<Double>, Double?) -> Unit,
    onSwitchToImages: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val hasCamera = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    if (!hasCamera) {
        CameraMessage("相机不可用", "此设备没有可用的前置或后置摄像头。", onSwitchToImages, modifier)
        return
    }
    fun hasPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    var permissionGranted by remember { mutableStateOf(hasPermission()) }
    var requestingPermission by remember { mutableStateOf(!permissionGranted) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionGranted = granted
        requestingPermission = false
    }
    LaunchedEffect(Unit) {
        if (!permissionGranted) requestPermission.launch(Manifest.permission.CAMERA)
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permissionGranted = hasPermission()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (permissionGranted) {
        CameraPreview(onImageCaptured, onSequenceCaptured, onSwitchToImages, onError, modifier)
    } else if (requestingPermission) {
        LinearProgressIndicator(modifier.fillMaxWidth())
    } else {
        CameraMessage(
            title = "需要相机权限",
            description = "开启相机权限后，可对准液滴单拍测角或定时连拍。也可使用相册图片和内置示例。",
            onSwitchToImages = onSwitchToImages,
            modifier = modifier,
            onOpenSettings = {
                val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                runCatching { context.startActivity(settings) }
                    .onFailure { onError("无法打开应用设置，请在系统设置中手动开启相机权限。") }
            },
        )
    }
}

private data class CameraSession(val camera: Camera, val imageCapture: ImageCapture, val frontFacing: Boolean)
private data class CapturedFrame(val image: RgbImage, val sensorTimeNs: Long, val requestTimeNs: Long)
private enum class CaptureMode { SINGLE, SEQUENCE }

@Composable
private fun CameraPreview(
    onImageCaptured: (RgbImage, Double?) -> Unit,
    onSequenceCaptured: (List<RgbImage>, List<Double>, Double?) -> Unit,
    onSwitchToImages: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val reportImage by rememberUpdatedState(onImageCaptured)
    val reportSequence by rememberUpdatedState(onSequenceCaptured)
    val reportError by rememberUpdatedState(onError)
    val previewView = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    val level by remember(context) { observeSpiritLevel(context) }.collectAsStateWithLifecycle(SpiritLevelState())
    var session by remember { mutableStateOf<CameraSession?>(null) }
    var zoom by remember { mutableStateOf<ZoomState?>(null) }
    var unavailable by remember { mutableStateOf<String?>(null) }
    var cameraHint by remember { mutableStateOf<String?>(null) }
    var previewReady by remember { mutableStateOf(false) }
    var captureMode by remember { mutableStateOf<CaptureMode?>(null) }
    var captureJob by remember { mutableStateOf<Job?>(null) }
    var earlyStop by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    var frameCount by remember { mutableIntStateOf(0) }
    var stopRequested by remember { mutableStateOf(false) }
    var remainingSeconds by remember { mutableIntStateOf(30) }

    DisposableEffect(lifecycleOwner, previewView) {
        var disposed = false
        var provider: ProcessCameraProvider? = null
        val future = runCatching { ProcessCameraProvider.getInstance(context) }.getOrElse {
            unavailable = "未能初始化摄像头。请重新进入实时相机或切换至图片模式。"
            return@DisposableEffect onDispose { }
        }
        val executor = ContextCompat.getMainExecutor(context)
        future.addListener({
            if (!disposed) {
                try {
                    val connected = future.get()
                    provider = connected
                    val selector = when {
                        connected.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                        connected.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                        else -> null
                    }
                    if (selector == null) {
                        unavailable = "此设备没有可用的前置或后置摄像头。"
                    } else {
                        val preview = Preview.Builder().build().apply { setSurfaceProvider(previewView.surfaceProvider) }
                        val imageCapture = ImageCapture.Builder()
                            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                            .build()
                        val camera = connected.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
                        if (camera.cameraInfo.hasFlashUnit()) camera.cameraControl.enableTorch(false)
                        camera.cameraInfo.zoomState.observe(lifecycleOwner) { zoom = it }
                        camera.cameraInfo.cameraState.observe(lifecycleOwner) { state ->
                            val error = state.error
                            cameraHint = when {
                                error == null -> null
                                error.code == CameraState.ERROR_CAMERA_DISABLED -> "系统已停用相机，请检查系统权限或隐私设置。"
                                error.code == CameraState.ERROR_CAMERA_IN_USE ||
                                    error.code == CameraState.ERROR_MAX_CAMERAS_IN_USE -> "相机正在被占用，请关闭其他相机应用。"
                                else -> "相机未能正常取景，可重进实时相机或切换至图片模式。"
                            }
                        }
                        previewView.previewStreamState.observe(lifecycleOwner) {
                            previewReady = it == PreviewView.StreamState.STREAMING
                        }
                        session = CameraSession(camera, imageCapture, selector == CameraSelector.DEFAULT_FRONT_CAMERA)
                    }
                } catch (_: Exception) {
                    unavailable = "未能打开摄像头。请检查系统相机权限或切换至图片模式。"
                }
            }
        }, executor)

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) captureJob?.cancel()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            disposed = true
            captureJob?.cancel()
            lifecycleOwner.lifecycle.removeObserver(observer)
            previewView.previewStreamState.removeObservers(lifecycleOwner)
            session?.camera?.cameraInfo?.let {
                it.zoomState.removeObservers(lifecycleOwner)
                it.cameraState.removeObservers(lifecycleOwner)
            }
            provider?.unbindAll()
        }
    }

    fun launchCapture(mode: CaptureMode, capture: suspend () -> Unit) {
        if (captureMode != null) return
        captureMode = mode
        captureJob = scope.launch {
            try {
                capture()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportError(error.message ?: "相机拍摄失败，请重新取景。")
            } finally {
                captureMode = null
                earlyStop = null
            }
        }
    }

    fun capturePitchDeg(session: CameraSession): Double? {
        val current = level
        if (!current.sensorAvailable) return null
        return if (session.frontFacing) -current.pitchDeg else current.pitchDeg
    }

    val issue = unavailable
    if (issue != null) {
        CameraMessage("相机不可用", issue, onSwitchToImages, modifier)
        return
    }
    val active = session
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF112623)).testTag("camera-preview"),
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            CameraGuide(
                Modifier.matchParentSize().pointerInput(active, previewReady) {
                    if (active != null && previewReady) detectTapGestures { position ->
                        val point = previewView.meteringPointFactory.createPoint(position.x, position.y)
                        val action = FocusMeteringAction.Builder(
                            point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                        active.camera.cameraControl.startFocusAndMetering(action)
                    }
                },
            )
            if (active == null) {
                Text("正在连接相机…", color = Color.White, modifier = Modifier.align(Alignment.Center))
            }
            Text(
                "点击画面对焦 · 闪光灯关闭",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                    .background(Color(0xD9102A2C), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
            )
            LevelBubble(level, Modifier.align(Alignment.BottomCenter).padding(10.dp))
        }
        cameraHint?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onSwitchToImages) { Text("切回图片／示例") }
        }
        if (active != null) {
            zoom?.let { ZoomControls(active.camera, it) }
            ExposureControl(active.camera)
        }
        if (captureMode == CaptureMode.SEQUENCE) {
            Text("已拍 $frameCount / $FRAME_LIMIT 帧 · 剩余 $remainingSeconds 秒", style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(
                progress = { (30 - remainingSeconds) / 30f },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    stopRequested = true
                    earlyStop?.complete(Unit)
                },
                enabled = !stopRequested,
                modifier = Modifier.fillMaxWidth().testTag("camera-stop-sequence"),
            ) {
                Text(if (stopRequested) "正在整理已拍图像…" else "停止并分析")
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = active != null && previewReady && captureMode == null,
                    modifier = Modifier.weight(1f).testTag("camera-single"),
                    onClick = {
                        val current = checkNotNull(active)
                        val imageCapture = current.imageCapture
                        val cameraPitchDeg = capturePitchDeg(current)
                        imageCapture.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
                        launchCapture(CaptureMode.SINGLE) { reportImage(captureStill(context, imageCapture), cameraPitchDeg) }
                    },
                ) { Text(if (captureMode == CaptureMode.SINGLE) "正在拍摄…" else "单拍即测") }
                OutlinedButton(
                    enabled = active != null && previewReady && captureMode == null,
                    modifier = Modifier.weight(1.35f).testTag("camera-start-sequence"),
                    onClick = {
                        val current = checkNotNull(active)
                        val imageCapture = current.imageCapture
                        val cameraPitchDeg = capturePitchDeg(current)
                        val stop = CompletableDeferred<Unit>()
                        earlyStop = stop
                        stopRequested = false
                        frameCount = 0
                        remainingSeconds = 30
                        launchCapture(CaptureMode.SEQUENCE) {
                            val frames = takeTimedSequence(
                                imageCapture = imageCapture,
                                stop = stop,
                                rotation = { previewView.display?.rotation ?: Surface.ROTATION_0 },
                                onTime = { remainingSeconds = it },
                                onFrame = { frameCount = it },
                                onInterrupted = reportError,
                            )
                            check(frames.isNotEmpty()) { "尚未拍到可用图像，请重新开始连拍。" }
                            reportSequence(frames.map { it.image }, relativeTimes(frames), cameraPitchDeg)
                        }
                    },
                ) { Text("30 秒定时连拍") }
            }
        }
    }
}

@Composable
private fun CameraGuide(modifier: Modifier) {
    Canvas(modifier) {
        val guide = Color(0xC900E1EB)
        val cx = size.width / 2
        val cy = size.height / 2
        val halfGuide = minOf(size.width, size.height) * 0.085f
        val width = size.width * 0.54f
        val height = size.height * 0.34f
        val baselineY = cy + height * 0.45f
        drawLine(guide, Offset(cx - halfGuide, cy), Offset(cx + halfGuide, cy), 1.5.dp.toPx())
        drawLine(guide, Offset(cx, cy - halfGuide), Offset(cx, cy + halfGuide), 1.5.dp.toPx())
        drawRect(
            guide.copy(alpha = 0.6f),
            topLeft = Offset(cx - width / 2, cy - height / 2),
            size = Size(width, height),
            style = Stroke(1.dp.toPx()),
        )
        drawLine(guide, Offset(cx - width / 2, baselineY), Offset(cx + width / 2, baselineY), 1.5.dp.toPx())
    }
}

@Composable
private fun LevelBubble(level: SpiritLevelState, modifier: Modifier) {
    val readingColor = when {
        !level.sensorAvailable -> Color(0xFFD0DFDB)
        level.isLevel -> Color(0xFF73EBBB)
        else -> Color(0xFFFFCA70)
    }
    val label = when {
        !level.sensorAvailable -> "水平仪传感器不可用"
        level.isLevel -> "已水平"
        else -> "请调平"
    }
    Column(
        modifier.background(Color(0xE6102A2C), RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(Modifier.fillMaxWidth(0.65f).height(17.dp)) {
            val center = size.width / 2
            val y = size.height / 2
            val radius = 5.dp.toPx()
            drawLine(Color(0xFF77958F), Offset(radius, y), Offset(size.width - radius, y), 2.dp.toPx(), StrokeCap.Round)
            val toleranceWidth = size.width * 0.09f
            for (direction in listOf(-1, 1)) {
                val markX = center + direction * toleranceWidth
                drawLine(Color.White, Offset(markX, y - radius), Offset(markX, y + radius), 1.dp.toPx())
            }
            if (level.sensorAvailable) {
                val fraction = (level.rollDeg / 8).toFloat().coerceIn(-1f, 1f)
                drawCircle(readingColor, radius, Offset(center + fraction * (center - radius), y))
            }
        }
        Text(
            if (level.sensorAvailable) {
                String.format(Locale.ROOT, "%s · 滚转 %+.1f° · 俯仰 %+.1f°", label, level.rollDeg, level.pitchDeg)
            } else {
                label
            },
            color = readingColor,
            style = MaterialTheme.typography.labelMedium,
        )
        if (level.sensorAvailable) PitchHint(level.tiltFromHorizontalDeg)
    }
}

@Composable
private fun PitchHint(pitch: Double) {
    val (label, foreground, background) = when {
        pitch < 4.0 -> Triple("最佳平视", Color(0xFFE0FFF2), Color(0xFF167253))
        pitch <= 32.0 -> Triple(
            String.format(Locale.ROOT, "俯角 %.1f° · 拍后自动透视校正", pitch),
            Color(0xFFE2FDFF), Color(0xFF0A5861),
        )
        else -> Triple("俯拍绿叶看覆盖 · 测角请放低手机", Color(0xFFFFE7B8), Color(0xFF704815))
    }
    Text(
        label, color = foreground, style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(top = 4.dp).background(background, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp).testTag("camera-pitch-hint"),
    )
}

@Composable
private fun ZoomControls(camera: Camera, state: ZoomState) {
    if (state.maxZoomRatio <= state.minZoomRatio) return
    val ratios = listOf(1f, 2f, 3f, 5f)
        .filter { it in state.minZoomRatio..state.maxZoomRatio }.toMutableList()
    if (ratios.isEmpty()) ratios += state.minZoomRatio
    if (state.maxZoomRatio < 5f && state.maxZoomRatio - ratios.last() > 0.05f) ratios += state.maxZoomRatio
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ratios.forEach { ratio ->
            FilterChip(
                selected = abs(state.zoomRatio - ratio) < 0.05f,
                onClick = { camera.cameraControl.setZoomRatio(ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)) },
                label = {
                    val value = if (ratio % 1f == 0f) ratio.toInt().toString() else String.format(Locale.ROOT, "%.1f", ratio)
                    Text("${value}×")
                },
            )
        }
    }
}

@Composable
private fun ExposureControl(camera: Camera) {
    val exposure = camera.cameraInfo.exposureState
    if (!exposure.isExposureCompensationSupported) return
    val range = exposure.exposureCompensationRange
    if (range.lower >= range.upper) return
    var compensation by remember(camera) { mutableIntStateOf(exposure.exposureCompensationIndex) }
    val value = compensation * exposure.exposureCompensationStep.toDouble()
    Text(String.format(Locale.ROOT, "曝光补偿 %+.2f EV", value), style = MaterialTheme.typography.labelLarge)
    Slider(
        value = compensation.toFloat(),
        onValueChange = { position ->
            val newValue = position.roundToInt().coerceIn(range.lower, range.upper)
            if (newValue != compensation) {
                compensation = newValue
                camera.cameraControl.setExposureCompensationIndex(newValue)
            }
        },
        valueRange = range.lower.toFloat()..range.upper.toFloat(),
        steps = (range.upper - range.lower - 1).coerceAtLeast(0),
        modifier = Modifier.testTag("camera-exposure"),
    )
}

@Composable
private fun CameraMessage(
    title: String,
    description: String,
    onSwitchToImages: () -> Unit,
    modifier: Modifier,
    onOpenSettings: (() -> Unit)? = null,
) {
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium)
            if (onOpenSettings != null) Button(onClick = onOpenSettings) { Text("前往应用设置") }
            OutlinedButton(onClick = onSwitchToImages) { Text("切回图片／示例") }
        }
    }
}

private suspend fun captureStill(context: Context, capture: ImageCapture): RgbImage =
    suspendCancellableCoroutine { continuation ->
        val file = File.createTempFile("leafdrop-shot-", ".jpg", context.cacheDir)
        continuation.invokeOnCancellation { file.delete() }
        try {
            capture.takePicture(
                ImageCapture.OutputFileOptions.Builder(file).build(),
                captureExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        val result = try {
                            if (continuation.isActive) runCatching { decodeUriToRgbImage(context, Uri.fromFile(file)) } else null
                        } finally {
                            file.delete()
                        }
                        result?.let(continuation::resumeWith)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        file.delete()
                        continuation.resumeWithException(IllegalStateException("拍摄失败，请确认相机可用后再试。", exception))
                    }
                },
            )
        } catch (error: Exception) {
            file.delete()
            continuation.resumeWithException(error)
        }
    }

private suspend fun captureJpeg(capture: ImageCapture): CapturedFrame =
    suspendCancellableCoroutine { continuation ->
        val requestedAt = SystemClock.elapsedRealtimeNanos()
        capture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val result = try {
                    if (continuation.isActive) runCatching {
                        check(image.format == ImageFormat.JPEG) { "相机没有返回可用于测角的 JPEG 图像。" }
                        val decoded = try {
                            val jpeg = image.planes.first().buffer.duplicate().apply { rewind() }
                            val bytes = ByteArray(jpeg.remaining())
                            jpeg.get(bytes)
                            decodeJpegToRgbImage(bytes, image.imageInfo.rotationDegrees, maxLongEdge = 960)
                        } catch (error: OutOfMemoryError) {
                            throw IllegalStateException("内存不足，无法解码当前连拍帧。", error)
                        }
                        CapturedFrame(decoded, image.imageInfo.timestamp, requestedAt)
                    } else null
                } finally {
                    image.close()
                }
                result?.let(continuation::resumeWith)
            }

            override fun onError(exception: ImageCaptureException) {
                continuation.resumeWithException(IllegalStateException("相机停止响应，请重新进入取景。", exception))
            }
        })
    }

private suspend fun takeTimedSequence(
    imageCapture: ImageCapture,
    stop: CompletableDeferred<Unit>,
    rotation: () -> Int,
    onTime: (Int) -> Unit,
    onFrame: (Int) -> Unit,
    onInterrupted: (String) -> Unit,
): List<CapturedFrame> = coroutineScope {
    val frames = ArrayList<CapturedFrame>(FRAME_LIMIT)
    val start = SystemClock.elapsedRealtime()
    val countdown = launch {
        while (true) {
            val remaining = (start + SEQUENCE_DURATION_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            onTime(((remaining + 999) / 1000).toInt())
            if (remaining == 0L) break
            delay(150)
        }
    }
    try {
        for (index in 0 until FRAME_LIMIT) {
            val wait = start + index * INTERVAL_MS - SystemClock.elapsedRealtime()
            if (stop.isCompleted) break
            if (wait > 0 && withTimeoutOrNull(wait) { stop.await() } != null) break
            if (wait <= -INTERVAL_MS) continue
            imageCapture.targetRotation = rotation()
            frames += captureJpeg(imageCapture)
            onFrame(frames.size)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (frames.isEmpty()) throw error
        onInterrupted("连拍中断，已保留 ${frames.size} 帧进行分析。")
    } finally {
        countdown.cancel()
    }
    frames
}

private fun relativeTimes(frames: List<CapturedFrame>): List<Double> {
    val useSensor = frames.first().sensorTimeNs > 0L &&
        frames.zipWithNext().all { (first, second) -> first.sensorTimeNs < second.sensorTimeNs }
    val times = frames.map { if (useSensor) it.sensorTimeNs else it.requestTimeNs }
    return times.map { (it - times.first()) / 1_000_000_000.0 }
}
