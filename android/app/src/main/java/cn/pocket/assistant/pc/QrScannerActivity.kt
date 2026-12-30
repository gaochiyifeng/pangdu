package cn.pocket.assistant.pc

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import cn.pocket.assistant.ui.PocketTheme
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Real-time live camera QR code viewfinder powered by Android Camera2 + ZXing core.
 * No system TakePicture shutter step, zero extra Gradle dependencies, continuous ~100ms decoding.
 */
class QrScannerActivity : ComponentActivity() {
    companion object {
        const val EXTRA_QR_TEXT = "qr_text"
        const val EXTRA_PICK_GALLERY = "pick_gallery"
        const val EXTRA_SUBTITLE = "subtitle"

        fun intent(context: Context, subtitle: String = ""): Intent =
            Intent(context, QrScannerActivity::class.java).apply {
                if (subtitle.isNotBlank()) putExtra(EXTRA_SUBTITLE, subtitle)
            }
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var textureView: TextureView? = null
    private var previewSize: Size = Size(1280, 720)
    private var sensorOrientation: Int = 90
    private var hasFlash by mutableStateOf(false)
    private var torchOn by mutableStateOf(false)
    private var errorText by mutableStateOf("")

    private val delivered = AtomicBoolean(false)
    private val decoding = AtomicBoolean(false)
    @Volatile private var lastDecodeAttemptMs = 0L
    private val qrReader = QRCodeReader()
    private val decodeHints = mapOf(
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.TRY_HARDER to true
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
            .ifBlank { "将方框对准电脑端「胖嘟连接助手」上的二维码，自动免拍照识别" }

        setContent {
            PocketTheme(dark = true) {
                ScannerOverlay(
                    subtitle = subtitle,
                    hasFlash = hasFlash,
                    torchOn = torchOn,
                    errorText = errorText,
                    onBindTexture = { tv ->
                        textureView = tv
                        tv.surfaceTextureListener = surfaceListener
                        if (tv.isAvailable) openCamera(tv.width, tv.height)
                    },
                    onToggleTorch = ::toggleTorch,
                    onPickGallery = {
                        if (delivered.compareAndSet(false, true)) {
                            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_PICK_GALLERY, true))
                            finish()
                        }
                    },
                    onBack = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startCameraThread()
        val tv = textureView
        if (tv != null && tv.isAvailable && cameraDevice == null) {
            openCamera(tv.width, tv.height)
        }
    }

    override fun onPause() {
        closeCamera()
        stopCameraThread()
        super.onPause()
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        val thread = HandlerThread("PangduQrCamera").apply { start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(600) }
        cameraThread = null
        cameraHandler = null
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera(width, height)
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(viewWidth: Int, viewHeight: Int) {
        if (cameraDevice != null || delivered.get()) return
        startCameraThread()
        val manager = getSystemService(CameraManager::class.java) ?: run {
            errorText = "设备未检测到可用相机，请改用「从相册导入」"
            return
        }
        try {
            val cameraId = selectBackCamera(manager) ?: run {
                errorText = "未找到后置摄像头，请改用「从相册导入」"
                return
            }
            val chars = manager.getCameraCharacteristics(cameraId)
            hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewChoices = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            val yuvChoices = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            previewSize = pickOptimalSize(previewChoices, 1280, 720)
            val scanSize = pickOptimalSize(yuvChoices, 960, 540)

            configureTransform(viewWidth, viewHeight)
            imageReader?.close()
            imageReader = ImageReader.newInstance(scanSize.width, scanSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener(::onFrameAvailable, cameraHandler)
            }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreview(camera)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    runOnUiThread { errorText = "相机启动失败（错误 $error），请改用相册导入" }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            errorText = "无法打开相机，请检查权限或从相册导入"
        }
    }

    private fun selectBackCamera(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun pickOptimalSize(choices: List<Size>, targetW: Int, targetH: Int): Size {
        if (choices.isEmpty()) return Size(targetW, targetH)
        val reasonable = choices.filter { it.width in 640..1920 && it.height in 480..1440 }
        val pool = reasonable.ifEmpty { choices }
        val targetArea = targetW.toLong() * targetH
        return pool.minByOrNull { abs(it.width.toLong() * it.height - targetArea) } ?: pool.first()
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        val tv = textureView ?: return
        if (viewWidth == 0 || viewHeight == 0) return
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val bufW = if (rotated) previewSize.height.toFloat() else previewSize.width.toFloat()
        val bufH = if (rotated) previewSize.width.toFloat() else previewSize.height.toFloat()
        val scale = maxOf(viewWidth / bufW, viewHeight / bufH)
        val scaledW = bufW * scale
        val scaledH = bufH * scale
        val dx = (viewWidth - scaledW) / 2f
        val dy = (viewHeight - scaledH) / 2f
        matrix.setScale(scaledW / viewWidth, scaledH / viewHeight, viewRect.centerX(), viewRect.centerY())
        matrix.postTranslate(0f, 0f)
        // Center-crop preview cleanly without distortion
        val sx = (previewSize.height.toFloat() / viewWidth)
        val sy = (previewSize.width.toFloat() / viewHeight)
        if (rotated && sx > 0f && sy > 0f) {
            val fill = maxOf(viewWidth.toFloat() / previewSize.height, viewHeight.toFloat() / previewSize.width)
            val m = Matrix()
            m.setScale(
                previewSize.height * fill / viewWidth,
                previewSize.width * fill / viewHeight,
                viewRect.centerX(),
                viewRect.centerY()
            )
            runOnUiThread { tv.setTransform(m) }
        } else {
            runOnUiThread { tv.setTransform(matrix) }
        }
        val unused = dx + dy
        if (unused.isNaN()) return
    }

    @Suppress("DEPRECATION")
    private fun startPreview(camera: CameraDevice) {
        val tv = textureView ?: return
        val texture = tv.surfaceTexture ?: return
        val reader = imageReader ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(texture)
        val readerSurface = reader.surface
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (torchOn && hasFlash) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            previewRequestBuilder = builder
            camera.createCaptureSession(
                listOf(previewSurface, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { errorText = "预览配置失败，请改用相册导入" }
                    }
                },
                cameraHandler
            )
        } catch (_: Exception) {
            runOnUiThread { errorText = "无法开启实时预览，请改用相册导入" }
        }
    }

    private fun toggleTorch() {
        if (!hasFlash) return
        val next = !torchOn
        torchOn = next
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        runCatching {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (next) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        }
    }

    private fun onFrameAvailable(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (delivered.get()) return
            val now = System.currentTimeMillis()
            if (now - lastDecodeAttemptMs < 90L || !decoding.compareAndSet(false, true)) return
            lastDecodeAttemptMs = now
            try {
                val plane = image.planes.firstOrNull() ?: return
                val w = image.width
                val h = image.height
                val rowStride = plane.rowStride
                val buf = plane.buffer
                val yData = ByteArray(w * h)
                if (rowStride == w) {
                    buf.get(yData)
                } else {
                    val rowBuf = ByteArray(rowStride)
                    for (row in 0 until h) {
                        val remaining = buf.remaining()
                        val toRead = minOf(rowStride, remaining)
                        if (toRead < w) break
                        buf.get(rowBuf, 0, toRead)
                        System.arraycopy(rowBuf, 0, yData, row * w, w)
                    }
                }
                val text = decodeQrFromLuminance(yData, w, h)
                if (!text.isNullOrBlank() && delivered.compareAndSet(false, true)) {
                    runOnUiThread {
                        textureView?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, text))
                        finish()
                    }
                }
            } finally {
                decoding.set(false)
            }
        } finally {
            runCatching { image.close() }
        }
    }

    private fun decodeQrFromLuminance(yData: ByteArray, w: Int, h: Int): String? {
        // First scan central 75% crop (faster & ignores cluttered desktop background), then full frame.
        val cropW = (w * 3) / 4
        val cropH = (h * 3) / 4
        val left = (w - cropW) / 2
        val top = (h - cropH) / 2
        val sources = listOf(
            PlanarYUVLuminanceSource(yData, w, h, left, top, cropW, cropH, false),
            PlanarYUVLuminanceSource(yData, w, h, 0, 0, w, h, false)
        )
        for (src in sources) {
            val hit = runCatching { qrReader.decode(BinaryBitmap(HybridBinarizer(src)), decodeHints).text }.getOrNull()
                ?: runCatching { qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(src)), decodeHints).text }.getOrNull()
            qrReader.reset()
            if (!hit.isNullOrBlank()) return hit
        }
        return null
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        previewRequestBuilder = null
    }
}

