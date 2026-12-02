package com.vidcap.screenrec

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import java.io.File
import kotlin.math.abs

/**
 * يسجّل المايكروفون + صوت وسائط الجهاز (AudioPlaybackCapture) ويخلطهما
 * ثم يرمّزهما AAC داخل ملف M4A. الكتم وإيقاف المؤقت يطبَّقان على المسارين.
 * صوت الوسائط قابل للتشغيل/الإيقاف لحظيًا دون إعادة تشغيل التسجيل.
 */
class AacAudioCapture(
    private val file: File,
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrate: Int,
    private val projection: MediaProjection? = null,
    private val micEnabled: Boolean = true,
    deviceEnabled: Boolean = true
) {
    @Volatile var paused = false
    @Volatile var muted = false
    @Volatile var deviceAudioEnabled = deviceEnabled
    @Volatile var deviceAvailable = false
        private set
    @Volatile var micAvailable = false
        private set
    @Volatile var deviceError: String? = null
        private set
    @Volatile var deviceSamples: Long = 0L
        private set
    private var devRate = sampleRate
    private var devChannels = channels
    @Volatile private var quit = false
    /** مدة تُملأ بصمت في البداية للحفاظ على تزامن الصوت عند استئناف الالتقاط. */
    @Volatile var skipMs: Long = 0L
    @Volatile var written = false
        private set
    private var thread: Thread? = null

    fun start() {
        thread = Thread { loop() }.also { it.start() }
    }

    fun stop(): Boolean {
        val t = thread ?: return written
        quit = true
        try { t.join(8000) } catch (_: InterruptedException) {}
        return written && file.exists() && file.length() > 0
    }

    private fun channelMask(): Int =
        if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO

    private fun bufferSize(): Int {
        val min = AudioRecord.getMinBufferSize(sampleRate, channelMask(), AudioFormat.ENCODING_PCM_16BIT)
        return maxOf(min * 2, 8192)
    }

    @Suppress("DEPRECATION")
    private fun makeMic(buf: Int): AudioRecord? = try {
        AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate, channelMask(),
            AudioFormat.ENCODING_PCM_16BIT, buf
        ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
    } catch (e: Exception) {
        Log.e(TAG, "mic init failed", e); null
    }

    /**
     * إنشاء AudioRecord لصوت الوسائط مع تجربة معدلات/قنوات بديلة؛
     * كثير من الأجهزة لا تدعم 44.1kHz أو أحاديًا لهذا المصدر.
     */
    private fun makeDevice(proj: MediaProjection, ignored: Int): AudioRecord? {
        if (Build.VERSION.SDK_INT < 29) {
            deviceError = "يتطلب أندرويد 10 أو أحدث"
            return null
        }
        val rates = linkedSetOf(sampleRate, 48_000, 44_100)
        val chans = linkedSetOf(channels, 1, 2)
        var last: Exception? = null
        for (rate in rates) {
            for (ch in chans) {
                val mask = if (ch == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                try {
                    val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                    if (min <= 0) continue
                    val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    val fmt = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build()
                    val rec = AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(cfg)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(maxOf(min * 2, 8192))
                        .build()
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        devRate = rate
                        devChannels = ch
                        return rec
                    }
                    rec.release()
                } catch (e: Exception) {
                    last = e
                    Log.e(TAG, "device audio init failed rate=$rate ch=$ch", e)
                }
            }
        }
        deviceError = last?.message ?: "الجهاز لا يسمح بتسجيل صوت التطبيقات"
        return null
    }

    private fun loop() {
        var mic: AudioRecord? = null
        var dev: AudioRecord? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var track = -1
        var muxerStarted = false
        try {
            val buf = bufferSize()
            if (micEnabled) mic = makeMic(buf)
            micAvailable = mic != null
            if (mic == null && !deviceAudioEnabled) {
                val projCheck = projection
                if (projCheck == null) {
                    deviceError = "لا يوجد مصدر صوت"
                }
            }
            val proj = projection
            if (proj != null && Build.VERSION.SDK_INT >= 29) {
                dev = makeDevice(proj, buf)
                deviceAvailable = dev != null
                if (dev == null) Log.e(TAG, "device audio unavailable: $deviceError")
            } else if (deviceAudioEnabled) {
                deviceError = "لم يُستلم إذن تسجيل الشاشة لصوت الوسائط"
            }
            if (mic == null && dev == null) {
                Log.e(TAG, "no audio source available")
                return
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            val micPcm = ByteArray(buf / 2)
            val devRaw = ByteArray(buf / 2)
            val devPcm = ByteArray(devRaw.size * 4)
            val mixed = ByteArray(maxOf(micPcm.size, devPcm.size))
            var frames = 0L
            mic?.startRecording()
            dev?.startRecording()
            if (skipMs > 0) {
                frames = fillSilence(codec, muxer, info, track, muxerStarted, skipMs) { t ->
                    track = t; muxerStarted = true
                }
            }

            while (!quit) {
                var len = 0
                if (mic != null) {
                    val n = mic.read(micPcm, 0, micPcm.size)
                    if (n > 0) len = n
                }
                var devLen = 0
                if (dev != null) {
                    val n = dev.read(devRaw, 0, devRaw.size)
                    // نقرأ دائمًا لتفريغ المخزن حتى عند تعطيل صوت الوسائط.
                    if (n > 0) {
                        deviceSamples += n.toLong()
                        if (deviceAudioEnabled) {
                            devLen = convert(devRaw, n, devRate, devChannels, devPcm, sampleRate, channels)
                        }
                    }
                }
                if (len <= 0 && devLen <= 0) continue
                if (paused) continue
                val size = maxOf(len, devLen)
                if (size <= 0) continue
                mix(micPcm, if (mic == null) 0 else len, devPcm, devLen, mixed, size, muted)
                val samples = size / (2 * channels)
                val pts = frames * 1_000_000L / sampleRate
                frames += samples

                drain(codec, muxer, info, track, muxerStarted) { t ->
                    track = t; muxerStarted = true
                }
                var inIdx = codec.dequeueInputBuffer(10000)
                var tries = 0
                while (inIdx < 0 && tries++ < 30 && !quit) {
                    drain(codec, muxer, info, track, muxerStarted) { t ->
                        track = t; muxerStarted = true
                    }
                    inIdx = codec.dequeueInputBuffer(10000)
                }
                if (inIdx < 0) continue
                val ib = codec.getInputBuffer(inIdx) ?: continue
                ib.clear()
                ib.put(mixed, 0, size)
                codec.queueInputBuffer(inIdx, 0, size, pts, 0)
            }

            try { mic?.stop() } catch (_: Exception) {}
            try { dev?.stop() } catch (_: Exception) {}
            val eosIdx = codec.dequeueInputBuffer(20000)
            if (eosIdx >= 0) {
                codec.queueInputBuffer(
                    eosIdx, 0, 0, frames * 1_000_000L / sampleRate,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            var guard = 0
            while (guard++ < 300) {
                val idx = codec.dequeueOutputBuffer(info, 20000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (idx >= 0) {
                    val ob = codec.getOutputBuffer(idx)
                    if (ob != null && info.size > 0 && muxerStarted &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        muxer.writeSampleData(track, ob, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            written = muxerStarted && file.exists() && file.length() > 0
        } catch (e: Exception) {
            Log.e(TAG, "audio capture failed", e)
        } finally {
            try { mic?.stop() } catch (_: Exception) {}
            try { mic?.release() } catch (_: Exception) {}
            try { dev?.stop() } catch (_: Exception) {}
            try { dev?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (e: Exception) { Log.e(TAG, "muxer stop", e); written = false }
            }
            try { muxer?.release() } catch (_: Exception) {}
            if (!written) file.delete()
        }
    }

    /** يضيف صمتًا بمدة محددة قبل بدء الالتقاط (بعد إعادة تهيئة المسار). */
    private inline fun fillSilence(
        codec: MediaCodec,
        muxer: MediaMuxer?,
        info: MediaCodec.BufferInfo,
        track: Int,
        started: Boolean,
        durationMs: Long,
        onFormat: (Int) -> Unit
    ): Long {
        var frames = 0L
        if (durationMs <= 0) return 0
        val chunk = (sampleRate / 10).coerceAtLeast(441)
        val pcm = ByteArray(chunk * 2 * channels)
        var currentTrack = track
        var muxerStarted = started
        var remaining = durationMs
        while (remaining > 0 && !quit) {
            val samples = minOf(chunk.toLong(), remaining * sampleRate / 1000).toInt().coerceAtLeast(1)
            val size = samples * 2 * channels
            drain(codec, muxer, info, currentTrack, muxerStarted) { t ->
                currentTrack = t; muxerStarted = true
            }
            val inIdx = codec.dequeueInputBuffer(10000)
            if (inIdx >= 0) {
                val ib = codec.getInputBuffer(inIdx) ?: continue
                ib.clear()
                ib.put(pcm, 0, size)
                codec.queueInputBuffer(inIdx, 0, size, frames * 1_000_000L / sampleRate, 0)
                frames += samples
            }
            remaining -= 100
        }
        return frames
    }

    /** يحوّل PCM إلى معدل/قنوات المخرج المطلوب (بأقرب عينة). */
    private fun convert(
        src: ByteArray, srcLen: Int, srcRate: Int, srcCh: Int,
        dst: ByteArray, dstRate: Int, dstCh: Int
    ): Int {
        if (srcLen <= 1) return 0
        val srcFrames = srcLen / (2 * srcCh)
        if (srcFrames <= 0) return 0
        val dstFrames = (srcFrames.toLong() * dstRate / srcRate).toInt().coerceAtLeast(1)
        var out = 0
        for (i in 0 until dstFrames) {
            val srcIndex = (i.toLong() * srcRate / dstRate).toInt().coerceAtMost(srcFrames - 1)
            for (c in 0 until dstCh) {
                val sc = if (c < srcCh) c else srcCh - 1
                val idx = (srcIndex * srcCh + sc) * 2
                if (idx + 1 >= srcLen) continue
                val v = sample(src, idx)
                if (out + 1 >= dst.size) return out
                dst[out] = (v and 0xFF).toByte()
                dst[out + 1] = ((v shr 8) and 0xFF).toByte()
                out += 2
            }
        }
        return out
    }

    /** يمزج عينات 16-bit مع منع التشبع. */
    private fun mix(mic: ByteArray, micLen: Int, dev: ByteArray, devLen: Int, out: ByteArray, size: Int, mutedAll: Boolean) {
        if (mutedAll) {
            java.util.Arrays.fill(out, 0, size, 0.toByte())
            return
        }
        for (i in 0 until size - 1 step 2) {
            val a = if (i < micLen - 1) sample(mic, i) else 0
            val b = if (i < devLen - 1) sample(dev, i) else 0
            val s = (a + b).coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
        }
    }

    private fun sample(b: ByteArray, i: Int): Int {
        val lo = b[i].toInt() and 0xFF
        val hi = b[i + 1].toInt()
        return (hi shl 8) or lo
    }

    private inline fun drain(
        codec: MediaCodec,
        muxer: MediaMuxer?,
        info: MediaCodec.BufferInfo,
        track: Int,
        started: Boolean,
        onFormat: (Int) -> Unit
    ) {
        while (true) {
            when (val idx = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxer != null && !started) {
                        val t = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        onFormat(t)
                    }
                }
                else -> {
                    if (idx >= 0) {
                        val ob = codec.getOutputBuffer(idx)
                        if (ob != null && info.size > 0 && started &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            muxer?.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(idx, false)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "ScreenRecAudio"
    }
}
