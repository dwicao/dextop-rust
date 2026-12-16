package com.dextop.rust.ui

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.data.OmniboxSuggestion
import com.dextop.rust.data.SuggestionSource
import com.dextop.rust.databinding.ItemOmniboxSuggestionBinding

class OmniboxSuggestionAdapter(
    private val onSelect: (OmniboxSuggestion) -> Unit
) : ListAdapter<OmniboxSuggestion, OmniboxSuggestionAdapter.SuggestionViewHolder>(DIFF_CALLBACK) {

    private var selectedIndex: Int = -1

    fun submit(newItems: List<OmniboxSuggestion>) {
        val oldSelected = selectedIndex
        selectedIndex = -1
        if (oldSelected in 0 until currentList.size) {
            notifyItemChanged(oldSelected)
        }
        submitList(newItems)
    }

    fun moveSelection(delta: Int): OmniboxSuggestion? {
        val items = currentList
        if (items.isEmpty()) return null
        val prev = selectedIndex
        val next = when {
            prev < 0 -> if (delta >= 0) 0 else items.lastIndex
            prev == 0 && delta < 0 -> -1
            else -> (prev + delta).coerceIn(0, items.lastIndex)
        }
        selectedIndex = next
        if (prev != next) {
            if (prev in items.indices) notifyItemChanged(prev)
            if (next in items.indices) notifyItemChanged(next)
        }
        return items.getOrNull(selectedIndex)
    }

    fun currentSelected(): OmniboxSuggestion? =
        currentList.getOrNull(selectedIndex)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SuggestionViewHolder {
        val binding = ItemOmniboxSuggestionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SuggestionViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SuggestionViewHolder, position: Int) {
        holder.bind(getItem(position), position == selectedIndex)
    }

    inner class SuggestionViewHolder(private val binding: ItemOmniboxSuggestionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val selectableBgResId: Int = TypedValue().also { outValue ->
            binding.root.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                outValue,
                true
            )
        }.resourceId

        private val highlightedBgColor: Int = ContextCompat.getColor(
            binding.root.context,
            R.color.dextop_accent_soft
        )

        init {
            binding.suggestionRowRoot.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onSelect(getItem(pos))
                }
            }
        }

        fun bind(item: OmniboxSuggestion, isHighlighted: Boolean) {
            binding.tvSuggestionTitle.text = item.title
            binding.tvSuggestionUrl.text = item.url

            val (iconRes, badgeText) = when (item.source) {
                SuggestionSource.BOOKMARK -> R.drawable.ic_star_filled to "Bookmark"
                SuggestionSource.OPEN_TAB -> R.drawable.ic_open_in_new to "Open Tab"
                SuggestionSource.HISTORY -> R.drawable.ic_globe to "History"
            }
            binding.ivSuggestionIcon.setImageResource(iconRes)
            binding.tvSuggestionBadge.text = badgeText

            if (isHighlighted) {
                binding.suggestionRowRoot.setBackgroundColor(highlightedBgColor)
            } else {
                binding.suggestionRowRoot.setBackgroundResource(selectableBgResId)
            }

            // Accessibility: contentDescription for TalkBack
            val sourceLabel = when (item.source) {
                SuggestionSource.BOOKMARK -> "Simpanan"
                SuggestionSource.OPEN_TAB -> "Tab terbuka"
                SuggestionSource.HISTORY -> "Riwayat"
            }
            val suggestionLabel = buildString {
                append("$sourceLabel. ")
                append(item.title.ifBlank { item.url })
                append(". ${item.url}")
            }
            binding.suggestionRowRoot.contentDescription = suggestionLabel
            binding.suggestionRowRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.suggestionRowRoot.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }

            binding.ivSuggestionIcon.contentDescription = "Ikon $sourceLabel"
            binding.ivSuggestionIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<OmniboxSuggestion>() {
            override fun areItemsTheSame(oldItem: OmniboxSuggestion, newItem: OmniboxSuggestion): Boolean =
                oldItem.source == newItem.source && oldItem.url == newItem.url

            override fun areContentsTheSame(oldItem: OmniboxSuggestion, newItem: OmniboxSuggestion): Boolean =
                oldItem == newItem
        }
    }
}
