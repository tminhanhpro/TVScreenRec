package com.tvscreenrec.app

import android.hardware.display.VirtualDisplay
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
import android.os.ParcelFileDescriptor
import android.view.Surface
import kotlin.concurrent.thread

/** Video (MediaCodec H.264 từ Surface) + âm thanh hệ thống (AudioPlaybackCapture → AAC) → MP4. */
class Recorder(
    private val w: Int,
    private val h: Int,
    private var withAudio: Boolean,
    private val projection: MediaProjection
) {
    var audioError: String? = null

    private val SR = 44100
    private val lock = Any()
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var venc: MediaCodec? = null
    private var aenc: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var inputSurface: Surface? = null
    private var vTrack = -1
    private var aTrack = -1
    private var started = false
    private var firstVideoPts = -1L
    @Volatile private var running = false
    private var vThread: Thread? = null
    private var aThread: Thread? = null

    fun start(out: ParcelFileDescriptor, vd: VirtualDisplay) {
        pfd = out
        if (withAudio) {
            try { setupAudio() } catch (e: Exception) {
                audioError = e.message ?: e.javaClass.simpleName
                withAudio = false
                try { audioRecord?.release() } catch (_: Exception) {}
                try { aenc?.release() } catch (_: Exception) {}
                audioRecord = null; aenc = null
            }
        }
        muxer = MediaMuxer(out.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val ve = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        ve.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = ve.createInputSurface()
        ve.start()
        venc = ve

        running = true
        vd.setSurface(inputSurface)
        vThread = thread(name = "venc") { drainVideo() }
        if (withAudio) aThread = thread(name = "aenc") { audioLoop() }
    }

    @android.annotation.TargetApi(29)
    private fun createPlaybackRecord(minBuf: Int): AudioRecord {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SR)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        return AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(minBuf * 4)
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
    }

    private fun setupAudio() {
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = if (Build.VERSION.SDK_INT >= 29) {
            createPlaybackRecord(minBuf)
        } else {
            // Android 9: chỉ chạy được nếu app có quyền CAPTURE_AUDIO_OUTPUT (system app / box đã root)
            AudioRecord(MediaRecorder.AudioSource.REMOTE_SUBMIX, SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException(if (Build.VERSION.SDK_INT < 29) "Android 9 không cho app thường ghi âm thanh hệ thống (cần root)" else "AudioRecord không khởi tạo được")
        }
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release()
            throw IllegalStateException("Không bắt đầu ghi được âm thanh hệ thống")
        }
        audioRecord = rec

        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val ae = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        ae.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        ae.start()
        aenc = ae
    }

    private fun tryStartMuxer() {
        if (!started && vTrack >= 0 && (!withAudio || aTrack >= 0)) {
            muxer?.start(); started = true
        }
    }

    private fun drainVideo() {
        val enc = venc ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = enc.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) { vTrack = muxer!!.addTrack(enc.outputFormat); tryStartMuxer() }
                } else if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0) {
                        synchronized(lock) {
                            if (started) {
                                if (firstVideoPts < 0) firstVideoPts = info.presentationTimeUs
                                info.presentationTimeUs -= firstVideoPts
                                buf.position(info.offset); buf.limit(info.offset + info.size)
                                muxer!!.writeSampleData(vTrack, buf, info)
                            }
                        }
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } catch (_: Exception) {}
    }

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val enc = aenc ?: return
        val pcm = ByteArray(8192)
        var total = 0L
        fun pts() = total * 1_000_000L / (SR * 4L)
        try {
            while (running) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) { Thread.sleep(5); continue }
                var off = 0
                while (off < n) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val ib = enc.getInputBuffer(i)!!
                        ib.clear()
                        val len = minOf(ib.remaining(), n - off)
                        ib.put(pcm, off, len)
                        enc.queueInputBuffer(i, 0, len, pts(), 0)
                        total += len; off += len
                    }
                    drainAudio(false)
                }
            }
            var i = -1; var tries = 0
            while (i < 0 && tries < 50) { i = enc.dequeueInputBuffer(10_000); tries++; drainAudio(false) }
            if (i >= 0) enc.queueInputBuffer(i, 0, 0, pts(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainAudio(true)
        } catch (_: Exception) {
            // Lỗi âm thanh giữa chừng: vẫn cho muxer chạy với video
            synchronized(lock) { withAudio = false; tryStartMuxer() }
        }
    }

    private fun drainAudio(untilEos: Boolean) {
        val enc = aenc ?: return
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) return
                if (++idle > 100) return
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) { aTrack = muxer!!.addTrack(enc.outputFormat); tryStartMuxer() }
            } else if (idx >= 0) {
                val buf = enc.getOutputBuffer(idx)!!
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                if (info.size > 0) {
                    synchronized(lock) {
                        if (started) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            muxer!!.writeSampleData(aTrack, buf, info)
                        }
                    }
                }
                enc.releaseOutputBuffer(idx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
            }
        }
    }

    /** Gọi SAU khi VirtualDisplay đã được chuyển surface về chỗ khác. */
    fun stop() {
        running = false
        try { venc?.signalEndOfInputStream() } catch (_: Exception) {}
        try { aThread?.join(4000) } catch (_: Exception) {}
        try { vThread?.join(4000) } catch (_: Exception) {}
        release()
    }

    fun abort() { running = false; release() }

    private fun release() {
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { venc?.stop() } catch (_: Exception) {}
        try { venc?.release() } catch (_: Exception) {}
        try { aenc?.stop() } catch (_: Exception) {}
        try { aenc?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        try { synchronized(lock) { if (started) muxer?.stop() } } catch (_: Exception) {}
        try { muxer?.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        audioRecord = null; venc = null; aenc = null; muxer = null; pfd = null
    }
}
