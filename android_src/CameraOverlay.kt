package com.vidcap.screenrec

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.util.concurrent.Executor

/**
 * نافذة كاميرا عائمة (مستطيلة / مربعة / دائرية)، تُسحب وتُكبَّر بالقرص.
 * تظهر داخل التسجيل عن قصد، وتُضاف قبل التسجيل أو خلاله.
 */
class CameraOverlay(
    private val ctx: Context,
    private val onError: (String?) -> Unit = {}
) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ctx.getSharedPreferences(RecorderService.PREFS, Context.MODE_PRIVATE)
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(ctx)
    private var owner = OverlayLifecycleOwner()
    private var container: FrameLayout? = null
    private var clip: FrameLayout? = null
    private var previewView: PreviewView? = null
    private var params: WindowManager.LayoutParams? = null
    private var provider: ProcessCameraProvider? = null
    private var lens = prefs.getInt("cam_lens", CameraSelector.LENS_FACING_FRONT)
    private var scaleDetector: ScaleGestureDetector? = null
    private var shapeListener: ((String) -> Unit)? = null
    private var preview: Preview? = null
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
    private var displayManager: android.hardware.display.DisplayManager? = null
    private var borderColor: Int = Color.parseColor("#B3FFFFFF")
    private var lastTapAt = 0L
    private var startX = 0
    private var startY = 0
    private var downX = 0f
    private var downY = 0f

    val isVisible: Boolean get() = container != null

    fun applyBorderColor(color: Int) {
        borderColor = color
        val root = container ?: return
        val p = params ?: return
        val w = (p.width - dp(4)).coerceAtLeast(dp(40))
        val h = (p.height - dp(4)).coerceAtLeast(dp(40))
        val inner = clip ?: return
        applyShape(root, inner, currentShape(), w, h)
    }

    fun show() {
        if (container != null) return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("إذن الكاميرا غير ممنوح")
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(ctx)) {
            onError("إذن الظهور فوق التطبيقات غير ممنوح")
            return
        }
        try {
            borderColor = prefs.getInt("border_color", Color.parseColor("#B3FFFFFF"))
            val root = FrameLayout(ctx)
            val shapeName = prefs.getString("cam_shape", "rect") ?: "rect"
            val width = responsiveWidth()
            val height = heightFor(shapeName, width)

            val inner = FrameLayout(ctx).apply { clipToOutline = true }
            val pv = PreviewView(ctx).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.BLACK)
                }
            }
            inner.addView(pv, FrameLayout.LayoutParams(MATCH, MATCH))
            root.addView(inner, FrameLayout.LayoutParams(width, height).apply { gravity = Gravity.CENTER })
            applyShape(root, inner, shapeName, width, height)

            val p = WindowManager.LayoutParams(
                width + dp(4),
                height + dp(4),
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.START
            val dm = ctx.resources.displayMetrics
            p.x = prefs.getInt("cam_x", dp(16)).coerceIn(0, (dm.widthPixels - p.width).coerceAtLeast(0))
            p.y = prefs.getInt("cam_y", dp(320)).coerceIn(0, (dm.heightPixels - p.height).coerceAtLeast(0))
            params = p

            scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val pp = params ?: return false
                    val factor = detector.scaleFactor.coerceIn(0.75f, 1.3f)
                    val contentW = (pp.width - dp(4)).coerceAtLeast(dp(82))
                    val nw = (contentW * factor).toInt().coerceIn(dp(72), maxWidth())
                    val shape = currentShape()
                    val nh = heightFor(shape, nw)
                    val dm = ctx.resources.displayMetrics
                    pp.width = nw + dp(4)
                    pp.height = nh + dp(4)
                    pp.x = pp.x.coerceIn(0, (dm.widthPixels - pp.width).coerceAtLeast(0))
                    pp.y = pp.y.coerceIn(0, (dm.heightPixels - pp.height).coerceAtLeast(0))
                    applyShape(root, inner, shape, nw, nh)
                    return true
                }
            })

            root.setOnTouchListener(object : View.OnTouchListener {
                override fun onTouch(v: View, e: MotionEvent): Boolean {
                    val pp = params ?: return false
                    scaleDetector?.onTouchEvent(e)
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = pp.x; startY = pp.y; downX = e.rawX; downY = e.rawY
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300L) {
                                lastTapAt = 0L
                                cycleShape()
                                return true
                            }
                            lastTapAt = now
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (!(scaleDetector?.isInProgress ?: false)) {
                                val dm = ctx.resources.displayMetrics
                                val nx = startX + (e.rawX - downX).toInt()
                                val ny = startY + (e.rawY - downY).toInt()
                                pp.x = nx.coerceIn(0, (dm.widthPixels - pp.width).coerceAtLeast(0))
                                pp.y = ny.coerceIn(0, (dm.heightPixels - pp.height).coerceAtLeast(0))
                                try { wm.updateViewLayout(root, pp) } catch (_: Exception) {}
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            val dm = ctx.resources.displayMetrics
                            pp.x = pp.x.coerceIn(0, (dm.widthPixels - pp.width).coerceAtLeast(0))
                            pp.y = pp.y.coerceIn(0, (dm.heightPixels - pp.height).coerceAtLeast(0))
                            try { wm.updateViewLayout(root, pp) } catch (_: Exception) {}
                            prefs.edit()
                                .putInt("cam_x", pp.x).putInt("cam_y", pp.y)
                                .putFloat("cam_frac", (pp.width - dp(4)).toFloat() / dm.widthPixels)
                                .apply()
                        }
                    }
                    return true
                }
            })

            container = root
            clip = inner
            previewView = pv
            registerDisplayListener()
            wm.addView(root, p)
            bindCamera()
        } catch (e: Exception) {
            onError(e.message ?: "تعذر عرض الكاميرا")
            hide()
        }
    }

    private fun screenWidth(): Int = ctx.resources.displayMetrics.widthPixels

    /** عرض نسبي: أصغر على الشاشات العريضة والأجهزة اللوحية. */
    private fun responsiveWidth(): Int {
        val sw = screenWidth()
        val frac = prefs.getFloat("cam_frac", 0f)
        val base = if (frac > 0f) (sw * frac).toInt() else (sw * 0.26f).toInt()
        return base.coerceIn(dp(80), maxWidth())
    }

    private fun maxWidth(): Int {
        val sw = screenWidth()
        val dm = ctx.resources.displayMetrics
        val widthDp = sw / dm.density
        val factor = when {
            widthDp > 700 -> 0.13f   // أجهزة لوحية
            widthDp > 480 -> 0.17f   // شاشات عريضة
            else -> 0.26f
        }
        val byHeight = (dm.heightPixels * 0.32f).toInt()
        return (sw * factor).toInt().coerceIn(dp(72), minOf(dp(200), byHeight))
    }

    private fun currentRotation(): Int = try {
        @Suppress("DEPRECATION")
        wm.defaultDisplay.rotation
    } catch (_: Exception) {
        android.view.Surface.ROTATION_0
    }

    private fun registerDisplayListener() {
        try {
            if (displayListener != null) return
            val dmgr = ctx.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            displayManager = dmgr
            val l = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                        previewView?.post { onConfigurationChanged() }
                    }
                }
            }
            displayListener = l
            dmgr.registerDisplayListener(l, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (_: Exception) {}
    }

    private fun unregisterDisplayListener() {
        try {
            displayListener?.let { displayManager?.unregisterDisplayListener(it) }
        } catch (_: Exception) {}
        displayListener = null
        displayManager = null
    }

    /**
     * تدوير حقيقي: يحدّث اتجاه المعاينة على نفس الـ use case بدون فكّ/إعادة ربط الكاميرا
     * (إعادة الربط كانت سبب اختفاء النافذة في الوضع الأفقي على بعض الأجهزة).
     */
    fun onConfigurationChanged() {
        val p = params ?: return
        val root = container ?: return
        val inner = clip ?: return
        try {
            if (container == null) return
            val shape = currentShape()
            val w = responsiveWidth()
            val h = heightFor(shape, w)
            val dm = ctx.resources.displayMetrics
            p.width = w + dp(4)
            p.height = h + dp(4)
            p.x = p.x.coerceIn(0, (dm.widthPixels - p.width).coerceAtLeast(0))
            p.y = p.y.coerceIn(0, (dm.heightPixels - p.height).coerceAtLeast(0))
            applyShape(root, inner, shape, w, h)
            wm.updateViewLayout(root, p)
            root.visibility = View.VISIBLE
            previewView?.visibility = View.VISIBLE
            // تحديث الاتجاه فقط: أسرع وأكثر أمانًا من إعادة الربط.
            try {
                preview?.targetRotation = currentRotation()
            } catch (_: Exception) {
                bindCamera()
            }
            if (provider == null || preview == null) bindCamera()
            prefs.edit().putInt("cam_x", p.x).putInt("cam_y", p.y).apply()
        } catch (_: Exception) {
            // في حال فشل التحديث نعيد الإضافة الكاملة.
            try {
                bindCamera()
            } catch (_: Exception) {}
        }
    }

    fun setShapeListener(cb: (String) -> Unit) {
        shapeListener = cb
    }

    /** يبدّل بين المستطيل والمربع والدائرة بلمستين سريعتين. */
    fun cycleShape() {
        val next = when (currentShape()) {
            "rect" -> "square"
            "square" -> "circle"
            else -> "rect"
        }
        setShape(next)
        try { container?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) } catch (_: Exception) {}
        shapeListener?.invoke(next)
    }

    fun setShape(shape: String) {
        prefs.edit().putString("cam_shape", shape).apply()
        val pp = params ?: return
        val root = container ?: return
        val inner = clip ?: return
        val w = (pp.width - dp(4)).coerceAtLeast(dp(82))
        pp.height = heightFor(shape, w) + dp(4)
        applyShape(root, inner, shape, w, pp.height - dp(4))
        try { wm.updateViewLayout(root, pp) } catch (_: Exception) {}
    }

    private fun currentShape(): String = prefs.getString("cam_shape", "rect") ?: "rect"

    private fun applyShape(root: FrameLayout, inner: FrameLayout, shapeName: String, width: Int, height: Int) {
        val radius = when (shapeName) {
            "circle" -> (width + dp(4)) / 2f
            "square" -> dp(14).toFloat()
            else -> dp(18).toFloat()
        }
        root.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#14181F"))
            setStroke(dp(3), borderColor)
        }
        root.clipToOutline = true
        inner.layoutParams = FrameLayout.LayoutParams(width, height).apply { gravity = Gravity.CENTER }
        inner.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = if (shapeName == "circle") width / 2f else dp(16).toFloat()
            setColor(Color.BLACK)
        }
        (inner.background as? GradientDrawable)?.let { inner.background = it }
        inner.requestLayout()
        params?.let { p ->
            p.width = width + dp(4)
            p.height = height + dp(4)
            container?.let { try { wm.updateViewLayout(it, p) } catch (_: Exception) {} }
        }
    }

    private fun heightFor(shape: String, width: Int): Int = when (shape) {
        "circle" -> width
        "square" -> width
        else -> {
            val dm = ctx.resources.displayMetrics
            val landscape = dm.widthPixels > dm.heightPixels
            (width * if (landscape) 0.95f else 1.4f).toInt()
        }
    }

    private fun bindCamera() {
        try {
            if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) owner = OverlayLifecycleOwner()
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                try {
                    val cp = future.get()
                    provider = cp
                    val previewUse = Preview.Builder()
                        .setTargetRotation(currentRotation())
                        .build()
                    preview = previewUse
                    previewView?.let { previewUse.setSurfaceProvider(it.surfaceProvider) }
                    cp.unbindAll()
                    val selector = CameraSelector.Builder().requireLensFacing(lens).build()
                    cp.bindToLifecycle(owner, selector, previewUse)
                    owner.registry.currentState = Lifecycle.State.RESUMED
                } catch (e: Exception) {
                    onError(e.message ?: "تعذر تشغيل الكاميرا")
                }
            }, mainExecutor)
        } catch (e: Exception) {
            onError(e.message ?: "تعذر تشغيل الكاميرا")
        }
    }

    fun flip(): Int {
        lens = if (lens == CameraSelector.LENS_FACING_FRONT) CameraSelector.LENS_FACING_BACK
        else CameraSelector.LENS_FACING_FRONT
        prefs.edit().putInt("cam_lens", lens).apply()
        if (container != null) bindCamera()
        return lens
    }

    fun hide() {
        unregisterDisplayListener()
        preview = null
        try { provider?.unbindAll() } catch (_: Exception) {}
        provider = null
        owner.registry.currentState = Lifecycle.State.DESTROYED
        container?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        container = null
        clip = null
        previewView = null
        params = null
        scaleDetector = null
    }

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private class OverlayLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        init { registry.currentState = Lifecycle.State.RESUMED }
    }

    companion object {
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
    }
}
