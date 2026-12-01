package com.brenpoly.cardboardxr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera-only 3DoF fallback for phones without ARCore support.
 * The camera preview remains live, screen sharing is shown as a movable overlay, and the same
 * bundled ONNX models analyse CameraX frames. This is deliberately not presented as 6DoF tracking:
 * there is no plane detection or world-locked anchor when ARCore is unavailable.
 */
class CameraFallbackController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onHandResult: (HandTrackingEngine.Result?, Int, Int) -> Unit,
    private val onStatus: (String) -> Unit
) : AutoCloseable {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var closed = false
    @Volatile var handTrackingEnabled: Boolean = true
    private var provider: ProcessCameraProvider? = null
    private var engine: HandTrackingEngine? = null
    private var lastAnalysisNs = 0L

    fun start() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (closed) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image -> analyse(image) }
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                onStatus("وضع الكاميرا البديل نشط · تتبع 3DoF بدون ARCore")
            } catch (e: Exception) {
                onStatus("تعذر تشغيل الكاميرا البديلة: ${e.localizedMessage ?: "خطأ بالكاميرا"}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun analyse(image: ImageProxy) {
        if (closed || !handTrackingEnabled || !busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        val now = System.nanoTime()
        // Run inference at up to 12 FPS. The palm detector itself is throttled separately by the engine.
        if (now - lastAnalysisNs < 83_000_000L) {
            busy.set(false)
            image.close()
            return
        }
        lastAnalysisNs = now
        var bitmap: Bitmap? = null
        try {
            bitmap = imageToBitmap(image)
            if (engine == null) engine = HandTrackingEngine(context)
            val result = engine?.process(bitmap)
            onHandResult(result, bitmap.width, bitmap.height)
        } catch (e: Exception) {
            onStatus("مشكلة في تتبع اليد: ${e.localizedMessage ?: "تعذر تشغيل النموذج"}")
        } finally {
            bitmap?.let { if (!it.isRecycled) it.recycle() }
            image.close()
            busy.set(false)
        }
    }

    private fun imageToBitmap(image: ImageProxy): Bitmap {
        require(image.planes.size >= 3) { "Unsupported camera image format" }
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPixel = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPixel = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPixel = vPlane.pixelStride
        val pixels = IntArray(width * height)
        for (row in 0 until height) {
            val yOffset = row * yRow
            val uOffset = (row shr 1) * uRow
            val vOffset = (row shr 1) * vRow
            for (col in 0 until width) {
                val y = yBuffer.get(yOffset + col * yPixel).toInt() and 0xff
                val u = (uBuffer.get(uOffset + (col shr 1) * uPixel).toInt() and 0xff) - 128
                val v = (vBuffer.get(vOffset + (col shr 1) * vPixel).toInt() and 0xff) - 128
                val yy = (y - 16).coerceAtLeast(0) * 1192
                val r = ((yy + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((yy - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((yy + 2066 * u) shr 10).coerceIn(0, 255)
                pixels[row * width + col] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val raw = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return raw
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
            if (it !== raw) raw.recycle()
        }
    }

    override fun close() {
        closed = true
        try { provider?.unbindAll() } catch (_: Exception) { }
        provider = null
        val oldEngine = engine
        engine = null
        analysisExecutor.shutdown()
        Thread({
            try {
                if (!analysisExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    analysisExecutor.shutdownNow()
                    analysisExecutor.awaitTermination(500, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                analysisExecutor.shutdownNow()
                Thread.currentThread().interrupt()
            } finally {
                try { oldEngine?.close() } catch (_: Exception) { }
            }
        }, "CardboardXR-CameraClose").start()
    }
}
