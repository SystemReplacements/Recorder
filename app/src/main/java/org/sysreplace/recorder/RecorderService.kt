package org.sysreplace.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import org.sysreplace.common.SRSettings
import java.util.Date
import java.util.Locale

/** Foreground service so recording continues with the screen off. */
class RecorderService : Service() {
    private var recorder: MediaRecorder? = null
    private var file: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            else -> startRecording()
        }
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (recorder != null) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Recording…")
            .setUsesChronometer(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(1, n)

        val f = File(recordingsDir(this), "Recording " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) + ".m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            SRSettings.init(this)
            r.setAudioSource(when (SRSettings.string("rec_source", "mic")) {
                "voice" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                "raw" -> if (Build.VERSION.SDK_INT >= 24) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
                else -> MediaRecorder.AudioSource.MIC
            })
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            val (bitrate, rate) = when (SRSettings.string("rec_quality", "standard")) {
                "low" -> 64_000 to 22_050
                "high" -> 256_000 to 48_000
                else -> 128_000 to 44_100
            }
            r.setAudioChannels(if (SRSettings.bool("rec_stereo", false)) 2 else 1)
            r.setAudioEncodingBitRate(bitrate)
            r.setAudioSamplingRate(rate)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            _state.value = State(false, 0, "Couldn't start: ${e.message}")
            stopSelf()
            return
        }
        recorder = r
        file = f
        _state.value = State(true, SystemClock.elapsedRealtime(), null, f.absolutePath)
    }

    private fun stopRecording() {
        recorder?.let { r ->
            runCatching { r.stop() }.onFailure { file?.delete() }
            r.release()
        }
        recorder = null
        _state.value = State(false, 0, null)
        // To shared storage (Recordings/Voice), where Files and Viewer see it; off the main thread, it copies the file.
        val done = file
        val app = applicationContext
        Thread {
            done?.let { Voice.publish(app, it) }
            _saved.value = _saved.value + 1
        }.start()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (recorder != null) stopRecording()
        super.onDestroy()
    }

    /** Recorder state exposed to the UI. [path] is the file being written, which the list must not play or delete. */
    data class State(val recording: Boolean, val startedAt: Long, val error: String?, val path: String? = null)

    companion object {
        private const val CHANNEL = "rec"
        const val ACTION_STOP = "stop"
        private val _state = MutableStateFlow(State(false, 0, null))
        val state: StateFlow<State> = _state
        private val _saved = MutableStateFlow(0)
        /** Bumps every time a recording is saved, so the list refreshes. */
        val saved: StateFlow<Int> = _saved

        fun recordingsDir(ctx: Context): File = File(ctx.getExternalFilesDir(null), "Recordings").apply { mkdirs() }
    }
}
