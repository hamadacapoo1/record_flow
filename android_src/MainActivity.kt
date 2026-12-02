package com.vidcap.screenrec

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {
    private val channelName = "screenrec/native"
    private val reqCode = 4711
    private var pending: MethodChannel.Result? = null
    private var cfg: Map<String, Any?> = HashMap()
    private var previewCamera: CameraOverlay? = null
    private var pickResult: MethodChannel.Result? = null
    private val pickCode = 4802
    private val folderCode = 4803
    private val batteryCode = 4804
    private var folderResult: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "start" -> startRecording(call.arguments as? Map<String, Any?> ?: HashMap(), result)
                    "stop" -> stopRecording(result)
                    "pause" -> { RecorderService.instance?.togglePause(); result.success(null) }
                    "resume" -> { RecorderService.instance?.togglePause(); result.success(null) }
                    "mute" -> {
                        RecorderService.instance?.setMuted(call.argument<Boolean>("value") ?: false)
                        result.success(null)
                    }
                    "cameraToggle" -> {
                        RecorderService.instance?.setCamera(call.argument<Boolean>("value") ?: false)
                        result.success(null)
                    }
                    "cameraFlip" -> { RecorderService.instance?.flipCamera(); result.success(null) }
                    "deviceAudio" -> {
                        RecorderService.instance?.setDeviceAudio(call.argument<Boolean>("value") ?: false)
                        result.success(null)
                    }
                    "borderColor" -> {
                        val color = call.argument<Int>("color") ?: 0xFFFFFFFF.toInt()
                        getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
                            .edit().putInt("border_color", color).apply()
                        previewCamera?.applyBorderColor(color)
                        RecorderService.instance?.refreshCameraBorder()
                        result.success(true)
                    }
                    "cameraShape" -> {
                        val shape = call.argument<String>("shape") ?: "rect"
                        getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
                            .edit().putString("cam_shape", shape).apply()
                        previewCamera?.setShape(shape)
                        RecorderService.instance?.refreshCameraShape()
                        result.success(true)
                    }
                    "controlsPolicy" -> {
                        val policy = call.argument<String>("policy") ?: "paused"
                        getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
                            .edit().putString("controls_policy", policy).apply()
                        result.success(true)
                    }
                    "hideTool" -> {
                        if (RecorderService.recording) {
                            startService(Intent(this, RecorderService::class.java).setAction("HIDETOOL"))
                        }
                        result.success(true)
                    }
                    "showTool" -> {
                        if (!RecorderService.recording) { result.success(false); return@setMethodCallHandler }
                        val svc = RecorderService.instance ?: run { result.success(false); return@setMethodCallHandler }
                        if (!RecorderService.paused) svc.togglePause()
                        startService(Intent(this, RecorderService::class.java).setAction("TOOL"))
                        result.success(true)
                    }
                    "cameraPreview" -> cameraPreview(call.arguments as? Map<String, Any?> ?: HashMap(), result)
                    "status" -> result.success(status())
                    "dirs" -> result.success(
                        hashMapOf(
                            "video" to RecorderService.videoDir(this).absolutePath,
                            "audio" to RecorderService.audioDir(this).absolutePath
                        )
                    )
                    "canOverlay" -> result.success(
                        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
                    )
                    "overlaySettings" -> {
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (_: Exception) {}
                        result.success(null)
                    }
                    "gallery" -> gallery(call.arguments as? Map<String, Any?> ?: HashMap(), result)
                    "player" -> {
                        val path = call.argument<String>("path")
                        if (path == null || !File(path).exists()) {
                            result.error("player", "الملف غير موجود", null)
                        } else {
                            startActivity(Intent(this, PlayerActivity::class.java).putExtra("path", path))
                            result.success(null)
                        }
                    }
                    "pickVideo" -> openPicker(result)
                    "openEmail" -> result.success(ContactLinks.openEmail(this))
                    "openWhatsApp" -> result.success(ContactLinks.openWhatsApp(this))
                    "contact" -> result.success(
                        hashMapOf("email" to ContactLinks.EMAIL, "whatsapp" to "01552525709")
                    )
                    "batteryOptimization" -> requestingBattery(result)
                    "pickFolder" -> openFolder(result)
                    "clearFolder" -> { FolderSaver.clear(this); result.success(null) }
                    "folderInfo" -> result.success(
                        hashMapOf("name" to FolderSaver.folderLabel(this), "uri" to FolderSaver.uri(this)?.toString())
                    )
                    "copyToFolder" -> {
                        val path = call.argument<String>("path")
                        if (path == null) {
                            result.error("folder", "مسار غير صالح", null)
                        } else {
                            Thread {
                                val ok = FolderSaver.copyToFolder(this, File(path), path.endsWith(".m4a"))
                                runOnUiThread {
                                    if (ok) result.success(true)
                                    else result.error("folder", "تعذر الحفظ في المجلد المختار", null)
                                }
                            }.start()
                        }
                    }
                    "copyAllToFolder" -> {
                        Thread {
                            var done = 0
                            val dirs = listOf(RecorderService.videoDir(this), RecorderService.audioDir(this))
                            for (d in dirs) {
                                d.listFiles()?.forEach { f ->
                                    if (f.isFile && FolderSaver.copyToFolder(this, f, f.name.endsWith(".m4a"))) done++
                                }
                            }
                            runOnUiThread { result.success(done) }
                        }.start()
                    }
                    "rename" -> {
                        val from = call.argument<String>("path")
                        val to = call.argument<String>("name")
                        if (from == null || to == null) {
                            result.error("rename", "بيانات غير صالحة", null)
                            return@setMethodCallHandler
                        }
                        val src = File(from)
                        val safe = to.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
                        if (!src.exists() || safe.isEmpty()) {
                            result.error("rename", "الملف غير موجود أو الاسم غير صالح", null)
                            return@setMethodCallHandler
                        }
                        val ext = src.name.substringAfterLast('.', "")
                        val base = if (ext.isEmpty()) safe else if (safe.endsWith(".$ext")) safe else "$safe.$ext"
                        val dst = File(src.parentFile, base)
                        if (dst.exists()) {
                            result.error("rename", "يوجد ملف بنفس الاسم", null)
                            return@setMethodCallHandler
                        }
                        try {
                            if (!src.renameTo(dst)) throw IllegalStateException("تعذر إعادة التسمية")
                            result.success(dst.absolutePath)
                        } catch (e: Exception) {
                            result.error("rename", e.message ?: "تعذر إعادة التسمية", null)
                        }
                    }
                    "mediaInfo" -> {
                        val p = call.argument<String>("path")
                        if (p == null || !File(p).exists()) result.error("info", "الملف غير موجود", null)
                        else result.success(MediaVerifier.info(File(p)))
                    }
                    "minimize" -> { moveTaskToBack(true); result.success(null) }
                    else -> result.notImplemented()
                }
            }
    }

    /** يفتح طلب استثناء من توفير الطاقة — مهم لسامسونج/هواوي/أوبو حتى لا يوقف التسجيل. */
    private fun requestingBattery(result: MethodChannel.Result) {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                result.success(true)
                return
            }
            val i = Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            @Suppress("DEPRECATION")
            startActivityForResult(i, batteryCode)
            result.success(false)
        } catch (e: Exception) {
            result.error("battery", e.message, null)
        }
    }

    private fun openFolder(result: MethodChannel.Result) {
        if (folderResult != null) {
            result.error("busy", "اختيار المجلد مفتوح بالفعل", null)
            return
        }
        folderResult = result
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            }
            @Suppress("DEPRECATION")
            startActivityForResult(i, folderCode)
        } catch (e: Exception) {
            folderResult = null
            result.error("folder", e.message ?: "تعذر فتح مدير المجلدات", null)
        }
    }

    private fun openPicker(result: MethodChannel.Result) {
        if (pickResult != null) {
            result.error("busy", "اختيار الملف مفتوح بالفعل", null)
            return
        }
        pickResult = result
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*", "application/octet-stream", "application/x-matroska"))
            }
            @Suppress("DEPRECATION")
            startActivityForResult(i, pickCode)
        } catch (e: Exception) {
            pickResult = null
            result.error("pick", e.message ?: "تعذر فتح مدير الملفات", null)
        }
    }

    @Suppress("DEPRECATION")
    private fun handlePicked(uri: Uri?) {
        val r = pickResult
        pickResult = null
        if (uri == null) {
            r?.success(null)
            return
        }
        Thread {
            try {
                val name = queryName(uri) ?: "imported_${System.currentTimeMillis()}.mp4"
                val safe = name.replace(Regex("[\\/:*?\"<>|]"), "_")
                val out = File(cacheDir, "import_${System.currentTimeMillis()}_$safe")
                contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("تعذر قراءة الملف")
                runOnUiThread {
                    r?.success(hashMapOf("path" to out.absolutePath, "name" to safe, "size" to out.length()))
                }
            } catch (e: Exception) {
                runOnUiThread { r?.error("pick", e.message ?: "تعذر قراءة الملف", null) }
            }
        }.start()
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
            }
        } catch (_: Exception) {}
        return name
    }

    private fun status(): Map<String, Any?> = hashMapOf(
        "recording" to RecorderService.recording,
        "finalizing" to RecorderService.finalizing,
        "paused" to RecorderService.paused,
        "muted" to RecorderService.muted,
        "camera" to RecorderService.cameraOn,
        "deviceAudio" to RecorderService.deviceAudio,
        "deviceAudioAvailable" to RecorderService.deviceAudioAvailable,
        "micAvailable" to RecorderService.micAvailable,
        "mode" to RecorderService.mode,
        "elapsed" to RecorderService.elapsedMs(),
        "error" to RecorderService.error,
        "current" to RecorderService.current,
        "lastSaved" to RecorderService.lastSaved,
        "overlay" to (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)),
        "controlsPolicy" to (getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
            .getString("controls_policy", "paused") ?: "paused"),
        "cameraShape" to (getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
            .getString("cam_shape", "rect") ?: "rect"),
        "folderName" to FolderSaver.folderLabel(this),
        "borderColor" to (getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
            .getInt("border_color", 0xFFFFFFFF.toInt()))
    )

    private fun cameraPreview(args: Map<String, Any?>, result: MethodChannel.Result) {
        try {
            val show = args["show"] as? Boolean ?: false
            if (RecorderService.recording) { result.success(false); return }
            if (show) {
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    result.success(false); return
                }
                if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                    result.success(false); return
                }
                if (previewCamera == null) previewCamera = CameraOverlay(applicationContext)
                previewCamera?.applyBorderColor(
                    getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
                        .getInt("border_color", 0xFFFFFFFF.toInt())
                )
                previewCamera?.show()
                result.success(previewCamera?.isVisible == true)
                return
            } else {
                previewCamera?.hide()
            }
            result.success(true)
        } catch (e: Exception) {
            result.success(false)
        }
    }

    private fun startRecording(args: Map<String, Any?>, result: MethodChannel.Result) {
        if (RecorderService.recording) { result.success(true); return }
        if (pending != null) { result.error("busy", "الطلب قيد التنفيذ", null); return }
        val audioMode = args["mode"] == "audio"
        cfg = args
        (args["borderColor"] as? Number)?.toInt()?.let { color ->
            getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE)
                .edit().putInt("border_color", color).apply()
        }
        pending = result
        previewCamera?.hide()
        RecorderService.error = null
        RecorderService.lastSaved = null
        RecorderService.onStarted = { err ->
            RecorderService.onStarted = null
            val r = pending
            pending = null
            if (r != null) {
                if (err == null) r.success(true) else r.error("start", err, null)
            }
        }
        if (audioMode) {
            launchService(null, RESULT_OK)
        } else {
            try {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                // يفرض مشاركة الشاشة كاملة بدل خيار «تطبيق واحد» في أندرويد 14+
                // (هو سبب عدم ظهور التطبيقات الأخرى في التسجيل).
                val intent = if (Build.VERSION.SDK_INT >= 34) {
                    mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    @Suppress("DEPRECATION")
                    mgr.createScreenCaptureIntent()
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, reqCode)
            } catch (e: Exception) {
                pending = null
                RecorderService.onStarted = null
                result.error("start", e.message, null)
            }
        }
    }

    private fun launchService(data: Intent?, resultCode: Int) {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val i = Intent(this, RecorderService::class.java)
            .setAction("START")
            .putExtra("mode", cfg["mode"] as? String ?: "screen")
            .putExtra("code", resultCode)
            .putExtra("data", data)
            .putExtra("w", dm.widthPixels)
            .putExtra("h", dm.heightPixels)
            .putExtra("dpi", dm.densityDpi)
            .putExtra("audio", cfg["audio"] as? Boolean ?: true)
            .putExtra("camera", cfg["camera"] as? Boolean ?: false)
            .putExtra("height", (cfg["height"] as? Number)?.toInt() ?: 1080)
            .putExtra("fps", (cfg["fps"] as? Number)?.toInt() ?: 30)
            .putExtra("bitrate", (cfg["bitrate"] as? Number)?.toInt() ?: 8_000_000)
            .putExtra("audioBitrate", (cfg["audioBitrate"] as? Number)?.toInt() ?: 128_000)
            .putExtra("sampleRate", (cfg["sampleRate"] as? Number)?.toInt() ?: 44_100)
            .putExtra("channels", (cfg["channels"] as? Number)?.toInt() ?: 1)
            .putExtra("autoGallery", cfg["autoGallery"] as? Boolean ?: false)
            .putExtra("deviceAudio", cfg["deviceAudio"] as? Boolean ?: false)
            .putExtra("folderSave", cfg["folderSave"] as? Boolean ?: false)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            RecorderService.onStarted = null
            val r = pending
            pending = null
            r?.error("start", e.message, null)
        }
    }

    private fun stopRecording(result: MethodChannel.Result) {
        val svc = RecorderService.instance
        if (svc == null || !RecorderService.recording) {
            result.error("stop", RecorderService.error ?: "لا يوجد تسجيل جارٍ", null)
            return
        }
        svc.stopRecording { path, err ->
            if (path != null) result.success(path) else result.error("stop", err ?: "تعذر إنهاء التسجيل", null)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == folderCode) {
            val r = folderResult
            folderResult = null
            if (resultCode == RESULT_OK && data?.data != null) {
                val uri = data.data!!
                try {
                    FolderSaver.setFolder(this, uri, null)
                    r?.success(hashMapOf("name" to FolderSaver.folderLabel(this), "uri" to uri.toString()))
                } catch (e: Exception) {
                    r?.error("folder", e.message ?: "تعذر استخدام المجلد", null)
                }
            } else {
                r?.success(null)
            }
            return
        }
        if (requestCode == pickCode) {
            handlePicked(if (resultCode == RESULT_OK) data?.data else null)
            return
        }
        if (requestCode != reqCode) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        if (resultCode != RESULT_OK || data == null) {
            val r = pending
            pending = null
            RecorderService.onStarted = null
            r?.success(false)
            return
        }
        launchService(data, resultCode)
    }

    override fun onResume() {
        super.onResume()
        val r = pending
        if (r != null && RecorderService.recording) {
            pending = null
            RecorderService.onStarted = null
            r.success(true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        try { RecorderService.instance?.onConfigurationChanged() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        previewCamera?.hide()
        previewCamera = null
        super.onDestroy()
    }

    private fun gallery(args: Map<String, Any?>, result: MethodChannel.Result) {
        val path = args["path"] as? String
        val isAudio = args["audio"] as? Boolean ?: false
        if (path == null) {
            result.error("gallery", "مسار غير صالح", null)
            return
        }
        Thread {
            try {
                GallerySaver.save(applicationContext, File(path), isAudio)
                runOnUiThread { result.success(true) }
            } catch (e: Exception) {
                runOnUiThread { result.error("gallery", e.message ?: "تعذر الحفظ في المعرض", null) }
            }
        }.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

}
