package com.dextop.rust.ui

import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.torrent.TorrentMetainfo
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** File-selection picker shown before a torrent starts downloading. */
object TorrentDialogs {

    fun showTorrentFilePicker(
        activity: BrowserActivity,
        metainfo: TorrentMetainfo,
        initialSelection: Set<Int>? = null,
        initialSeedAfterComplete: Boolean = false,
        onConfirm: (wantedFiles: Set<Int>, seedAfterComplete: Boolean) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val padding = (16 * activity.resources.displayMetrics.density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val summary = TextView(activity).apply {
            text = "${metainfo.files.size} files • ${DownloadRangePlanner.formatBytes(metainfo.totalLength)}"
            textSize = 13f
        }
        container.addView(summary)

        val selected = initialSelection?.toSet() ?: metainfo.files.indices.toSet()
        val checks = ArrayList<CheckBox>()
        val filesLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        metainfo.files.forEachIndexed { index, file ->
            val checkBox = CheckBox(activity).apply {
                text = "${file.displayPath}  (${DownloadRangePlanner.formatBytes(file.length)})"
                isChecked = index in selected
                textSize = 13f
            }
            checks.add(checkBox)
            filesLayout.addView(checkBox)
        }
        val scroll = ScrollView(activity).apply {
            addView(filesLayout)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (280 * activity.resources.displayMetrics.density).toInt()
            )
        }
        container.addView(scroll)

        val totalLabel = TextView(activity).apply { textSize = 13f }
        container.addView(totalLabel)

        val seedCheck = CheckBox(activity).apply {
            text = "Seed after complete (upload to others)"
            isChecked = initialSeedAfterComplete
            textSize = 13f
        }
        container.addView(seedCheck)

        fun refreshTotal() {
            val total = checks.indices
                .filter { checks[it].isChecked }
                .sumOf { metainfo.files[it].length }
            val trackers = metainfo.trackers.size
            totalLabel.text = buildString {
                append("Selected: ${DownloadRangePlanner.formatBytes(total)}")
                if (trackers > 0) append(" • $trackers tracker${if (trackers == 1) "" else "s"}")
                else append(" • no trackers (needs peers)")
            }
        }
        checks.forEach { it.setOnCheckedChangeListener { _, _ -> refreshTotal() } }
        refreshTotal()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(metainfo.name)
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val wanted = checks.indices.filter { checks[it].isChecked }.toSet()
                if (wanted.isEmpty()) {
                    Toast.makeText(activity, "Select at least one file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                onConfirm(wanted, seedCheck.isChecked)
            }
        }
        dialog.show()
    }
}
