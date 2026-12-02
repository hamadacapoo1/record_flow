package com.vidcap.screenrec

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/** يدمج عدة ملفات M4A متتالية في ملف واحد بدون إعادة ترميز. */
object AudioConcatenator {
    private const val TAG = "ScreenRecAudioJoin"

    fun concat(parts: List<File>, out: File): Boolean {
        val existing = parts.filter { it.exists() && it.length() > 0 }
        if (existing.isEmpty()) return false
        if (existing.size == 1) {
            return try { existing.first().copyTo(out, overwrite = true).length() > 0 } catch (_: Exception) { false }
        }
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            val first = MediaExtractor().apply { setDataSource(existing.first().absolutePath) }
            var aIdx = -1
            for (i in 0 until first.trackCount) {
                val mime = first.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { aIdx = i; break }
            }
            if (aIdx < 0) { first.release(); return false }
            val format = first.getTrackFormat(aIdx)
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            first.release()

            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val track = muxer.addTrack(format)
            muxer.start()
            var frames = 0L
            val info = MediaCodec.BufferInfo()
            var capacity = 4 * 1024 * 1024
            var buffer: ByteBuffer = ByteBuffer.allocateDirect(capacity)
            for ((index, part) in existing.withIndex()) {
                val ex = MediaExtractor().apply { setDataSource(part.absolutePath) }
                var trackIndex = -1
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) { trackIndex = i; break }
                }
                if (trackIndex < 0) { ex.release(); continue }
                ex.selectTrack(trackIndex)
                var lastUs = 0L
                while (true) {
                    var size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                    if (size > capacity) {
                        capacity = size * 2
                        buffer = ByteBuffer.allocateDirect(capacity)
                        size = ex.readSampleData(buffer, 0)
                        if (size < 0) break
                    }
                    buffer.position(0)
                    buffer.limit(size)
                    val pts = ex.sampleTime + frames
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = pts
                    info.flags = ex.sampleFlags
                    muxer.writeSampleData(track, buffer, info)
                    lastUs = pts
                    ex.advance()
                }
                ex.release()
                // نهاية الجزء = آخر طابع زمني + مدة عينة AAC (1024 عينة).
                frames = lastUs + 1024L * 1_000_000L / sampleRate
                if (index < existing.size - 1) frames += 20_000L
            }
            muxer.stop()
            muxer.release()
            muxer = null
            ok = out.exists() && out.length() > 0
        } catch (e: Exception) {
            Log.e(TAG, "concat failed", e)
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            if (!ok) out.delete()
        }
        return ok
    }
}
