package com.dextop.rust.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.data.OmniboxSuggestion
import com.dextop.rust.data.SuggestionSource
import com.dextop.rust.databinding.ItemOmniboxSuggestionBinding

class OmniboxSuggestionAdapter(
    private val onSelect: (OmniboxSuggestion) -> Unit
) : RecyclerView.Adapter<OmniboxSuggestionAdapter.SuggestionViewHolder>() {

    // Plain adapter on purpose: the previous ListAdapter paired an
    // async AsyncListDiffer with a manual notifyItemChanged() in
    // submit(), which desynced RecyclerView's position bookkeeping
    // and crashed layout with "Invalid view holder adapter position".
    // The suggestion list is a handful of rows, so diffing buys
    // nothing; a whole-list swap notified while idle cannot desync.
    internal var skipObserverNotifyForTests: Boolean = false

    private var items: List<OmniboxSuggestion> = emptyList()
    private var selectedIndex: Int = -1
    private var recyclerView: RecyclerView? = null
    internal var themeContext: Context? = null
        private set

    fun setThemeContext(context: Context) {
        themeContext = context
        if (!skipObserverNotifyForTests && itemCount > 0) {
            applyWhenIdle { notifyItemRangeChanged(0, itemCount) }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (this.recyclerView === recyclerView) {
            this.recyclerView = null
        }
    }

    /** Run [block] only when the RecyclerView is not mid-layout. */
    private fun applyWhenIdle(block: () -> Unit) {
        val rv = recyclerView
        if (rv == null || !rv.isComputingLayout) {
            block()
        } else {
            rv.post { applyWhenIdle(block) }
        }
    }

    private var submitSeq: Long = 0L

    fun submit(newItems: List<OmniboxSuggestion>) {
        selectedIndex = -1
        val seq = ++submitSeq
        val snapshot = newItems.toList()
        applyWhenIdle {
            if (seq != submitSeq) return@applyWhenIdle
            items = snapshot
            if (!skipObserverNotifyForTests) notifyDataSetChanged()
        }
    }

    fun moveSelection(delta: Int): OmniboxSuggestion? {
        val current = items
        if (current.isEmpty()) return null
        val prev = selectedIndex
        val next = when {
            prev < 0 -> if (delta >= 0) 0 else current.lastIndex
            prev == 0 && delta < 0 -> -1
            else -> (prev + delta).coerceIn(0, current.lastIndex)
        }
        selectedIndex = next
        if (prev != next) {
            applyWhenIdle {
                if (!skipObserverNotifyForTests) {
                    if (prev in items.indices) notifyItemChanged(prev)
                    if (next in items.indices) notifyItemChanged(next)
                }
            }
        }
        return current.getOrNull(selectedIndex)
    }

    fun clearSelection() {
        val prev = selectedIndex
        selectedIndex = -1
        if (prev in items.indices) {
            applyWhenIdle {
                if (!skipObserverNotifyForTests && prev in items.indices) notifyItemChanged(prev)
            }
        }
    }

    fun currentSelected(): OmniboxSuggestion? =
        items.getOrNull(selectedIndex)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SuggestionViewHolder {
        val binding = ItemOmniboxSuggestionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SuggestionViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SuggestionViewHolder, position: Int) {
        val item = items.getOrNull(position) ?: return
        holder.bind(item, position == selectedIndex)
    }

    inner class SuggestionViewHolder(private val binding: ItemOmniboxSuggestionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val selectableBgResId: Int = R.drawable.bg_suggestion_item

        init {
            binding.suggestionRowRoot.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    items.getOrNull(pos)?.let { onSelect(it) }
                }
            }
        }

        fun bind(item: OmniboxSuggestion, isHighlighted: Boolean) {
            val themeCtx = themeContext ?: binding.root.context
            binding.tvSuggestionTitle.text = item.title
            binding.tvSuggestionUrl.text = item.url
            binding.tvSuggestionTitle.setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_text_primary))
            binding.tvSuggestionUrl.setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary))
            binding.tvSuggestionBadge.setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary))

            val (iconRes, badgeText) = when (item.source) {
                SuggestionSource.BOOKMARK -> R.drawable.ic_star_filled to "Bookmark"
                SuggestionSource.OPEN_TAB -> R.drawable.ic_open_in_new to "Open Tab"
                SuggestionSource.HISTORY -> R.drawable.ic_globe to "History"
            }
            binding.ivSuggestionIcon.setImageResource(iconRes)
            binding.tvSuggestionBadge.text = badgeText

            if (isHighlighted) {
                binding.suggestionRowRoot.setBackgroundColor(
                    ContextCompat.getColor(themeCtx, R.color.dextop_accent_soft)
                )
            } else {
                binding.suggestionRowRoot.background =
                    ContextCompat.getDrawable(themeCtx, selectableBgResId)
            }

            // Accessibility: contentDescription for TalkBack (unified English)
            val sourceLabel = badgeText
            val suggestionLabel = buildString {
                append("$sourceLabel. ")
                append(item.title.ifBlank { item.url })
                append(". ${item.url}")
            }
            binding.suggestionRowRoot.contentDescription = suggestionLabel
            binding.suggestionRowRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.suggestionRowRoot.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }

            binding.ivSuggestionIcon.contentDescription = "$sourceLabel icon"
            binding.ivSuggestionIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }
    }

}