@Composable
private fun ScannerOverlay(
    subtitle: String,
    hasFlash: Boolean,
    torchOn: Boolean,
    errorText: String,
    onBindTexture: (TextureView) -> Unit,
    onToggleTorch: () -> Unit,
    onPickGallery: () -> Unit,
    onBack: () -> Unit
) {
    val infinite = rememberInfiniteTransition(label = "scan-line")
    val lineFraction by infinite.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scan-line-y"
    )

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also(onBindTexture)
            },
            modifier = Modifier.fillMaxSize()
        )

        // Darkened mask with transparent rounded viewfinder cutout & purple corner brackets
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        ) {
            val boxSize = minOf(size.width, size.height) * 0.66f
            val left = (size.width - boxSize) / 2f
            val top = (size.height - boxSize) * 0.42f
            val corner = 24.dp.toPx()

            drawRect(Color.Black.copy(alpha = 0.56f))
            drawRoundRect(
                color = Color.Transparent,
                topLeft = Offset(left, top),
                size = ComposeSize(boxSize, boxSize),
                cornerRadius = CornerRadius(corner, corner),
                blendMode = BlendMode.Clear
            )

            // Crisp border + corner brackets
            val accent = Color(0xFF9C7AFF)
            drawRoundRect(
                color = Color.White.copy(alpha = 0.28f),
                topLeft = Offset(left, top),
                size = ComposeSize(boxSize, boxSize),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = 1.5.dp.toPx())
            )
            val stroke = 4.dp.toPx()
            val len = 28.dp.toPx()
            // Top-left
            drawLine(accent, Offset(left, top + len), Offset(left, top + 6f), stroke, StrokeCap.Round)
            drawLine(accent, Offset(left + 6f, top), Offset(left + len, top), stroke, StrokeCap.Round)
            // Top-right
            drawLine(accent, Offset(left + boxSize - len, top), Offset(left + boxSize - 6f, top), stroke, StrokeCap.Round)
            drawLine(accent, Offset(left + boxSize, top + 6f), Offset(left + boxSize, top + len), stroke, StrokeCap.Round)
            // Bottom-left
            drawLine(accent, Offset(left, top + boxSize - len), Offset(left, top + boxSize - 6f), stroke, StrokeCap.Round)
            drawLine(accent, Offset(left + 6f, top + boxSize), Offset(left + len, top + boxSize), stroke, StrokeCap.Round)
            // Bottom-right
            drawLine(accent, Offset(left + boxSize - len, top + boxSize), Offset(left + boxSize - 6f, top + boxSize), stroke, StrokeCap.Round)
            drawLine(accent, Offset(left + boxSize, top + boxSize - len), Offset(left + boxSize, top + boxSize - 6f), stroke, StrokeCap.Round)

            // Animated scan laser line
            val lineY = top + boxSize * lineFraction
            drawLine(
                color = Color(0xFFB69DFF).copy(alpha = 0.85f),
                start = Offset(left + 16.dp.toPx(), lineY),
                end = Offset(left + boxSize - 16.dp.toPx(), lineY),
                strokeWidth = 2.5.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        // Top controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.4f), CircleShape)
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = Color.White)
            }
            Text(
                "扫一扫连接电脑",
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (hasFlash) {
                IconButton(
                    onClick = onToggleTorch,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.4f), CircleShape)
                ) {
                    Icon(
                        if (torchOn) Icons.Outlined.FlashOn else Icons.Outlined.FlashOff,
                        if (torchOn) "关闭手电筒" else "打开手电筒",
                        tint = if (torchOn) Color(0xFFFFE082) else Color.White
                    )
                }
            }
        }

        // Bottom helper + gallery import button
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (errorText.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        errorText,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
            Text(
                subtitle,
                color = Color.White.copy(alpha = 0.9f),
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            FilledTonalButton(
                onClick = onPickGallery,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = Color.White.copy(alpha = 0.16f),
                    contentColor = Color.White
                )
            ) {
                Icon(Icons.Outlined.PhotoLibrary, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("从相册导入二维码")
            }
        }
    }
}
