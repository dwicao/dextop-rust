package com.dextop.rust.ui

import android.content.Context
import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.data.TabGroup
import com.dextop.rust.databinding.ItemTabBinding
import com.dextop.rust.tabs.BrowserTab
import kotlin.math.roundToInt

class TabStripAdapter(
    private val onSelectTab: (String) -> Unit,
    private val onCloseTab: (String) -> Unit,
    private val onTabContextMenu: (tabId: String, anchor: View) -> Unit,
    private val onToggleMuteTab: ((String) -> Unit)? = null
) : RecyclerView.Adapter<TabStripAdapter.TabViewHolder>() {

    // Single source of truth for both normal diff updates and drag-to-reorder.
    // Previously ListAdapter kept a separate AsyncListDiffer snapshot while
    // drags mutated a shadow list via notifyItemMoved; on drop AsyncListDiffer
    // fired notifyItemMoved a second time against the stale snapshot, snapping
    // the dragged tab straight back to its original position.
    private val items: MutableList<TabUiItem> = mutableListOf()
    val currentList: List<TabUiItem> get() = items

    private var pendingSubmitDuringDrag: List<TabUiItem>? = null
    private var pendingCommitCallbackDuringDrag: Runnable? = null

    var isDragging: Boolean = false
        private set

    internal var skipObserverNotifyForTests: Boolean = false

    private var dynamicTabWidthDp: Int = 172
    private var themeContext: Context? = null

    fun setThemeContext(context: Context) {
        themeContext = context
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    fun setDynamicTabWidthDp(widthDp: Int) {
        val clamped = widthDp.coerceIn(112, 208)
        if (clamped != dynamicTabWidthDp) {
            dynamicTabWidthDp = clamped
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount)
            }
        }
    }

    // Set when a swap actually happened during the current/last drag.
    private var dragHadSwap: Boolean = false

    /**
     * Set by a holder's touch long-press. ItemTouchHelper's own long-press
     * detector independently starts the drag at the same timeout; if the
     * user then releases without moving (no swap), the host opens the
     * context menu for this candidate when the drag ends (see
     * [consumeStationaryLongPressMenu]). Any real move clears it via
     * [dragHadSwap].
     */
    private var stationaryLongPressCandidate: Pair<String, View?>? = null

    fun noteStationaryLongPress(tabId: String, anchor: View) {
        stationaryLongPressCandidate = tabId to anchor
    }

    internal fun noteStationaryLongPressId(tabId: String) {
        stationaryLongPressCandidate = tabId to null
    }

    fun clearStationaryLongPressCandidate() {
        stationaryLongPressCandidate = null
    }

    /** Returns the pending stationary-long-press menu target, if the drag never swapped. */
    fun consumeStationaryLongPressMenu(): Pair<String, View>? {
        val candidate = stationaryLongPressCandidate
        stationaryLongPressCandidate = null
        val hadSwap = dragHadSwap
        dragHadSwap = false
        val anchor = candidate?.second ?: return null
        return if (!hadSwap) candidate.first to anchor else null
    }

    internal fun consumeStationaryLongPressId(): String? {
        val candidate = stationaryLongPressCandidate
        stationaryLongPressCandidate = null
        val hadSwap = dragHadSwap
        dragHadSwap = false
        return if (!hadSwap) candidate?.first else null
    }

    private fun itemAt(position: Int): TabUiItem? = items.getOrNull(position)

    override fun getItemCount(): Int = items.size

    fun submitList(list: List<TabUiItem>?) {
        submitList(list, null)
    }

    fun submitList(list: List<TabUiItem>?, commitCallback: Runnable?) {
        if (isDragging) {
            pendingSubmitDuringDrag = list
            pendingCommitCallbackDuringDrag = commitCallback
            return
        }
        applyListWithDiff(list.orEmpty(), commitCallback)
    }

    private fun applyListWithDiff(next: List<TabUiItem>, commitCallback: Runnable?) {
        val oldSnapshot = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldSnapshot.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                DIFF_CALLBACK.areItemsTheSame(oldSnapshot[oldItemPosition], next[newItemPosition])
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                DIFF_CALLBACK.areContentsTheSame(oldSnapshot[oldItemPosition], next[newItemPosition])
        }, true)
        items.clear()
        items.addAll(next)
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        if (!skipObserverNotifyForTests) {
            diff.dispatchUpdatesTo(this)
        }
        commitCallback?.run()
    }

    fun beginDragSession() {
        dragHadSwap = false
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        isDragging = true
    }

    fun swapDuringDrag(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in items.indices || toPosition !in items.indices || fromPosition == toPosition) {
            return false
        }
        // Shift (removeAt + add) so backing order matches notifyItemMoved even when |from - to| > 1.
        val moved = items.removeAt(fromPosition)
        items.add(toPosition, moved)
        dragHadSwap = true
        if (!skipObserverNotifyForTests) {
            notifyItemMoved(fromPosition, toPosition)
        }
        return true
    }

    /** Ends the drag session and returns the dropped tab-id order. */
    fun endDragSession(): List<String> {
        val ids = items.map { it.id }
        val hadSwap = dragHadSwap
        isDragging = false
        if (!hadSwap) {
            flushPendingAfterDrag()
        }
        return ids
    }

    /** Applies any list buffered during a drag when no TabManager reorder emission follows. */
    fun flushPendingAfterDrag() {
        val pending = pendingSubmitDuringDrag
        val pendingCallback = pendingCommitCallbackDuringDrag
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        if (pending != null) {
            applyListWithDiff(pending, pendingCallback)
        }
    }

    data class TabUiItem(
        val id: String,
        val title: String,
        val favicon: Bitmap?,
        val isPrivate: Boolean,
        val isPinned: Boolean,
        val isActive: Boolean,
        val isHibernated: Boolean = false,
        val isMediaPlaying: Boolean = false,
        val isMuted: Boolean = false,
        val hasCrashed: Boolean = false,
        val url: String = "",
        val groupColorHex: String? = null,
        val groupName: String? = null
    )

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TabViewHolder {
        val binding = ItemTabBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TabViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TabViewHolder, position: Int) {
        itemAt(position)?.let { holder.bind(it) }
    }

    inner class TabViewHolder(private val binding: ItemTabBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val density: Float = binding.root.resources.displayMetrics.density

        // Only used to tell a real touch stream apart from an accessibility
        // long-click. Drag arming lives in ItemTouchHelper (its long-press
        // detector) plus the RecyclerView-level fast-drag listener in the
        // activity — a child touch listener never sees the MOVE that crosses
        // touch slop, because RecyclerView intercepts it for scrolling first.
        private var touchActive = false

        /**
         * Resolves the tab id for this holder. Falls back to the bind-time tag
         * when the adapter position is temporarily NO_POSITION (e.g. right
         * after resume/layout), so a tap then is not silently dropped.
         */
        private fun resolveTabId(): String? {
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                itemAt(pos)?.let { return it.id }
            }
            return binding.tabItemRoot.tag as? String
        }

        private fun resolveCloseTabId(): String? {
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                itemAt(pos)?.let { return it.id }
            }
            return binding.btnCloseTab.tag as? String
        }

        init {
            binding.tabItemRoot.setOnClickListener {
                if (isDragging) return@setOnClickListener
                resolveTabId()?.let(onSelectTab)
            }
            binding.tabIconContainer.setOnClickListener {
                if (isDragging) return@setOnClickListener
                val pos = bindingAdapterPosition
                val item = if (pos != RecyclerView.NO_POSITION) itemAt(pos) else null
                val tabId = item?.id ?: resolveTabId() ?: return@setOnClickListener
                if (item != null && (item.isMediaPlaying || item.isMuted) && onToggleMuteTab != null) {
                    onToggleMuteTab.invoke(tabId)
                } else {
                    onSelectTab(tabId)
                }
            }
            binding.btnCloseTab.setOnClickListener {
                if (isDragging) return@setOnClickListener
                val tabId = resolveCloseTabId() ?: return@setOnClickListener
                val pos = bindingAdapterPosition
                val pinned = if (pos != RecyclerView.NO_POSITION) {
                    itemAt(pos)?.isPinned == true
                } else {
                    false
                }
                if (!pinned) {
                    onCloseTab(tabId)
                }
            }
            binding.tabItemRoot.setOnLongClickListener {
                if (!touchActive) {
                    // Accessibility long-click without a touch stream: open
                    // the context menu immediately.
                    val tabId = resolveTabId() ?: return@setOnLongClickListener false
                    onTabContextMenu(tabId, binding.tabItemRoot)
                    return@setOnLongClickListener true
                }
                // Touch/mouse long-press: ItemTouchHelper's long-press
                // detector starts the drag at this same timeout. Remember
                // the candidate so a stationary hold released without a
                // move still opens the context menu when the drag ends.
                resolveTabId()?.let { noteStationaryLongPress(it, binding.tabItemRoot) }
                true
            }
            binding.tabItemRoot.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchActive = true
                        clearStationaryLongPressCandidate()
                        false
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        touchActive = false
                        false
                    }
                    else -> false
                }
            }
            // Desktop mouse middle-click closes unpinned tab; right-click opens tab context menu
            binding.tabItemRoot.setOnGenericMotionListener { _, event ->
                if (event.action != MotionEvent.ACTION_BUTTON_PRESS) return@setOnGenericMotionListener false
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnGenericMotionListener false
                val tab = itemAt(pos) ?: return@setOnGenericMotionListener false
                when {
                    event.isButtonPressed(MotionEvent.BUTTON_TERTIARY) -> {
                        if (!tab.isPinned) {
                            onCloseTab(tab.id)
                        }
                        true
                    }
                    event.isButtonPressed(MotionEvent.BUTTON_SECONDARY) -> {
                        onTabContextMenu(tab.id, binding.tabItemRoot)
                        true
                    }
                    else -> false
                }
            }
        }

        fun bind(item: TabUiItem) {
            // Bind-time tags: click fallback when bindingAdapterPosition is
            // transiently NO_POSITION (resume/layout races).
            binding.tabItemRoot.tag = item.id
            binding.btnCloseTab.tag = item.id

            // Pinned tabs are strictly favicon-only (Chrome/Firefox-style):
            // 36dp wide, centered 16dp favicon, no title, no pin/close icons.
            // Grouped pinned tabs use a slim 2dp bottom color bar so the icon stays centered.
            val targetWidth = ((if (item.isPinned) 36 else dynamicTabWidthDp) * density).roundToInt()
            if (binding.tabItemRoot.layoutParams.width != targetWidth) {
                binding.tabItemRoot.layoutParams = binding.tabItemRoot.layoutParams.apply {
                    width = targetWidth
                }
            }
            val startPadPx = ((if (item.isPinned) 0 else 8) * density).roundToInt()
            val endPadPx = ((if (item.isPinned) 0 else 4) * density).roundToInt()
            if (binding.tabContentRow.paddingStart != startPadPx || binding.tabContentRow.paddingEnd != endPadPx) {
                binding.tabContentRow.setPaddingRelative(
                    startPadPx,
                    binding.tabContentRow.paddingTop,
                    endPadPx,
                    binding.tabContentRow.paddingBottom
                )
            }
            binding.tabContentRow.gravity = if (item.isPinned) {
                android.view.Gravity.CENTER
            } else {
                android.view.Gravity.CENTER_VERTICAL
            }
            (binding.tabIconContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val wantMarginEnd = if (item.isPinned) 0 else (6 * density).roundToInt()
                if (lp.marginEnd != wantMarginEnd) {
                    lp.marginEnd = wantMarginEnd
                    binding.tabIconContainer.layoutParams = lp
                }
            }
            binding.tvTabTitle.visibility = if (item.isPinned) View.GONE else View.VISIBLE
            binding.tvTabTitle.text = item.title.ifBlank { "Untitled" }
            val parsedGroupColor = if (!item.groupColorHex.isNullOrBlank()) {
                runCatching { android.graphics.Color.parseColor(item.groupColorHex) }.getOrNull()
            } else {
                null
            }
            if (parsedGroupColor != null) {
                if (item.isPinned) {
                    binding.viewGroupAccent.visibility = View.GONE
                    binding.viewGroupAccentBottom.setBackgroundColor(parsedGroupColor)
                    binding.viewGroupAccentBottom.visibility = View.VISIBLE
                } else {
                    binding.viewGroupAccent.setBackgroundColor(parsedGroupColor)
                    binding.viewGroupAccent.visibility = View.VISIBLE
                    binding.viewGroupAccentBottom.visibility = View.GONE
                }
            } else {
                binding.viewGroupAccent.visibility = View.GONE
                binding.viewGroupAccentBottom.visibility = View.GONE
            }
            binding.ivTabPin.visibility = View.GONE
            binding.btnCloseTab.visibility = if (item.isPinned) View.GONE else View.VISIBLE

            val themeCtx = themeContext ?: binding.root.context
            val badgeState = audioBadgeState(item.isMuted, item.isMediaPlaying)
            val iconInteractive = (item.isMediaPlaying || item.isMuted) && onToggleMuteTab != null
            binding.ivTabIcon.imageTintList = null
            binding.ivTabIcon.alpha = if (item.isHibernated) 0.5f else 1.0f
            binding.tabIconContainer.isClickable = iconInteractive
            if (item.hasCrashed) {
                binding.ivTabIcon.setImageResource(R.drawable.ic_close)
                binding.ivTabIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_error)
                )
            } else if (item.favicon != null) {
                binding.ivTabIcon.setImageBitmap(item.favicon)
            } else {
                binding.ivTabIcon.setImageResource(
                    if (item.isPrivate) R.drawable.ic_incognito else R.drawable.ic_globe
                )
                binding.ivTabIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(
                        themeCtx,
                        if (item.isPrivate) R.color.dextop_private_accent else R.color.dextop_text_secondary
                    )
                )
            }
            when (badgeState) {
                AudioBadgeState.MUTED -> {
                    binding.ivTabAudioBadge.visibility = View.VISIBLE
                    binding.ivTabAudioBadge.setImageResource(R.drawable.ic_volume_off)
                    binding.ivTabAudioBadge.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(themeCtx, R.color.dextop_surface)
                    )
                    binding.ivTabAudioBadge.imageTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(themeCtx, R.color.dextop_error)
                    )
                }
                AudioBadgeState.PLAYING -> {
                    binding.ivTabAudioBadge.visibility = View.VISIBLE
                    binding.ivTabAudioBadge.setImageResource(R.drawable.ic_volume_up)
                    binding.ivTabAudioBadge.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(themeCtx, R.color.dextop_surface)
                    )
                    binding.ivTabAudioBadge.imageTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(themeCtx, R.color.dextop_accent)
                    )
                }
                AudioBadgeState.NONE -> {
                    binding.ivTabAudioBadge.visibility = View.GONE
                }
            }
            binding.tabIconContainer.tooltipText = when {
                item.isMuted && onToggleMuteTab != null -> "Unmute tab"
                item.isMediaPlaying && onToggleMuteTab != null -> "Mute tab"
                item.hasCrashed -> "Tab crashed"
                else -> null
            }
            binding.tabItemRoot.tooltipText = when {
                item.url.isNotBlank() && item.title.isNotBlank() -> "${item.title}\n${item.url}"
                item.title.isNotBlank() -> item.title
                else -> item.url.ifBlank { null }
            }

            binding.tabItemRoot.background = ContextCompat.getDrawable(
                themeCtx,
                when {
                    item.isActive && item.isPrivate -> R.drawable.bg_tab_active_private
                    item.isActive -> R.drawable.bg_tab_active
                    else -> R.drawable.bg_tab_inactive
                }
            )
            val titleColor = ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
            binding.tvTabTitle.setTextColor(titleColor)
            binding.btnCloseTab.imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(
                    themeCtx,
                    if (item.isActive && item.isPrivate) R.color.dextop_private_accent else R.color.dextop_text_secondary
                )
            )
            binding.btnCloseTab.tooltipText = "Close tab (Ctrl+W)"

            binding.tvTabTitle.alpha = when {
                item.isHibernated -> 0.52f
                item.isActive -> 1.0f
                else -> 0.78f
            }
            binding.btnCloseTab.alpha = if (item.isActive) 1.0f else 0.75f

            // Accessibility: contentDescription for TalkBack (unified English)
            val titleText = item.title.ifBlank { "Untitled" }
            val tabLabel = buildString {
                if (item.isMuted) append("Muted. ")
                if (item.isPrivate) append("Private tab. ") else append("Tab. ")
                append(titleText)
                if (item.isPinned) append(", pinned")
                if (!item.groupName.isNullOrBlank()) append(", group ${item.groupName}")
                if (item.isActive) append(", active")
                if (item.isHibernated) append(", sleeping")
                if (item.isMediaPlaying) append(", playing media")
                if (item.hasCrashed) append(", crashed")
            }
            binding.tabItemRoot.contentDescription = tabLabel
            binding.tabItemRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.tabItemRoot.apply { if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) setScreenReaderFocusable(true) }

            binding.tabIconContainer.contentDescription = when {
                item.isMuted && onToggleMuteTab != null -> "Unmute tab $titleText"
                item.isMediaPlaying && onToggleMuteTab != null -> "Mute tab $titleText"
                else -> "Site icon for $titleText"
            }
            binding.tabIconContainer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
            binding.ivTabIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO)

            binding.btnCloseTab.contentDescription = if (item.isPinned) {
                "Pinned tab cannot be closed"
            } else {
                "Close tab $titleText"
            }
            binding.btnCloseTab.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)

            binding.ivTabPin.contentDescription = if (item.isPinned) {
                "Unpin tab"
            } else {
                "Pin tab"
            }
            binding.ivTabPin.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }
    }

    enum class AudioBadgeState { NONE, PLAYING, MUTED }

    companion object {
        internal fun audioBadgeState(isMuted: Boolean, isMediaPlaying: Boolean): AudioBadgeState = when {
            isMuted -> AudioBadgeState.MUTED
            isMediaPlaying -> AudioBadgeState.PLAYING
            else -> AudioBadgeState.NONE
        }

        fun fromTabs(
            tabs: List<BrowserTab>,
            activeTabId: String?,
            groups: List<TabGroup> = emptyList()
        ): List<TabUiItem> {
            val groupMap = if (groups.isEmpty()) emptyMap() else groups.associateBy { it.id }
            return tabs
                .filter { tab ->
                    tab.id == activeTabId || tab.groupId == null || groupMap[tab.groupId]?.collapsed != true
                }
                .map {
                    val grp = it.groupId?.let { gid -> groupMap[gid] }
                    TabUiItem(
                        id = it.id,
                        title = it.title,
                        favicon = it.favicon,
                        isPrivate = it.isPrivate,
                        isPinned = it.isPinned,
                        isActive = it.id == activeTabId,
                        isHibernated = it.isHibernated,
                        isMediaPlaying = it.isMediaPlaying,
                        isMuted = it.isMuted,
                        hasCrashed = it.hasCrashed,
                        url = it.url,
                        groupColorHex = grp?.colorHex,
                        groupName = grp?.name
                    )
                }
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<TabUiItem>() {
            override fun areItemsTheSame(oldItem: TabUiItem, newItem: TabUiItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: TabUiItem, newItem: TabUiItem): Boolean =
                oldItem == newItem
        }
    }
}
