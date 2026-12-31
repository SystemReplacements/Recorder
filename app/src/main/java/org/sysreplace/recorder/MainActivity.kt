package org.sysreplace.recorder

import android.Manifest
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
        setContent { SRAppTheme { App() } }
    }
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
    }
}

private fun fmt(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecorderScreen(openSettings: () -> Unit) {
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
        val list = withContext(Dispatchers.IO) {
            RecorderService.recordingsDir(ctx).listFiles { f -> f.extension == "m4a" }.orEmpty().sortedByDescending { it.lastModified() }
        }
        files = list
        list.forEach { f -> if (f.path !in lengths) lengths[f.path] = withContext(Dispatchers.IO) { duration(f) } }
    }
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
        player[0] = MediaPlayer().apply {
            setDataSource(f.absolutePath); prepare(); start()
            setOnCompletionListener { playing = null }
        }
        playing = f
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Recorder") }, actions = {
            IconButton(onClick = openSettings) { Icon(Icons.Outlined.Settings, "Settings") }
        })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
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
                if (files.isEmpty()) item { Text("No recordings yet.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(files, key = { it.path }) { f ->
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
