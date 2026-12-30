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

        dialog = MaterialAlertDialogBuilder(activity.themeContext())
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
                    MaterialAlertDialogBuilder(activity.themeContext())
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

        dialog = MaterialAlertDialogBuilder(activity.themeContext())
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

        dialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("History (Ctrl+H)")
            .setView(panelBinding.root)
            .setNeutralButton("Clear History") { _, _ ->
                MaterialAlertDialogBuilder(activity.themeContext())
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
        Toast.makeText(
            activity,
            "Saved in Downloads/Dextop/${record.filename}",
            Toast.LENGTH_LONG
        ).show()
        runCatching {
            activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }
    }

    fun showDownloadsDialog() {
        val panelBinding = DialogListPanelBinding.inflate(layoutInflater)
        val adapter = DownloadsAdapter(
            items = mergedDownloadItems(
                app.downloader.downloads.value,
                app.torrentManager.torrents.value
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
                MaterialAlertDialogBuilder(activity.themeContext())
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
            }
        )
        panelBinding.panelRecyclerView.layoutManager = LinearLayoutManager(activity)
        panelBinding.panelRecyclerView.setHasFixedSize(true)
        panelBinding.panelRecyclerView.itemAnimator = null
        panelBinding.panelRecyclerView.adapter = adapter
        panelBinding.tvEmptyList.visibility =
            if (mergedDownloadItems(
                    app.downloader.downloads.value,
                    app.torrentManager.torrents.value
                ).isEmpty()
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }

        val observerJob = lifecycleScope.launch {
            combine(app.downloader.downloads, app.torrentManager.torrents) { http, torrents ->
                mergedDownloadItems(http, torrents)
            }.collect { list ->
                adapter.updateItems(list)
                panelBinding.tvEmptyList.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }

        val downloadsDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Downloads (Multi-Connection • Ctrl+J)")
            .setView(panelBinding.root)
            .setNeutralButton("System Downloads") { _, _ ->
                runCatching {
                    activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                }
            }
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                observerJob.cancel()
            }
            .show()
        ResponsiveDialog.apply(downloadsDialog)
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
        val builder = MaterialAlertDialogBuilder(activity.themeContext())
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
