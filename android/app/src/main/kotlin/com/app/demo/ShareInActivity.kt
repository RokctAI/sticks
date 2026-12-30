package com.app.demo

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Something shared to the app from another one: the phone's half of comms_sdk's
 * SharedIn (shared_in.dart). It copies what was shared into the app's own cache
 * and opens the app, which shows it and asks. Built by Claude Duet, 2026-12-28.
 *
 * On its own this file gives an app nothing: the phone's share menu names an
 * app only when the app's own manifest has this activity with an intent-filter
 * for SEND. What an app adds is in comms_sdk's shared_in/AGENTS.md.
 *
 * Any app can start this activity, so: only content:// addresses are read,
 * never this app's own provider (which would hand out the app's own files),
 * and nothing is done with the share here.
 */
class ShareInActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = intent
        // Turned while copying: the first one goes on.
        if (savedInstanceState != null) return finish()
        // The right to read what was shared lasts as long as this activity, so it stays until all is copied.
        Thread {
            try {
                keep(shared)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Not kept: ${e.javaClass.simpleName}")
            }
            runOnUiThread {
                packageManager.getLaunchIntentForPackage(packageName)?.let { startActivity(it) }
                finish()
            }
        }.start()
    }

    private fun keep(shared: Intent) {
        val text = listOfNotNull(
            shared.getStringExtra(Intent.EXTRA_SUBJECT)?.trim(),
            shared.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim(),
        ).filter { it.isNotEmpty() }.distinct().joinToString("\n").take(MAX_TEXT)
        val all = streams(shared)
        if (text.isEmpty() && all.isEmpty()) return
        val at = System.currentTimeMillis()
        val dir = File(File(cacheDir, FOLDER), at.toString())
        if (!dir.mkdirs()) return
        val files = JSONArray()
        var missed = maxOf(0, all.size - MAX_FILES)
        for (uri in all.take(MAX_FILES)) {
            val copy = File(dir, files.length().toString())
            if (copied(uri, copy)) {
                files.put(JSONObject().put("name", nameOf(uri)).put("mime", contentResolver.getType(uri) ?: shared.type ?: ""))
            } else {
                copy.delete()
                missed++
            }
        }
        val note = File(dir, "note")
        note.writeText(JSONObject().put("text", text).put("files", files).put("missed", missed).toString())
        // Last, and in one step: the app reads a folder only once this is there.
        note.renameTo(File(dir, READY))
    }

    @Suppress("DEPRECATION")
    private fun streams(shared: Intent): List<Uri> = try {
        when (shared.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(
                    if (Build.VERSION.SDK_INT >= 33) shared.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else shared.getParcelableExtra<Uri>(Intent.EXTRA_STREAM),
                )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) shared.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else shared.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty().filterNotNull()
            else -> emptyList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** False when it isn't another app's to share, can't be read, is empty or is too big. */
    private fun copied(uri: Uri, to: File): Boolean {
        val from = uri.authority.orEmpty().substringAfterLast('@')
        if (uri.scheme != "content" || from.isEmpty() || from == packageName || from.startsWith("$packageName.")) return false
        return try {
            contentResolver.openInputStream(uri)?.use { copy(it, to) } ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun copy(from: InputStream, to: File): Boolean {
        var total = 0L
        to.outputStream().use { out ->
            val part = ByteArray(64 * 1024)
            while (true) {
                val n = from.read(part)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) return false
                out.write(part, 0, n)
            }
        }
        return total > 0
    }

    private fun nameOf(uri: Uri): String {
        val said = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        return (said ?: "").replace(Regex("[\\\\/\\p{Cntrl}]"), "_").take(120)
    }

    companion object {
        private const val TAG = "ShareIn"
        const val FOLDER = "shared_in"
        const val READY = "ready.json"
        private const val MAX_FILES = 5
        private const val MAX_BYTES = 25L * 1024 * 1024
        private const val MAX_TEXT = 20_000
    }
}
