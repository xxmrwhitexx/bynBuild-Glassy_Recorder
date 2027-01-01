package com.glass.recorder

import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.os.Bundle
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.concurrent.thread

@SuppressLint("MissingPermission")
class Engine(
    fd: FileDescriptor, private val projection: MediaProjection,
    w: Int, h: Int, dpi: Int, fps: Int, mic: Boolean, internal: Boolean
) {
    private val rate = 44100
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val video = MediaCodec.createEncoderByType("video/avc")
    private var audio: MediaCodec? = null
    private val records = mutableListOf<AudioRecord>()
    private var display: VirtualDisplay? = null
    private val threads = mutableListOf<Thread>()
    @Volatile private var running = true
    @Volatile private var paused = false
    private var started = false
    private var gotKey = false
    private var tracks = 0
    private var videoTrack = -1
    private var audioTrack = -1
    private val t0 = System.nanoTime() / 1000
    private var pausedUs = 0L
    private var pauseAt = 0L
    private val last = longArrayOf(-1, -1)

    init {
        val f = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (w * h * fps * 0.12).toInt())
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        video.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = video.createInputSurface()
        video.start()

        val format = AudioFormat.Builder().setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        if (mic) records += AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format).setBufferSizeInBytes(32768).build()
        if (internal) {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            records += AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format).setBufferSizeInBytes(32768).build()
        }
        if (records.isNotEmpty()) {
            val a = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
            audio = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                configure(a, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start()
            }
        }
        display = projection.createVirtualDisplay(
            "glass", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )
        threads += thread { videoLoop() }
        if (audio != null) threads += thread { audioLoop() }
    }

    private fun videoLoop() {
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            val i = video.dequeueOutputBuffer(info, 10_000)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) videoTrack = add(video.outputFormat)
            else if (i >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0)
                    write(videoTrack, video.getOutputBuffer(i)!!, info, true)
                video.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else if (!running && ++idle > 100) break
        }
    }

    private fun audioLoop() {
        val codec = audio!!
        val info = MediaCodec.BufferInfo()
        val mix = ShortArray(2048)
        val tmp = ShortArray(2048)
        records.forEach { it.startRecording() }
        while (running) {
            mix.fill(0)
            var n = 0
            for (r in records) {
                val read = r.read(tmp, 0, tmp.size)
                for (j in 0 until read) mix[j] = (mix[j] + tmp[j]).coerceIn(-32768, 32767).toShort()
                n = maxOf(n, read)
            }
            if (n > 0 && !paused) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    codec.getInputBuffer(i)!!.apply { clear(); order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(mix, 0, n) }
                    codec.queueInputBuffer(i, 0, n * 2, System.nanoTime() / 1000 - n * 1_000_000L / rate, 0)
                }
            }
            while (true) {
                val o = codec.dequeueOutputBuffer(info, 0)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) audioTrack = add(codec.outputFormat)
                else if (o >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0)
                        write(audioTrack, codec.getOutputBuffer(o)!!, info, false)
                    codec.releaseOutputBuffer(o, false)
                } else break
            }
        }
    }

    @Synchronized private fun add(f: MediaFormat): Int {
        val t = muxer.addTrack(f)
        if (++tracks == if (audio != null) 2 else 1) {
            muxer.start(); started = true; param(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        return t
    }

    @Synchronized private fun write(track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo, isVideo: Boolean) {
        if (!started || paused) return
        if (!gotKey) {
            if (!isVideo || info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
            gotKey = true
        }
        val k = if (isVideo) 0 else 1
        last[k] = maxOf(info.presentationTimeUs - t0 - pausedUs, last[k] + 1)
        val out = MediaCodec.BufferInfo().apply { set(info.offset, info.size, last[k], info.flags) }
        muxer.writeSampleData(track, buf, out)
    }

    private fun param(key: String, v: Int) = video.setParameters(Bundle().apply { putInt(key, v) })

    @Synchronized fun setPaused(p: Boolean) {
        if (p == paused) return
        paused = p
        param(MediaCodec.PARAMETER_KEY_SUSPEND, if (p) 1 else 0)
        if (p) pauseAt = System.nanoTime() / 1000
        else { pausedUs += System.nanoTime() / 1000 - pauseAt; param(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
    }

    /** يعيد true إذا حُفظ ملف صالح */
    fun stop(): Boolean {
        running = false
        runCatching { video.signalEndOfInputStream() }
        threads.forEach { it.join(2000) }
        display?.release()
        records.forEach { runCatching { it.stop() }; it.release() }
        runCatching { video.stop() }; video.release()
        runCatching { audio?.stop() }; audio?.release()
        val ok = gotKey && runCatching { muxer.stop() }.isSuccess
        runCatching { muxer.release() }
        return ok
    }
}
