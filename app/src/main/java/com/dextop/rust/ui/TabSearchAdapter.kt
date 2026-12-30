package com.dextop.rust.ui

import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.data.TabGroup
import com.dextop.rust.databinding.ItemTabSearchRowBinding
import com.dextop.rust.tabs.BrowserTab

class TabSearchAdapter(
    items: List<BrowserTab>,
    activeTabId: String?,
    private val groupsProvider: () -> List<TabGroup> = { emptyList() },
    private val onSelectTab: (BrowserTab) -> Unit,
    private val onTogglePin: (BrowserTab) -> Unit,
    private val onCloseTab: (BrowserTab) -> Unit,
    private val onContextMenu: (BrowserTab, View) -> Unit
) : ListAdapter<TabSearchAdapter.Row, TabSearchAdapter.SearchTabViewHolder>(DIFF) {

    data class Row(val tab: BrowserTab, val isActive: Boolean, val groupName: String? = null)

    init {
        submitList(toRows(items, activeTabId))
    }

    private fun toRows(list: List<BrowserTab>, activeId: String?): List<Row> {
        val groupMap = groupsProvider().associateBy { it.id }
        return list.map { t ->
            Row(t, t.id == activeId, t.groupId?.let { gid -> groupMap[gid]?.name })
        }
    }

    fun update(newItems: List<BrowserTab>, newActiveTabId: String?) {
        submitList(toRows(newItems, newActiveTabId))
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SearchTabViewHolder {
        val binding = ItemTabSearchRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SearchTabViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SearchTabViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private fun currentRowAt(holder: RecyclerView.ViewHolder): Row? {
        val position = holder.bindingAdapterPosition
        return if (position == RecyclerView.NO_POSITION) null else getItem(position)
    }

    inner class SearchTabViewHolder(private val binding: ItemTabSearchRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.tabSearchRowRoot.setOnClickListener {
                currentRowAt(this)?.let { onSelectTab(it.tab) }
            }
            binding.btnSearchTabPin.setOnClickListener {
                currentRowAt(this)?.let { onTogglePin(it.tab) }
            }
            binding.btnSearchTabClose.setOnClickListener {
                currentRowAt(this)?.let { onCloseTab(it.tab) }
            }
            binding.tabSearchRowRoot.setOnLongClickListener {
                val row = currentRowAt(this) ?: return@setOnLongClickListener false
                onContextMenu(row.tab, binding.tabSearchRowRoot)
                true
            }
            binding.tabSearchRowRoot.setOnGenericMotionListener { _, event ->
                val row = currentRowAt(this)
                if (row != null && event.action == MotionEvent.ACTION_BUTTON_PRESS &&
                    event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)
                ) {
                    onContextMenu(row.tab, binding.tabSearchRowRoot)
                    true
                } else {
                    false
                }
            }
            binding.tabSearchRowRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.tabSearchRowRoot.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }
            binding.ivSearchTabFavicon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnSearchTabPin.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.btnSearchTabClose.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }

        fun bind(row: Row) {
            val tab = row.tab
            val isActive = row.isActive
            val ctx = binding.root.context

            val groupName = row.groupName
            binding.tvSearchTabTitle.text = buildString {
                if (isActive) append("• ")
                if (!groupName.isNullOrBlank()) append("[$groupName] ")
                append(tab.title)
            }
            binding.tvSearchTabUrl.text = tab.url.ifBlank { "about:blank" }
            binding.tvSearchTabTitle.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isActive) R.color.dextop_accent else R.color.dextop_text_primary
                )
            )

            binding.ivSearchTabFavicon.imageTintList = null
            if (tab.favicon != null) {
                binding.ivSearchTabFavicon.setImageBitmap(tab.favicon)
            } else {
                binding.ivSearchTabFavicon.setImageResource(
                    if (tab.isPrivate) R.drawable.ic_incognito else R.drawable.ic_globe
                )
            }

            binding.ivSearchTabPin.visibility = if (tab.isPinned) View.VISIBLE else View.GONE
            binding.btnSearchTabPin.alpha = if (tab.isPinned) 1.0f else 0.45f
            binding.btnSearchTabClose.isEnabled = !tab.isPinned
            binding.btnSearchTabClose.visibility = if (tab.isPinned) View.INVISIBLE else View.VISIBLE

            // Accessibility: contentDescription for TalkBack (unified English)
            val titleText = tab.title.ifBlank { "Untitled" }
            val tabLabel = buildString {
                if (tab.isPrivate) append("Private tab. ") else append("Tab. ")
                append(titleText)
                append(". ${tab.url.ifBlank { "about:blank" }}")
                if (tab.isPinned) append(", pinned")
                if (isActive) append(", active")
                if (tab.isHibernated) append(", sleeping")
            }
            binding.tabSearchRowRoot.contentDescription = tabLabel

            binding.ivSearchTabFavicon.contentDescription = "Site icon for $titleText"

            binding.btnSearchTabPin.contentDescription = if (tab.isPinned) {
                "Unpin tab $titleText"
            } else {
                "Pin tab $titleText"
            }

            binding.btnSearchTabClose.contentDescription = if (tab.isPinned) {
                "Pinned tab cannot be closed"
            } else {
                "Close tab $titleText"
            }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem.tab.id == newItem.tab.id

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem == newItem
        }
    }
}
