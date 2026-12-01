package com.brenpoly.cardboardxr

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.hypot
import kotlin.math.max

class MainActivity : ComponentActivity() {
    private lateinit var glView: android.opengl.GLSurfaceView
    private lateinit var renderer: ArRenderer
    private lateinit var status: TextView
    private lateinit var root: FrameLayout
    private lateinit var homePanel: ScrollView
    private var experienceStarted = false
    private lateinit var previewView: PreviewView
    private lateinit var fallbackPanel: ImageView
    private var fallbackController: CameraFallbackController? = null
    private var fallbackHeadTracker: FallbackHeadTracker? = null
    private var lastFallbackYaw = 0f
    private var lastFallbackPitch = 0f
    private val screenCaptureRequest = 4102
    private val cameraRequest = 4103
    private val notificationRequest = 4104
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastPinchSpan = 0f
    @Volatile private var handTrackingEnabled = true
    @Volatile private var fallbackMode = false
    private val fallbackPinchGate = PinchGate()
    private var fallbackLastX = Float.NaN
    private var fallbackLastY = Float.NaN
    private var lastFallbackStatusNs = 0L
    private var lastFallbackBitmap: Bitmap? = null
    private var fallbackPanelAspect = 16f / 9f
    private var arCheckPending = false
    private var activityResumed = false
    private var pendingCaptureAfterNotification = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xff07111f.toInt()
        window.navigationBarColor = 0xff07111f.toInt()
        renderer = ArRenderer(this)

