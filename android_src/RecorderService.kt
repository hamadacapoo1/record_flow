package com.vidcap.screenrec

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service(), ControlOverlay.Listener {

    companion object {
        const val PREFS = "screenrec"
        const val CHANNEL = "screenrec_channel"
        const val NOTIF_ID = 1001
        const val MODE_SCREEN = "screen"
        const val MODE_AUDIO = "audio"

        @Volatile var instance: RecorderService? = null
        @Volatile var recording = false
        @Volatile var finalizing = false
        @Volatile var paused = false
        @Volatile var muted = false
        @Volatile var cameraOn = false
        @Volatile var micAvailable = false
        @Volatile var cameraAvailable = false
        @Volatile var deviceAudio = false
        @Volatile var deviceAudioAvailable = false
        @Volatile var mode = MODE_SCREEN
        @Volatile var error: String? = null
        @Volatile var current: String? = null
        @Volatile var lastSaved: String? = null

        var onStarted: ((String?) -> Unit)? = null

        fun rootDir(ctx: Context): File {
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val d = File(base, "ScreenRecorder")
            if (!d.exists()) d.mkdirs()
            return d
        }

        fun videoDir(ctx: Context): File = File(rootDir(ctx), "videos").apply { mkdirs() }
        fun audioDir(ctx: Context): File = File(rootDir(ctx), "audio").apply { mkdirs() }

        fun elapsedMs(): Long = instance?.elapsedInternal() ?: 0L

        private const val TAG = "ScreenRecorderSvc"
    }

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var display: VirtualDisplay? = null
    private var videoFile: File? = null
    private var tempAudio: File? = null
    private var audioCapture: AacAudioCapture? = null
    private var controls: ControlOverlay? = null
    private var edgeTrigger: EdgeTrigger? = null
    private var camera: CameraOverlay? = null

    private var activeMs = 0L
    private var segmentStart = 0L
    private var outputHeight = 1080
    private var fps = 30
    private var bitrate = 8_000_000
    private var audioBitrate = 128_000
    private var sampleRate = 44_100
    private var channels = 1
    private var autoGallery = false
    private var wantDeviceAudio = false
    private var folderSave = false
    private val audioParts = ArrayList<File>()
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val projectionThread = android.os.HandlerThread("screenrec-projection").apply { start() }
    private val projectionHandler = android.os.Handler(projectionThread.looper)
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        registerRotation()
    }

    /** يتابع دوران الشاشة حتى لو كان التطبيق في الخلفية (سامسونج/هواوي/أوبو). */
    private fun registerRotation() {
        if (displayListener != null) return
        try {
            val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val l = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == android.view.Display.DEFAULT_DISPLAY) onConfigurationChanged()
                }
            }
            displayListener = l
            dm.registerDisplayListener(l, main)
        } catch (_: Exception) {}
    }

    private fun unregisterRotation() {
        try {
            val dm = getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            displayListener?.let { dm.unregisterDisplayListener(it) }
        } catch (_: Exception) {}
        displayListener = null
    }

    override fun onDestroy() {
        if (recording) stopRecording(null)
        hideOverlays()
        instance = null
        releaseWakeLock()
        unregisterRotation()
        hideEdgeTrigger()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "START" -> begin(intent)
            "STOP" -> stopRecording(null)
            "PAUSE" -> togglePause()
            "MUTE" -> {
                setMuted(!muted)
            }
            "CAMERA" -> setCamera(!cameraOn)
            "DEVAUDIO" -> setDeviceAudio(!deviceAudio)
            "TOOL" -> showToolAction()
            "HIDETOOL" -> hideControlsPanel()
        }
        return START_NOT_STICKY
    }

    // ---------- start ----------

    private fun begin(intent: Intent) {
        if (recording) {
            onStarted?.invoke(null)
            return
        }
        error = null
        lastSaved = null
        val isAudio = intent.getStringExtra("mode") == MODE_AUDIO
        mode = if (isAudio) MODE_AUDIO else MODE_SCREEN
        muted = false
        paused = false
        activeMs = 0L
        segmentStart = SystemClock.elapsedRealtime()
        outputHeight = intent.getIntExtra("height", 1080)
        fps = intent.getIntExtra("fps", 30)
        bitrate = intent.getIntExtra("bitrate", 8_000_000)
        audioBitrate = intent.getIntExtra("audioBitrate", 128_000)
        sampleRate = intent.getIntExtra("sampleRate", 44_100)
        channels = intent.getIntExtra("channels", 1)
        autoGallery = intent.getBooleanExtra("autoGallery", false)
        wantDeviceAudio = intent.getBooleanExtra("deviceAudio", false)
        folderSave = intent.getBooleanExtra("folderSave", false)
        val wantMic = if (isAudio) true else intent.getBooleanExtra("audio", true)
        // مستقلان تمامًا: أي منهما قد يعمل دون الآخر.
        val useDevice = deviceAudioEnabled(intent) && !isAudio
        val wantAudio = wantMic || useDevice || isAudio
        micAvailable = wantMic
        deviceAudio = useDevice
        audioParts.clear()
        deviceAudioAvailable = false
        cameraOn = intent.getBooleanExtra("camera", false) && !isAudio
        cameraAvailable = !isAudio && hasCameraPermission() && canOverlay()

        try {
            createChannel()
            startAsForeground()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

            if (!isAudio) {
                val code = intent.getIntExtra("code", 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra("data", Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
                if (data == null) throw IllegalStateException("لم يتم استلام إذن تسجيل الشاشة")

                val sw = intent.getIntExtra("w", 1080)
                val sh = intent.getIntExtra("h", 1920)
                val dpi = intent.getIntExtra("dpi", 320)
                val (w, h) = videoSize(sw, sh)

                cacheDir.listFiles { f -> f.name.startsWith("tmp_") }?.forEach { it.delete() }
                val file = File(cacheDir, "tmp_vid_$stamp.mp4")
                videoFile = file
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val proj = mgr.getMediaProjection(code, data)
                projection = proj
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (recording) stopRecording(null)
                    }
                }, main)

                val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this)
                else @Suppress("DEPRECATION") MediaRecorder()
                recorder = r
                r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setOutputFile(file.absolutePath)
                r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                r.setVideoSize(w, h)
                r.setVideoFrameRate(fps)
                r.setVideoEncodingBitRate(bitrate.coerceIn(1_000_000, 20_000_000))
                r.prepare()
                display = proj.createVirtualDisplay(
                    "ScreenRecorder", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                    r.surface, null, projectionHandler
                )
                r.start()
            }

            // مهم: يجب إنشاء MediaProjection أولًا، لأن التقاط صوت الوسائط
            // يحتاج نسخة نشطة من العرض، وكان يُنشأ سابقًا بقيمة null فيفشل بصمت.
            if (wantAudio) {
                val target = if (isAudio) {
                    File(audioDir(this), "AUD_$stamp.m4a")
                } else {
                    File(cacheDir, "tmp_aud_$stamp.m4a")
                }
                tempAudio = target
                if (isAudio) videoFile = null
                val cap = AacAudioCapture(
                    target, sampleRate, channels, audioBitrate,
                    projection = if (isAudio) null else projection,
                    micEnabled = wantMic,
                    deviceEnabled = deviceAudio
                )
                audioCapture = cap
                cap.start()
            }

            recording = true
            paused = false
            current = if (mode == MODE_AUDIO) tempAudio?.absolutePath else videoFile?.absolutePath
            acquireWakeLock()
            main.postDelayed({ syncDeviceAudioState() }, 900)
            main.postDelayed({ verifyDeviceAudioSamples() }, 6_000)
            syncOverlays()
            onStarted?.invoke(null)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            error = e.message ?: e.javaClass.simpleName
            recording = false
            safeStop()
            onStarted?.invoke(error)
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun deviceAudioEnabled(intent: Intent): Boolean =
        intent.getBooleanExtra("deviceAudio", false) && Build.VERSION.SDK_INT >= 29

    private fun videoSize(sw: Int, sh: Int): Pair<Int, Int> {
        val shortSide = minOf(sw, sh).coerceAtLeast(240)
        val target = if (outputHeight <= 0) 1080 else outputHeight
        var scale = target.toFloat() / shortSide
        var w = (sw * scale).toInt()
        var h = (sh * scale).toInt()
        val longSide = maxOf(w, h)
        if (longSide > 1920) {
            val s = 1920f / longSide
            w = (w * s).toInt()
            h = (h * s).toInt()
        }
        fun a16(v: Int) = (v / 16 * 16).coerceAtLeast(240)
        return a16(w) to a16(h)
    }

    // ---------- controls ----------

    fun togglePause() {
        if (!recording) return
        if (Build.VERSION.SDK_INT < 24) {
            // MediaRecorder.pause غير مدعوم قبل أندرويد 7؛ نعرض الأداة فقط.
            error = null
            syncOverlays()
            return
        }
        if (paused) {
            segmentStart = SystemClock.elapsedRealtime()
            paused = false
            // لا تُخفى الأداة عند المتابعة: تُصغَّر إلى لسان على الحافة ويبقى ظاهرًا.
            try { controls?.collapse() } catch (_: Exception) {}
            if (controls == null) collapseControlsPanel()
            try { recorder?.resume() } catch (_: Exception) {}
            audioCapture?.paused = false
        } else {
            activeMs += SystemClock.elapsedRealtime() - segmentStart
            paused = true
            try { recorder?.pause() } catch (_: Exception) {}
            audioCapture?.paused = true
            expandControlsPanel()
        }
        refreshNotification()
    }

    fun setMuted(value: Boolean) {
        muted = value
        audioCapture?.muted = value
        refreshNotification()
    }

    /**
     * تشغيل/إيقاف صوت وسائط الجهاز. إن لم يكن محرك الصوت مهيأ لالتقاط الوسائط
     * (بدأ التسجيل بلا صوت أو بالمايك فقط) يُعاد تهيئته فورًا على ملف مؤقت جديد
     * مع الحفاظ على المدة المتصاعدة، ثم يُدمج مع الفيديو عند الإنهاء.
     */
    fun setDeviceAudio(value: Boolean) {
        if (!recording) {
            wantDeviceAudio = value
            deviceAudio = value
            refreshNotification()
            return
        }
        if (mode == MODE_AUDIO) {
            error = "صوت الوسائط متاح في وضع تسجيل الشاشة فقط"
            refreshNotification()
            return
        }
        val proj = projection
        if (proj == null || Build.VERSION.SDK_INT < 29) {
            error = "صوت الوسائط غير مدعوم قبل أندرويد 10"
            refreshNotification()
            return
        }
        // إذن التسجيل الصوتي شرط تقني من النظام لصوت الوسائط، ولا يعني تشغيل المايك.
        if (!hasMicPermission()) {
            error = "امنح إذن التسجيل الصوتي من إعدادات التطبيق لتفعيل صوت الوسائط"
            refreshNotification()
            return
        }
        val micOn = micAvailable
        val cap = audioCapture
        if (value && cap != null && cap.deviceAvailable) {
            deviceAudio = true
            cap.deviceAudioEnabled = true
            deviceAudioAvailable = true
            errReset()
            refreshNotification()
            return
        }

        // إعادة بناء محرك الصوت ليلتقط الوسائط (أو لإيقاف التقاطها نهائيًا).
        val old = audioCapture
        val keepPath = tempAudio
        val oldOk = try { old?.stop() ?: false } catch (_: Exception) { false }
        val keepFile = if (oldOk && keepPath != null && keepPath.exists()) keepPath else null
        val stamp = System.currentTimeMillis()
        val fresh = File(cacheDir, "tmp_aud_$stamp.m4a")
        val until = if (paused) activeMs else activeMs + (SystemClock.elapsedRealtime() - segmentStart)
        tempAudio = fresh
        val next = AacAudioCapture(
            fresh, sampleRate, channels, audioBitrate,
            projection = proj,
            micEnabled = micOn,
            deviceEnabled = value
        )
        audioCapture = next
        next.paused = paused
        next.muted = muted
        next.start()
        next.skipMs = until
        deviceAudio = value
        deviceAudioAvailable = value
        if (keepFile != null) audioParts.add(keepFile)
        errReset()
        refreshNotification()
        main.postDelayed({ syncDeviceAudioState() }, 900)
    }

    private fun errReset() {
        error = null
    }

    private fun syncDeviceAudioState() {
        val cap = audioCapture
        deviceAudioAvailable = cap?.deviceAvailable == true
        deviceAudio = cap?.deviceAudioEnabled == true
        if (deviceAudio && !deviceAudioAvailable) {
            val reason = cap?.deviceError
            error = "تعذر التقاط صوت الوسائط: ${reason ?: "المحتوى محمي أو غير مدعوم على هذا الجهاز"}"
        }
        refreshNotification()
    }

    private fun controlsPolicy(): String =
        getSharedPreferences(PREFS, MODE_PRIVATE).getString("controls_policy", "paused") ?: "paused"

    private fun showToolAction() {
        if (!recording) return
        if (paused || controlsPolicy() == "always") showControlsPanel() else togglePause()
    }

    fun setCamera(value: Boolean) {
        if (mode == MODE_AUDIO) return
        cameraOn = value
        if (value) {
            val cam = ensureCamera()
            if (!cam.isVisible) cam.show()
            try { startAsForeground() } catch (_: Exception) {}
        } else {
            camera?.hide()
        }
        refreshNotification()
    }

    fun flipCamera() {
        if (camera == null || !cameraOn) return
        camera?.flip()
    }

    fun refreshCameraBorder() {
        val color = borderColor()
        main.post { camera?.applyBorderColor(color) }
    }

    fun refreshCameraShape() {
        val shape = getSharedPreferences(PREFS, MODE_PRIVATE).getString("cam_shape", "rect") ?: "rect"
        main.post { camera?.setShape(shape) }
    }

    /** يُستدعى من النشاط عند تدوير الشاشة لتدوير الكاميرا وإعادة ضبط الحدود. */
    fun onConfigurationChanged() {
        main.post {
            if (recording && canOverlay()) {
                // إعادة إظهار الأدوات بعد التدوير لأن بعض الأجهزة تفقد نوافذ الأوفرلاي.
                if (controls == null) {
                    val expand = paused || controlsPolicy() == "always"
                    controls = ControlOverlay(this, this).also { it.show(!expand) }
                }
                if (cameraOn) {
                    val cam = ensureCamera()
                    if (!cam.isVisible) cam.show()
                    else cam.onConfigurationChanged()
                }
            } else {
                try { camera?.onConfigurationChanged() } catch (_: Exception) {}
            }
            try { controls?.clampToScreen() } catch (_: Exception) {}
            refreshNotification()
        }
    }

    private fun borderColor(): Int {
        val custom = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("border_color", 0)
        if (custom != 0) return custom
        return android.graphics.Color.WHITE
    }

    private fun ensureCamera(): CameraOverlay {
        camera?.let { return it }
        val c = CameraOverlay(applicationContext) { msg ->
            if (msg != null) {
                error = msg
                refreshNotification()
            }
        }
        c.applyBorderColor(borderColor())
        c.setShapeListener { shape ->
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("cam_shape", shape).apply()
            refreshNotification()
        }
        camera = c
        return c
    }

    private fun ensureEdgeTrigger() {
        if (!canOverlay() || edgeTrigger != null) return
        edgeTrigger = EdgeTrigger(applicationContext) { revealControls() }.also { it.show() }
    }

    private fun hideEdgeTrigger() {
        try { edgeTrigger?.hide() } catch (_: Exception) {}
        edgeTrigger = null
    }

    private fun showControlsPanel(collapsed: Boolean = false) {
        if (!canOverlay()) return
        main.post {
            if (controls == null) controls = ControlOverlay(this, this)
            controls?.show(collapsed)
        }
    }

    private fun expandControlsPanel() {
        if (!canOverlay()) return
        hideEdgeTrigger()
        main.post {
            if (controls == null) controls = ControlOverlay(this, this).also { it.show(false) }
            controls?.expand()
        }
    }

    private fun collapseControlsPanel() {
        if (!canOverlay()) return
        main.post {
            if (controls == null) controls = ControlOverlay(this, this).also { it.show(true) }
            controls?.collapse()
        }
    }

    private fun hideControlsPanel() {
        try { controls?.hide() } catch (_: Exception) {}
        controls = null
    }

    /**
     * الأداة العائمة تظهر أثناء الإيقاف المؤقت فقط افتراضيًا (لا تُكتب إطارات حينها)،
     * لذلك لا تترك أي أثر في الفيديو. الكاميرا تُعرض دائمًا لأنها مطلوبة داخل التسجيل.
     */
    private fun syncOverlays() {
        if (!canOverlay()) return
        main.postDelayed({
            if (!recording) {
                hideEdgeTrigger()
                return@postDelayed
            }
            val expand = paused || controlsPolicy() == "always"
            if (controls == null) {
                // عند بدء التسجيل تظهر الأداة مصغّرة كلسان على الحافة، فلا تختفي أبدًا.
                controls = ControlOverlay(this, this).also { it.show(!expand) }
            }
            if (expand) controls?.expand() else controls?.collapse()
            if (cameraOn) {
                val cam = ensureCamera()
                if (!cam.isVisible) cam.show()
            } else {
                try { camera?.hide() } catch (_: Exception) {}
            }
            // لا نضع شريط اللمس فوق اللسان المصغّر كي لا يسرق اللمسات.
            hideEdgeTrigger()
        }, 250)
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK, "screenrec:capture"
            ).apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    /** يفتح لوحة التحكم: يوقف الكتابة أولًا حتى لا يظهر أي شيء في الفيديو، بلا علامة سوداء. */
    fun revealControls() {
        if (!recording) return
        if (!paused && Build.VERSION.SDK_INT >= 24) {
            activeMs += SystemClock.elapsedRealtime() - segmentStart
            paused = true
            try { recorder?.pause() } catch (_: Exception) {}
            audioCapture?.paused = true
            refreshNotification()
        }
        showControlsPanel(false)
        main.postDelayed({
            if (recording && paused && controls != null && controlsPolicy() != "always") {
                togglePause()
            }
        }, 60_000)
    }

    private fun hideOverlays() {
        try { controls?.hide() } catch (_: Exception) {}
        controls = null
        hideEdgeTrigger()
        try { camera?.hide() } catch (_: Exception) {}
        camera = null
    }

    private fun verifyDeviceAudioSamples() {
        if (!recording || !deviceAudio) return
        val cap = audioCapture ?: return
        if (!cap.deviceAvailable) return
        if (cap.deviceSamples <= 0) {
            error = "صوت الوسائط جاهز لكن لم تصل بيانات: شغّل صوتًا من تطبيق آخر. " +
                "بعض التطبيقات (DRM/بنوك) تمنع التقاط صوتها"
            refreshNotification()
        }
    }

    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)

    private fun hasCameraPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasMicPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---------- stop ----------

    fun stopRecording(callback: ((String?, String?) -> Unit)?) {
        synchronized(this) {
            if (!recording) {
                callback?.invoke(null, error ?: "لا يوجد تسجيل جارٍ")
                return
            }
            recording = false
            finalizing = true
            paused = false
            val rec = recorder
            val cap = audioCapture
            val vFile = videoFile
            val aFile = tempAudio
            val isAudio = mode == MODE_AUDIO
            recorder = null
            audioCapture = null
            hideOverlays()

            Thread {
                var path: String? = null
                var err: String? = null
                try {
                    if (rec != null) {
                        try { rec.stop() } catch (e: Exception) {
                            Log.e(TAG, "recorder stop", e)
                            err = "التسجيل قصير جدًا أو فشل إنهاؤه"
                        }
                        try { rec.reset() } catch (_: Exception) {}
                        try { rec.release() } catch (_: Exception) {}
                    }
                    try { display?.release() } catch (_: Exception) {}
                    try { projection?.stop() } catch (_: Exception) {}
                    display = null
                    projection = null

                    val audioOk = cap?.stop() ?: false
                    if (audioOk && aFile != null) audioParts.add(aFile)
                    val mergedAudio: File? = if (audioParts.size <= 1) {
                        audioParts.firstOrNull()?.takeIf { it.exists() }
                    } else {
                        File(cacheDir, "tmp_aud_joined_${System.currentTimeMillis()}.m4a").also { joined ->
                            if (AudioConcatenator.concat(audioParts, joined)) audioParts.add(joined)
                        }
                    }
                    if (isAudio) {
                        if (mergedAudio != null && playable(mergedAudio)) {
                            path = mergedAudio.absolutePath
                        } else {
                            err = "تعذر حفظ الصوت، حاول مرة أخرى"
                            audioParts.forEach { it.delete() }
                        }
                    } else if (vFile != null) {
                        val name = vFile.name.replace("tmp_vid_", "REC_")
                        val out = File(videoDir(this), name)
                        if (mergedAudio != null) {
                            if (Mp4Merger.merge(vFile, mergedAudio, out) && playable(out)) {
                                path = out.absolutePath
                                audioParts.forEach { it.delete() }
                                vFile.delete()
                            } else {
                                out.delete()
                                // لا نفقد الصوت: نبقيه كملف منفصل قابل للتشغيل.
                                try {
                                    val keep = File(audioDir(this), "AUD_${System.currentTimeMillis()}.m4a")
                                    val source = audioParts.firstOrNull { it.exists() }
                                    if (source != null && !source.renameTo(keep)) source.copyTo(keep, overwrite = true)
                                } catch (_: Exception) {}
                                audioParts.forEach { it.delete() }
                            }
                        }
                        if (path == null && playable(vFile)) {
                            val moved = File(videoDir(this), name)
                            if (vFile.renameTo(moved) || (vFile.copyTo(moved, overwrite = true).length() > 0)) {
                                vFile.delete()
                                path = moved.absolutePath
                            } else {
                                path = vFile.absolutePath
                            }
                            err = if (audioOk) null else err
                        } else if (path == null) {
                            err = "تعذر إنشاء فيديو صالح، جرّب دقة أقل"
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "finalize failed", e)
                    err = e.message ?: "تعذر إنهاء التسجيل"
                } finally {
                    if (folderSave && path != null) {
                        try {
                            FolderSaver.copyToFolder(applicationContext, File(path), path.endsWith(".m4a"))
                        } catch (e: Exception) {
                            Log.e(TAG, "folder save failed", e)
                        }
                    }
                    if (autoGallery && path != null) {
                        try {
                            GallerySaver.save(applicationContext, File(path), isAudio || path.endsWith(".m4a"))
                        } catch (e: Exception) {
                            Log.e(TAG, "auto gallery failed", e)
                        }
                    }
                    releaseWakeLock()
                    audioParts.clear()
                    deviceAudioAvailable = false
                    deviceAudio = false
                    error = err
                    current = null
                    lastSaved = path
                    finalizing = false
                    main.post {
                        callback?.invoke(path, err)
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }.start()
        }
    }

    private fun safeStop() {
        try { recorder?.release() } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        recorder = null
        display = null
        projection = null
        audioCapture?.stop()
        audioCapture = null
        current = null
        hideOverlays()
    }

    private fun playable(f: File): Boolean = MediaVerifier.isPlayable(f)

    fun elapsedInternal(): Long {
        if (!recording) return 0
        return activeMs + if (paused) 0 else SystemClock.elapsedRealtime() - segmentStart
    }

    // ---------- ControlOverlay.Listener ----------

    override fun onTogglePause() = togglePause()
    override fun onStop() = stopRecording(null)
    override fun onToggleMute() = setMuted(!muted)
    override fun onToggleCamera() = setCamera(!cameraOn)
    override fun onFlipCamera() = flipCamera()
    override fun onToggleDeviceAudio() = setDeviceAudio(!deviceAudio)
    override fun isDeviceAudioOn(): Boolean = deviceAudio
    override fun deviceAudioAvailable(): Boolean =
        deviceAudioAvailable || (audioCapture?.deviceAvailable == true) ||
            (mode == MODE_SCREEN && Build.VERSION.SDK_INT >= 29 && hasMicPermission())
    override fun onHide() {
        hideControlsPanel()
        if (recording) main.post { ensureEdgeTrigger() }
    }
    override fun hideHint(): Boolean = controlsPolicy() == "paused"
    override fun elapsedMs(): Long = elapsedInternal()
    override fun isPaused(): Boolean = paused
    override fun isMuted(): Boolean = muted
    override fun isCameraOn(): Boolean = cameraOn
    override fun micAvailable(): Boolean = micAvailable && hasMicPermission()
    override fun cameraAvailable(): Boolean = cameraAvailable || (hasCameraPermission() && canOverlay())

    // ---------- notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "تسجيل الشاشة", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun action(action: String, request: Int): PendingIntent {
        val i = Intent(this, RecorderService::class.java).setAction(action)
        return PendingIntent.getService(
            this, request, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun notification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        val open = packageManager.getLaunchIntentForPackage(packageName)
        val openPi = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (mode == MODE_AUDIO) "جارٍ تسجيل الصوت" else "جارٍ تسجيل الشاشة")
            .setContentText(if (paused) "متوقف مؤقتًا — اضغط متابعة" else "التحكم متاح من الإشعار")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "متابعة" else "إيقاف مؤقت",
                action("PAUSE", 2)
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إنهاء", action("STOP", 1))
        if (micAvailable) {
            b.addAction(
                if (muted) android.R.drawable.ic_btn_speak_now else android.R.drawable.ic_lock_silent_mode,
                if (muted) "تشغيل المايك" else "كتم المايك",
                action("MUTE", 3)
            )
        }
        if (mode == MODE_SCREEN && cameraAvailable) {
            b.addAction(
                if (cameraOn) android.R.drawable.ic_menu_camera else android.R.drawable.ic_menu_camera,
                if (cameraOn) "إخفاء الكاميرا" else "تشغيل الكاميرا",
                action("CAMERA", 4)
            )
        }
        if (audioCapture?.deviceAvailable == true) {
            b.addAction(
                android.R.drawable.ic_media_play,
                if (deviceAudio) "إيقاف صوت الوسائط" else "تشغيل صوت الوسائط",
                action("DEVAUDIO", 6)
            )
        }
        b.addAction(android.R.drawable.ic_menu_sort_by_size, "الأداة العائمة", action("TOOL", 5))
        return b.build()
    }

    private fun startAsForeground() {
        var type = 0
        if (mode == MODE_SCREEN) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (micAvailable) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (mode == MODE_SCREEN && cameraOn && Build.VERSION.SDK_INT >= 30) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (Build.VERSION.SDK_INT >= 29 && type != 0) {
            startForeground(NOTIF_ID, notification(), type)
        } else {
            startForeground(NOTIF_ID, notification())
        }
    }

    private fun refreshNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notification())
        } catch (_: Exception) {}
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Exception) {}
    }

}
