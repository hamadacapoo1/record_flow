package com.vidcap.screenrec

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * لوحة تحكم عائمة. لا تحمل FLAG_SECURE (لتفادي المستطيل الأسود في التسجيل)،
 * ويتم إظهارها أثناء الإيقاف المؤقت فقط حين لا تُكتب إطارات في الفيديو.
 * كل اللمس داخل اللوحة يُستهلك فلا يصل إلى التطبيق بالخلفية.
 */
class ControlOverlay(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onTogglePause()
        fun onStop()
        fun onToggleMute()
        fun onToggleCamera()
        fun onFlipCamera()
        fun onToggleDeviceAudio()
        fun isDeviceAudioOn(): Boolean
        fun deviceAudioAvailable(): Boolean
        fun onHide()
        fun elapsedMs(): Long
        fun isPaused(): Boolean
        fun isMuted(): Boolean
        fun isCameraOn(): Boolean
        fun micAvailable(): Boolean
        fun cameraAvailable(): Boolean
        fun hideHint(): Boolean
    }

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ctx.getSharedPreferences(RecorderService.PREFS, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var panel: LinearLayout? = null
    private var mini: LinearLayout? = null
    private var miniDot: TextView? = null
    private var collapsed = false
    private var savedX = 0
    private var savedY = 0
    private var dockRight = true
    private var params: WindowManager.LayoutParams? = null
    private var timer: TextView? = null
    private var pauseBtn: ImageButton? = null
    private var muteBtn: ImageButton? = null
    private var camBtn: ImageButton? = null
    private var flipBtn: ImageButton? = null
    private var deviceBtn: ImageButton? = null
    private var ticker: Runnable? = null

    fun show(collapsed: Boolean = false) {
        if (root != null) return
        try {
            val container = FrameLayout(ctx)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.START
            p.x = prefs.getInt("ctl_x", dp(16)).coerceAtLeast(0)
            p.y = prefs.getInt("ctl_y", dp(160)).coerceAtLeast(0)
            if (collapsed) {
                val dm = ctx.resources.displayMetrics
                p.x = if (prefs.getBoolean("dock_right", true)) dm.widthPixels - dp(24) else -dp(22)
                p.y = prefs.getInt("mini_y", p.y).coerceIn(0, (dm.heightPixels - dp(66)).coerceAtLeast(0))
            }
            params = p

            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = rounded(Color.parseColor("#D9101419"), 26)
                elevation = dp(8).toFloat()
            }

            val handle = TextView(ctx).apply {
                text = "\u2630"
                setTextColor(Color.parseColor("#99FFFFFF"))
                textSize = 15f
                gravity = Gravity.CENTER
                contentDescription = "اسحب للتحريك"
            }
            bar.addView(handle, LinearLayout.LayoutParams(dp(22), dp(38)))

            timer = TextView(ctx).apply {
                typeface = Typeface.MONOSPACE
                setTextColor(Color.WHITE)
                textSize = 12.5f
                text = "00:00:00"
                gravity = Gravity.CENTER
            }
            bar.addView(timer, LinearLayout.LayoutParams(dp(58), dp(38)))

            pauseBtn = icon(if (listener.isPaused()) android.R.drawable.ic_media_play
            else android.R.drawable.ic_media_pause, Color.WHITE) { listener.onTogglePause() }
            muteBtn = icon(android.R.drawable.ic_lock_silent_mode, Color.WHITE) { listener.onToggleMute() }
            camBtn = icon(android.R.drawable.ic_menu_camera, Color.WHITE) { listener.onToggleCamera() }
            flipBtn = icon(android.R.drawable.ic_menu_rotate, Color.WHITE) { listener.onFlipCamera() }
            deviceBtn = icon(android.R.drawable.ic_media_play, Color.WHITE) {
                listener.onToggleDeviceAudio()
                try { bar.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) } catch (_: Exception) {}
            }
            bar.addView(pauseBtn, size())
            bar.addView(muteBtn, size())
            bar.addView(camBtn, size())
            bar.addView(flipBtn, size())
            bar.addView(deviceBtn, size())

            val stop = TextView(ctx).apply {
                text = "\u25A0"
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                contentDescription = "إنهاء التسجيل"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E53935"))
                }
                setOnClickListener { listener.onStop() }
            }
            bar.addView(stop, LinearLayout.LayoutParams(dp(36), dp(38)))

            val minimize = ImageButton(ctx).apply {
                setImageResource(android.R.drawable.arrow_down_float)
                setColorFilter(Color.LTGRAY)
                background = null
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = "تصغير الأداة إلى حافة الشاشة"
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener { collapse() }
                setOnLongClickListener { listener.onHide(); true }
            }
            bar.addView(minimize, size())

            container.addView(bar)
            panel = bar

            // لسان صغير يبقى ظاهرًا على حافة الشاشة عند التصغير.
            val tab = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(5), dp(2), dp(5))
                background = rounded(Color.parseColor("#D9101419"), 16)
                elevation = dp(8).toFloat()
                visibility = View.GONE
                contentDescription = "توسيع أدوات التسجيل"
                isClickable = true
            }
            miniDot = TextView(ctx).apply {
                text = "\u25CF"
                setTextColor(Color.parseColor("#E53935"))
                textSize = 13f
                gravity = Gravity.CENTER
            }
            tab.addView(miniDot, LinearLayout.LayoutParams(dp(20), dp(18)))
            val grip = TextView(ctx).apply {
                text = "\u2630"
                setTextColor(Color.parseColor("#B3FFFFFF"))
                textSize = 11f
                gravity = Gravity.CENTER
            }
            tab.addView(grip, LinearLayout.LayoutParams(dp(20), dp(18)))
            container.addView(tab)
            mini = tab
            root = container

            // كل اللمس داخل النافذة يُستهلك: سحب للتحريك، ولا يصل للتطبيق خلفها.
            val drag = dragListener(container)
            container.setOnTouchListener(drag)
            bar.setOnTouchListener(drag)
            handle.setOnTouchListener(drag)
            timer?.setOnTouchListener(drag)

            // اللسان المصغّر: لمسة توسّع، سحب يحرّكه رأسياً على الحافة، وضغطة طويلة تُخفيه.
            val tabDrag = miniTouchListener(container, tab)
            tab.setOnTouchListener(tabDrag)
            miniDot?.setOnTouchListener(tabDrag)
            grip.setOnTouchListener(tabDrag)
            tab.setOnClickListener { expand() }

            wm.addView(container, p)
            if (collapsed) {
                this.collapsed = false
                collapse()
            }

            ticker = object : Runnable {
                override fun run() {
                    update()
                    handler.postDelayed(this, 1000)
                }
            }
            update()
            handler.post(ticker!!)
        } catch (e: Exception) {
            hide()
        }
    }

    fun hide() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        root?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        root = null
        panel = null
        mini = null
        miniDot = null
        collapsed = false
        timer = null
        pauseBtn = null
        deviceBtn = null
        muteBtn = null
        camBtn = null
        flipBtn = null
    }

    private fun update() {
        timer?.text = fmt(listener.elapsedMs())
        miniDot?.setTextColor(
            when {
                listener.isPaused() -> Color.parseColor("#FFC107")
                listener.isMuted() -> Color.parseColor("#EF9A9A")
                else -> Color.parseColor("#E53935")
            }
        )
        pauseBtn?.setImageResource(
            if (listener.isPaused()) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        )
        pauseBtn?.contentDescription = if (listener.isPaused()) "متابعة" else "إيقاف مؤقت"
        muteBtn?.apply {
            isEnabled = listener.micAvailable()
            alpha = if (listener.micAvailable()) 1f else 0.3f
            setColorFilter(
                if (listener.isMuted()) Color.parseColor("#EF9A9A") else Color.WHITE,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
        }
        camBtn?.apply {
            isEnabled = listener.cameraAvailable()
            alpha = if (listener.cameraAvailable()) 1f else 0.3f
            setColorFilter(
                if (listener.isCameraOn()) Color.parseColor("#80CBC4") else Color.WHITE,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
        }
        flipBtn?.apply {
            isEnabled = listener.cameraAvailable()
            alpha = if (listener.cameraAvailable()) 1f else 0.3f
        }
        deviceBtn?.apply {
            val available = true
            isEnabled = true
            alpha = if (listener.deviceAudioAvailable() || listener.isDeviceAudioOn()) 1f else 0.55f
            background = rounded(
                if (listener.isDeviceAudioOn()) Color.parseColor("#33E53935") else Color.TRANSPARENT, 20
            )
            setColorFilter(
                if (listener.isDeviceAudioOn()) Color.parseColor("#80CBC4") else Color.WHITE,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
            contentDescription = if (listener.isDeviceAudioOn()) "إيقاف صوت الوسائط" else "تشغيل صوت الوسائط"
        }
    }

    private fun icon(res: Int, tint: Int, onClick: () -> Unit): ImageButton =
        ImageButton(ctx).apply {
            setImageResource(res)
            setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
            background = rounded(Color.TRANSPARENT, 20)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setOnClickListener { onClick() }
        }

    private fun size() = LinearLayout.LayoutParams(dp(34), dp(38))

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        setStroke(dp(1), Color.parseColor("#33FFFFFF"))
    }

    private fun measuredWidth(): Int {
        val v = root
        val w = v?.width ?: 0
        if (w > 0) return w
        return if (collapsed) dp(28) else dp(330)
    }

    private fun measuredHeight(): Int {
        val v = root
        val h = v?.height ?: 0
        if (h > 0) return h
        return if (collapsed) dp(66) else dp(48)
    }

    private fun safeInsetBottom(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= 17) ctx.resources.displayMetrics.heightPixels * 0 else 0
        } catch (_: Exception) {
            0
        }
    }

    /** يضمن بقاء الأداة كاملة داخل الشاشة بعد التدوير أو السحب. */
    fun clampToScreen() {
        val p = params ?: return
        val view = root ?: return
        view.post {
            val dm = ctx.resources.displayMetrics
            val w = measuredWidth()
            val h = measuredHeight()
            if (collapsed) {
                p.x = if (dockRight) dm.widthPixels - dp(12) else -dp(16)
                p.y = p.y.coerceIn(0, (dm.heightPixels - h).coerceAtLeast(0))
            } else {
                p.x = p.x.coerceIn(0, (dm.widthPixels - w).coerceAtLeast(0))
                p.y = p.y.coerceIn(0, (dm.heightPixels - h).coerceAtLeast(0))
            }
            try { wm.updateViewLayout(view, p) } catch (_: Exception) {}
            prefs.edit().putInt("ctl_x", p.x).putInt("ctl_y", p.y).apply()
        }
    }

    /** يصغّر الأداة إلى لسان صغير نصف ظاهر على أقرب حافة. */
    fun collapse() {
        if (collapsed) return
        val p = params ?: return
        val rootView = root ?: return
        val dm = ctx.resources.displayMetrics
        savedX = p.x
        savedY = p.y
        collapsed = true
        dockRight = p.x + dp(120) >= dm.widthPixels / 2
        prefs.edit().putBoolean("dock_right", dockRight).apply()
        val w = dp(28)
        val h = dp(66)
        p.width = w
        p.height = h
        p.x = if (dockRight) dm.widthPixels - dp(12) else -dp(16)
        p.y = p.y.coerceIn(0, (dm.heightPixels - h).coerceAtLeast(0))
        applyDock()
        panel?.visibility = View.GONE
        mini?.visibility = View.VISIBLE
        try {
            wm.updateViewLayout(rootView, p)
            rootView.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        } catch (_: Exception) {}
    }

    /** يعيد الأداة بحجمها الكامل في مكانها السابق. */
    fun expand() {
        if (!collapsed) return
        val p = params ?: return
        val rootView = root ?: return
        val dm = ctx.resources.displayMetrics
        collapsed = false
        mini?.visibility = View.GONE
        panel?.visibility = View.VISIBLE
        p.width = WindowManager.LayoutParams.WRAP_CONTENT
        p.height = WindowManager.LayoutParams.WRAP_CONTENT
        p.x = savedX.coerceIn(0, (dm.widthPixels - dp(220)).coerceAtLeast(0))
        p.y = savedY.coerceIn(0, (dm.heightPixels - dp(80)).coerceAtLeast(0))
        try {
            wm.updateViewLayout(rootView, p)
            rootView.animate().alpha(1f).setDuration(120).start()
        } catch (_: Exception) {}
        prefs.edit().putInt("ctl_x", p.x).putInt("ctl_y", p.y).apply()
    }

    /**
     * سحب اللسان في كل الاتجاهات: رأسيًا بحرية، وأفقيًا حتى ينقلب للطرف الآخر
     * عند تجاوز منتصف الشاشة. اللمس بدون سحب يوسّع، والضغط المطول يخفي.
     */
    private fun miniTouchListener(rootView: View, clickTarget: View?): View.OnTouchListener {
        var startY = 0
        var downY = 0f
        var downX = 0f
        var moved = false
        var longPressed = false
        var longPress: Runnable? = null
        return View.OnTouchListener { _, e ->
            val p = params ?: return@OnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = p.y; downY = e.rawY; downX = e.rawX
                    moved = false; longPressed = false
                    longPress = Runnable {
                        if (!moved) {
                            longPressed = true
                            try { rootView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (_: Exception) {}
                            listener.onHide()
                        }
                    }
                    handler.postDelayed(longPress!!, 700)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm = ctx.resources.displayMetrics
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) {
                        if (!moved) longPress?.let { handler.removeCallbacks(it) }
                        moved = true
                    }
                    if (moved) {
                        // نقلب الطرف حسب موضع الإصبع على الشاشة (يعمل في الوضعين).
                        val targetRight = e.rawX >= dm.widthPixels / 2f
                        if (targetRight != dockRight) {
                            dockRight = targetRight
                            applyDock()
                        }
                        p.y = (startY + dy).coerceIn(0, (dm.heightPixels - p.height).coerceAtLeast(0))
                        p.x = if (dockRight) dm.widthPixels - dp(12) else -dp(16)
                        try { wm.updateViewLayout(rootView, p) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPress?.let { handler.removeCallbacks(it) }
                    if (!moved && !longPressed) {
                        try { clickTarget?.performClick() } catch (_: Exception) {}
                    } else if (moved) {
                        prefs.edit()
                            .putInt("mini_y", p.y)
                            .putBoolean("dock_right", dockRight)
                            .apply()
                        try { rootView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) } catch (_: Exception) {}
                    }
                    true
                }
                else -> true
            }
        }
    }

    /** يضبط اتجاه اللسان وحشوه حسب الطرف المثبت عليه. */
    private fun applyDock() {
        mini?.gravity = if (dockRight) Gravity.START or Gravity.CENTER_VERTICAL
        else Gravity.END or Gravity.CENTER_VERTICAL
        mini?.setPadding(
            if (dockRight) dp(6) else 0, dp(4),
            if (dockRight) 0 else dp(6), dp(4)
        )
    }

    /** سحب النافذة مع استهلاك كل أحداث اللمس حتى لا تصل إلى التطبيق أسفلها. */
    private fun dragListener(view: View): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var moved = false
        return View.OnTouchListener { _, e ->
            val p = params ?: return@OnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = p.x; startY = p.y; downX = e.rawX; downY = e.rawY; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4)) moved = true
                    val dm = ctx.resources.displayMetrics
                    val maxX = (dm.widthPixels - measuredWidth()).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - measuredHeight() - safeInsetBottom()).coerceAtLeast(0)
                    p.x = (startX + dx).coerceIn(0, maxX)
                    p.y = (startY + dy).coerceIn(0, maxY)
                    try { wm.updateViewLayout(view, p) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dm = ctx.resources.displayMetrics
                    val maxX = (dm.widthPixels - measuredWidth()).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - measuredHeight() - safeInsetBottom()).coerceAtLeast(0)
                    p.x = p.x.coerceIn(0, maxX)
                    p.y = p.y.coerceIn(0, maxY)
                    try { wm.updateViewLayout(view, p) } catch (_: Exception) {}
                    prefs.edit().putInt("ctl_x", p.x).putInt("ctl_y", p.y).apply()
                    view.performClick()
                    true
                }
                else -> true
            }
        }
    }

    private fun fmt(msLong: Long): String {
        val s = (msLong / 1000).toInt()
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
}

