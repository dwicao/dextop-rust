package com.dextop.rust.ui

import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.torrent.TorrentFileEntry
import com.dextop.rust.torrent.TorrentMetainfo
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** File-selection picker shown before a torrent starts downloading. */
object TorrentDialogs {

    private class TorrentFilesAdapter(
        private val files: List<TorrentFileEntry>,
        private val selectedIndices: MutableSet<Int>,
        private val onSelectionChanged: () -> Unit
    ) : RecyclerView.Adapter<TorrentFilesAdapter.FileViewHolder>() {

        inner class FileViewHolder(val checkBox: CheckBox) : RecyclerView.ViewHolder(checkBox)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
            val cb = CheckBox(parent.context).apply {
                textSize = 13f
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            return FileViewHolder(cb)
        }

        override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
            val file = files[position]
            holder.checkBox.setOnCheckedChangeListener(null)
            holder.checkBox.text = "${file.displayPath}  (${DownloadRangePlanner.formatBytes(file.length)})"
            holder.checkBox.isChecked = position in selectedIndices
            holder.checkBox.setOnCheckedChangeListener { _, isChecked ->
                val idx = holder.bindingAdapterPosition
                if (idx == RecyclerView.NO_POSITION) return@setOnCheckedChangeListener
                if (isChecked) selectedIndices.add(idx) else selectedIndices.remove(idx)
                onSelectionChanged()
            }
        }

