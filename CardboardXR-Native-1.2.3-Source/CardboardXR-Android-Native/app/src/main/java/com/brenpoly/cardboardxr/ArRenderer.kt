package com.brenpoly.cardboardxr

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.view.Surface
import android.media.Image
import android.graphics.Bitmap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** ARCore camera background plus a world-anchored, live screen texture. */
class ArRenderer(private val context: Context) : GLSurfaceView.Renderer {
    private val frameLock = Any()
    private val handExecutor = Executors.newSingleThreadExecutor()
    private val handBusy = AtomicBoolean(false)
    private data class HandFrame(val result: HandTrackingEngine.Result?)
    private val latestHand = AtomicReference<HandFrame?>(null)
    @Volatile private var handTrackingEnabled = true
    @Volatile var onHandStatus: ((String) -> Unit)? = null
    private var handEngine: HandTrackingEngine? = null
    private var handFrameCounter = 0
    private var lastIndexX = Float.NaN
    private var lastIndexY = Float.NaN
    private val pinchGate = PinchGate()
    private var pendingBitmap: android.graphics.Bitmap? = null
    @Volatile private var clearScreen = false
    @Volatile private var hasScreenFrame = false
    @Volatile private var panelOffsetX = 0f
    @Volatile private var panelOffsetY = 0f
    @Volatile private var panelScale = 1f

