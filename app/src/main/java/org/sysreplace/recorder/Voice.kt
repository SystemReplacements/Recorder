package org.sysreplace.recorder

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Voice recordings. They are recorded into the app's own folder, then (Android 10+) moved to shared storage,
 * Recordings/Voice, where Files, Viewer and other apps see them. Android 8–9 keeps them in the app's folder.
 */
object Voice {
    val shared get() = Build.VERSION.SDK_INT >= 29
    val DIR: String = if (Build.VERSION.SDK_INT >= 31) "Recordings/Voice" else "Music/Voice recordings"

    /** One recording: where to open it, its name without ".m4a", when it was made and how long it is (0 = unknown). */
    data class Item(val uri: Uri, val name: String, val date: Long, val ms: Long, val file: File? = null)

    private fun base() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** Moves a finished recording to shared storage; the private file goes once the copy is complete. */
    fun publish(ctx: Context, f: File): Boolean {
        if (!shared || !f.exists() || f.length() == 0L) return false
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, f.name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, DIR)
                put(MediaStore.Audio.Media.DATE_TAKEN, f.lastModified())
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(base(), values)!!
            try {
                ctx.contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                ctx.contentResolver.delete(uri, null, null); throw e
            }
            f.delete()
        }.getOrDefault(false)
    }

    /** Recordings made before they went to shared storage (or whose move failed): moved now. [live] is still being recorded. */
    fun moveOld(ctx: Context, live: String?) {
        if (!shared) return
        RecorderService.recordingsDir(ctx).listFiles { f -> f.extension == "m4a" && f.path != live }.orEmpty().forEach { publish(ctx, it) }
    }

    /** Newest first. */
    fun list(ctx: Context, live: String?): List<Item> {
        if (!shared) return RecorderService.recordingsDir(ctx).listFiles { f -> f.extension == "m4a" && f.path != live }.orEmpty()
            .map { f -> Item(fileUri(ctx, f), f.nameWithoutExtension, f.lastModified(), 0, f) }.sortedByDescending { it.date }
        val out = ArrayList<Item>()
        runCatching {
            // When it was recorded (kept when it moved here), else when it arrived.
            ctx.contentResolver.query(base(), arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DATE_TAKEN),
                "${MediaStore.Audio.Media.RELATIVE_PATH} = ?", arrayOf("$DIR/"), null)?.use { c ->
                while (c.moveToNext()) {
                    val taken = if (c.isNull(4)) 0L else c.getLong(4)
                    out += Item(ContentUris.withAppendedId(base(), c.getLong(0)), c.getString(1).substringBeforeLast('.'),
                        if (taken > 0) taken else c.getLong(2) * 1000, c.getLong(3))
                }
            }
            out.sortByDescending { it.date }
        }
        return out
    }

    fun delete(ctx: Context, item: Item) {
        if (item.file != null) item.file.delete() else runCatching { ctx.contentResolver.delete(item.uri, null, null) }
    }

    private fun fileUri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)

    /** Plays it in Viewer (System Replacements), or else any app that plays audio. */
    fun play(ctx: Context, item: Item) = view(ctx, item.uri, "audio/mp4", item.name)

    /** Opens the recordings folder in Files (System Replacements), or else any file manager that opens folders. */
    fun showInFiles(ctx: Context) = openFolder(ctx, DIR)
}

/** Opens [uri] in Viewer when it's installed, else in any app for [type]. */
fun view(ctx: Context, uri: Uri, type: String, title: String) {
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { ctx.startActivity(Intent(i).setPackage("org.sysreplace.viewer")) }
        .recoverCatching { ctx.startActivity(Intent.createChooser(i, title)) }
        .onFailure { Toast.makeText(ctx, "No app can play this", Toast.LENGTH_SHORT).show() }
}

/** Opens the shared-storage folder [dir] (like "Movies/Screen recordings") in Files, or any file manager. */
fun openFolder(ctx: Context, dir: String) {
    val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$dir")
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
    runCatching { ctx.startActivity(Intent(i).setPackage("org.sysreplace.files")) }
        .recoverCatching { ctx.startActivity(i) }
        .onFailure { Toast.makeText(ctx, "No file manager to open $dir", Toast.LENGTH_LONG).show() }
}
