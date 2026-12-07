package us.fusscam.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Extracts a tightly packed width*height Y-luma byte array from an Android YUV_420_888
 * plane, respecting non-trivial rowStride padding and pixelStride.
 */
internal fun extractYPlaneTight(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
): ByteArray {
    val dup = buffer.duplicate()
    dup.rewind()
    val packed = ByteArray(width * height)
    if (width <= 0 || height <= 0) return packed
    if (pixelStride == 1 && rowStride == width && dup.remaining() >= packed.size) {
        dup.get(packed, 0, packed.size)
        return packed
    }
    val safeRowStride = rowStride.coerceAtLeast(width)
    val safePixelStride = pixelStride.coerceAtLeast(1)
    val rowBuf = ByteArray(safeRowStride)
    for (row in 0 until height) {
        val remaining = dup.remaining()
        if (remaining <= 0) break
        val toRead = if (row == height - 1) {
            minOf(remaining, (width - 1) * safePixelStride + 1)
        } else {
            minOf(remaining, safeRowStride)
        }
        dup.get(rowBuf, 0, toRead)
        val dstOffset = row * width
        if (safePixelStride == 1) {
            System.arraycopy(rowBuf, 0, packed, dstOffset, minOf(width, toRead))
        } else {
            for (col in 0 until width) {
                val srcIdx = col * safePixelStride
                if (srcIdx < toRead) {
                    packed[dstOffset + col] = rowBuf[srcIdx]
                }
            }
        }
    }
    return packed
}

/**
 * 100% Google-Play-Services-free QR Scanner (CameraX + ZXing) — works natively on
 * Amazon Fire HD tablets as well as all standard Android phones.
 */
@Composable
fun QrScannerDialog(
    onDismiss: () -> Unit,
    onResult: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
    }
    LaunchedEffect(Unit) {
        if (!hasPermission) permLauncher.launch(Manifest.permission.CAMERA)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Scan Fuss-Cam QR Code", style = MaterialTheme.typography.titleMedium)
                if (!hasPermission) {
                    Text(
                        "Camera permission is required to scan pairing or share QR codes.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Grant Camera Permission")
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.Black)
                    ) {
                        val scanned = remember { AtomicBoolean(false) }
                        val disposed = remember { AtomicBoolean(false) }
                        val cameraProviderRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
                        val executor = remember { Executors.newSingleThreadExecutor() }
                        val reader = remember {
                            MultiFormatReader().apply {
                                setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
                            }
                        }

                        DisposableEffect(Unit) {
                            onDispose {
                                disposed.set(true)
                                runCatching { cameraProviderRef.getAndSet(null)?.unbindAll() }
                                runCatching { executor.shutdown() }
                            }
                        }

                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val previewView = PreviewView(ctx)
                                val future = ProcessCameraProvider.getInstance(ctx)
                                future.addListener({
                                    if (disposed.get()) return@addListener
                                    runCatching {
                                        val provider = future.get()
                                        if (disposed.get()) {
                                            provider.unbindAll()
                                            return@addListener
                                        }
                                        cameraProviderRef.set(provider)
                                        val preview = Preview.Builder().build().also {
                                            it.surfaceProvider = previewView.surfaceProvider
                                        }
                                        val analysis = ImageAnalysis.Builder()
                                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                            .build()
                                        analysis.setAnalyzer(executor) { proxy ->
                                            try {
                                                if (disposed.get() || scanned.get()) return@setAnalyzer
                                                val plane = proxy.planes[0]
                                                val packed = extractYPlaneTight(
                                                    buffer = plane.buffer,
                                                    width = proxy.width,
                                                    height = proxy.height,
                                                    rowStride = plane.rowStride,
                                                    pixelStride = plane.pixelStride,
                                                )
                                                val source = PlanarYUVLuminanceSource(
                                                    packed,
                                                    proxy.width,
                                                    proxy.height,
                                                    0,
                                                    0,
                                                    proxy.width,
                                                    proxy.height,
                                                    false,
                                                )
                                                val bmp = BinaryBitmap(HybridBinarizer(source))
                                                val decoded = reader.decodeWithState(bmp).text
                                                if (!decoded.isNullOrBlank() && !disposed.get() && scanned.compareAndSet(false, true)) {
                                                    previewView.post {
                                                        if (!disposed.get()) onResult(decoded)
                                                    }
                                                }
                                            } catch (_: Throwable) {
                                                // Frame had no QR code
                                            } finally {
                                                reader.reset()
                                                proxy.close()
                                            }
                                        }
                                        provider.unbindAll()
                                        if (!disposed.get()) {
                                            provider.bindToLifecycle(
                                                lifecycleOwner,
                                                CameraSelector.DEFAULT_BACK_CAMERA,
                                                preview,
                                                analysis,
                                            )
                                        }
                                        if (disposed.get()) {
                                            provider.unbindAll()
                                        }
                                    }
                                }, ContextCompat.getMainExecutor(ctx))
                                previewView
                            },
                        )
                    }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    }
}
