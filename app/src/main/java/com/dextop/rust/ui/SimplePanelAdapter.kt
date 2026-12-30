package com.dextop.rust.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.databinding.ItemListRowBinding

data class PanelRow(
    val id: String,
    val title: String,
    val subtitle: String,
    val payloadUrl: String,
    val deletable: Boolean = false
)

class SimplePanelAdapter(
    rows: List<PanelRow>,
    private val onClick: (PanelRow) -> Unit,
    private val onDelete: ((PanelRow) -> Unit)? = null
) : ListAdapter<PanelRow, SimplePanelAdapter.RowViewHolder>(DIFF) {

    init {
        submitList(rows)
    }

    fun updateRows(newRows: List<PanelRow>) {
        submitList(newRows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowViewHolder {
        val binding = ItemListRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return RowViewHolder(binding)
    }

    override fun onBindViewHolder(holder: RowViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private fun currentRowAt(holder: RecyclerView.ViewHolder): PanelRow? {
        val position = holder.bindingAdapterPosition
        return if (position == RecyclerView.NO_POSITION) null else getItem(position)
    }

    inner class RowViewHolder(private val binding: ItemListRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                currentRowAt(this)?.let(onClick)
            }
            binding.btnRowDelete.setOnClickListener {
                val row = currentRowAt(this) ?: return@setOnClickListener
                if (row.deletable) onDelete?.invoke(row)
            }
            binding.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.root.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.btnRowDelete.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }

        fun bind(row: PanelRow) {
            binding.tvRowTitle.text = row.title
            binding.tvRowSubtitle.text = row.subtitle
            binding.btnRowDelete.visibility = if (row.deletable && onDelete != null) View.VISIBLE else View.GONE

            // Accessibility: contentDescription for TalkBack (unified English)
            val rowLabel = buildString {
                append(row.title.ifBlank { row.subtitle })
                append(". ")
                append(row.subtitle)
                if (row.deletable) append(", deletable")
            }
            binding.root.contentDescription = rowLabel

            binding.btnRowDelete.contentDescription = "Delete ${row.title.ifBlank { row.subtitle }}"
            binding.btnRowDelete.tooltipText = "Delete"
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<PanelRow>() {
            override fun areItemsTheSame(oldItem: PanelRow, newItem: PanelRow): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: PanelRow, newItem: PanelRow): Boolean =
                oldItem == newItem
        }
    }
}
