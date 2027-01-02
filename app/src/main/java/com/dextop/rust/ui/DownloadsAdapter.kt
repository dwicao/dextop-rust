package com.dextop.rust.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.data.DownloadRecord
import com.dextop.rust.data.DownloadStatus
import com.dextop.rust.databinding.ItemDownloadRowBinding

class DownloadsAdapter(
    items: List<DownloadRecord>,
    private val onPrimaryAction: (DownloadRecord) -> Unit,
    private val onRemove: (DownloadRecord) -> Unit,
    private val onRowClick: ((DownloadRecord) -> Unit)? = null
) : ListAdapter<DownloadRecord, DownloadsAdapter.DownloadViewHolder>(DIFF) {

    init {
        submitList(items)
    }

    fun updateItems(newItems: List<DownloadRecord>) {
        submitList(newItems)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadViewHolder {
        val binding = ItemDownloadRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return DownloadViewHolder(binding)
    }

    override fun onBindViewHolder(holder: DownloadViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private fun currentItemAt(holder: RecyclerView.ViewHolder): DownloadRecord? {
        val position = holder.bindingAdapterPosition
        return if (position == RecyclerView.NO_POSITION) null else getItem(position)
    }

    inner class DownloadViewHolder(private val binding: ItemDownloadRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.btnDownloadPrimary.setOnClickListener {
                currentItemAt(this)?.let(onPrimaryAction)
            }
            binding.btnDownloadRemove.setOnClickListener {
                currentItemAt(this)?.let(onRemove)
            }
            binding.root.setOnClickListener {
                currentItemAt(this)?.let { rec -> onRowClick?.invoke(rec) }
            }
            binding.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.root.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.btnDownloadPrimary.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnDownloadRemove.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }

        fun bind(item: DownloadRecord) {
            binding.tvDownloadName.text = item.filename

            val sizeText = if (item.totalBytes > 0L) {
                "${DownloadRangePlanner.formatBytes(item.downloadedBytes)} / ${DownloadRangePlanner.formatBytes(item.totalBytes)} (${item.progressPercent}%)"
            } else {
                DownloadRangePlanner.formatBytes(item.downloadedBytes)
            }

            val threadsLabel = if (item.supportsRange && item.connections > 1) {
                "${item.connections} connections"
            } else {
                "1 connection"
            }

            val subtitle = when (item.status) {
                DownloadStatus.QUEUED -> if (item.waitingForSchedule) {
                    "Waiting for schedule • $threadsLabel"
                } else {
                    "Queued • $threadsLabel"
                }
                DownloadStatus.RUNNING -> {
                    val speed = DownloadRangePlanner.formatSpeed(item.speedBytesPerSec)
                    val remaining = (item.totalBytes - item.downloadedBytes).coerceAtLeast(0L)
                    val eta = DownloadRangePlanner.formatEta(remaining, item.speedBytesPerSec)
                    listOfNotNull(
                        sizeText,
                        threadsLabel,
                        speed.takeIf { it.isNotEmpty() },
                        eta.takeIf { it.isNotEmpty() }?.let { "ETA $it" }
                    ).joinToString(" • ")
                }
                DownloadStatus.PAUSED -> "Paused • $sizeText • $threadsLabel"
                DownloadStatus.COMPLETED -> "Completed • ${DownloadRangePlanner.formatBytes(item.totalBytes.coerceAtLeast(item.downloadedBytes))}"
                DownloadStatus.FAILED -> "Failed: ${item.errorMessage.ifBlank { "Network error" }} • $sizeText"
                DownloadStatus.CANCELED -> "Canceled"
            }
            val verifyBadge = when (item.verifyStatus) {
                "ok" -> "✓ Hash OK"
                "warn" -> "⚠ Hash mismatch (kept)"
                "mismatch" -> "✗ Hash mismatch"
                else -> ""
            }
            val metaParts = mutableListOf<String>()
            metaParts += if (item.torrentKind && item.errorMessage.isNotBlank()) item.errorMessage else subtitle
            if (item.sequentialMode && item.status == DownloadStatus.RUNNING) metaParts += "Preview"
            if (verifyBadge.isNotEmpty()) metaParts += verifyBadge
            binding.tvDownloadMeta.text = metaParts.joinToString(" • ")

            val hasSegments = !item.torrentKind && item.totalBytes > 0L && item.segmentsJson.length > 4
            when (item.status) {
                DownloadStatus.QUEUED -> {
                    binding.spvDownloadSegments.visibility = View.GONE
                    binding.pbDownloadProgress.visibility = View.VISIBLE
                    binding.pbDownloadProgress.isIndeterminate = true
                    binding.btnDownloadPrimary.text = "Pause"
                }
                DownloadStatus.RUNNING -> {
                    if (hasSegments) {
                        binding.pbDownloadProgress.visibility = View.GONE
                        binding.spvDownloadSegments.visibility = View.VISIBLE
                        binding.spvDownloadSegments.update(item.totalBytes, item.segmentsJson)
                    } else {
                        binding.spvDownloadSegments.visibility = View.GONE
                        binding.pbDownloadProgress.visibility = View.VISIBLE
                        binding.pbDownloadProgress.isIndeterminate = item.totalBytes <= 0L
                        binding.pbDownloadProgress.progress = item.progressPercent
                    }
                    binding.btnDownloadPrimary.text = "Pause"
                }
                DownloadStatus.PAUSED -> {
                    if (hasSegments) {
                        binding.pbDownloadProgress.visibility = View.GONE
                        binding.spvDownloadSegments.visibility = View.VISIBLE
                        binding.spvDownloadSegments.update(item.totalBytes, item.segmentsJson)
                    } else {
                        binding.spvDownloadSegments.visibility = View.GONE
                        binding.pbDownloadProgress.visibility = View.VISIBLE
                        binding.pbDownloadProgress.isIndeterminate = false
                        binding.pbDownloadProgress.progress = item.progressPercent
                    }
                    binding.btnDownloadPrimary.text = "Resume"
                }
                DownloadStatus.FAILED -> {
                    binding.spvDownloadSegments.visibility = View.GONE
                    binding.pbDownloadProgress.visibility = View.VISIBLE
                    binding.pbDownloadProgress.isIndeterminate = false
                    binding.pbDownloadProgress.progress = item.progressPercent
                    binding.btnDownloadPrimary.text = "Retry"
                }
                DownloadStatus.COMPLETED -> {
                    binding.spvDownloadSegments.visibility = View.GONE
                    binding.pbDownloadProgress.visibility = View.GONE
                    binding.btnDownloadPrimary.text = "Open"
                }
                DownloadStatus.CANCELED -> {
                    binding.spvDownloadSegments.visibility = View.GONE
                    binding.pbDownloadProgress.visibility = View.GONE
                    binding.btnDownloadPrimary.text = "Retry"
                }
            }

            // Torrent rows: state-specific primary action labels that the
            // plain DownloadStatus mapping cannot express (Files picker,
            // metadata fetch, seeding) come from TorrentManager.
            if (item.torrentKind) {
                binding.btnDownloadPrimary.text = when (item.torrentState) {
                    "AWAITING_FILES" -> "Files"
                    "FETCHING_METADATA" -> "Pause"
                    "DOWNLOADING", "SEEDING" -> "Pause"
                    "PAUSED" -> "Resume"
                    "COMPLETED" -> "Open"
                    "ERROR" -> "Retry"
                    else -> binding.btnDownloadPrimary.text
                }
                if (item.torrentState == "FETCHING_METADATA") {
                    binding.pbDownloadProgress.visibility = View.VISIBLE
                    binding.pbDownloadProgress.isIndeterminate = true
                }
            }

            // Accessibility: contentDescription for TalkBack (unified English)
            val statusLabel = when (item.status) {
                DownloadStatus.QUEUED -> "Queued"
                DownloadStatus.RUNNING -> "Downloading"
                DownloadStatus.PAUSED -> "Paused"
                DownloadStatus.COMPLETED -> "Completed"
                DownloadStatus.FAILED -> "Failed: ${item.errorMessage.ifBlank { "Network error" }}"
                DownloadStatus.CANCELED -> "Canceled"
            }
            binding.root.contentDescription = "Download ${item.filename}. $statusLabel. $sizeText"

            val primaryDesc = primaryActionContentDescription(item)
            binding.btnDownloadPrimary.contentDescription = primaryDesc
            binding.btnDownloadPrimary.tooltipText = primaryDesc

            binding.btnDownloadRemove.contentDescription = "Remove download ${item.filename}"
            binding.btnDownloadRemove.tooltipText = "Remove"
        }
    }

    internal companion object {
        internal fun primaryActionContentDescription(item: DownloadRecord): String =
            if (item.torrentKind) {
                when (item.torrentState) {
                    "FETCHING_METADATA", "DOWNLOADING", "SEEDING" -> "Pause torrent ${item.filename}"
                    "AWAITING_FILES" -> "Choose files for torrent ${item.filename}"
                    "PAUSED" -> "Resume torrent ${item.filename}"
                    "COMPLETED" -> "Open torrent ${item.filename}"
                    else -> "Retry torrent ${item.filename}"
                }
            } else {
                when (item.status) {
                    DownloadStatus.QUEUED, DownloadStatus.RUNNING -> "Pause download ${item.filename}"
                    DownloadStatus.PAUSED -> "Resume download ${item.filename}"
                    DownloadStatus.FAILED, DownloadStatus.CANCELED -> "Retry download ${item.filename}"
                    DownloadStatus.COMPLETED -> "Open download ${item.filename}"
                }
            }

        private val DIFF = object : DiffUtil.ItemCallback<DownloadRecord>() {
            override fun areItemsTheSame(oldItem: DownloadRecord, newItem: DownloadRecord): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadRecord, newItem: DownloadRecord): Boolean =
                oldItem == newItem
        }
    }
}