    private var session: Session? = null
    private var sessionResumed = false
    private var cameraTexture = 0
    private var panelTexture = 0
    private var cameraProgram = 0
    private var panelProgram = 0
    private var panelPose: Pose? = null
    private var screenWidth = 1
    private var screenHeight = 1
    private var displayRotation = Surface.ROTATION_0
    private val cameraSensorOrientation: Int by lazy {
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val backId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            backId?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 90
        } catch (_: Exception) { 90 }
    }
    private lateinit var cameraVertices: FloatBuffer
    private lateinit var cameraUvs: FloatBuffer
    private lateinit var transformedCameraUvs: FloatBuffer
    private lateinit var panelVertices: FloatBuffer
    private lateinit var panelUvs: FloatBuffer
    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val model = FloatArray(16)
    private val vp = FloatArray(16)
    private val mvp = FloatArray(16)
    private val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val cameraUv = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    private val panel = floatArrayOf(-0.58f, -0.34f, 0f, 0.58f, -0.34f, 0f, -0.58f, 0.34f, 0f, 0.58f, 0.34f, 0f)
    private val panelUv = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    fun setScreenFrame(bitmap: android.graphics.Bitmap?) {
        synchronized(frameLock) {
            if (bitmap == null) {
                pendingBitmap?.let { if (!it.isRecycled) it.recycle() }
                pendingBitmap = null
                clearScreen = true
                hasScreenFrame = false
            } else {
                pendingBitmap?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
                pendingBitmap = bitmap
                clearScreen = false
                hasScreenFrame = true
            }
        }
    }

    fun movePanel(dx: Float, dy: Float) {
        panelOffsetX = (panelOffsetX + dx).coerceIn(-1.5f, 1.5f)
        panelOffsetY = (panelOffsetY + dy).coerceIn(-1.2f, 1.2f)
    }

    fun resizePanel(factor: Float) { panelScale = (panelScale * factor).coerceIn(0.45f, 2.5f) }

    fun resumeSession(): Boolean {
        return try {
            if (session == null) {
                val activity = context as android.app.Activity
                if (ArCoreApk.getInstance().requestInstall(activity, true) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) return false
                val created = Session(context)
                val config = Config(created).apply {
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                    focusMode = Config.FocusMode.AUTO
                }
                created.configure(config)
                session = created
            }
            if (!sessionResumed) {
                session?.resume()
                sessionResumed = true
            }
            true
        } catch (_: Exception) { false }
    }

    fun pauseSession() {
        try { if (sessionResumed) { session?.pause(); sessionResumed = false } } catch (_: Exception) { }
    }

    fun closeSession() {
        pauseSession()
        try { session?.close() } catch (_: Exception) { }
        session = null
        handExecutor.shutdownNow()
        try { handEngine?.close() } catch (_: Exception) { }
        handEngine = null
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        cameraTexture = createExternalTexture()
        panelTexture = createTexture()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panelTexture)
        val initialPixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        initialPixel.put(byteArrayOf(0, 0, 0, 0)); initialPixel.position(0)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, initialPixel)
        cameraProgram = program(CAMERA_VERTEX, CAMERA_FRAGMENT)
        panelProgram = program(PANEL_VERTEX, PANEL_FRAGMENT)
        cameraVertices = floatBuffer(quad)
        cameraUvs = floatBuffer(cameraUv)
        transformedCameraUvs = floatBuffer(FloatArray(8))
        panelVertices = floatBuffer(panelGeometry(16f / 9f))
        panelUvs = floatBuffer(panelUv)
        try { session?.setCameraTextureName(cameraTexture) } catch (_: Exception) { }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, screenWidth, screenHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            s.setCameraTextureName(cameraTexture)
            s.setDisplayGeometry(displayRotation, screenWidth, screenHeight)
            val frame: Frame = s.update()
            if (handTrackingEnabled) {
                handFrameCounter++
                if (handFrameCounter % 4 == 0) submitHandFrame(frame)
                applyHandGesture()
            }
            frame.camera.getViewMatrix(view, 0)
            frame.camera.getProjectionMatrix(projection, 0, 0.1f, 100f)
            cameraUvs.position(0)
            transformedCameraUvs.position(0)
            frame.transformDisplayUvCoords(cameraUvs, transformedCameraUvs)
            drawCamera()
            if (frame.camera.trackingState == TrackingState.TRACKING) {
                if (panelPose == null) panelPose = frame.camera.pose.compose(Pose.makeTranslation(0f, 0f, -1.35f))
                uploadPendingFrame()
                if (hasScreenFrame) drawPanel()
            } else {
                panelPose = null
            }
        } catch (_: Exception) { }
    }

    fun setDisplayRotation(rotation: Int) { displayRotation = rotation }
    fun setHandTrackingEnabled(enabled: Boolean) {
        handTrackingEnabled = enabled
        if (!enabled) {
            latestHand.set(null)
            pinchGate.reset()
            lastIndexX = Float.NaN
            lastIndexY = Float.NaN
            onHandStatus?.invoke("تتبع اليد متوقف")
        } else onHandStatus?.invoke("تتبع اليد يعمل · ارفع يدك أمام الكاميرا")
    }

    private fun submitHandFrame(frame: Frame) {
        if (handBusy.get()) return
        val image = try { frame.acquireCameraImage() } catch (_: Exception) { return }
        val bitmap = try { imageToBitmap(image) } catch (_: Exception) { null } finally { image.close() }
        if (bitmap == null) return
        if (!handBusy.compareAndSet(false, true)) { bitmap.recycle(); return }
        handExecutor.execute {
            try {
                if (handEngine == null) handEngine = HandTrackingEngine(context)
                latestHand.set(HandFrame(handEngine?.process(bitmap)))
            } catch (e: Exception) {
                onHandStatus?.invoke("تعذر تشغيل تتبع اليد: ${e.localizedMessage ?: "خطأ بالنموذج"}")
                handTrackingEnabled = false
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
                handBusy.set(false)
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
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
        // Match the Unity tracker limit (640 px on the long edge) before allocating the bitmap.
        val scale = minOf(1f, 640f / maxOf(width, height).toFloat())
        val outWidth = (width * scale).toInt().coerceAtLeast(1)
        val outHeight = (height * scale).toInt().coerceAtLeast(1)
        val pixels = IntArray(outWidth * outHeight)
        for (row in 0 until outHeight) {
            val sourceY = ((row + 0.5f) * height / outHeight).toInt().coerceIn(0, height - 1)
            val yRowOffset = sourceY * yRow
            val uvRowU = (sourceY shr 1) * uRow
            val uvRowV = (sourceY shr 1) * vRow
            for (col in 0 until outWidth) {
                val sourceX = ((col + 0.5f) * width / outWidth).toInt().coerceIn(0, width - 1)
                val y = yBuffer.get(yRowOffset + sourceX * yPixel).toInt() and 0xff
                val u = (uBuffer.get(uvRowU + (sourceX shr 1) * uPixel).toInt() and 0xff) - 128
                val v = (vBuffer.get(uvRowV + (sourceX shr 1) * vPixel).toInt() and 0xff) - 128
                val yy = (y - 16).coerceAtLeast(0) * 1192
                val r = ((yy + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((yy - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((yy + 2066 * u) shr 10).coerceIn(0, 255)
                pixels[row * outWidth + col] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, outWidth, outHeight, Bitmap.Config.ARGB_8888)
    }

    private fun applyHandGesture() {
        val frame = latestHand.getAndSet(null) ?: return
        val hand = frame.result
        if (hand == null || hand.presence < 0.5f || hand.landmarks.size < 21) {
            pinchGate.reset()
            lastIndexX = Float.NaN
            lastIndexY = Float.NaN
            onHandStatus?.invoke("لم يتم رصد اليد · قرّبها من الكاميرا")
            return
        }
        val index = mapImagePointToDisplay(hand.landmarks[8])
        val wasPinched = pinchGate.isPinched
        val active = pinchGate.update(hand.pinchRatio, hand.presence)
        if (active) {
            // Do not move on the acquisition frame; this avoids a jump from the open-hand position.
            if (wasPinched && lastIndexX.isFinite() && lastIndexY.isFinite()) {
                val dx = (index.first - lastIndexX) * 2.0f
                val dy = -(index.second - lastIndexY) * 1.6f
                movePanel(dx, dy)
            }
            onHandStatus?.invoke("تم رصد 21 نقطة · القرص للتحريك")
        } else {
            onHandStatus?.invoke("اليد مرصودة · قرّب الإبهام والسبابة للتحريك")
        }
        lastIndexX = index.first
        lastIndexY = index.second
    }

    // ONNX landmarks are expressed in the camera sensor image's native orientation.
    // Convert them into display-normalized coordinates before moving the AR panel.
    private fun mapImagePointToDisplay(point: Pair<Float, Float>): Pair<Float, Float> =
        CameraOrientationMapper.imageToDisplay(
            point.first, point.second, cameraSensorOrientation, displayRotation
        )

    private fun drawCamera() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glUseProgram(cameraProgram)
        val pos = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        val tex = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
        cameraVertices.position(0)
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, cameraVertices)
        transformedCameraUvs.position(0)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, transformedCameraUvs)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(cameraProgram, "uCamera"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
    }

    private fun uploadPendingFrame() {
        synchronized(frameLock) {
            if (clearScreen) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panelTexture)
                val blank = ByteBuffer.allocateDirect(4)
                blank.put(byteArrayOf(0, 0, 0, 0)); blank.position(0)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, blank)
                clearScreen = false
                hasScreenFrame = false
            }
            val bitmap = pendingBitmap ?: return
            pendingBitmap = null
            if (!bitmap.isRecycled) {
                val aspect = (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)).coerceIn(0.45f, 2.4f)
                panelVertices = floatBuffer(panelGeometry(aspect))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panelTexture)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                hasScreenFrame = true
                bitmap.recycle()
            }
        }
    }

    private fun panelGeometry(aspect: Float): FloatArray {
        val halfHeight = 0.34f
        val halfWidth = halfHeight * aspect
        return floatArrayOf(
            -halfWidth, -halfHeight, 0f, halfWidth, -halfHeight, 0f,
            -halfWidth, halfHeight, 0f, halfWidth, halfHeight, 0f
        )
    }

    private fun drawPanel() {
        val basePose = panelPose ?: return
        val pose = basePose.compose(Pose.makeTranslation(panelOffsetX, panelOffsetY, 0f))
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        pose.toMatrix(model, 0)
        android.opengl.Matrix.multiplyMM(vp, 0, projection, 0, view, 0)
        android.opengl.Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
        GLES20.glUseProgram(panelProgram)
        val pos = GLES20.glGetAttribLocation(panelProgram, "aPosition")
        val tex = GLES20.glGetAttribLocation(panelProgram, "aTexCoord")
        panelVertices.position(0)
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 3, GLES20.GL_FLOAT, false, 0, panelVertices)
        panelUvs.position(0)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, panelUvs)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(panelProgram, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(panelProgram, "uScale"), panelScale)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, panelTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(panelProgram, "uScreen"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
    }

    private fun createExternalTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun createTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        return t[0]
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }
    private fun program(vertex: String, fragment: String): Int {
        val vs = shader(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vs)
        GLES20.glAttachShader(id, fs)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(id)
            GLES20.glDeleteProgram(id)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            throw IllegalStateException("OpenGL program link failed: $log")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return id
    }
    private fun shader(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, source)
        GLES20.glCompileShader(id)
        val status = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(id)
            GLES20.glDeleteShader(id)
            throw IllegalStateException("OpenGL shader compile failed: $log")
        }
        return id
    }

    companion object {
        private const val CAMERA_VERTEX = "attribute vec2 aPosition; attribute vec2 aTexCoord; varying vec2 vUv; void main(){ gl_Position=vec4(aPosition,0.0,1.0); vUv=aTexCoord; }"
        private const val CAMERA_FRAGMENT = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 vUv; uniform samplerExternalOES uCamera; void main(){ gl_FragColor=texture2D(uCamera,vUv); }"
        private const val PANEL_VERTEX = "attribute vec3 aPosition; attribute vec2 aTexCoord; uniform mat4 uMvp; uniform float uScale; varying vec2 vUv; void main(){ gl_Position=uMvp*vec4(aPosition.xy*uScale,aPosition.z,1.0); vUv=aTexCoord; }"
        private const val PANEL_FRAGMENT = "precision mediump float; varying vec2 vUv; uniform sampler2D uScreen; void main(){ gl_FragColor=texture2D(uScreen,vUv); }"
    }
}