        override fun getItemCount(): Int = files.size
    }

    fun showTorrentFilePicker(
        activity: BrowserActivity,
        metainfo: TorrentMetainfo,
        initialSelection: Set<Int>? = null,
        initialSeedAfterComplete: Boolean = false,
        onConfirm: (wantedFiles: Set<Int>, seedAfterComplete: Boolean) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val themeCtx = activity.themeContext()
        val padding = (16 * activity.resources.displayMetrics.density).toInt()
        val container = LinearLayout(themeCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val summary = TextView(themeCtx).apply {
            text = "${metainfo.files.size} files • ${DownloadRangePlanner.formatBytes(metainfo.totalLength)}"
            textSize = 13f
        }
        container.addView(summary)

        val selectedIndices = (initialSelection?.filter { it in metainfo.files.indices }?.toMutableSet()
            ?: metainfo.files.indices.toMutableSet())
        val totalLabel = TextView(themeCtx).apply { textSize = 13f }

        fun refreshTotal() {
            val total = selectedIndices.sumOf { metainfo.files[it].length }
            val trackers = metainfo.trackers.size
            totalLabel.text = buildString {
                append("Selected: ${DownloadRangePlanner.formatBytes(total)}")
                if (trackers > 0) append(" • $trackers tracker${if (trackers == 1) "" else "s"}")
                else append(" • no trackers (needs peers)")
            }
        }

        val recycler = RecyclerView(themeCtx).apply {
            layoutManager = LinearLayoutManager(themeCtx)
            setHasFixedSize(false)
            adapter = TorrentFilesAdapter(metainfo.files, selectedIndices) { refreshTotal() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (280 * activity.resources.displayMetrics.density).toInt()
            )
        }
        container.addView(recycler)
        container.addView(totalLabel)

        val seedCheck = CheckBox(themeCtx).apply {
            text = "Seed after complete (upload to others)"
            isChecked = initialSeedAfterComplete
            textSize = 13f
        }
        container.addView(seedCheck)
        refreshTotal()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(metainfo.name)
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                if (selectedIndices.isEmpty()) {
                    Toast.makeText(activity, "Select at least one file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val wanted = selectedIndices.toSet()
                dialog.dismiss()
                onConfirm(wanted, seedCheck.isChecked)
            }
        }
        dialog.show()
        ResponsiveDialog.apply(dialog)
    }

    /** Utility hub for v1.28.0 pure-Rust BitTorrent extensions (DHT, RSS, Blocklist, Public Trackers). */
    fun showTorrentToolsDialog(
        activity: BrowserActivity,
        scope: kotlinx.coroutines.CoroutineScope
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!com.dextop.rust.RustCore.available) {
            Toast.makeText(activity, "Rust core unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val items = arrayOf(
            "DHT Peer Lookup (BEP-5)…",
            "Load IP Blocklist (CIDR / range)…",
            "Test Torrent RSS Feed XML…",
            "View Public Trackers"
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle("BitTorrent Pro Tools")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showDhtLookupDialog(activity, scope)
                    1 -> showBlocklistDialog(activity)
                    2 -> showRssTestDialog(activity)
                    3 -> showPublicTrackersDialog(activity)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDhtLookupDialog(
        activity: BrowserActivity,
        scope: kotlinx.coroutines.CoroutineScope
    ) {
        val ctx = activity.themeContext()
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val input = android.widget.EditText(ctx).apply {
            hint = "40-hex infohash"
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("DHT Peer Lookup")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Lookup") { _, _ ->
                val hex = input.text?.toString().orEmpty().trim()
                if (hex.length != 40) {
                    Toast.makeText(activity, "Enter a 40-char hex infohash", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(activity, "Querying BEP-5 DHT…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            com.dextop.rust.RustCore.call(
                                "torrent.dhtGetPeers",
                                org.json.JSONObject().put("infoHashHex", hex).put("timeoutMs", 5000)
                            )
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    res.onSuccess { obj ->
                        val arr = obj.optJSONArray("peers")
                        val count = arr?.length() ?: 0
                        val preview = buildString {
                            for (i in 0 until minOf(count, 20)) {
                                val p = arr?.optJSONObject(i) ?: continue
                                append("${p.optString("ip")}:${p.optInt("port")}\n")
                            }
                        }.ifBlank { "No peers returned." }
                        MaterialAlertDialogBuilder(activity)
                            .setTitle("DHT Peers ($count)")
                            .setMessage(preview.trim())
                            .setPositiveButton("Close", null)
                            .show()
                    }.onFailure { err ->
                        Toast.makeText(activity, "DHT error: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun showBlocklistDialog(activity: BrowserActivity) {
        val ctx = activity.themeContext()
        val input = android.widget.EditText(ctx).apply {
            hint = "Paste P2P blocklist lines (e.g. Desc:1.2.3.0-1.2.3.255)"
            minLines = 4
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Load IP Blocklist")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Load") { _, _ ->
                val text = input.text?.toString().orEmpty()
                val res = com.dextop.rust.RustCore.callOrNull(
                    "torrent.blocklistLoad",
                    org.json.JSONObject().put("text", text)
                )
                val ranges = res?.optInt("ranges", 0) ?: 0
                Toast.makeText(activity, "Loaded $ranges IP blocklist range(s)", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showRssTestDialog(activity: BrowserActivity) {
        val ctx = activity.themeContext()
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val xmlInput = android.widget.EditText(ctx).apply {
            hint = "Paste RSS <rss>...</rss> XML"
            minLines = 4
        }
        val filterInput = android.widget.EditText(ctx).apply {
            hint = "Optional regex filter (e.g. ubuntu)"
        }
        box.addView(xmlInput)
        box.addView(filterInput)
        MaterialAlertDialogBuilder(activity)
            .setTitle("Parse Torrent RSS Feed")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Parse") { _, _ ->
                val args = org.json.JSONObject().put("xml", xmlInput.text?.toString().orEmpty())
                val f = filterInput.text?.toString().orEmpty().trim()
                if (f.isNotEmpty()) args.put("filterRegex", f)
                val res = com.dextop.rust.RustCore.callOrNull("torrent.parseRss", args)
                val arr = res?.optJSONArray("items")
                val count = arr?.length() ?: 0
                val summary = buildString {
                    for (i in 0 until minOf(count, 15)) {
                        val it = arr?.optJSONObject(i) ?: continue
                        append("• ${it.optString("title")}\n")
                    }
                }.ifBlank { "No matching items." }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("RSS Items ($count)")
                    .setMessage(summary.trim())
                    .setPositiveButton("Close", null)
                    .show()
            }
            .show()
    }

    private fun showPublicTrackersDialog(activity: BrowserActivity) {
        val res = com.dextop.rust.RustCore.callOrNull("torrent.publicTrackers", org.json.JSONObject())
        val arr = res?.optJSONArray("trackers")
        val list = buildString {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    append(arr.optString(i)).append('\n')
                }
            }
        }.trim().ifBlank { "No trackers available." }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Public Trackers")
            .setMessage(list)
            .setNeutralButton("Copy") { _, _ ->
                val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Public Trackers", list))
                Toast.makeText(activity, "Copied trackers", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Close", null)
            .show()
    }
}
