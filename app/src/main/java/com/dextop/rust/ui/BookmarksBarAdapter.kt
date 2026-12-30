package com.dextop.rust.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.data.BookmarkItem
import com.dextop.rust.databinding.ItemBookmarkChipBinding

class BookmarksBarAdapter(
    private val onClick: (BookmarkItem) -> Unit
) : ListAdapter<BookmarkItem, BookmarksBarAdapter.ChipViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipViewHolder {
        val binding =
            ItemBookmarkChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ChipViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChipViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ChipViewHolder(private val binding: ItemBookmarkChipBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.root.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onClick(getItem(position))
            }
        }

        fun bind(item: BookmarkItem) {
            binding.tvBookmarkChipTitle.text = item.title
            binding.root.tooltipText = if (item.title.isNotBlank() && item.url.isNotBlank()) {
                "${item.title}\n${item.url}"
            } else {
                item.url
            }
            binding.root.contentDescription = "Bookmark ${item.title.ifBlank { item.url }}. Open ${item.url}"
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<BookmarkItem>() {
            override fun areItemsTheSame(oldItem: BookmarkItem, newItem: BookmarkItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BookmarkItem, newItem: BookmarkItem): Boolean =
                oldItem == newItem
        }
    }
}