        glView = android.opengl.GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = android.opengl.GLSurfaceView.RENDERMODE_CONTINUOUSLY
            visibility = View.GONE
            setOnTouchListener { _, event -> handleArTouch(event) }
        }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            visibility = View.GONE
        }
        fallbackPanel = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(0xff101820.toInt())
                setStroke(dp(2), 0xff58c7ff.toInt())
                cornerRadius = dp(16).toFloat()
            }
            elevation = dp(18).toFloat()
            setOnTouchListener { view, event -> handleFallbackPanelTouch(view, event) }
        }
        status = TextView(this).apply {
            text = "جاهز — لم يتم تشغيل الكاميرا بعد"
            setTextColor(0xffd8e7ff.toInt())
            textSize = 12f
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(0xdd10223b.toInt())
                setStroke(dp(1), 0xff245078.toInt())
                cornerRadius = dp(14).toFloat()
            }
        }

        val share = smallActionButton("مشاركة الشاشة", 0xff1677e8.toInt()) { requestScreenCapture() }
        lateinit var hand: Button
        hand = smallActionButton("إيقاف تتبع اليد", 0xff28415e.toInt()) {
            handTrackingEnabled = !handTrackingEnabled
            if (fallbackMode) {
                fallbackPinchGate.reset()
                fallbackLastX = Float.NaN
                fallbackLastY = Float.NaN
                fallbackController?.handTrackingEnabled = handTrackingEnabled
            } else renderer.setHandTrackingEnabled(handTrackingEnabled)
            hand.text = if (handTrackingEnabled) "إيقاف تتبع اليد" else "تشغيل تتبع اليد"
        }
        val stop = smallActionButton("إيقاف المشاركة", 0xff6b2638.toInt()) {
            stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
            if (!fallbackMode) renderer.setScreenFrame(null)
            clearFallbackPanel()
            status.text = "تم طلب إيقاف مشاركة الشاشة"
        }

        val topControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(0xe8071425.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xff294766.toInt())
            }
            addView(status)
            val actions = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(share, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
                addView(hand, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
                addView(stop, LinearLayout.LayoutParams(0, dp(42), 1f))
            }
            addView(actions, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(7) })
            visibility = View.GONE
        }

        val moveLeft = controlButton("◀") { if (fallbackMode) fallbackPanel.translationX -= dp(28).toFloat() else renderer.movePanel(-0.12f, 0f) }
        val moveRight = controlButton("▶") { if (fallbackMode) fallbackPanel.translationX += dp(28).toFloat() else renderer.movePanel(0.12f, 0f) }
        val moveUp = controlButton("▲") { if (fallbackMode) fallbackPanel.translationY -= dp(28).toFloat() else renderer.movePanel(0f, 0.12f) }
        val moveDown = controlButton("▼") { if (fallbackMode) fallbackPanel.translationY += dp(28).toFloat() else renderer.movePanel(0f, -0.12f) }
        val smaller = controlButton("−") { if (fallbackMode) resizeFallbackPanel(0.88f) else renderer.resizePanel(0.88f) }
        val larger = controlButton("+") { if (fallbackMode) resizeFallbackPanel(1.14f) else renderer.resizePanel(1.14f) }
        val bottomControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(9))
            background = GradientDrawable().apply {
                setColor(0xe8071425.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xff294766.toInt())
            }
            addView(moveLeft); addView(moveRight); addView(moveUp); addView(moveDown); addView(smaller); addView(larger)
            visibility = View.GONE
        }

        root = FrameLayout(this).apply { setBackgroundColor(0xff07111f.toInt()) }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(glView, FrameLayout.LayoutParams(-1, -1))
        root.addView(fallbackPanel, FrameLayout.LayoutParams(dp(320), dp(180), Gravity.CENTER))
        root.addView(topControls, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            setMargins(dp(12), dp(10), dp(12), 0)
        })
        root.addView(bottomControls, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(12))
        })

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandMark = TextView(this).apply {
            text = "XR"
            gravity = Gravity.CENTER
            textSize = 17f
            setTextColor(0xffffffff.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xff1687ff.toInt(), 0xff31d2d0.toInt())).apply {
                cornerRadius = dp(15).toFloat()
            }
        }
        brandRow.addView(brandMark, LinearLayout.LayoutParams(dp(48), dp(48)))
        val brandText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = "CardboardXR"
                textSize = 23f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(0xffffffff.toInt())
            })
            addView(TextView(this@MainActivity).apply {
                text = "AR EXPERIENCE  •  NATIVE ANDROID"
                textSize = 9f
                setTextColor(0xff83a9d4.toInt())
            })
        }
        brandRow.addView(brandText, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(brandRow)

        val hero = ImageView(this).apply {
            setImageResource(R.drawable.cardboardxr_hero)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(0xff102747.toInt())
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0xff3479ba.toInt())
            }
            clipToOutline = true
            contentDescription = "CardboardXR — تجربة الواقع المعزز"
            elevation = dp(5).toFloat()
        }
        content.addView(hero, LinearLayout.LayoutParams(-1, dp(168)).apply {
            topMargin = dp(17)
        })

        content.addView(TextView(this).apply {
            text = "ابدأ تجربتك بطريقتك"
            textSize = 21f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xffffffff.toInt())
            setPadding(0, dp(19), 0, dp(5))
        })
        content.addView(TextView(this).apply {
            text = "شغّل الكاميرا، واعرض شاشة هاتفك داخل مشهد تفاعلي، وتحكّم في اللوحة باللمس أو إيماءة القرص."
            textSize = 13f
            setTextColor(0xffb8cbe2.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
        })

        val start = Button(this).apply {
            text = "تشغيل تجربة AR"
            isAllCaps = false
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xffffffff.toInt())
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xff087cff.toInt(), 0xff13a6d6.toInt())).apply {
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener { startExperience() }
        }
        content.addView(start, LinearLayout.LayoutParams(-1, dp(54)).apply { topMargin = dp(16) })

        val guideButton = smallActionButton("طريقة استخدام النظارة", 0xff182b45.toInt()) { showCardboardHelp() }
        content.addView(guideButton, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(9) })

        addInfoCard(content, "قبل ما توصل النظارة",
            "نظارة Cardboard العادية عدسات وحامل للموبايل، مش جهاز Bluetooth؛ مفيش اقتران أو كود اتصال. لكن وضع العرض الثنائي للعينين (Cardboard VR) مش مضاف في النسخة الحالية.", 0xff34c7dc.toInt())
        addInfoCard(content, "إيه اللي شغال دلوقتي؟",
            "التطبيق الحالي AR بالكاميرا: لو جهازك يدعم ARCore هيشتغل تتبّع 6DoF، ولو مش بيدعمه هيستخدم وضع كاميرا بديل 3DoF. مشاركة الشاشة وتتبع اليد بيشتغلوا بعد بدء التجربة.", 0xff438cff.toInt())
        addInfoCard(content, "طريقة التشغيل",
            "1) اضغط «تشغيل تجربة AR» واسمح باستخدام الكاميرا.\n2) اضغط «مشاركة الشاشة» ووافق على نافذة Android.\n3) استخدم اللمس أو القرص بالإبهام والسبابة لتحريك اللوحة.", 0xff9b7bff.toInt())

        homePanel = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xff07111f.toInt())
            addView(content, ScrollView.LayoutParams(-1, -2))
        }
        root.addView(homePanel, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        renderer.onHandStatus = { message -> runOnUiThread {
            if (message.isNotBlank() && !fallbackMode && experienceStarted) status.text = message
        } }
    }

    private fun startExperience() {
        experienceStarted = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), cameraRequest)
            return
        }
        activateExperience()
    }

    private fun activateExperience() {
        if (!experienceStarted || isFinishing || isDestroyed) return
        homePanel.visibility = View.GONE
        glView.visibility = if (fallbackMode) View.GONE else View.VISIBLE
        topExperienceControls(true)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            initializeAr()
        }
    }

    private fun topExperienceControls(show: Boolean) {
        // The controls are kept as root overlays; home is the onboarding screen.
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child !== previewView && child !== glView && child !== fallbackPanel && child !== homePanel) {
                if (child is LinearLayout) child.visibility = if (show) View.VISIBLE else View.GONE
            }
        }
    }

    private fun smallActionButton(label: String, color: Int, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(0xffffffff.toInt())
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(5), 0, dp(5), 0)
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xff416487.toInt())
            }
            setOnClickListener { action() }
        }

    private fun addInfoCard(parent: LinearLayout, title: String, body: String, accent: Int) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(13))
            background = GradientDrawable().apply {
                setColor(0xff101f34.toInt())
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), 0xff243d5b.toInt())
            }
        }
        val heading = TextView(this).apply {
            text = title
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
        }
        val description = TextView(this).apply {
            text = body
            textSize = 12f
            setTextColor(0xffc0d0e3.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(heading)
        card.addView(description)
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(11) })
    }

    private fun showCardboardHelp() {
        android.app.AlertDialog.Builder(this)
            .setTitle("توصيل نظارة Cardboard")
            .setMessage(
                "نظارة Google Cardboard التقليدية لا تتصل بالموبايل بالبلوتوث؛ هي عدسات وحامل فقط.\n\n" +
                "مهم: التطبيق الحالي يعرض تجربة AR بالكاميرا على شاشة واحدة، وليس وضع Cardboard VR المقسوم لصورتين (عين يمنى ويسرى). لذلك لا تضع الهاتف داخل النظارة وتتوقع صورة VR الآن.\n\n" +
                "لتشغيل التجربة الحالية: اترك الهاتف خارج النظارة، واضغط «تشغيل تجربة AR»، ثم اسمح بالكاميرا. دعم Cardboard VR الحقيقي يحتاج إضافة عارض العينين ومعايرة العدسات وتتبع الرأس."
            )
            .setPositiveButton("تمام", null)
            .show()
    }

    private fun handleArTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastTouchX = event.x; lastTouchY = event.y; return true }
            MotionEvent.ACTION_POINTER_DOWN -> { if (event.pointerCount >= 2) lastPinchSpan = pointerSpan(event); return true }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val span = pointerSpan(event)
                    if (lastPinchSpan > 0f && span > 0f) renderer.resizePanel((span / lastPinchSpan).coerceIn(0.85f, 1.18f))
                    lastPinchSpan = span
                } else {
                    val dx = (event.x - lastTouchX) / glView.width.coerceAtLeast(1) * 1.4f
                    val dy = -(event.y - lastTouchY) / glView.height.coerceAtLeast(1) * 1.0f
                    renderer.movePanel(dx, dy)
                    lastTouchX = event.x; lastTouchY = event.y
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { lastPinchSpan = 0f; return true }
        }
        return true
    }

    private fun handleFallbackPanelTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastTouchX = event.rawX; lastTouchY = event.rawY; return true }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val span = pointerSpan(event)
                    if (lastPinchSpan > 0f && span > 0f) resizeFallbackPanel((span / lastPinchSpan).coerceIn(0.88f, 1.14f))
                    lastPinchSpan = span
                } else {
                    view.translationX += event.rawX - lastTouchX
                    view.translationY += event.rawY - lastTouchY
                    lastTouchX = event.rawX; lastTouchY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> { if (event.pointerCount >= 2) lastPinchSpan = pointerSpan(event); return true }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { lastPinchSpan = 0f; return true }
        }
        return true
    }

    private fun pointerSpan(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot((event.getX(0) - event.getX(1)).toDouble(), (event.getY(0) - event.getY(1)).toDouble()).toFloat()
    }

    private fun controlButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label; minWidth = 44; setPadding(4, 0, 4, 0); setOnClickListener { action() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun resizeFallbackPanel(factor: Float) {
        val params = fallbackPanel.layoutParams
        params.width = (params.width * factor).toInt().coerceIn(dp(180), (resources.displayMetrics.widthPixels * 0.94f).toInt())
        params.height = (params.width / fallbackPanelAspect).toInt()
        fallbackPanel.layoutParams = params
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == cameraRequest && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            activateExperience()
        } else if (requestCode == cameraRequest) {
            experienceStarted = false
            homePanel.visibility = View.VISIBLE
            status.text = "لازم تسمح بالكاميرا لتشغيل وضع AR"
        } else if (requestCode == notificationRequest && pendingCaptureAfterNotification) {
            pendingCaptureAfterNotification = false
            beginScreenCaptureRequest()
        }
    }

    private fun initializeAr() {
        if (fallbackMode || isFinishing || isDestroyed) return
        try {
            val availability = com.google.ar.core.ArCoreApk.getInstance().checkAvailability(this)
            if (availability == com.google.ar.core.ArCoreApk.Availability.UNKNOWN_CHECKING) {
                status.text = "جاري التحقق من دعم ARCore…"
                if (!arCheckPending) {
                    arCheckPending = true
                    root.postDelayed({ arCheckPending = false; if (!fallbackMode && !isFinishing) initializeAr() }, 700L)
                }
                return
            }
            if (availability.isSupported) {
                renderer.setDisplayRotation(windowManager.defaultDisplay.rotation)
                status.text = "ARCore متاح · وجّه الكاميرا للمشهد"
                if (!renderer.resumeSession()) status.text = "جاري تجهيز ARCore؛ وافق على تثبيت خدمات Google AR إذا طُلب منك"
            } else {
                startFallbackMode("الجهاز لا يدعم ARCore · تم تشغيل وضع الكاميرا البديل")
            }
        } catch (e: Exception) {
            startFallbackMode("تعذر تشغيل ARCore · وضع الكاميرا البديل: ${e.localizedMessage ?: ""}")
        }
    }

    private fun startFallbackMode(message: String) {
        if (fallbackMode) return
        fallbackMode = true
        renderer.closeSession() // Release ARCore's camera before CameraX opens the rear camera.
        glView.visibility = View.GONE
        previewView.visibility = View.VISIBLE
        fallbackPanel.visibility = View.GONE
        status.text = message
        fallbackController?.close()
        fallbackHeadTracker?.stop()
        fallbackHeadTracker = FallbackHeadTracker(this) { yaw, pitch ->
            val dx = -(yaw - lastFallbackYaw) * previewView.width / 110f
            val dy = (pitch - lastFallbackPitch) * previewView.height / 95f
            lastFallbackYaw = yaw
            lastFallbackPitch = pitch
            runOnUiThread {
                if (fallbackMode && fallbackPanel.visibility == View.VISIBLE) {
                    fallbackPanel.translationX = (fallbackPanel.translationX + dx).coerceIn(-previewView.width * 0.45f, previewView.width * 0.45f)
                    fallbackPanel.translationY = (fallbackPanel.translationY + dy).coerceIn(-previewView.height * 0.4f, previewView.height * 0.4f)
                }
            }
        }.also {
            it.displayRotation = windowManager.defaultDisplay.rotation
            if (activityResumed) it.start()
        }
        fallbackController = CameraFallbackController(
            this,
            this,
            previewView,
            onHandResult = { result, imageWidth, imageHeight ->
                if (handTrackingEnabled) handleFallbackHand(result, imageWidth, imageHeight)
            },
            onStatus = { value -> runOnUiThread { if (fallbackMode && !isFinishing) status.text = value } }
        ).also {
            it.handTrackingEnabled = handTrackingEnabled
            it.start()
        }
    }

    private fun handleFallbackHand(result: HandTrackingEngine.Result?, imageWidth: Int, imageHeight: Int) {
        val now = System.nanoTime()
        if (result == null || result.presence < 0.5f || result.landmarks.size < 21) {
            fallbackPinchGate.reset()
            fallbackLastX = Float.NaN
            fallbackLastY = Float.NaN
            if (now - lastFallbackStatusNs > 900_000_000L) {
                lastFallbackStatusNs = now
                runOnUiThread { if (fallbackMode) status.text = "وضع بديل · لم يتم رصد اليد" }
            }
            return
        }
        val tip = result.landmarks[8]
        val wasPinched = fallbackPinchGate.isPinched
        val active = fallbackPinchGate.update(result.pinchRatio, result.presence)
        if (active && wasPinched && fallbackLastX.isFinite() && fallbackLastY.isFinite()) {
            val scale = max(previewView.width.toFloat() / imageWidth, previewView.height.toFloat() / imageHeight)
            val dx = (tip.first - fallbackLastX) * imageWidth * scale
            val dy = (tip.second - fallbackLastY) * imageHeight * scale
            runOnUiThread {
                if (fallbackMode && fallbackPanel.visibility == View.VISIBLE) {
                    fallbackPanel.translationX = (fallbackPanel.translationX + dx).coerceIn(-previewView.width * 0.45f, previewView.width * 0.45f)
                    fallbackPanel.translationY = (fallbackPanel.translationY + dy).coerceIn(-previewView.height * 0.4f, previewView.height * 0.4f)
                }
                status.text = "وضع بديل · 21 نقطة مرصودة · القرص للتحريك"
            }
        } else if (!active && now - lastFallbackStatusNs > 900_000_000L) {
            lastFallbackStatusNs = now
            runOnUiThread { if (fallbackMode) status.text = "وضع بديل · اليد مرصودة · قرّب الإبهام والسبابة" }
        }
        fallbackLastX = tip.first
        fallbackLastY = tip.second
    }

    private fun requestScreenCapture() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingCaptureAfterNotification = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), notificationRequest)
            return
        }
        beginScreenCaptureRequest()
    }

    private fun beginScreenCaptureRequest() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), screenCaptureRequest)
    }

    @Deprecated("Activity result API retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == screenCaptureRequest) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenCaptureService.onFrame = { bitmap ->
                    if (fallbackMode) {
                        runOnUiThread { showFallbackFrame(bitmap) }
                    } else renderer.setScreenFrame(bitmap)
                }
                val service = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                }
                try {
                    ContextCompat.startForegroundService(this, service)
                    status.text = "مشاركة الشاشة نشطة · تظهر على لوحة داخل AR"
                } catch (e: Exception) {
                    ScreenCaptureService.onFrame = null
                    status.text = "تعذر بدء مشاركة الشاشة: ${e.localizedMessage ?: "خطأ"}"
                }
            } else status.text = "تم إلغاء إذن مشاركة الشاشة"
        }
    }

    private fun showFallbackFrame(bitmap: Bitmap?) {
        if (bitmap == null) {
            fallbackPanel.setImageDrawable(null)
            fallbackPanel.visibility = View.GONE
            lastFallbackBitmap?.let { if (!it.isRecycled) it.recycle() }
            lastFallbackBitmap = null
            return
        }
        val previous = lastFallbackBitmap
        fallbackPanel.setImageBitmap(bitmap)
        resizeFallbackPanelToAspect(bitmap.width, bitmap.height)
        fallbackPanel.visibility = View.VISIBLE
        lastFallbackBitmap = bitmap
        if (previous != null && previous !== bitmap && !previous.isRecycled) previous.recycle()
    }

    private fun resizeFallbackPanelToAspect(imageWidth: Int, imageHeight: Int) {
        if (previewView.width <= 0 || previewView.height <= 0 || imageHeight <= 0) return
        val maxWidth = (previewView.width * 0.78f).toInt().coerceAtLeast(dp(180))
        val maxHeight = (previewView.height * 0.52f).toInt().coerceAtLeast(dp(140))
        val aspect = imageWidth.toFloat() / imageHeight
        fallbackPanelAspect = aspect.coerceIn(0.45f, 2.4f)
        var width = maxWidth
        var height = (width / aspect).toInt()
        if (height > maxHeight) {
            height = maxHeight
            width = (height * aspect).toInt()
        }
        fallbackPanel.layoutParams = fallbackPanel.layoutParams.apply {
            this.width = width.coerceAtLeast(dp(120))
            this.height = height.coerceAtLeast(dp(120))
        }
    }

    private fun clearFallbackPanel() {
        fallbackPanel.setImageDrawable(null)
        fallbackPanel.visibility = View.GONE
        lastFallbackBitmap?.let { if (!it.isRecycled) it.recycle() }
        lastFallbackBitmap = null
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (::glView.isInitialized && !fallbackMode) glView.onResume()
        if (fallbackMode) {
            fallbackHeadTracker?.displayRotation = windowManager.defaultDisplay.rotation
            fallbackHeadTracker?.start()
        }
        if (experienceStarted && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) initializeAr()
    }

    override fun onPause() {
        activityResumed = false
        if (::glView.isInitialized && !fallbackMode) glView.onPause()
        if (::renderer.isInitialized && !fallbackMode) renderer.pauseSession()
        fallbackHeadTracker?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        ScreenCaptureService.onFrame = null
        fallbackController?.close()
        fallbackController = null
        fallbackHeadTracker?.stop()
        fallbackHeadTracker = null
        clearFallbackPanel()
        if (::renderer.isInitialized) renderer.closeSession()
        super.onDestroy()
    }
}
