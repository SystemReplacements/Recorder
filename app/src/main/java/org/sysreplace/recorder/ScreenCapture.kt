package org.sysreplace.recorder

import android.annotation.SuppressLint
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
import android.view.Surface
import androidx.annotation.RequiresApi
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Encodes the screen (a surface the virtual display draws on) to H.264 and, if asked, sound to AAC, into one MP4.
 * Sound can be the phone's own (Android's playback capture: media, games and other apps that allow it),
 * the microphone, or both mixed together.
 */
@RequiresApi(29)
class ScreenCapture(
    fd: FileDescriptor, w: Int, h: Int, fps: Int, bitrate: Int,
    private val playback: MediaProjection?, private val mic: Boolean,
) {
    private val video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val sound = playback != null || mic
    private var audio: MediaCodec? = null
    private var sys: AudioRecord? = null
    private var micRec: AudioRecord? = null

    private val lock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var written = false
    private var failed = false
    /** Set (under [lock]) once the muxer is stopped or released: a late drain thread must not touch it then. */
    private var closed = false
    /** Samples that came out before the muxer could start (it needs every track first). */
    private val early = ArrayList<Triple<Boolean, ByteBuffer, MediaCodec.BufferInfo>>()

    @Volatile private var running = false
    private val threads = ArrayList<Thread>()

    init {
        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // A still screen draws nothing; repeat the last frame so the video doesn't freeze or skip.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        // A phone that refuses this size or rate throws here; free the encoder and the file before passing that on.
        surface = try {
            video.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            video.createInputSurface()
        } catch (e: Exception) {
            runCatching { video.release() }; runCatching { muxer.release() }
            throw e
        }
        if (sound) {
            try {
                setUpSound()
            } catch (e: Exception) {
                release(); throw e
            }
        }
    }

    @SuppressLint("MissingPermission") // The service only asks for sound when the microphone permission is granted.
    private fun setUpSound() {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(min, CHUNK * 4) * 2
        if (playback != null) {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(playback)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            sys = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(size).setAudioPlaybackCaptureConfig(cfg).build()
                .also { check(it.state == AudioRecord.STATE_INITIALIZED) { "the phone's sound isn't available" } }
        }
        if (mic) {
            micRec = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(fmt).setBufferSizeInBytes(size).build()
                .also { check(it.state == AudioRecord.STATE_INITIALIZED) { "the microphone isn't available" } }
        }
        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 4 * 2)
        }
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
    }

    fun start() {
        running = true
        video.start()
        // Caught: once finish() gives up waiting and frees the encoder, a late call here throws, and that mustn't crash the app.
        threads += Thread({ runCatching { drain(video, true) } }, "screen-video")
        audio?.let { a ->
            a.start()
            sys?.startRecording()
            micRec?.startRecording()
            threads += Thread(::soundLoop, "screen-sound")
        }
        threads.forEach { it.start() }
    }

    /** Ends both streams, waits for the encoders to write everything, closes the file. True when the video is usable. */
    fun finish(): Boolean {
        running = false
        runCatching { video.signalEndOfInputStream() }
        threads.forEach { it.join(5_000) }
        // Stopped under the lock and marked closed, so a drain thread that outlived the wait can't write into a stopped muxer.
        val (ok, stopped) = synchronized(lock) {
            val ok = started && written && !failed
            val stopped = runCatching { if (started && !closed) muxer.stop() }.isSuccess
            closed = true
            ok to stopped
        }
        release()
        return ok && stopped
    }

    private fun release() {
        runCatching { video.stop() }; runCatching { video.release() }
        runCatching { audio?.stop() }; runCatching { audio?.release() }
        runCatching { sys?.stop() }; runCatching { sys?.release() }
        runCatching { micRec?.stop() }; runCatching { micRec?.release() }
        runCatching { surface.release() }
        synchronized(lock) { closed = true; runCatching { muxer.release() } }
    }

    /** Reads sound in chunks, mixes the phone's sound with the microphone, and feeds the AAC encoder. */
    private fun soundLoop() {
        val a = audio ?: return
        val shorts = CHUNK * 2
        val one = ShortArray(shorts)
        val two = ShortArray(shorts)
        val bytes = ByteArray(shorts * 2)
        var frames = 0L
        var base = -1L
        try {
            while (running) {
                val n = read(sys ?: micRec!!, one)
                if (n <= 0) { if (n < 0) break else continue }
                if (sys != null && micRec != null) {
                    val m = read(micRec!!, two, n, exact = true)
                    for (i in 0 until minOf(n, m)) one[i] = (one[i] + two[i]).coerceIn(-32768, 32767).toShort()
                }
                if (base < 0) base = System.nanoTime() / 1000 - n / 2 * 1_000_000L / RATE
                for (i in 0 until n) { bytes[2 * i] = one[i].toInt().toByte(); bytes[2 * i + 1] = (one[i].toInt() shr 8).toByte() }
                queue(a, bytes, n * 2, base + frames * 1_000_000L / RATE, false)
                frames += n / 2
                drain(a, false, once = true)
            }
            queue(a, bytes, 0, base.coerceAtLeast(0) + frames * 1_000_000L / RATE, true)
            drain(a, false)
        } catch (e: Exception) {
            synchronized(lock) { failed = !written }
        }
    }

    /** Reads up to [want] shorts; for the microphone after the phone's sound it waits for exactly as many, so both stay in step. */
    private fun read(r: AudioRecord, into: ShortArray, want: Int = into.size, exact: Boolean = false): Int {
        var got = 0
        while (got < want) {
            val n = r.read(into, got, want - got)
            if (n < 0) return if (got > 0) got else n
            got += n
            if (!exact) break // first source: take whatever came
        }
        return got
    }

    private fun queue(c: MediaCodec, data: ByteArray, len: Int, pts: Long, end: Boolean) {
        var i: Int
        do { i = c.dequeueInputBuffer(10_000) } while (i < 0 && (running || end))
        if (i < 0) return
        c.getInputBuffer(i)!!.apply { clear(); put(data, 0, len) }
        c.queueInputBuffer(i, 0, len, pts, if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
    }

    /** Moves encoded samples to the muxer until the stream ends (or, with [once], until nothing is ready). */
    private fun drain(c: MediaCodec, isVideo: Boolean, once: Boolean = false) {
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            val i = try { c.dequeueOutputBuffer(info, if (once) 0 else 10_000) } catch (e: Exception) { return }
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (once) return
                    // An encoder can miss the end signal (the screen never drew, the sound stalled):
                    // once stopped, give up after about 2 s with nothing coming out.
                    if (!running && ++idle > 200) return
                }
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(isVideo, c.outputFormat)
                i >= 0 -> {
                    idle = 0
                    val buf = c.getOutputBuffer(i)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) write(isVideo, buf, info)
                    c.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun addTrack(isVideo: Boolean, f: MediaFormat) = synchronized(lock) {
        if (started || closed) return@synchronized
        if (isVideo) videoTrack = muxer.addTrack(f) else audioTrack = muxer.addTrack(f)
        if (videoTrack >= 0 && (!sound || audioTrack >= 0)) {
            muxer.start()
            started = true
            for ((v, b, inf) in early) muxer.writeSampleData(if (v) videoTrack else audioTrack, b, inf)
            if (early.isNotEmpty()) written = true
            early.clear()
        }
    }

    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (closed) return@synchronized
        buf.position(info.offset); buf.limit(info.offset + info.size)
        if (started) {
            runCatching { muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, buf, info) }
                .onSuccess { written = true }
        } else if (early.size < 600) {
            val copy = ByteBuffer.allocate(info.size).put(buf).apply { flip() }
            val i = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
            early += Triple(isVideo, copy, i)
        }
    }

    companion object {
        const val RATE = 44_100
        /** Frames read and encoded at a time: about 23 ms. */
        const val CHUNK = 1024
    }
}
