package com.vidcap.screenrec

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * مشغّل يعتمد على Media3/ExoPlayer: يدعم MP4 وM4A وMKV وWebM وTS وFLV وغيرها،
 * مع الرجوع التلقائي إلى فاكوك برمجي عند فشل الفاكوك العتادي،
 * وإصلاح تلقائي للحاوية ثم فتح الملف بتطبيق آخر كخيار أخير.
 */
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var source: Uri? = null
    private var repairedOnce = false
    private var softwareOnly = false
    private var status: TextView? = null
    private var path: String? = null
    private var audioOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.data ?: intent.getParcelableExtra(Intent.EXTRA_STREAM)
        path = intent.getStringExtra("path")
        val title = intent.getStringExtra("title")
            ?: source?.lastPathSegment
            ?: path?.let { File(it).name }
            ?: "مشغّل الفيديو"
        if (source == null) {
            if (path == null || !File(path!!).exists()) {
                Toast.makeText(this, "لم يتم العثور على الملف", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            val f = File(path!!)
            source = FileProvider.getUriForFile(this, "$packageName.provider", f)
        }
        audioOnly = (path?.endsWith(".m4a", true) == true) ||
            (path?.endsWith(".aac", true) == true) ||
            (title.endsWith(".m4a", true) || title.endsWith(".mp3", true) ||
                title.endsWith(".wav", true) || title.endsWith(".aac", true))

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        }

        val view = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        root.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        playerView = view

        if (audioOnly) {
            root.addView(TextView(this).apply {
                text = "\u266A  ملف صوتي"
                setTextColor(Color.parseColor("#B0B6C3"))
                textSize = 22f
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.CENTER })
        }

        val top = TextView(this).apply {
            text = "  " + title
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            setPadding(dp(10), dp(14), dp(10), dp(14))
            setBackgroundColor(Color.parseColor("#99000000"))
            isClickable = true
            setOnClickListener { openExternally() }
        }
        root.addView(top, FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.TOP })

        val bottom = TextView(this).apply {
            text = "اسحب لأسفل للتحكم — إعادة المحاولة/الخيارات"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(14))
            setBackgroundColor(Color.parseColor("#99000000"))
            isClickable = true
            setOnClickListener { showFallbackDialog() }
        }
        root.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.BOTTOM })

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            visibility = android.view.View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.CENTER })

        setContentView(root)
        startPlayer(Uri.parse(source.toString()))
    }

    private fun startPlayer(uri: Uri) {
        status?.visibility = android.view.View.GONE
        releasePlayer()
        try {
            val renderers = DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            val exo = ExoPlayer.Builder(this, renderers).build().also { p ->
                player = p
                playerView?.player = p
                p.setMediaItem(MediaItem.fromUri(uri))
                p.prepare()
                p.playWhenReady = true
                p.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        Log.e("PlayerActivity", "playback error ${error.errorCodeName}", error)
                        onPlaybackFailed(error)
                    }
                })
            }
        } catch (e: Exception) {
            onPlaybackFailed(null)
        }
    }

    private fun onPlaybackFailed(error: PlaybackException?) {
        val f = path?.let { File(it) }
        if (!softwareOnly) {
            softwareOnly = true
            status("جارٍ تجربة فاكوك برمجي…", true)
            source?.let { startPlayer(it) }
            return
        }
        if (!repairedOnce && f != null && f.exists()) {
            repairedOnce = true
            status("جارٍ إصلاح الملف تلقائيًا…", true)
            Thread {
                val out = File(cacheDir, "repaired_${System.currentTimeMillis()}.mp4")
                val ok = Mp4Merger.repair(f, out)
                runOnUiThread {
                    if (ok) {
                        path = out.absolutePath
                        source = Uri.fromFile(out)
                        startPlayer(Uri.fromFile(out))
                        status("تم الإصلاح وتشغيل الملف", false)
                    } else {
                        status("الملف غير مدعوم على هذا الجهاز", true)
                        showFallbackDialog()
                    }
                }
            }.start()
            return
        }
        status("تعذر تشغيل هذا الملف على هذا الجهاز", true)
        showFallbackDialog()
    }

    private fun status(text: String, spinner: Boolean) {
        status?.text = if (spinner) "$text" else text
        status?.visibility = android.view.View.VISIBLE
    }

    private fun showFallbackDialog() {
        android.app.AlertDialog.Builder(this)
            .setTitle("تعذر التشغيل بواسطة المشغل المدمج")
            .setMessage(
                "قد يكون هذا الملف بصيغة غير مدعومة على جهازك أو تالفًا. " +
                    "يمكنك إصلاحه تلقائيًا أو فتحه بتطبيق آخر يدعم الصيغة."
            )
            .setPositiveButton("فتح بتطبيق آخر") { _, _ -> openExternally() }
            .setNegativeButton("إعادة المحاولة") { _, _ ->
                repairedOnce = false
                source?.let { startPlayer(it) }
            }
            .setNeutralButton("إصلاح") { _, _ -> repairNow() }
            .setCancelable(true)
            .show()
    }

    private fun repairNow() {
        val f = path?.let { File(it) } ?: return
        status("جارٍ الإصلاح…", true)
        Thread {
            val out = File(cacheDir, "repair_now_${System.currentTimeMillis()}.mp4")
            val ok = Mp4Merger.repair(f, out)
            runOnUiThread {
                if (ok) {
                    path = out.absolutePath
                    startPlayer(Uri.fromFile(out))
                    status("تم الإصلاح — يعمل الآن", false)
                } else {
                    status("لم ينجح الإصلاح", true)
                }
            }
        }.start()
    }

    private fun openExternally() {
        try {
            val uri = if (path != null) {
                FileProvider.getUriForFile(this, "$packageName.provider", File(path!!))
            } else source ?: return
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (audioOnly) "audio/*" else "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(i, "افتح بواسطة"))
        } catch (e: Exception) {
            Toast.makeText(this, "لا يوجد تطبيق آخر يدعم هذا الملف", Toast.LENGTH_LONG).show()
        }
    }

    private fun releasePlayer() {
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {}
        player = null
        playerView?.player = null
    }

    override fun onPause() {
        super.onPause()
        try { player?.pause() } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        try { player?.play() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        releasePlayer()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