/**
 * مناطق لمس شفافة تمامًا (لا ترسم أي بكسل): حافة يمنى وشريط سفلي.
 * تفتح لوحة التحكم مع إيقاف الكتابة مؤقتًا، فلا تظهر اللوحة في الفيديو ولا تترك أي أثر.
 */
class EdgeTrigger(private val ctx: Context, private val onReveal: () -> Unit) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ctx.getSharedPreferences(RecorderService.PREFS, Context.MODE_PRIVATE)
    private val views = ArrayList<View>()

    fun show() {
        if (views.isNotEmpty()) return
        try {
            add(Gravity.TOP or Gravity.END, dp(26), dp(240), dp(4), prefs.getInt("edge_y", dp(240)))
            add(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, dp(160), dp(26), 0, dp(84))
        } catch (_: Exception) {
            hide()
        }
    }

    private fun add(gravity: Int, w: Int, h: Int, x: Int, y: Int) {
        val v = View(ctx)
        v.alpha = 0.01f
        v.setBackgroundColor(Color.TRANSPARENT)
        v.contentDescription = "افتح أدوات التسجيل"
        v.isClickable = true
        v.setOnClickListener {
            try { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (_: Exception) {}
            onReveal()
        }
        val p = WindowManager.LayoutParams(
            w, h,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = gravity
        p.x = x
        p.y = y
        wm.addView(v, p)
        views.add(v)
    }

    fun hide() {
        for (v in views) { try { wm.removeView(v) } catch (_: Exception) {} }
        views.clear()
    }

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
}
