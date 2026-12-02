package com.vidcap.screenrec

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * دمج فيديو MP4 مع صوت M4A بدون إعادة ترميز.
 * يستخدم مخزنًا مؤقتًا يتوسّع تلقائيًا: الإطارات المفتاحية في الإعدادات العالية
 * تتجاوز 2 ميجابايت، وكانت تُقتطع سابقًا فيتلف الملف ويقول المشغّل «غير مدعوم».
 */
object Mp4Merger {
    private const val TAG = "ScreenRecMux"
    private const val INITIAL = 4 * 1024 * 1024
    private const val MAX = 128 * 1024 * 1024

    fun merge(video: File, audio: File, out: File): Boolean {
        var ve: MediaExtractor? = null
        var ae: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var success = false
        try {
            ve = MediaExtractor().apply { setDataSource(video.absolutePath) }
            val vIdx = firstTrack(ve, "video/") ?: return false
            ae = MediaExtractor().apply { setDataSource(audio.absolutePath) }
            val aIdx = firstTrack(ae, "audio/") ?: return false

            val vFormat = ve.getTrackFormat(vIdx)
            val aFormat = ae.getTrackFormat(aIdx)
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vFormat)
            val aOut = muxer.addTrack(aFormat)
            muxer.start()

            ve.selectTrack(vIdx)
            ae.selectTrack(aIdx)
            copy(ve, muxer, vOut)
            copy(ae, muxer, aOut)
            muxer.stop()
            muxer.release()
            muxer = null
            success = MediaVerifier.isPlayable(out)
            if (success) MediaVerifier.verifyAudioAndVideo(out)
        } catch (e: Exception) {
            Log.e(TAG, "merge failed", e)
        } finally {
            try { ve?.release() } catch (_: Exception) {}
            try { ae?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            if (!success) out.delete()
        }
        return success
    }

    /** ينسخ ملف فيديو/صوت كما هو إلى MP4 آخر (إصلاح حاويات تالفة). */
    fun repair(source: File, out: File): Boolean {
        var ex: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            ex = MediaExtractor().apply { setDataSource(source.absolutePath) }
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val map = HashMap<Int, Int>()
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val track = muxer.addTrack(fmt)
                    map[i] = track
                    ex.selectTrack(i)
                }
            }
            if (map.isEmpty()) return false
            muxer.start()
            var capacity = INITIAL
            var buffer: ByteBuffer = ByteBuffer.allocateDirect(capacity)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val track = ex.sampleTrackIndex
                if (track < 0) break
                val outTrack = map[track] ?: break
                var size = ex.readSampleData(buffer, 0)
                if (size < 0) break
                if (size > capacity) {
                    capacity = minOf(MAX, size * 2)
                    buffer = ByteBuffer.allocateDirect(capacity)
                    size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                }
                info.offset = 0
                info.size = size
                info.presentationTimeUs = ex.sampleTime
                info.flags = ex.sampleFlags
                muxer.writeSampleData(outTrack, buffer, info)
                ex.advance()
            }
            muxer.stop()
            muxer.release()
            muxer = null
            ok = MediaVerifier.isPlayable(out)
        } catch (e: Exception) {
            Log.e(TAG, "repair failed", e)
        } finally {
            try { ex?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            if (!ok) out.delete()
        }
        return ok
    }

    private fun firstTrack(ex: MediaExtractor, prefix: String): Int? {
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return null
    }

    private fun copy(ex: MediaExtractor, muxer: MediaMuxer, track: Int) {
        var capacity = INITIAL
        var buffer: ByteBuffer = ByteBuffer.allocateDirect(capacity)
        val info = MediaCodec.BufferInfo()
        while (true) {
            var size = ex.readSampleData(buffer, 0)
            if (size < 0) break
            if (size > capacity) {
                capacity = minOf(MAX, size * 2)
                buffer = ByteBuffer.allocateDirect(capacity)
                size = ex.readSampleData(buffer, 0)
                if (size < 0) break
            }
            buffer.position(0)
            buffer.limit(size)
            info.offset = 0
            info.size = size
            info.presentationTimeUs = ex.sampleTime
            info.flags = ex.sampleFlags
            muxer.writeSampleData(track, buffer, info)
            ex.advance()
        }
    }
}

/** فحص ملفات الوسائط بدون الاعتماد على المشغّل. */
object MediaVerifier {
    private const val TAG = "ScreenRecVerify"

    fun isPlayable(f: File): Boolean {
        if (!f.exists() || f.length() < 2048) return false
        return try {
            val r = MediaMetadataRetriever()
            r.setDataSource(f.absolutePath)
            val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val hasTrack = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" ||
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            r.release()
            duration > 0 && hasTrack
        } catch (e: Exception) {
            Log.e(TAG, "verify failed ${f.name}", e)
            false
        }
    }

    /** يعيد وصف الملف (فيديو/صوت + المدة) للعرض في الواجهة. */
    fun info(f: File): Map<String, Any> {
        val out = HashMap<String, Any>()
        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(f.absolutePath)
            out["duration"] = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000L
            out["video"] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            out["audio"] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            out["width"] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            out["height"] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            r.release()
        } catch (_: Exception) {
        }
        return out
    }

    fun verifyAudioAndVideo(f: File) {
        var ex: MediaExtractor? = null
        try {
            ex = MediaExtractor().apply { setDataSource(f.absolutePath) }
            var v = 0
            var a = 0
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) v++
                if (mime.startsWith("audio/")) a++
            }
            Log.i(TAG, "merged ${f.name}: video=$v audio=$a")
        } catch (_: Exception) {
        } finally {
            try { ex?.release() } catch (_: Exception) {}
        }
    }
}
