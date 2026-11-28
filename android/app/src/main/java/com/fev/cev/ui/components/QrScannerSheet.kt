package com.fev.cev.ui.components

import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fev.cev.data.SavedHost
import com.fev.cev.data.parseCevUri
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrScannerSheet(
    haptics: Boolean = true,
    onScanned: (SavedHost) -> Unit,
    onPasteUri: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val animatorsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }

    BackHandler(onBack = onClose)

    fun hasCameraPerm(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    var cameraGranted by remember { mutableStateOf(hasCameraPerm()) }
    var askedOnce by remember { mutableStateOf(false) }
    var permanentlyDenied by remember { mutableStateOf(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var hasFlash by remember { mutableStateOf(false) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var boundAnalysis by remember { mutableStateOf<ImageAnalysis?>(null) }
    var scanStatus by remember { mutableStateOf("Point camera at QR from `cevd setup` or `cevd pair`") }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        askedOnce = true
        cameraGranted = granted || hasCameraPerm()
        if (!cameraGranted) {
            val act = context as? ComponentActivity
            permanentlyDenied = act != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(act, Manifest.permission.CAMERA)
        }
    }

    DisposableEffect(context) {
        val act = context as? ComponentActivity
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                cameraGranted = hasCameraPerm()
                if (cameraGranted) permanentlyDenied = false
            }
        }
        act?.lifecycle?.addObserver(obs)
        onDispose { act?.lifecycle?.removeObserver(obs) }
    }

    LaunchedEffect(Unit) {
        if (!cameraGranted && !askedOnce) {
            askedOnce = true
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CeVColors.BgApp)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        if (cameraGranted) {
            val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
            val handled = remember { AtomicBoolean(false) }
            val isDisposed = remember { AtomicBoolean(false) }
            val currentOnScanned by rememberUpdatedState(onScanned)

            DisposableEffect(Unit) {
                onDispose {
                    isDisposed.set(true)
                    runCatching { boundCamera?.cameraControl?.enableTorch(false) }
                    runCatching { boundAnalysis?.clearAnalyzer() }
                    runCatching { boundProvider?.unbindAll() }
                    boundCamera = null
                    boundAnalysis = null
                    boundProvider = null
                    analyzerExecutor.shutdown()
                }
            }

            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                    val future = ProcessCameraProvider.getInstance(ctx)
                    future.addListener(
                        {
                            if (isDisposed.get()) return@addListener
                            runCatching {
                                val provider = future.get()
                                if (isDisposed.get()) return@addListener
                                val preview = Preview.Builder().build().also {
                                    it.surfaceProvider = previewView.surfaceProvider
                                }
                                val resSelector = ResolutionSelector.Builder()
                                    .setResolutionStrategy(
                                        ResolutionStrategy(
                                            Size(1280, 720),
                                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                        ),
                                    )
                                    .build()
                                val analysis = ImageAnalysis.Builder()
                                    .setResolutionSelector(resSelector)
                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    .build()
                                analysis.setAnalyzer(
                                    analyzerExecutor,
                                    QrCodeAnalyzer { raw ->
                                        if (handled.get() || isDisposed.get()) return@QrCodeAnalyzer
                                        val parsed = parseCevUri(raw, ctx)
                                        if (parsed != null) {
                                            if (handled.compareAndSet(false, true)) {
                                                previewView.post {
                                                    runCatching { boundCamera?.cameraControl?.enableTorch(false) }
                                                    runCatching { analysis.clearAnalyzer() }
                                                    runCatching { provider.unbindAll() }
                                                    if (haptics) {
                                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                    }
                                                    currentOnScanned(parsed)
                                                }
                                            }
                                        } else {
                                            previewView.post {
                                                scanStatus = "Not a CeV pairing QR — scan the QR from `cevd setup`"
                                            }
                                        }
                                    },
                                )
                                provider.unbindAll()
                                val cam = provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis,
                                )
                                if (isDisposed.get()) {
                                    runCatching { analysis.clearAnalyzer() }
                                    runCatching { provider.unbindAll() }
                                    return@addListener
                                }
                                boundProvider = provider
                                boundAnalysis = analysis
                                boundCamera = cam
                                hasFlash = cam.cameraInfo.hasFlashUnit()
                            }.onFailure { err ->
                                cameraError = err.message ?: "Camera unavailable"
                            }
                        },
                        ContextCompat.getMainExecutor(ctx),
                    )
                    previewView
                },
                modifier = Modifier.fillMaxSize(),
            )

            // Dark vignette + amber corner reticle + subtle scan beam
            val amber = CeVColors.Amber
            val scanFrac = if (animatorsEnabled) {
                val inf = rememberInfiniteTransition(label = "qrScan")
                inf.animateFloat(
                    initialValue = 0.08f,
                    targetValue = 0.92f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(1900, easing = LinearEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "scanBeam",
                ).value
            } else {
                0.5f
            }
            Canvas(modifier = Modifier.fillMaxSize()) {
                val boxSize = minOf(size.width, size.height) * 0.66f
                val left = (size.width - boxSize) * 0.5f
                val top = (size.height - boxSize) * 0.46f
                val right = left + boxSize
                val bottom = top + boxSize
                val scrim = Color.Black.copy(alpha = 0.52f)

                drawRect(scrim, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, top))
                drawRect(scrim, Offset(0f, bottom), androidx.compose.ui.geometry.Size(size.width, size.height - bottom))
                drawRect(scrim, Offset(0f, top), androidx.compose.ui.geometry.Size(left, boxSize))
                drawRect(scrim, Offset(right, top), androidx.compose.ui.geometry.Size(size.width - right, boxSize))

                val beamY = top + boxSize * scanFrac
                drawLine(
                    color = amber.copy(alpha = 0.45f),
                    start = Offset(left + 14.dp.toPx(), beamY),
                    end = Offset(right - 14.dp.toPx(), beamY),
                    strokeWidth = 1.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                val corner = 28.dp.toPx()
                val stroke = 3.dp.toPx()
                // Top-left
                drawLine(amber, Offset(left, top), Offset(left + corner, top), stroke, StrokeCap.Round)
                drawLine(amber, Offset(left, top), Offset(left, top + corner), stroke, StrokeCap.Round)
                // Top-right
                drawLine(amber, Offset(right - corner, top), Offset(right, top), stroke, StrokeCap.Round)
                drawLine(amber, Offset(right, top), Offset(right, top + corner), stroke, StrokeCap.Round)
                // Bottom-left
                drawLine(amber, Offset(left, bottom - corner), Offset(left, bottom), stroke, StrokeCap.Round)
                drawLine(amber, Offset(left, bottom), Offset(left + corner, bottom), stroke, StrokeCap.Round)
                // Bottom-right
                drawLine(amber, Offset(right - corner, bottom), Offset(right, bottom), stroke, StrokeCap.Round)
                drawLine(amber, Offset(right, bottom - corner), Offset(right, bottom), stroke, StrokeCap.Round)
            }

            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "SCAN PAIRING QR",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(CeVColors.BgApp.copy(alpha = 0.82f))
                        .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasFlash) {
                        IconButton(
                            onClick = {
                                val next = !torchEnabled
                                torchEnabled = next
                                boundCamera?.cameraControl?.enableTorch(next)
                            },
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(CeVColors.BgApp.copy(alpha = 0.82f))
                                .border(
                                    1.dp,
                                    if (torchEnabled) CeVColors.Amber else CeVColors.Border,
                                    RoundedCornerShape(10.dp),
                                ),
                        ) {
                            Icon(
                                imageVector = if (torchEnabled) CeVIcons.FlashOn else CeVIcons.FlashOff,
                                contentDescription = "Toggle Flash",
                                tint = if (torchEnabled) CeVColors.Amber else CeVColors.TextPrimary,
                            )
                        }
                    }
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(CeVColors.BgApp.copy(alpha = 0.82f))
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(10.dp)),
                    ) {
                        Icon(
                            imageVector = CeVIcons.Close,
                            contentDescription = "Close Scanner",
                            tint = CeVColors.TextPrimary,
                        )
                    }
                }
            }

            // Bottom hint + fallback
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = cameraError ?: scanStatus,
                    color = if (cameraError != null) CeVColors.Offline else CeVColors.TextPrimary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CeVColors.BgApp.copy(alpha = 0.86f))
                        .border(1.dp, CeVColors.Border, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
                if (onPasteUri != null) {
                    OutlinedButton(
                        onClick = onPasteUri,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = "PASTE CEV:// URI INSTEAD",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        } else {
            // Camera permission rationale / fallback card
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "CAMERA QR SCANNER",
                        color = CeVColors.Amber,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    IconButton(onClick = onClose) {
                        Icon(CeVIcons.Close, contentDescription = "Close", tint = CeVColors.TextSecondary)
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(CeVColors.SurfaceCard)
                        .border(1.dp, CeVColors.Border, RoundedCornerShape(16.dp))
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = CeVIcons.QrCodeScanner,
                        contentDescription = null,
                        tint = CeVColors.Amber,
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = "Camera access needed for QR pairing",
                        color = CeVColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "CeV decodes the `cev://` QR code locally on-device using CameraX + ZXing. No images leave your phone and no Google Play Services are required.",
                        color = CeVColors.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (permanentlyDenied) {
                                val intent = Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null),
                                )
                                runCatching { context.startActivity(intent) }
                            } else {
                                permLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CeVColors.Amber,
                            contentColor = CeVColors.BgApp,
                        ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = if (permanentlyDenied) "OPEN APP SETTINGS" else "ALLOW CAMERA",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                    if (onPasteUri != null) {
                        OutlinedButton(
                            onClick = onPasteUri,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = "USE PIN / PASTE URI INSTEAD",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

private class QrCodeAnalyzer(
    private val onDecoded: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    private val reader = QRCodeReader()
    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )
    private var yBuffer = ByteArray(0)

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return

            val needed = width * height
            if (yBuffer.size != needed) {
                yBuffer = ByteArray(needed)
            }

            val buf = plane.buffer
            buf.rewind()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            if (pixelStride == 1 && rowStride == width) {
                buf.get(yBuffer, 0, minOf(needed, buf.remaining()))
            } else if (pixelStride == 1) {
                for (row in 0 until height) {
                    val rowStart = row * rowStride
                    if (rowStart >= buf.limit()) break
                    buf.position(rowStart)
                    val toRead = minOf(width, buf.remaining())
                    buf.get(yBuffer, row * width, toRead)
                }
            } else {
                for (row in 0 until height) {
                    val rowStart = row * rowStride
                    for (col in 0 until width) {
                        val idx = rowStart + col * pixelStride
                        if (idx < buf.limit()) {
                            yBuffer[row * width + col] = buf.get(idx)
                        }
                    }
                }
            }

            val source = PlanarYUVLuminanceSource(
                yBuffer,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )

            val text = tryDecode(source) ?: tryDecode(source.invert())
            if (!text.isNullOrBlank()) {
                onDecoded(text)
            }
        } finally {
            image.close()
        }
    }

    private fun tryDecode(source: com.google.zxing.LuminanceSource): String? {
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return try {
            reader.decode(bitmap, hints).text
        } catch (_: Exception) {
            null
        } finally {
            reader.reset()
        }
    }
}
