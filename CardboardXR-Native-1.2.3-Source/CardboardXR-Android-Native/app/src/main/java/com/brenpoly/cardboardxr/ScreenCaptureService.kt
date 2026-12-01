package com.brenpoly.cardboardxr

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

/** Captures the user's display only after Android's MediaProjection consent dialog. */
class ScreenCaptureService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        @Volatile var onFrame: ((Bitmap?) -> Unit)? = null
    }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val stopped = AtomicBoolean(false)
    private var lastDeliveredFrameNs = 0L

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel("screen_capture", "AR screen capture", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A single MediaProjection token is valid for one capture session. Ignore duplicate starts.
        if (projection != null || virtualDisplay != null) return START_NOT_STICKY
        val notification = Notification.Builder(this, "screen_capture")
            .setContentTitle("CardboardXR")
            .setContentText("مشاركة الشاشة داخل مشهد AR نشطة")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(7, notification)
            }
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (resultCode != Activity.RESULT_OK || data == null) {
                stopCapture(false)
                return START_NOT_STICKY
            }
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            startCapture()
            return START_NOT_STICKY
        } catch (e: Exception) {
            stopCapture(true)
            return START_NOT_STICKY
        }
    }

    private fun startCapture() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        // Keep the display aspect ratio and cap bandwidth/CPU use on high-resolution phones.
        val scale = minOf(1f, 1280f / maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1))
        val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(2).let { if (it % 2 == 0) it else it - 1 }
        val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(2).let { if (it % 2 == 0) it else it - 1 }
        val density = metrics.densityDpi

        captureThread = HandlerThread("CardboardXR-Capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader?.setOnImageAvailableListener({ source ->
            val image = try { source.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            if (now - lastDeliveredFrameNs < 66_000_000L) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastDeliveredFrameNs = now
            var frame: Bitmap? = null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
                val paddedWidth = image.width + rowPadding / pixelStride
                val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
                buffer.rewind()
                padded.copyPixelsFromBuffer(buffer)
                frame = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                padded.recycle()
                val consumer = onFrame
                if (consumer != null) consumer.invoke(frame) else frame.recycle()
            } catch (_: Exception) {
                frame?.let { if (!it.isRecycled) it.recycle() }
            } finally {
                image.close()
            }
        }, captureHandler)

        // Android 14+ requires callback registration before createVirtualDisplay().
        val callback = object : MediaProjection.Callback() {
            override fun onStop() { stopCapture(false) }
        }
        projectionCallback = callback
        projection?.registerCallback(callback, captureHandler)
        virtualDisplay = projection?.createVirtualDisplay(
            "CardboardXR-screen",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface,
            null,
            captureHandler
        )
        if (virtualDisplay == null) throw IllegalStateException("Unable to create screen capture display")
    }

    private fun stopCapture(stopProjection: Boolean) {
        if (!stopped.compareAndSet(false, true)) return
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { reader?.setOnImageAvailableListener(null, null); reader?.close() } catch (_: Exception) { }
        reader = null
        try {
            val p = projection
            val cb = projectionCallback
            if (p != null && cb != null) p.unregisterCallback(cb)
            if (stopProjection) p?.stop()
        } catch (_: Exception) { }
        projection = null
        projectionCallback = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        onFrame?.invoke(null)
        onFrame = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCapture(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
