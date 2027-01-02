package com.dextop.rust.ui

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.dextop.rust.DextopApp
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.data.DownloadRecord
import com.dextop.rust.data.DownloadStatus
import com.dextop.rust.data.ReadingListItem
import com.dextop.rust.databinding.DialogListPanelBinding
import com.dextop.rust.tabs.TabManager
import com.dextop.rust.update.UpdateChecker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.mozilla.geckoview.StorageController
import java.io.File

/**
 * Modular UI controller for profile-scoped Bookmarks, History, Downloads, and Clear Browsing Data.
 */
class LibraryUiController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val copyToClipboard: (label: String, text: String) -> Unit
) {
    private val layoutInflater: LayoutInflater
        get() = LayoutInflater.from(activity.themeContext())

    fun showBookmarksDialog() {
        val panelBinding = DialogListPanelBinding.inflate(layoutInflater)
        panelBinding.etPanelSearch.visibility = View.VISIBLE
        panelBinding.etPanelSearch.hint = "Filter bookmarks by title or URL…"
        lateinit var dialog: AlertDialog
        var query = ""

        fun filteredRows(): List<PanelRow> {
            val all = app.repository.bookmarks.value
            val matching = if (query.isBlank()) {
                all
            } else {
                all.filter {
                    it.title.contains(query, ignoreCase = true) ||
                        it.url.contains(query, ignoreCase = true)
                }
            }
            return matching.map { PanelRow(it.id, it.title, it.url, it.url, deletable = true) }
        }

        lateinit var adapter: SimplePanelAdapter
        fun refreshList() {
            val rows = filteredRows()
            adapter.updateRows(rows)
            panelBinding.tvEmptyList.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        }

        adapter = SimplePanelAdapter(
            rows = filteredRows(),
            onClick = { row ->
                dialog.dismiss()
                tabManager.loadInActiveTab(row.payloadUrl)
            },
            onDelete = { row ->
                app.repository.removeBookmark(row.id)
                refreshList()
            }
        )
        panelBinding.panelRecyclerView.layoutManager = LinearLayoutManager(activity)
        panelBinding.panelRecyclerView.setHasFixedSize(true)
        panelBinding.panelRecyclerView.itemAnimator = null
        panelBinding.panelRecyclerView.adapter = adapter
        panelBinding.tvEmptyList.visibility =
            if (app.repository.bookmarks.value.isEmpty()) View.VISIBLE else View.GONE

        panelBinding.etPanelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                refreshList()
            }
        })

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Bookmarks")
            .setView(panelBinding.root)
            .setNegativeButton("Import HTML") { _, _ ->
                activity.launchImportBookmarksPicker()
            }
            .setNeutralButton("Export HTML") { _, _ ->
                val html = app.repository.exportBookmarksAsNetscapeHtml()
                val exportIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/html"
                    putExtra(Intent.EXTRA_SUBJECT, "Dextop Bookmarks Export")
                    putExtra(Intent.EXTRA_TEXT, html)
                }
                runCatching {
                    activity.startActivity(Intent.createChooser(exportIntent, "Export Bookmarks HTML"))
                }.onFailure {
                    copyToClipboard("Bookmarks HTML", html)
                }
            }
            .setPositiveButton("Close", null)
            .show()
        ResponsiveDialog.apply(dialog)
    }

    fun showReadingListDialog() {
        val panelBinding = DialogListPanelBinding.inflate(layoutInflater)
        panelBinding.etPanelSearch.visibility = View.VISIBLE
        panelBinding.etPanelSearch.hint = "Filter reading list…"
        var filterMode = 0 // 0=All, 1=Unread, 2=Read
        var query = ""
        lateinit var dialog: AlertDialog

        fun filteredItems(): List<ReadingListItem> {
            return app.repository.readingList.value.filter { item ->
                val matchesFilter = when (filterMode) {
                    1 -> !item.isRead
                    2 -> item.isRead
                    else -> true
                }
                val matchesQuery = query.isBlank() ||
                    item.title.contains(query, ignoreCase = true) ||
                    item.url.contains(query, ignoreCase = true)
                matchesFilter && matchesQuery
            }
        }

        fun toRows(items: List<ReadingListItem>): List<PanelRow> = items.map { item ->
            val badge = if (item.isRead) "✓ Read" else "Unread"
            val subtitle = "$badge · ~${item.estMinutes} min · ${item.host.ifBlank { item.url }}"
            PanelRow(item.id, item.title, subtitle, item.url, deletable = true)
        }

        lateinit var adapter: SimplePanelAdapter
        fun refreshList() {
            val rows = toRows(filteredItems())
            adapter.updateRows(rows)
            panelBinding.tvEmptyList.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            dialog.setTitle(
                when (filterMode) {
                    1 -> "Reading List (Unread)"
                    2 -> "Reading List (Read)"
                    else -> "Reading List (${app.repository.readingList.value.size})"
                }
            )
        }

        adapter = SimplePanelAdapter(
            rows = toRows(filteredItems()),
            onClick = { row ->
                val item = app.repository.readingList.value.firstOrNull { it.id == row.id }
                if (item != null) {
                    val actions = arrayOf(
                        "Open article",
                        if (item.isRead) "Mark as Unread" else "Mark as Read",
                        "Copy link"
                    )
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(item.title)
                        .setItems(actions) { _, which ->
                            when (which) {
                                0 -> {
                                    dialog.dismiss()
                                    tabManager.loadInActiveTab(item.url)
                                }
                                1 -> {
                                    app.repository.toggleReadingListRead(item.id)
                                    if (dialog.isShowing) refreshList()
                                }
                                2 -> copyToClipboard("URL", item.url)
                            }
                        }
                        .show()
                }
            },
            onDelete = { row ->
                val removed = app.repository.removeFromReadingList(row.id)
                refreshList()
                if (removed != null) {
                    val snackAnchor = dialog.window?.decorView
                        ?: activity.findViewById(android.R.id.content)
                    Snackbar.make(snackAnchor, "Removed from Reading List", Snackbar.LENGTH_LONG)
                        .setAction("UNDO") {
                            app.repository.restoreReadingListItem(removed)
                            if (dialog.isShowing) refreshList()
                        }
                        .show()
                }
            }
        )
        panelBinding.panelRecyclerView.layoutManager = LinearLayoutManager(activity)
        panelBinding.panelRecyclerView.setHasFixedSize(true)
        panelBinding.panelRecyclerView.itemAnimator = null
        panelBinding.panelRecyclerView.adapter = adapter
        panelBinding.tvEmptyList.visibility =
            if (app.repository.readingList.value.isEmpty()) View.VISIBLE else View.GONE

        panelBinding.etPanelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                refreshList()
            }
        })

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Reading List (${app.repository.readingList.value.size})")
            .setView(panelBinding.root)
            .setNeutralButton("Filter: All", null)
            .setNegativeButton("Save Current") { _, _ ->
                val tab = tabManager.activeTab()
                when {
                    tab == null || !tab.url.startsWith("http", ignoreCase = true) -> {
                        Toast.makeText(activity, "Open a web page first", Toast.LENGTH_SHORT).show()
                    }
                    tab.isPrivate -> {
                        Toast.makeText(activity, "Private tabs cannot be saved to Reading List", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val added = app.repository.addToReadingList(tab.title, tab.url)
                        Toast.makeText(
                            activity,
                            if (added) "Saved to Reading List" else "Already in Reading List",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setPositiveButton("Close", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { btn ->
            filterMode = (filterMode + 1) % 3
            (btn as? android.widget.Button)?.text = when (filterMode) {
                1 -> "Filter: Unread"
                2 -> "Filter: Read"
                else -> "Filter: All"
            }
            refreshList()
        }
        ResponsiveDialog.apply(dialog)
    }

    fun showHistoryDialog() {
        val panelBinding = DialogListPanelBinding.inflate(layoutInflater)
        panelBinding.etPanelSearch.visibility = View.VISIBLE
        panelBinding.etPanelSearch.hint = "Filter history by title or URL…"
        lateinit var dialog: AlertDialog
        var query = ""

        fun filteredRows(): List<PanelRow> {
            val all = app.repository.history.value
            val matching = if (query.isBlank()) {
                all
            } else {
                all.filter {
                    it.title.contains(query, ignoreCase = true) ||
                        it.url.contains(query, ignoreCase = true)
                }
            }
            return matching.map { PanelRow(it.url, it.title, it.url, it.url) }
        }

        val adapter = SimplePanelAdapter(
            rows = filteredRows(),
            onClick = { row ->
                dialog.dismiss()
                tabManager.loadInActiveTab(row.payloadUrl)
            }
        )
        panelBinding.panelRecyclerView.layoutManager = LinearLayoutManager(activity)
        panelBinding.panelRecyclerView.setHasFixedSize(true)
        panelBinding.panelRecyclerView.itemAnimator = null
        panelBinding.panelRecyclerView.adapter = adapter
        panelBinding.tvEmptyList.visibility =
            if (app.repository.history.value.isEmpty()) View.VISIBLE else View.GONE

        panelBinding.etPanelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                val rows = filteredRows()
                adapter.updateRows(rows)
                panelBinding.tvEmptyList.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        })

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("History (Ctrl+H)")
            .setView(panelBinding.root)
            .setNeutralButton("Clear History") { _, _ ->
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Clear browsing history?")
                    .setMessage("This removes all saved history entries and cannot be undone.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ ->
                        app.repository.clearHistory()
                        Toast.makeText(activity, "History cleared", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setPositiveButton("Close", null)
            .show()
        ResponsiveDialog.apply(dialog)
    }

    private fun mergedDownloadItems(
        httpDownloads: List<DownloadRecord>,
        torrents: List<com.dextop.rust.torrent.TorrentRecord>
    ): List<DownloadRecord> =
        torrents.map { it.toDownloadRecord() } + httpDownloads

    private fun handleTorrentPrimaryAction(record: DownloadRecord) {
        val infoHash = record.torrentInfoHash
        when (record.torrentState) {
            "AWAITING_FILES" -> {
                val metainfo = app.torrentManager.metainfoFor(infoHash)
                if (metainfo != null) {
                    TorrentDialogs.showTorrentFilePicker(activity, metainfo) { wanted, seed ->
                        app.torrentManager.confirmFileSelection(infoHash, wanted, seed)
                        Toast.makeText(activity, "Torrent downloading: ${metainfo.name}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(activity, "Torrent info not ready yet", Toast.LENGTH_SHORT).show()
                }
            }
            "FETCHING_METADATA", "DOWNLOADING", "SEEDING" ->
                app.torrentManager.pauseTorrent(infoHash)
            "PAUSED", "ERROR" ->
                app.torrentManager.resumeTorrent(infoHash).onFailure { err ->
                    Toast.makeText(activity, err.message ?: "Cannot resume torrent", Toast.LENGTH_LONG).show()
                }
            "COMPLETED" -> openCompletedTorrent(record)
            else -> app.torrentManager.pauseTorrent(infoHash)
        }
    }

    private fun openCompletedTorrent(record: DownloadRecord) {
        val target = record.savedPathOrUri
        val file = target.takeIf { it.startsWith("/") }?.let { File(it) }
        if (file != null && file.exists()) {
            val targetFile = if (file.isDirectory) {
                file.walkTopDown().firstOrNull { it.isFile } ?: file
            } else {
                file
            }
            if (targetFile.isFile) {
                val opened = runCatching {
                    val uri = FileProvider.getUriForFile(
                        activity,
                        "${activity.packageName}.fileprovider",
                        targetFile
                    )
                    val ext = targetFile.extension.lowercase()
                    val mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(ext) ?: "*/*"
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (opened) return
            }
        }
        val categorySuffix = if (app.repository.downloadCategoriesEnabled) {
            val c = DownloadRangePlanner.downloadCategory(record.filename, record.mimeType)
            if (c != "Other") "$c/" else ""
        } else {
            ""
        }
        Toast.makeText(
            activity,
            "Saved in Downloads/Dextop/$categorySuffix${record.filename}",
            Toast.LENGTH_LONG
        ).show()
        runCatching {
            activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }
    }

    fun showDownloadsDialog() {
        val panelBinding = DialogListPanelBinding.inflate(layoutInflater)
        var activeFilter = "ALL"
        fun filterItems(all: List<DownloadRecord>): List<DownloadRecord> = when (activeFilter) {
            "ACTIVE" -> all.filter { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }
            "UNFINISHED" -> all.filter { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING }
            "DONE" -> all.filter { it.status == DownloadStatus.COMPLETED }
            "FAILED" -> all.filter { it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELED }
            else -> all
        }

        val adapter = DownloadsAdapter(
            items = filterItems(
                mergedDownloadItems(
                    app.downloader.downloads.value,
                    app.torrentManager.torrents.value
                )
            ),
            onPrimaryAction = { record ->
                if (record.torrentKind) {
                    handleTorrentPrimaryAction(record)
                } else when (record.status) {
                    DownloadStatus.RUNNING, DownloadStatus.QUEUED -> app.downloader.pause(record.id)
                    DownloadStatus.PAUSED, DownloadStatus.FAILED, DownloadStatus.CANCELED ->
                        app.downloader.resume(record.id)
                    DownloadStatus.COMPLETED -> openCompletedDownload(record)
                }
            },
            onRemove = { record ->
                val kindLabel = if (record.torrentKind) "torrent" else "download"
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Remove $kindLabel?")
                    .setMessage("Remove \"${record.filename}\" from the list?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove") { _, _ ->
                        if (record.torrentKind) {
                            app.torrentManager.removeTorrent(record.torrentInfoHash)
                        } else {
                            app.downloader.remove(record.id)
                        }
                    }
                    .show()
            },
            onRowClick = { record ->
                if (!record.torrentKind) showDownloadDetailsDialog(record)
            }
        )

        // MDM-style filter bar (All / Downloading / Unfinished / Finished / Failed).
        val filterScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(24, 0, 24, 8)
        }
        val chipGroup = com.google.android.material.chip.ChipGroup(activity).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val chipDefs = listOf(
            "ALL" to "All",
            "ACTIVE" to "Downloading",
            "UNFINISHED" to "Unfinished",
            "DONE" to "Finished",
            "FAILED" to "Failed"
        )
        val chipMap = LinkedHashMap<String, com.google.android.material.chip.Chip>()
        chipDefs.forEach { (key, label) ->
            val chip = com.google.android.material.chip.Chip(activity).apply {
                text = label
                isCheckable = true
                isChecked = key == "ALL"
                setOnClickListener {
                    activeFilter = key
                    val merged = mergedDownloadItems(
                        app.downloader.downloads.value,
                        app.torrentManager.torrents.value
                    )
                    val shown = filterItems(merged)
                    adapter.updateItems(shown)
                    panelBinding.tvEmptyList.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
                }
            }
            chipMap[key] = chip
            chipGroup.addView(chip)
        }
        filterScroll.addView(chipGroup)
        (panelBinding.root as? android.widget.LinearLayout)?.addView(filterScroll, 0)

        panelBinding.panelRecyclerView.layoutManager = LinearLayoutManager(activity)
        panelBinding.panelRecyclerView.setHasFixedSize(true)
        panelBinding.panelRecyclerView.itemAnimator = null
        panelBinding.panelRecyclerView.adapter = adapter
        panelBinding.tvEmptyList.visibility =
            if (filterItems(
                    mergedDownloadItems(
                        app.downloader.downloads.value,
                        app.torrentManager.torrents.value
                    )
                ).isEmpty()
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }

        val observerJob = lifecycleScope.launch {
            combine(app.downloader.downloads, app.torrentManager.torrents) { http, torrents ->
                mergedDownloadItems(http, torrents)
            }.collect { all ->
                chipMap["ALL"]?.text = "All (${all.size})"
                chipMap["ACTIVE"]?.text = "Downloading (${all.count { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }})"
                chipMap["UNFINISHED"]?.text = "Unfinished (${all.count { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING }})"
                chipMap["DONE"]?.text = "Finished (${all.count { it.status == DownloadStatus.COMPLETED }})"
                chipMap["FAILED"]?.text = "Failed (${all.count { it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELED }})"
                val shown = filterItems(all)
                adapter.updateItems(shown)
                panelBinding.tvEmptyList.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            }
        }

        val downloadsDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Downloads • MDM Engine (Ctrl+J)")
            .setView(panelBinding.root)
            .setNeutralButton("Batch / Grabber") { _, _ -> showBatchDownloadDialog() }
            .setPositiveButton("Close", null)
            .setNegativeButton("Queue & Limits") { _, _ -> showDownloadSettingsDialog() }
            .setOnDismissListener {
                observerJob.cancel()
            }
            .show()
        ResponsiveDialog.apply(downloadsDialog)
    }

    private fun showBatchDownloadDialog() {
        val input = android.widget.EditText(activity).apply {
            hint = "Paste one HTTP(S) URL per line…"
            minLines = 5
            maxLines = 12
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
        }
        val wrap = android.widget.FrameLayout(activity).apply {
            setPadding(48, 24, 48, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Batch Download / Link Grabber")
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Queue All") { _, _ ->
                val urls = input.text?.toString().orEmpty().lines()
                val added = app.downloader.enqueueBatch(urls)
                Toast.makeText(activity, "Queued $added download(s)", Toast.LENGTH_SHORT).show()
                showDownloadsDialog()
            }
            .show()
    }

    private fun showDownloadDetailsDialog(initial: DownloadRecord) {
        val rec = app.downloader.downloads.value.firstOrNull { it.id == initial.id } ?: initial
        val lines = mutableListOf<String>()
        lines += "Status: ${rec.status.name}"
        lines += "Size: ${DownloadRangePlanner.formatBytes(rec.downloadedBytes)} / ${DownloadRangePlanner.formatBytes(rec.totalBytes)}"
        lines += "Connections: ${rec.connections} • Range: ${if (rec.supportsRange) "Yes" else "No"}"
        if (rec.contentEncoding.isNotBlank()) lines += "Encoding: ${rec.contentEncoding}"
        if (rec.validatorEtag.isNotBlank()) lines += "ETag: ${rec.validatorEtag}"
        if (rec.validatorLastModified.isNotBlank()) lines += "Last-Modified: ${rec.validatorLastModified}"
        if (rec.expectedHash.isNotBlank()) lines += "Checksum: ${rec.expectedHash} (${rec.verifyStatus.ifBlank { "pending" }})"
        if (rec.verifyWarning.isNotBlank()) lines += "Note: ${rec.verifyWarning}"
        if (rec.sequentialMode) lines += "Order: Sequential (Preview)"
        if (rec.mirrorUrls.isNotEmpty()) lines += "Mirrors: ${rec.mirrorUrls.size}"

        val actions = arrayOf(
            "Verify / Set checksum",
            "Toggle Sequential mode (${if (rec.sequentialMode) "On" else "Off"})",
            "Refresh download address",
            "Add mirror URL",
            "Per-download speed limit (${if (rec.perDownloadLimitBps <= 0L) "Default" else DownloadRangePlanner.formatSpeed(rec.perDownloadLimitBps)})",
            "Verify & Repair ZIP",
            "Copy URL"
        )
        val container = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val infoView = android.widget.TextView(activity).apply {
            text = lines.joinToString("\n")
            textSize = 12.5f
        }
        container.addView(infoView)
        if (rec.totalBytes > 0L && rec.segmentsJson.length > 4) {
            val spv = SegmentProgressView(activity).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    (12 * activity.resources.displayMetrics.density).toInt()
                ).apply { topMargin = 20; bottomMargin = 12 }
                update(rec.totalBytes, rec.segmentsJson)
            }
            container.addView(spv)
        }
        val actView = android.widget.ListView(activity).apply {
            adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_list_item_1, actions)
        }
        container.addView(actView)

        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(rec.filename)
            .setView(container)
            .setPositiveButton("Close", null)
            .show()

        actView.setOnItemClickListener { _, _, which, _ ->
            dlg.dismiss()
            when (which) {
                0 -> promptInput(
                    title = "Verify / Set checksum",
                    hint = "sha256:..., md5:..., crc32:..., or raw hex",
                    initial = rec.expectedHash
                ) { hash ->
                    app.downloader.verifyChecksum(rec.id, hash) { res ->
                        val msg = res.fold(
                            onSuccess = { (ok, actual) -> if (ok) "Checksum verified!" else "Mismatch! Actual: $actual" },
                            onFailure = { it.message ?: "Verify failed" }
                        )
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                1 -> {
                    app.downloader.setSequentialMode(rec.id, !rec.sequentialMode)
                    Toast.makeText(
                        activity,
                        if (!rec.sequentialMode) "Sequential mode enabled (Preview)" else "Dynamic parallel mode enabled",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                2 -> promptInput(
                    title = "Refresh download address",
                    hint = "New HTTP(S) URL for the same file",
                    initial = rec.url
                ) { newUrl ->
                    app.downloader.refreshDownloadUrl(rec.id, newUrl) { res ->
                        val msg = res.fold(
                            onSuccess = { "URL refreshed — tap Resume to continue" },
                            onFailure = { it.message ?: "Refresh failed" }
                        )
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                3 -> promptInput(
                    title = "Add mirror URL",
                    hint = "Alternate HTTP(S) mirror URL",
                    initial = ""
                ) { mUrl ->
                    app.downloader.addMirror(rec.id, mUrl) { accepted ->
                        Toast.makeText(
                            activity,
                            if (accepted) "Mirror verified and added" else "Mirror rejected or saved for next start",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                4 -> pickDownloadSpeedOption(
                    "Speed limit for ${rec.filename}",
                    rec.perDownloadLimitBps,
                    reopenSettings = false
                ) { bps ->
                    app.downloader.setJobLimitLive(rec.id, bps)
                    Toast.makeText(
                        activity,
                        if (bps <= 0L) "Per-download speed limit cleared" else "Speed limit set to ${DownloadRangePlanner.formatSpeed(bps)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                5 -> app.downloader.repairZip(rec.id, true) { res ->
                    val msg = res.fold(
                        onSuccess = { o ->
                            if (o.optBoolean("valid", true)) {
                                "ZIP OK (${o.optInt("entries")} entries checked)"
                            } else {
                                val count = o.optJSONArray("damaged")?.length() ?: 0
                                "Found $count damaged entry(ies). Repair prepared — tap Resume."
                            }
                        },
                        onFailure = { it.message ?: "ZIP check failed" }
                    )
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                }
                6 -> {
                    val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Download URL", rec.url))
                    Toast.makeText(activity, "URL copied", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun promptInput(title: String, hint: String, initial: String, onSubmit: (String) -> Unit) {
        val input = android.widget.EditText(activity).apply {
            this.hint = hint
            setText(initial)
            setSingleLine(false)
        }
        val wrap = android.widget.FrameLayout(activity).apply {
            setPadding(48, 24, 48, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("OK") { _, _ ->
                val v = input.text?.toString().orEmpty().trim()
                if (v.isNotEmpty()) onSubmit(v)
            }
            .show()
    }

    private fun showDownloadSettingsDialog() {
        fun formatBps(bps: Long): String = when {
            bps <= 0L -> "Off"
            bps < 1024L * 1024L -> "${bps / 1024} KB/s"
            else -> "${bps / (1024L * 1024L)} MB/s"
        }
        fun scheduleLabel(): String {
            val s = app.repository.downloadScheduleStartMin
            val e = app.repository.downloadScheduleEndMin
            fun two(n: Int) = n.toString().padStart(2, '0')
            return if (s < 0 || e < 0) "Off" else "${two(s / 60)}:${two(s % 60)}–${two(e / 60)}:${two(e % 60)}"
        }
        val options = arrayOf(
            "Max concurrent downloads: ${
                app.repository.maxConcurrentDownloads.let { if (it <= 0) "Unlimited" else it.toString() }
            }",
            "Global speed limit: ${formatBps(app.repository.downloadSpeedLimitBps)}",
            "Per-download speed limit: ${formatBps(app.repository.downloadPerDownloadLimitBps)}",
            "Schedule: ${scheduleLabel()}",
            "Category folders: ${if (app.repository.downloadCategoriesEnabled) "On" else "Off"}",
            "Connections per download: ${app.repository.downloadConnectionsPerDownload}"
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle("Queue, schedule & limits")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> pickDownloadIntOption(
                        title = "Max concurrent downloads",
                        labels = listOf("1", "2", "3", "5", "8", "Unlimited"),
                        values = listOf(1, 2, 3, 5, 8, 0),
                        current = app.repository.maxConcurrentDownloads
                    ) { app.repository.maxConcurrentDownloads = it }
                    1 -> pickDownloadSpeedOption("Global speed limit", app.repository.downloadSpeedLimitBps) {
                        app.repository.downloadSpeedLimitBps = it
                    }
                    2 -> pickDownloadSpeedOption(
                        "Per-download speed limit",
                        app.repository.downloadPerDownloadLimitBps
                    ) {
                        app.repository.downloadPerDownloadLimitBps = it
                    }
                    3 -> pickDownloadScheduleOption()
                    4 -> {
                        app.repository.downloadCategoriesEnabled =
                            !app.repository.downloadCategoriesEnabled
                        app.downloader.onLimitsChanged()
                        showDownloadSettingsDialog()
                    }
                    5 -> pickDownloadIntOption(
                        title = "Connections per download",
                        labels = listOf("1", "2", "4", "8", "16", "32"),
                        values = listOf(1, 2, 4, 8, 16, 32),
                        current = app.repository.downloadConnectionsPerDownload
                    ) { app.repository.downloadConnectionsPerDownload = it }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun pickDownloadIntOption(
        title: String,
        labels: List<String>,
        values: List<Int>,
        current: Int,
        onPick: (Int) -> Unit
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setSingleChoiceItems(
                labels.toTypedArray(),
                values.indexOf(current).coerceAtLeast(0)
            ) { dialog, which ->
                onPick(values[which])
                dialog.dismiss()
                app.downloader.onLimitsChanged()
                showDownloadSettingsDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickDownloadSpeedOption(
        title: String,
        currentBps: Long,
        reopenSettings: Boolean = true,
        onPick: (Long) -> Unit
    ) {
        val labels = listOf("Off", "256 KB/s", "512 KB/s", "1 MB/s", "2 MB/s", "5 MB/s", "10 MB/s")
        val values = listOf(
            0L, 256L * 1024, 512L * 1024, 1024L * 1024,
            2L * 1024 * 1024, 5L * 1024 * 1024, 10L * 1024 * 1024
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setSingleChoiceItems(
                labels.toTypedArray(),
                values.indexOf(currentBps).coerceAtLeast(0)
            ) { dialog, which ->
                onPick(values[which])
                dialog.dismiss()
                app.downloader.onLimitsChanged()
                if (reopenSettings) showDownloadSettingsDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickDownloadScheduleOption() {
        val labels = listOf(
            "Off", "Nights 22:00–06:00", "Early 00:00–06:00",
            "Mornings 06:00–12:00", "Daytime 08:00–18:00"
        )
        val windows = listOf(-1 to -1, 1320 to 360, 0 to 360, 360 to 720, 480 to 1080)
        val cur = app.repository.downloadScheduleStartMin to app.repository.downloadScheduleEndMin
        MaterialAlertDialogBuilder(activity)
            .setTitle("Download schedule")
            .setSingleChoiceItems(
                labels.toTypedArray(),
                windows.indexOf(cur).coerceAtLeast(0)
            ) { dialog, which ->
                val (s, e) = windows[which]
                app.repository.downloadScheduleStartMin = s
                app.repository.downloadScheduleEndMin = e
                dialog.dismiss()
                app.downloader.onLimitsChanged()
                showDownloadSettingsDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openCompletedDownload(record: DownloadRecord) {
        val target = record.savedPathOrUri
        if (target.isBlank()) {
            runCatching {
                activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            }
            return
        }
        val isApk = record.filename.endsWith(".apk", ignoreCase = true) ||
            record.mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)
        if (isApk && !target.startsWith("content://")) {
            val file = File(target)
            if (file.exists()) {
                promptInstallApk(file)
                return
            }
        }
        if (isApk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "Allow install unknown apps for Dextop, then tap Open again",
                Toast.LENGTH_LONG
            ).show()
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
            return
        }
        runCatching {
            val uri = if (target.startsWith("content://")) {
                Uri.parse(target)
            } else {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", File(target))
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, record.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        }.onFailure {
            Toast.makeText(activity, "Saved in Downloads: ${record.filename}", Toast.LENGTH_SHORT).show()
        }
    }

    fun promptInstallApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "Allow install unknown apps for Dextop, then tap Open in Downloads",
                Toast.LENGTH_LONG
            ).show()
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
            return
        }
        runCatching {
            activity.startActivity(UpdateChecker.buildApkInstallIntent(activity, apkFile))
        }.onFailure { err ->
            Toast.makeText(
                activity,
                "Unable to launch installer: ${err.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun showClearBrowsingDataDialog() {
        val activeProfile = app.profileManager.activeProfile.value
        val activeContextId = activeProfile.geckoContextId
        val labels = arrayOf(
            "Browsing History",
            "Cookies & Site Storage",
            "Cached Files & Images",
            "Saved Site Permissions"
        )
        val checked = booleanArrayOf(true, true, true, false)
        val isIsolated = !activeContextId.isNullOrBlank()
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Clear Data (${activeProfile.name})")
        if (isIsolated) {
            builder.setMessage(
                "This isolated profile uses a dedicated GeckoView session context. " +
                    "Clearing site data removes all cookies, cache, storage, and permissions for \"${activeProfile.name}\" only (other profiles stay signed in)."
            )
            builder.setNegativeButton("Cancel", null)
            builder.setPositiveButton("Clear Profile Data") { _, _ ->
                app.repository.clearHistory()
                app.repository.clearAllSitePermissions()
                app.geckoRuntime.storageController.clearDataForSessionContext(activeContextId!!)
                Toast.makeText(
                    activity,
                    "Cleared all data for ${activeProfile.name}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            builder.setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            builder.setNegativeButton("Cancel", null)
            builder.setPositiveButton("Clear Data") { _, _ ->
                if (checked[0]) {
                    app.repository.clearHistory()
                }
                if (checked[3]) {
                    app.repository.clearAllSitePermissions()
                }
                var flags = 0L
                if (checked[1]) {
                    flags = flags or StorageController.ClearFlags.COOKIES or
                        StorageController.ClearFlags.DOM_STORAGES or
                        StorageController.ClearFlags.SITE_DATA or
                        StorageController.ClearFlags.AUTH_SESSIONS
                }
                if (checked[2]) {
                    flags = flags or StorageController.ClearFlags.NETWORK_CACHE or
                        StorageController.ClearFlags.IMAGE_CACHE
                }
                if (checked[3]) {
                    flags = flags or StorageController.ClearFlags.PERMISSIONS
                }
                if (flags != 0L) {
                    app.geckoRuntime.storageController.clearData(flags)
                }
                Toast.makeText(
                    activity,
                    "Cleared selected data for ${activeProfile.name}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        ResponsiveDialog.apply(builder.show())
    }
}
