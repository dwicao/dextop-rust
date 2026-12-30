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

        val dialog = MaterialAlertDialogBuilder(themeCtx)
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
}
