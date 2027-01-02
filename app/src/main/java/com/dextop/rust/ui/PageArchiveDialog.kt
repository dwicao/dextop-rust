package com.dextop.rust.ui

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.RustCore
import com.dextop.rust.data.DownloadRangePlanner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Single-HTML offline page archiver backed by pure-Rust `archive.saveSingleHtml`
 * (clean-room `Y2Z/monolith`, 0BSD). Inlines CSS, favicon, and images as data URIs
 * into one self-contained `.html` file in `Downloads/DextopArchives/`.
 */
object PageArchiveDialog {

    fun show(
        activity: BrowserActivity,
        scope: CoroutineScope,
        pageUrl: String,
        pageTitle: String
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!pageUrl.startsWith("http://", true) && !pageUrl.startsWith("https://", true)) {
            Toast.makeText(activity, "Open an HTTP/HTTPS page to archive", Toast.LENGTH_SHORT).show()
            return
        }
        if (!RustCore.available) {
            Toast.makeText(activity, "Rust core unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val ctx = activity.themeContext()
        val pad = (18 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        box.addView(TextView(ctx).apply {
            text = "Saves CSS, images & favicon into a single offline .html file.\n$pageUrl"
            textSize = 13f
        })
        val cbStripScripts = CheckBox(ctx).apply {
            text = "Strip <script> tags (recommended for offline reading)"
            isChecked = true
            setPadding(0, pad / 2, 0, 0)
        }
        box.addView(cbStripScripts)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Save Offline Single-HTML")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Archive") { _, _ ->
                val stripScripts = cbStripScripts.isChecked
                Toast.makeText(activity, "Archiving page…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            val r = RustCore.call(
                                "archive.saveSingleHtml",
                                JSONObject()
                                    .put("url", pageUrl)
                                    .put("stripScripts", stripScripts)
                            )
                            val html = r.optString("html")
                            if (html.isBlank()) error("Empty archive output")
                            val inlined = r.optInt("assetsInlined", 0)
                            val skipped = r.optInt("assetsSkipped", 0)
                            val safeBase = pageTitle
                                .ifBlank { "page" }
                                .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
                                .trim('_')
                                .take(48)
                                .ifBlank { "page" }
                            val filename = "${safeBase}_${System.currentTimeMillis() % 100_000}.html"
                            val bytes = html.toByteArray(Charsets.UTF_8)
                            saveToDownloads(activity, filename, bytes)
                            Triple(filename, bytes.size.toLong(), inlined to skipped)
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    res.onSuccess { (filename, size, counts) ->
                        val (inlined, skipped) = counts
                        Toast.makeText(
                            activity,
                            "Saved $filename (${DownloadRangePlanner.formatBytes(size)}, $inlined inlined, $skipped skipped)",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            activity,
                            "Archive failed: ${err.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    private fun saveToDownloads(activity: BrowserActivity, filename: String, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, "text/html")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DextopArchives")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = activity.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Cannot create archive file")
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: error("Cannot write archive file")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "DextopArchives"
            )
            dir.mkdirs()
            File(dir, filename).writeBytes(bytes)
        }
    }
}
