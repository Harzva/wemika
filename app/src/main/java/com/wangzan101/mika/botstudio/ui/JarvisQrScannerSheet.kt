package com.wangzan101.mika.botstudio.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-MLKit / zero-CameraX QR scanner using Android platform Camera2 (`TextureView` + `ImageReader`)
 * + bundled `com.google.zxing:core` (`QrBitmapDecoder`) + `PickVisualMedia(ImageOnly)` gallery fallback.
 */
@Composable
internal fun JarvisQrScannerSection(
    onQrDecoded: (String) -> Unit,
    onError: (String) -> Unit,
    resetKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    val latestDecoded by rememberUpdatedState(onQrDecoded)
    val latestError by rememberUpdatedState(onError)

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraFailed by remember { mutableStateOf(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    val src = ImageDecoder.createSource(context.contentResolver, uri)
                    val bitmap = ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
                        decoder.isMutableRequired = false
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    try {
                        QrBitmapDecoder.decodeBitmap(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }.getOrNull()
            }
            if (decoded != null) {
                latestDecoded(decoded)
            } else {
                latestError("No QR code detected in selected image.")
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .clip(MikaShapes.Card)
                .background(c.fill)
                .border(1.dp, c.edge, MikaShapes.Card),
            contentAlignment = Alignment.Center,
        ) {
            when {
                !hasCameraPermission -> {
                    Column(
                        Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            JarvisUiCopy.PAIRING_SCAN_HINT,
                            style = MikaType.Caption,
                            color = c.ink2,
                            textAlign = TextAlign.Center,
                        )
                        MikaButton(
                            text = JarvisUiCopy.PAIRING_CAMERA_PERMISSION,
                            onClick = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                            kind = ButtonKind.Primary,
                            size = ButtonSize.Small,
                        )
                    }
                }
                cameraFailed -> {
                    Text(
                        JarvisUiCopy.PAIRING_CAMERA_UNAVAILABLE,
                        Modifier.padding(16.dp),
                        style = MikaType.Caption,
                        color = c.ink2,
                        textAlign = TextAlign.Center,
                    )
                }
                else -> {
                    Camera2QrPreview(
                        onDecoded = latestDecoded,
                        onFailure = { cameraFailed = true },
                        resetKey = resetKey,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        MikaButton(
            text = JarvisUiCopy.PAIRING_CHOOSE_IMAGE,
            onClick = {
                imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            modifier = Modifier.fillMaxWidth(),
            kind = ButtonKind.Tonal,
            size = ButtonSize.Medium,
        )
    }
}

@Composable
private fun Camera2QrPreview(
    onDecoded: (String) -> Unit,
    onFailure: () -> Unit,
    resetKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val latestDecoded by rememberUpdatedState(onDecoded)
    val latestFailure by rememberUpdatedState(onFailure)
    val controller = remember { Camera2QrController(context.applicationContext) }

    LaunchedEffect(resetKey) {
        controller.resetDecode()
    }

    DisposableEffect(controller) {
        onDispose { controller.release() }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                        controller.start(
                            surfaceTexture = surface,
                            onDecoded = latestDecoded,
                            onFailure = latestFailure,
                        )
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        controller.release()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        },
        modifier = modifier,
    )
}

private class Camera2QrController(
    private val context: Context,
) {
    private val released = AtomicBoolean(false)
    private val decodedHit = AtomicBoolean(false)
    private val lastAnalyzeMs = AtomicLong(0L)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    @SuppressLint("MissingPermission")
    fun start(
        surfaceTexture: SurfaceTexture,
        onDecoded: (String) -> Unit,
        onFailure: () -> Unit,
    ) {
        if (released.get()) return
        val bgThread = HandlerThread("jarvis-qr-camera").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        thread = bgThread
        handler = bgHandler

        val manager = context.getSystemService(CameraManager::class.java) ?: run {
            onFailure()
            return
        }

        val cameraId = selectBackCamera(manager) ?: run {
            onFailure()
            return
        }

        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val targetSize = choosePreviewSize(chars)

        surfaceTexture.setDefaultBufferSize(targetSize.width, targetSize.height)
        val pSurface = Surface(surfaceTexture)
        previewSurface = pSurface

        val reader = ImageReader.newInstance(
            targetSize.width,
            targetSize.height,
            ImageFormat.YUV_420_888,
            2,
        )
        imageReader = reader

        val mainHandler = Handler(context.mainLooper)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (released.get() || decodedHit.get()) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                val prev = lastAnalyzeMs.get()
                if (now - prev < 220L || !lastAnalyzeMs.compareAndSet(prev, now)) return@setOnImageAvailableListener
                val yPlane = QrBitmapDecoder.extractYPlane(img) ?: return@setOnImageAvailableListener
                val text = QrBitmapDecoder.decodeYuv420(yPlane, img.width, img.height, sensorOrientation)
                    ?: QrBitmapDecoder.decodeYuv420(yPlane, img.width, img.height, 0)
                if (!text.isNullOrBlank() && decodedHit.compareAndSet(false, true)) {
                    mainHandler.post { onDecoded(text) }
                }
            } finally {
                img.close()
            }
        }, bgHandler)

        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (released.get()) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createSession(camera, pSurface, reader.surface, bgHandler, mainHandler, onFailure)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        cameraDevice = null
                        mainHandler.post(onFailure)
                    }
                },
                bgHandler,
            )
        }.onFailure {
            mainHandler.post(onFailure)
        }
    }

    private fun createSession(
        camera: CameraDevice,
        pSurface: Surface,
        readerSurface: Surface,
        bgHandler: Handler,
        mainHandler: Handler,
        onFailure: () -> Unit,
    ) {
        val executor = Executor { command -> bgHandler.post(command) }
        val outputs = listOf(OutputConfiguration(pSurface), OutputConfiguration(readerSurface))
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(captureSession: CameraCaptureSession) {
                if (released.get()) {
                    captureSession.close()
                    return
                }
                session = captureSession
                runCatching {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(pSurface)
                        addTarget(readerSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build()
                    captureSession.setRepeatingRequest(req, null, bgHandler)
                }.onFailure {
                    mainHandler.post(onFailure)
                }
            }

            override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                mainHandler.post(onFailure)
            }
        }
        runCatching {
            camera.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    executor,
                    callback,
                ),
            )
        }.onFailure {
            mainHandler.post(onFailure)
        }
    }

    private fun selectBackCamera(manager: CameraManager): String? {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        return ids.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    }

    private fun choosePreviewSize(chars: CameraCharacteristics?): Size {
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1280, 720)
        val choices = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        return choices.firstOrNull { it.width in 640..1280 && it.height in 480..960 }
            ?: choices.minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) }
            ?: Size(1280, 720)
    }

    fun resetDecode() {
        decodedHit.set(false)
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { session?.close() }
        session = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }
}
