package org.sysreplace.recorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.sysreplace.common.SRSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the screen (Android's screen capture) into Movies/Screen recordings, where the gallery finds it.
 * A foreground service, so it keeps going in other apps; stopped from the app or the Quick Settings tile.
 */
@RequiresApi(29)
class ScreenService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var capture: ScreenCapture? = null
    @Volatile private var stopping = false
    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java) else intent.getParcelableExtra(EXTRA_DATA)
                start(intent.getIntExtra(EXTRA_CODE, 0), data)
            }
            else -> stop()
        }
        return START_NOT_STICKY
    }

    private fun start(code: Int, data: Intent?) {
        if (capture != null) return
        // The last video is still being written: say so instead of ignoring the tap.
        if (stopping) { _state.value = RecorderService.State(false, 0, SAVING); return }
        SRSettings.init(this)
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val mic = granted && micOn()
        val system = granted && systemOn()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ScreenService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_screen)
            .setContentTitle("Recording the screen…")
            .setUsesChronometer(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        // Android wants the service in the foreground, of this type, before it hands over the screen.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (mic || system) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(2, n, type)
        } catch (e: Exception) {
            fail("Couldn't start: ${e.message}"); return
        }

        val p = data?.let { runCatching { getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, it) }.getOrNull() }
            ?: run { fail("Android didn't allow recording the screen"); return }
        projection = p
        // Stopped by Android (the status bar's stop button, the screen locking on some phones): save what's there.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop() }
        }, Handler(Looper.getMainLooper()))

        val (sw, sh, dpi) = screen()
        val high = SRSettings.string("scr_quality", "standard") == "high"
        val fps = SRSettings.string("scr_fps", "30").toIntOrNull() ?: 30
        val caps = avc()
        val (w, h) = fit(sw, sh, if (high) 1920 else 1280, caps)
        var bitrate = (if (high) 12_000_000 else 6_000_000) * fps / 30
        caps?.bitrateRange?.let { bitrate = it.clamp(bitrate) }

        val name = "Screen " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, DIR)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        try {
            val u = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: error("no room for the file")
            uri = u
            val fd = contentResolver.openFileDescriptor(u, "rw") ?: error("can't write the file")
            pfd = fd
            val c = ScreenCapture(fd.fileDescriptor, w, h, fps, bitrate, if (system) p else null, mic)
            capture = c
            display = p.createVirtualDisplay("Recorder", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, c.surface, null, null)
            c.start()
        } catch (e: Exception) {
            fail("Couldn't start: ${e.message}")
            return
        }
        _state.value = RecorderService.State(true, SystemClock.elapsedRealtime(), null)
        tile()
    }

    /**
     * Stops and keeps the video (unless nothing was recorded). Safe to call twice: Android's onStop calls it too.
     * The encoders finish on a background thread, so the last second is written without holding up the screen.
     */
    private fun stop() {
        if (stopping) return
        stopping = true
        saving.value = true
        val c = capture
        val p = projection
        val d = display
        val fd = pfd
        val u = uri
        capture = null; projection = null; display = null; pfd = null; uri = null
        _state.value = RecorderService.State(false, 0, null)
        tile()
        Thread {
            d?.release()
            val ok = c?.finish() ?: false
            runCatching { p?.stop() }
            runCatching { fd?.close() }
            u?.let {
                if (ok) contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                else runCatching { contentResolver.delete(it, null, null) }
            }
            Handler(Looper.getMainLooper()).post {
                saving.value = false
                _saved.value = _saved.value + 1
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.start()
    }

    private fun fail(msg: String) {
        stop()
        _state.value = RecorderService.State(false, 0, msg)
    }

    private fun tile() = runCatching { TileService.requestListeningState(this, ComponentName(this, ScreenTile::class.java)) }

    override fun onDestroy() {
        if (capture != null || projection != null) stop()
        super.onDestroy()
    }

    /** The real screen size in pixels (portrait or landscape as it is now) and its density. */
    private fun screen(): Triple<Int, Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            Triple(m.widthPixels, m.heightPixels, dpi)
        }
    }

    private fun avc() = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
    }.getOrNull()

    /** The screen scaled so its long side is at most [limit], in a size the phone's video encoder takes. */
    private fun fit(w: Int, h: Int, limit: Int, caps: android.media.MediaCodecInfo.VideoCapabilities?): Pair<Int, Int> {
        var s = minOf(1f, limit.toFloat() / maxOf(w, h))
        while (true) {
            val vw = (w * s).toInt() / 16 * 16
            val vh = (h * s).toInt() / 16 * 16
            if (caps == null || s < 0.3f || runCatching { caps.isSizeSupported(vw, vh) }.getOrDefault(true)) return vw to vh
            s *= 0.9f
        }
    }

    companion object {
        private const val CHANNEL = "screen"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        /** Where the videos go: shared storage, so the gallery and Files see them. */
        val DIR = "Movies/Screen recordings"

        private val _state = MutableStateFlow(RecorderService.State(false, 0, null))
        val state: StateFlow<RecorderService.State> = _state
        private val _saved = MutableStateFlow(0)
        /** Bumps every time a video is saved, so the list refreshes. */
        val saved: StateFlow<Int> = _saved
        /** True while the last video is still being finished and saved; a new recording can't start until then. */
        val saving = MutableStateFlow(false)
        const val SAVING = "Still saving the last recording – try again in a moment"
        /** Set when the Quick Settings tile asks the app to start recording (the screen permission needs a window). */
        val request = MutableStateFlow(false)

        /** Whether screen recordings take in the microphone (on before, when "Sound" was a single choice). */
        fun micOn() = SRSettings.bool("scr_mic", SRSettings.string("scr_sound", "none") == "mic")
        /** Whether screen recordings take in the phone's own sound: apps, videos, games. */
        fun systemOn() = SRSettings.bool("scr_system", false)
    }
}
