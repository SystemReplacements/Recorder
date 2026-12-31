package org.sysreplace.recorder

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.ui.text.style.TextAlign
import org.sysreplace.common.SRSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.IconButton
import androidx.compose.runtime.saveable.rememberSaveable
import org.sysreplace.common.PrefChoice
import org.sysreplace.common.PrefSwitch
import org.sysreplace.common.Release
import org.sysreplace.common.SRActivity
import org.sysreplace.common.SettingsScreen
import org.sysreplace.common.SettingsSection
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.sysreplace.common.SRAppTheme
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : SRActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        setContent { SRAppTheme { App() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** The Quick Settings tile opens the app to start a screen recording: Android asks for it in a window. */
    private fun handle(i: Intent?) {
        if (i?.action == ACTION_SCREEN && Build.VERSION.SDK_INT >= 29) { ScreenService.request.value = true; i.action = null }
    }

    companion object { const val ACTION_SCREEN = "org.sysreplace.recorder.SCREEN" }
}

/** Empty until the first public release; entries start from then on. */
private val CHANGELOG = emptyList<Release>()

@Composable
private fun App() {
    var settings by rememberSaveable { mutableStateOf(false) }
    // The recorder screen stays composed underneath, so playback isn't cut off by opening settings.
    RecorderScreen { settings = true }
    if (settings) SettingsScreen("Recorder", CHANGELOG, onBack = { settings = false }, dataSummary = "Deletes all your recordings and settings") {
        SettingsSection("Recording", "Quality, stereo, microphone mode") {
            PrefChoice("rec_quality", "standard", "Quality", listOf(
                "low" to "Low · 64 kbps, smallest files", "standard" to "Standard · 128 kbps", "high" to "High · 256 kbps"))
            PrefSwitch("rec_stereo", false, "Stereo", "Uses both microphones if the phone has them")
            PrefChoice("rec_source", "mic", "Microphone mode", listOf(
                "mic" to "Normal", "voice" to "Voice (reduces noise and echo)", "raw" to "Unprocessed (music, sounds)"))
            Text("Changes apply to the next recording.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (Build.VERSION.SDK_INT >= 29) SettingsSection("Screen recording", "Quality, smoothness, sound") {
            PrefChoice("scr_quality", "standard", "Quality", listOf(
                "standard" to "Standard · 720p, smaller files", "high" to "High · 1080p"))
            PrefChoice("scr_fps", "30", "Smoothness", listOf("30" to "30 frames a second", "60" to "60 frames a second (games, scrolling)"))
            PrefSwitch("scr_mic", ScreenService.micOn(), "Record the microphone", "Your voice and the sound around you")
            PrefSwitch("scr_system", ScreenService.systemOn(), "Record system sounds",
                "Sound from apps, videos and games. Calls and apps that don't allow it stay silent.")
        }
    }
}

private fun fmt(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecorderScreen(openSettings: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val request by ScreenService.request.collectAsState()
    LaunchedEffect(request) { if (request) tab = 1 }
    Scaffold(topBar = {
        Column {
            TopAppBar(title = { Text("Recorder") }, actions = {
                IconButton(onClick = openSettings) { Icon(Icons.Outlined.Settings, "Settings") }
            })
            PrimaryTabRow(selectedTabIndex = tab) {
                val dim = MaterialTheme.colorScheme.onSurfaceVariant
                Tab(tab == 0, { tab = 0 }, text = { Text("Sound") }, unselectedContentColor = dim)
                Tab(tab == 1, { tab = 1 }, text = { Text("Screen") }, unselectedContentColor = dim)
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (tab == 0) SoundTab()
            else if (Build.VERSION.SDK_INT >= 29) ScreenTab()
            else Text("Screen recording needs Android 10 or newer.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SoundTab() {
    val ctx = LocalContext.current
    val state by RecorderService.state.collectAsState()
    val saved by RecorderService.saved.collectAsState()
    var files by remember { mutableStateOf(listOf<File>()) }
    // Lengths are read once per file in the background, not on every redraw (it opens the file).
    val lengths = remember { mutableStateMapOf<String, String>() }
    var reloads by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<File?>(null) }
    var toDelete by remember { mutableStateOf<File?>(null) }
    val player = remember { arrayOfNulls<MediaPlayer>(1) }

    fun reload() { reloads++ }
    LaunchedEffect(saved, reloads) {
        // The file still being recorded is left out: it can't be played yet and mustn't be deleted.
        val live = RecorderService.state.value.path
        val list = withContext(Dispatchers.IO) {
            RecorderService.recordingsDir(ctx).listFiles { f -> f.extension == "m4a" && f.path != live }.orEmpty().sortedByDescending { it.lastModified() }
        }
        files = list
        list.forEach { f -> if (f.path !in lengths) lengths[f.path] = withContext(Dispatchers.IO) { duration(f) } }
    }
    // Also hidden if the list was loaded before that recording started.
    val shown = files.filter { it.path != state.path }
    DisposableEffect(Unit) { onDispose { player[0]?.release() } }

    fun start() = ContextCompat.startForegroundService(ctx, Intent(ctx, RecorderService::class.java))
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.RECORD_AUDIO] == true) start()
    }
    fun toggle() {
        if (state.recording) {
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
        } else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            permLauncher.launch(perms.toTypedArray())
        }
    }
    fun play(f: File) {
        player[0]?.release(); player[0] = null
        if (playing == f) { playing = null; return }
        // A broken or unfinished file throws here; that must not crash the app.
        val mp = MediaPlayer()
        runCatching { mp.setDataSource(f.absolutePath); mp.prepare(); mp.start() }.onFailure {
            mp.release(); playing = null
            Toast.makeText(ctx, "Can't play this recording", Toast.LENGTH_SHORT).show()
            return
        }
        mp.setOnCompletionListener { playing = null }
        player[0] = mp
        playing = f
    }

    run {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                RecordingClock(state.recording, state.startedAt)
                Spacer(Modifier.height(20.dp))
                Surface(onClick = ::toggle, shape = CircleShape, color = Color(0xFFD32F2F), modifier = Modifier.size(84.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(if (state.recording) Icons.Default.Stop else Icons.Default.Mic, if (state.recording) "Stop" else "Record",
                            tint = Color.White, modifier = Modifier.size(40.dp))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(state.error ?: if (state.recording) "Recording – keeps going with the screen off" else "Tap to record",
                    color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider()
            LazyColumn(Modifier.weight(1f)) {
                if (shown.isEmpty()) item { Text("No recordings yet.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(shown, key = { it.path }) { f ->
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(f.nameWithoutExtension, fontWeight = FontWeight.Bold)
                            Text("${lengths[f.path] ?: "--:--"} · ${DATE.format(Date(f.lastModified()))}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { play(f) }) { Icon(if (playing == f) Icons.Default.Stop else Icons.Default.PlayArrow, "Play") }
                        IconButton(onClick = { toDelete = f }) { Icon(Icons.Default.Delete, "Delete") }
                    }
                }
            }
        }
    }
    toDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete recording?") },
            text = { Text(f.nameWithoutExtension) },
            confirmButton = { TextButton(onClick = { if (playing == f) play(f); f.delete(); toDelete = null; reload() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

/** The running time; only this redraws while recording, not the whole screen. */
@Composable
private fun RecordingClock(recording: Boolean, startedAt: Long) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(recording) { while (recording) { now = SystemClock.elapsedRealtime(); delay(250) } }
    Text(if (recording) fmt(now - startedAt) else "00:00", fontSize = 56.sp, fontWeight = FontWeight.Light)
}

private val DATE: DateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

private fun duration(f: File): String {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(f.absolutePath)
        fmt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong())
    } catch (e: Exception) {
        "--:--"
    } finally {
        r.release()
    }
}

private data class Clip(val uri: Uri, val name: String, val date: Long, val length: String)

/** This app's screen recordings in Movies/Screen recordings (Android lists an app its own videos without asking). */
@RequiresApi(29)
private fun screenClips(ctx: Context): List<Clip> {
    val base = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val cols = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.DURATION)
    val out = mutableListOf<Clip>()
    runCatching {
        ctx.contentResolver.query(base, cols, "${MediaStore.Video.Media.RELATIVE_PATH} = ?", arrayOf(ScreenService.DIR + "/"),
            "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(base, c.getLong(0))
                var ms = c.getLong(3)
                // Android fills in the length a moment after a video is saved.
                if (ms <= 0) ms = runCatching {
                    val r = MediaMetadataRetriever()
                    try { r.setDataSource(ctx, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L } finally { r.release() }
                }.getOrDefault(0L)
                out += Clip(uri, c.getString(1).substringBeforeLast('.'), c.getLong(2) * 1000, if (ms > 0) fmt(ms) else "--:--")
            }
        }
    }
    return out
}

@RequiresApi(29)
@Composable
private fun ScreenTab() {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val state by ScreenService.state.collectAsState()
    val saved by ScreenService.saved.collectAsState()
    val request by ScreenService.request.collectAsState()
    var clips by remember { mutableStateOf(listOf<Clip>()) }
    var reloads by remember { mutableIntStateOf(0) }
    var toDelete by remember { mutableStateOf<Clip?>(null) }
    var fromTile by remember { mutableStateOf(false) }
    var tileAdded by remember { mutableStateOf(SRSettings.bool("scr_tile_added", false)) }
    LaunchedEffect(saved, reloads) { clips = withContext(Dispatchers.IO) { screenClips(ctx) } }

    val mpm = remember { ctx.getSystemService(MediaProjectionManager::class.java) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ScreenService::class.java).setAction(ScreenService.ACTION_START)
                .putExtra(ScreenService.EXTRA_CODE, r.resultCode).putExtra(ScreenService.EXTRA_DATA, data))
            // Started from Quick Settings: back to what the user was doing, which is what they want recorded.
            if (fromTile) activity?.moveTaskToBack(true)
        }
        fromTile = false
    }
    // Both kinds of sound need the microphone permission; without it the video is still recorded, just silent.
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { consent.launch(mpm.createScreenCaptureIntent()) }
    fun start() {
        // Checked before asking Android, so the screen permission isn't granted just to be thrown away.
        if (ScreenService.saving.value) { Toast.makeText(ctx, ScreenService.SAVING, Toast.LENGTH_SHORT).show(); return }
        if ((ScreenService.micOn() || ScreenService.systemOn()) &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) micPerm.launch(Manifest.permission.RECORD_AUDIO)
        else consent.launch(mpm.createScreenCaptureIntent())
    }
    LaunchedEffect(request) {
        if (request) {
            ScreenService.request.value = false
            if (!ScreenService.state.value.recording) { fromTile = true; start() }
        }
    }
    fun toggle() {
        if (state.recording) ctx.startService(Intent(ctx, ScreenService::class.java).setAction(ScreenService.ACTION_STOP)) else start()
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            RecordingClock(state.recording, state.startedAt)
            Spacer(Modifier.height(20.dp))
            Surface(onClick = ::toggle, shape = CircleShape, color = Color(0xFFD32F2F), modifier = Modifier.size(84.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(if (state.recording) Icons.Default.Stop else Icons.Default.Videocam, if (state.recording) "Stop" else "Record the screen",
                        tint = Color.White, modifier = Modifier.size(40.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(state.error ?: if (state.recording) "Recording the screen – stop here or with the Screen record tile" else "Tap to record the screen",
                Modifier.padding(horizontal = 24.dp), textAlign = TextAlign.Center,
                color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (Build.VERSION.SDK_INT >= 33 && !tileAdded && !state.recording) {
                TextButton(onClick = {
                    ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
                        ComponentName(ctx, ScreenTile::class.java), "Screen record",
                        android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_tile_screen), ctx.mainExecutor,
                    ) { res ->
                        if (res == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED || res == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            tileAdded = true; SRSettings.set("scr_tile_added", true)
                        }
                    }
                }) { Text("Add Screen record to Quick Settings") }
            }
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f)) {
            if (clips.isEmpty()) item {
                Text("No screen recordings yet. They're saved in Movies/Screen recordings, where your gallery finds them.",
                    Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(clips, key = { it.uri.toString() }) { c ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(c.name, fontWeight = FontWeight.Bold)
                        Text("${c.length} · ${DATE.format(Date(c.date))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    }) { Icon(Icons.Default.PlayArrow, "Play") }
                    IconButton(onClick = { toDelete = c }) { Icon(Icons.Default.Delete, "Delete") }
                }
            }
        }
    }
    toDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete screen recording?") },
            text = { Text(c.name) },
            confirmButton = { TextButton(onClick = { runCatching { ctx.contentResolver.delete(c.uri, null, null) }; toDelete = null; reloads++ }) {
                Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}
