package com.dextop.rust.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.data.TabGroup
import com.dextop.rust.databinding.ItemSidebarGroupHeaderBinding
import com.dextop.rust.databinding.ItemSidebarTabBinding
import com.dextop.rust.databinding.ItemSidebarTabCompactBinding
import com.dextop.rust.tabs.BrowserTab
import kotlin.math.roundToInt

/**
 * Vertical sidebar & compact-rail tab adapter for Samsung DeX mode.
 *
 * Reuses [TabStripAdapter.TabUiItem] and [TabStripAdapter.audioBadgeState] so
 * horizontal and vertical tab surfaces stay visually and functionally aligned
 * while keeping [TabStripAdapter] untouched.
 */
class SidebarTabAdapter(
    private val isPinnedGrid: Boolean = false,
    private val onSelectTab: (String) -> Unit,
    private val onCloseTab: (String) -> Unit,
    private val onTabContextMenu: (tabId: String, anchor: View) -> Unit,
    private val onToggleMuteTab: ((String) -> Unit)? = null,
    private val onToggleGroupCollapsed: ((String) -> Unit)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class SidebarRow {
        abstract val stableKey: String

        data class GroupHeader(
            val group: TabGroup,
            val memberCount: Int,
            val hasActiveTab: Boolean,
        ) : SidebarRow() {
            override val stableKey: String = "group:${group.id}"
        }

        data class TabRow(
            val item: TabStripAdapter.TabUiItem,
            val isInGroup: Boolean,
            val trailDepth: Int = 0,
        ) : SidebarRow() {
            override val stableKey: String = "tab:${item.id}"
        }
    }

    private val rows: MutableList<SidebarRow> = mutableListOf()
    val currentRows: List<SidebarRow> get() = rows

    private var pendingSubmitDuringDrag: List<SidebarRow>? = null
    private var pendingCommitCallbackDuringDrag: Runnable? = null
    var isDragging: Boolean = false
        private set
    private var dragHadSwap: Boolean = false
    internal var skipObserverNotifyForTests: Boolean = false

    private var compactMode: Boolean = false
    private var themeContext: Context? = null
    private var hoveredTabId: String? = null

    fun currentHoveredTabId(): String? = hoveredTabId

    /**
     * Single-source-of-truth hover tracking driven by outer row hit-testing in
     * [SidebarUiController], avoiding the classic Android ViewGroup hover loop
     * where showing a child close button triggers HOVER_EXIT on the parent row.
     */
    fun setHoveredTabId(tabId: String?) {
        val prev = hoveredTabId
        if (prev == tabId) return
        hoveredTabId = tabId
        if (prev != null) {
            val prevIdx = rows.indexOfFirst { it is SidebarRow.TabRow && it.item.id == prev }
            if (prevIdx >= 0 && !skipObserverNotifyForTests) {
                notifyItemChanged(prevIdx, PAYLOAD_HOVER_CHANGED)
            }
        }
        if (tabId != null) {
            val nextIdx = rows.indexOfFirst { it is SidebarRow.TabRow && it.item.id == tabId }
            if (nextIdx >= 0 && !skipObserverNotifyForTests) {
                notifyItemChanged(nextIdx, PAYLOAD_HOVER_CHANGED)
            }
        }
    }

    fun setThemeContext(context: Context) {
        themeContext = context
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    fun setCompactMode(compact: Boolean) {
        if (compactMode != compact) {
            compactMode = compact
            if (itemCount > 0) {
                notifyDataSetChanged()
            }
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is SidebarRow.GroupHeader -> VIEW_TYPE_GROUP_HEADER
            is SidebarRow.TabRow -> {
                if (isPinnedGrid || compactMode) VIEW_TYPE_TAB_COMPACT else VIEW_TYPE_TAB
            }
        }
    }

    fun submitList(next: List<SidebarRow>, commitCallback: Runnable? = null) {
        if (isDragging) {
            pendingSubmitDuringDrag = next
            pendingCommitCallbackDuringDrag = commitCallback
            return
        }
        applyListWithDiff(next, commitCallback)
    }

    private fun applyListWithDiff(next: List<SidebarRow>, commitCallback: Runnable?) {
        val oldSnapshot = rows.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldSnapshot.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldSnapshot[oldPos].stableKey == next[newPos].stableKey
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldSnapshot[oldPos] == next[newPos]
        }, true)
        rows.clear()
        rows.addAll(next)
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        if (!skipObserverNotifyForTests) {
            diff.dispatchUpdatesTo(this)
        }
        commitCallback?.run()
    }

    fun isTabRow(position: Int): Boolean = rows.getOrNull(position) is SidebarRow.TabRow

    fun beginDragSession() {
        dragHadSwap = false
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        isDragging = true
    }

    fun swapDuringDrag(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in rows.indices || toPosition !in rows.indices || fromPosition == toPosition) {
            return false
        }
        // Only reorder TabRow items; never drag a GroupHeader or move past it illegally.
        if (rows[fromPosition] !is SidebarRow.TabRow || rows[toPosition] !is SidebarRow.TabRow) {
            return false
        }
        val moved = rows.removeAt(fromPosition)
        rows.add(toPosition, moved)
        dragHadSwap = true
        if (!skipObserverNotifyForTests) {
            notifyItemMoved(fromPosition, toPosition)
        }
        return true
    }

    /** Ends the drag session and returns the dropped tab ID order (headers excluded). */
    fun endDragSession(): List<String> {
        val ids = rows.mapNotNull { (it as? SidebarRow.TabRow)?.item?.id }
        val hadSwap = dragHadSwap
        dragHadSwap = false
        isDragging = false
        if (!hadSwap) {
            flushPendingAfterDrag()
        }
        return ids
    }

    fun flushPendingAfterDrag() {
        val pending = pendingSubmitDuringDrag
        val pendingCallback = pendingCommitCallbackDuringDrag
        pendingSubmitDuringDrag = null
        pendingCommitCallbackDuringDrag = null
        if (pending != null) {
            applyListWithDiff(pending, pendingCallback)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_GROUP_HEADER -> GroupHeaderViewHolder(
                ItemSidebarGroupHeaderBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_TAB_COMPACT -> CompactTabViewHolder(
                ItemSidebarTabCompactBinding.inflate(inflater, parent, false)
            )
            else -> ExpandedTabViewHolder(
                ItemSidebarTabBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is SidebarRow.GroupHeader -> (holder as GroupHeaderViewHolder).bind(row)
            is SidebarRow.TabRow -> when (holder) {
                is CompactTabViewHolder -> holder.bind(row)
                is ExpandedTabViewHolder -> holder.bind(row)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PAYLOAD_HOVER_CHANGED) && holder is ExpandedTabViewHolder) {
            val row = rows.getOrNull(position) as? SidebarRow.TabRow
            if (row != null) {
                holder.updateCloseVisibility(row.item)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun bindTabIconAndBadge(
        item: TabStripAdapter.TabUiItem,
        themeCtx: Context,
        iconView: android.widget.ImageView,
        badgeView: android.widget.ImageView,
        iconContainer: View,
    ) {
        val badgeState = TabStripAdapter.audioBadgeState(item.isMuted, item.isMediaPlaying)
        val iconInteractive = (item.isMediaPlaying || item.isMuted) && onToggleMuteTab != null
        iconView.imageTintList = null
        iconView.alpha = if (item.isHibernated) 0.5f else 1.0f
        iconContainer.isClickable = iconInteractive
        if (item.hasCrashed) {
            iconView.setImageResource(R.drawable.ic_close)
            iconView.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(themeCtx, R.color.dextop_error)
            )
        } else if (item.favicon != null) {
            iconView.setImageBitmap(item.favicon)
        } else {
            iconView.setImageResource(
                if (item.isPrivate) R.drawable.ic_incognito else R.drawable.ic_globe
            )
            iconView.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    themeCtx,
                    if (item.isPrivate) R.color.dextop_private_accent else R.color.dextop_text_secondary
                )
            )
        }
        when (badgeState) {
            TabStripAdapter.AudioBadgeState.MUTED -> {
                badgeView.visibility = View.VISIBLE
                badgeView.setImageResource(R.drawable.ic_volume_off)
                badgeView.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_surface)
                )
                badgeView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_error)
                )
            }
            TabStripAdapter.AudioBadgeState.PLAYING -> {
                badgeView.visibility = View.VISIBLE
                badgeView.setImageResource(R.drawable.ic_volume_up)
                badgeView.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_surface)
                )
                badgeView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_accent)
                )
            }
            TabStripAdapter.AudioBadgeState.NONE -> badgeView.visibility = View.GONE
        }
        iconContainer.tooltipText = when {
            item.isMuted && onToggleMuteTab != null -> "Unmute tab"
            item.isMediaPlaying && onToggleMuteTab != null -> "Mute tab"
            item.hasCrashed -> "Tab crashed"
            else -> null
        }
    }

    private fun attachTabPointerListeners(
        root: View,
        resolveTabId: () -> String?,
    ) {
        root.setOnClickListener {
            resolveTabId()?.let(onSelectTab)
        }
        root.setOnLongClickListener { view ->
            resolveTabId()?.let { onTabContextMenu(it, view) }
            true
        }
        root.setOnGenericMotionListener { view, event ->
            if (event.action == MotionEvent.ACTION_BUTTON_PRESS &&
                event.isFromSource(InputDevice.SOURCE_MOUSE)
            ) {
                val tabId = resolveTabId() ?: return@setOnGenericMotionListener false
                when (event.actionButton) {
                    MotionEvent.BUTTON_TERTIARY -> {
                        onCloseTab(tabId)
                        true
                    }
                    MotionEvent.BUTTON_SECONDARY -> {
                        onTabContextMenu(tabId, view)
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }
    }

    private inner class ExpandedTabViewHolder(
        private val binding: ItemSidebarTabBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            attachTabPointerListeners(
                root = binding.sidebarTabRoot,
                resolveTabId = {
                    val pos = bindingAdapterPosition
                    val row = if (pos in rows.indices) rows[pos] as? SidebarRow.TabRow else null
                    row?.item?.id ?: (binding.sidebarTabRoot.tag as? String)
                }
            )
            binding.btnSidebarCloseTab.setOnClickListener {
                val pos = bindingAdapterPosition
                val row = if (pos in rows.indices) rows[pos] as? SidebarRow.TabRow else null
                val id = row?.item?.id ?: (binding.btnSidebarCloseTab.tag as? String)
                if (id != null) onCloseTab(id)
            }
            binding.sidebarTabIconContainer.setOnClickListener {
                val pos = bindingAdapterPosition
                val row = if (pos in rows.indices) rows[pos] as? SidebarRow.TabRow else null
                val item = row?.item ?: return@setOnClickListener
                if ((item.isMediaPlaying || item.isMuted) && onToggleMuteTab != null) {
                    onToggleMuteTab.invoke(item.id)
                } else {
                    onSelectTab(item.id)
                }
            }
        }

        fun updateCloseVisibility(item: TabStripAdapter.TabUiItem) {
            binding.btnSidebarCloseTab.visibility =
                if (shouldShowCloseButton(item.isActive, item.id == hoveredTabId)) {
                    View.VISIBLE
                } else {
                    View.INVISIBLE
                }
        }

        fun bind(row: SidebarRow.TabRow) {
            val item = row.item
            binding.sidebarTabRoot.tag = item.id
            binding.btnSidebarCloseTab.tag = item.id

            val themeCtx = themeContext ?: binding.root.context
            val density = binding.root.resources.displayMetrics.density
            val basePadDp = if (row.isInGroup) 14 else 8
            val trailPadDp = row.trailDepth.coerceIn(0, 4) * 12
            val startPadPx = ((basePadDp + trailPadDp) * density).roundToInt()
            binding.sidebarTabRoot.setPaddingRelative(
                startPadPx,
                binding.sidebarTabRoot.paddingTop,
                binding.sidebarTabRoot.paddingEnd,
                binding.sidebarTabRoot.paddingBottom
            )

            val parsedColor = item.groupColorHex?.takeIf { it.isNotBlank() }?.let {
                runCatching { Color.parseColor(it) }.getOrNull()
            }
            if (parsedColor != null) {
                binding.viewSidebarGroupAccent.setBackgroundColor(parsedColor)
                binding.viewSidebarGroupAccent.visibility = View.VISIBLE
            } else {
                binding.viewSidebarGroupAccent.visibility = View.GONE
            }

            bindTabIconAndBadge(
                item = item,
                themeCtx = themeCtx,
                iconView = binding.ivSidebarTabIcon,
                badgeView = binding.ivSidebarTabAudioBadge,
                iconContainer = binding.sidebarTabIconContainer
            )

            binding.tvSidebarTabTitle.text = item.title.ifBlank { "Untitled" }
            binding.tvSidebarTabTitle.setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_text_primary))
            binding.tvSidebarTabTitle.alpha = when {
                item.isHibernated -> 0.52f
                item.isActive -> 1.0f
                else -> 0.82f
            }

            updateCloseVisibility(item)
            binding.btnSidebarCloseTab.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    themeCtx,
                    if (item.isActive && item.isPrivate) R.color.dextop_private_accent else R.color.dextop_text_secondary
                )
            )
            binding.sidebarTabRoot.background = ContextCompat.getDrawable(
                themeCtx,
                when {
                    item.isActive && item.isPrivate -> R.drawable.bg_sidebar_tab_active_private
                    item.isActive -> R.drawable.bg_sidebar_tab_active
                    else -> R.drawable.bg_sidebar_tab_inactive
                }
            )
            binding.sidebarTabRoot.tooltipText = buildTooltip(item)
            binding.sidebarTabRoot.contentDescription = buildContentDescription(item)
        }
    }

    private inner class CompactTabViewHolder(
        private val binding: ItemSidebarTabCompactBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            attachTabPointerListeners(
                root = binding.sidebarCompactRoot,
                resolveTabId = {
                    val pos = bindingAdapterPosition
                    val row = if (pos in rows.indices) rows[pos] as? SidebarRow.TabRow else null
                    row?.item?.id ?: (binding.sidebarCompactRoot.tag as? String)
                }
            )
            binding.compactIconContainer.setOnClickListener {
                val pos = bindingAdapterPosition
                val row = if (pos in rows.indices) rows[pos] as? SidebarRow.TabRow else null
                val item = row?.item ?: return@setOnClickListener
                if ((item.isMediaPlaying || item.isMuted) && onToggleMuteTab != null) {
                    onToggleMuteTab.invoke(item.id)
                } else {
                    onSelectTab(item.id)
                }
            }
        }

        fun bind(row: SidebarRow.TabRow) {
            val item = row.item
            binding.sidebarCompactRoot.tag = item.id

            val themeCtx = themeContext ?: binding.root.context
            val parsedColor = item.groupColorHex?.takeIf { it.isNotBlank() }?.let {
                runCatching { Color.parseColor(it) }.getOrNull()
            }
            if (parsedColor != null) {
                if (item.isPinned) {
                    binding.viewCompactGroupLeft.visibility = View.GONE
                    binding.viewCompactGroupBottom.setBackgroundColor(parsedColor)
                    binding.viewCompactGroupBottom.visibility = View.VISIBLE
                } else {
                    binding.viewCompactGroupLeft.setBackgroundColor(parsedColor)
                    binding.viewCompactGroupLeft.visibility = View.VISIBLE
                    binding.viewCompactGroupBottom.visibility = View.GONE
                }
            } else {
                binding.viewCompactGroupLeft.visibility = View.GONE
                binding.viewCompactGroupBottom.visibility = View.GONE
            }

            bindTabIconAndBadge(
                item = item,
                themeCtx = themeCtx,
                iconView = binding.ivCompactIcon,
                badgeView = binding.ivCompactAudioBadge,
                iconContainer = binding.compactIconContainer
            )

            binding.sidebarCompactRoot.background = ContextCompat.getDrawable(
                themeCtx,
                when {
                    item.isActive && item.isPrivate -> R.drawable.bg_sidebar_tab_active_private
                    item.isActive -> R.drawable.bg_sidebar_tab_active
                    else -> R.drawable.bg_sidebar_tab_inactive
                }
            )
            binding.sidebarCompactRoot.tooltipText = buildTooltip(item)
            binding.sidebarCompactRoot.contentDescription = buildContentDescription(item)
        }
    }

    private inner class GroupHeaderViewHolder(
        private val binding: ItemSidebarGroupHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.sidebarGroupHeaderRoot.setOnClickListener {
                val pos = bindingAdapterPosition
                val row = if (pos in rows.indices) rows[pos] as? SidebarRow.GroupHeader else null
                val groupId = row?.group?.id ?: (binding.sidebarGroupHeaderRoot.tag as? String)
                if (groupId != null) onToggleGroupCollapsed?.invoke(groupId)
            }
        }

        fun bind(row: SidebarRow.GroupHeader) {
            val themeCtx = themeContext ?: binding.root.context
            val density = binding.root.resources.displayMetrics.density
            binding.sidebarGroupHeaderRoot.tag = row.group.id

            val parsedColor = runCatching { Color.parseColor(row.group.colorHex) }
                .getOrDefault(ContextCompat.getColor(themeCtx, R.color.dextop_accent))
            binding.viewGroupHeaderDot.backgroundTintList = ColorStateList.valueOf(parsedColor)
            binding.sidebarGroupHeaderRoot.background = ContextCompat.getDrawable(
                themeCtx,
                R.drawable.bg_sidebar_tab_inactive
            )

            val lp = binding.sidebarGroupHeaderRoot.layoutParams
            val targetHeight = ((if (compactMode) 18 else 28) * density).roundToInt()
            if (lp != null && lp.height != targetHeight) {
                lp.height = targetHeight
                binding.sidebarGroupHeaderRoot.layoutParams = lp
            }

            if (compactMode) {
                binding.sidebarGroupHeaderRoot.gravity = android.view.Gravity.CENTER
                binding.sidebarGroupHeaderRoot.setPaddingRelative(0, 0, 0, 0)
                binding.tvGroupHeaderName.visibility = View.GONE
                binding.tvGroupHeaderCount.visibility = View.GONE
                binding.ivGroupHeaderChevron.visibility = View.GONE
                (binding.viewGroupHeaderDot.layoutParams as? ViewGroup.MarginLayoutParams)?.let { dotLp ->
                    dotLp.marginEnd = 0
                    binding.viewGroupHeaderDot.layoutParams = dotLp
                }
            } else {
                binding.sidebarGroupHeaderRoot.gravity = android.view.Gravity.CENTER_VERTICAL
                val padStart = (8 * density).roundToInt()
                val padEnd = (6 * density).roundToInt()
                binding.sidebarGroupHeaderRoot.setPaddingRelative(padStart, 0, padEnd, 0)
                binding.tvGroupHeaderName.visibility = View.VISIBLE
                binding.tvGroupHeaderCount.visibility = View.VISIBLE
                binding.ivGroupHeaderChevron.visibility = View.VISIBLE
                (binding.viewGroupHeaderDot.layoutParams as? ViewGroup.MarginLayoutParams)?.let { dotLp ->
                    dotLp.marginEnd = (6 * density).roundToInt()
                    binding.viewGroupHeaderDot.layoutParams = dotLp
                }
                binding.tvGroupHeaderName.text = row.group.name
                binding.tvGroupHeaderName.setTextColor(
                    if (row.hasActiveTab) parsedColor
                    else ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
                )
                binding.tvGroupHeaderCount.text = row.memberCount.toString()
                binding.tvGroupHeaderCount.setTextColor(
                    ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
                )
                binding.ivGroupHeaderChevron.setImageResource(
                    if (row.group.collapsed) R.drawable.ic_chevron_right else R.drawable.ic_down
                )
                binding.ivGroupHeaderChevron.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
                )
            }
            val stateWord = if (row.group.collapsed) "collapsed" else "expanded"
            binding.sidebarGroupHeaderRoot.tooltipText = "${row.group.name} (${row.memberCount}, $stateWord)"
            binding.sidebarGroupHeaderRoot.contentDescription =
                "Tab group ${row.group.name}, ${row.memberCount} tabs, $stateWord. Tap to toggle."
        }
    }

    private fun buildTooltip(item: TabStripAdapter.TabUiItem): String? = when {
        item.url.isNotBlank() && item.title.isNotBlank() -> "${item.title}\n${item.url}"
        item.title.isNotBlank() -> item.title
        else -> item.url.ifBlank { null }
    }

    private fun buildContentDescription(item: TabStripAdapter.TabUiItem): String {
        val titleText = item.title.ifBlank { "Untitled" }
        return buildString {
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
    }

    companion object {
        internal const val VIEW_TYPE_TAB = 0
        internal const val VIEW_TYPE_TAB_COMPACT = 1
        internal const val VIEW_TYPE_GROUP_HEADER = 2
        internal const val PAYLOAD_HOVER_CHANGED = "hover_changed"

        internal fun shouldShowCloseButton(isActive: Boolean, isHovered: Boolean): Boolean =
            isActive || isHovered

        /**
         * Pure row builder for unpinned vertical sidebar tabs:
         * emits a [SidebarRow.GroupHeader] once per group, hides collapsed group
         * members (except the active tab so the user never loses track of it),
         * and preserves the relative tab order from [tabs].
         */
        fun buildRows(
            tabs: List<BrowserTab>,
            activeTabId: String?,
            groups: List<TabGroup>,
            tabTrailsEnabled: Boolean = false,
        ): List<SidebarRow> {
            val groupMap = if (groups.isEmpty()) emptyMap() else groups.associateBy { it.id }
            val items = tabs.map { tab ->
                val grp = tab.groupId?.let { groupMap[it] }
                TabStripAdapter.TabUiItem(
                    id = tab.id,
                    title = tab.title,
                    favicon = tab.favicon,
                    isPrivate = tab.isPrivate,
                    isPinned = tab.isPinned,
                    isActive = tab.id == activeTabId,
                    isHibernated = tab.isHibernated,
                    isMediaPlaying = tab.isMediaPlaying,
                    isMuted = tab.isMuted,
                    hasCrashed = tab.hasCrashed,
                    url = tab.url,
                    groupColorHex = grp?.colorHex,
                    groupName = grp?.name
                )
            }
            val groupIdsByTabId = tabs.associate { it.id to it.groupId }
            val depthsByTabId = if (tabTrailsEnabled && tabs.any { it.openerTabId != null }) {
                computeTrailDepthsMap(tabs, maxDepth = 4)
            } else {
                emptyMap()
            }
            return buildRowsFromItems(items, groups, groupIdsByTabId, depthsByTabId)
        }

        internal fun computeTrailDepthsMap(tabs: List<BrowserTab>, maxDepth: Int = 4): Map<String, Int> {
            if (tabs.isEmpty()) return emptyMap()
            if (com.dextop.rust.RustCore.available) {
                val ids = org.json.JSONArray().apply { tabs.forEach { put(it.id) } }
                val openers = org.json.JSONArray().apply {
                    tabs.forEach { put(it.openerTabId ?: org.json.JSONObject.NULL) }
                }
                val res = com.dextop.rust.RustCore.callOrNull(
                    "tabs.trailDepths",
                    org.json.JSONObject()
                        .put("ids", ids)
                        .put("openerIds", openers)
                        .put("maxDepth", maxDepth)
                )
                val arr = res?.optJSONArray("depths")
                if (arr != null && arr.length() == tabs.size) {
                    return buildMap {
                        for (i in tabs.indices) {
                            put(tabs[i].id, arr.optInt(i, 0).coerceIn(0, maxDepth))
                        }
                    }
                }
            }
            val byId = tabs.associateBy { it.id }
            return buildMap {
                for (tab in tabs) {
                    var d = 0
                    var cur: BrowserTab? = tab
                    val seen = mutableSetOf(tab.id)
                    while (d < maxDepth) {
                        val parentId = cur?.openerTabId ?: break
                        if (parentId in seen) break
                        val parent = byId[parentId] ?: break
                        seen.add(parentId)
                        d++
                        cur = parent
                    }
                    put(tab.id, d)
                }
            }
        }

        /** Pure JVM-testable variant of [buildRows] without requiring live [GeckoSession] instances. */
        internal fun buildRowsFromItems(
            items: List<TabStripAdapter.TabUiItem>,
            groups: List<TabGroup>,
            groupIdsByTabId: Map<String, String?>,
            trailDepthsByTabId: Map<String, Int> = emptyMap(),
        ): List<SidebarRow> {
            val groupMap = if (groups.isEmpty()) emptyMap() else groups.associateBy { it.id }
            val counts = mutableMapOf<String, Int>()
            val activeGroups = mutableSetOf<String>()
            for (item in items) {
                val gid = groupIdsByTabId[item.id] ?: continue
                if (gid in groupMap) {
                    counts[gid] = (counts[gid] ?: 0) + 1
                    if (item.isActive) activeGroups.add(gid)
                }
            }
            val emittedHeaders = mutableSetOf<String>()
            val result = mutableListOf<SidebarRow>()
            for (item in items) {
                val grp = groupIdsByTabId[item.id]?.let { groupMap[it] }
                if (grp != null && emittedHeaders.add(grp.id)) {
                    result.add(
                        SidebarRow.GroupHeader(
                            group = grp,
                            memberCount = counts[grp.id] ?: 0,
                            hasActiveTab = grp.id in activeGroups
                        )
                    )
                }
                if (grp != null && grp.collapsed && !item.isActive) {
                    continue
                }
                result.add(
                    SidebarRow.TabRow(
                        item = item,
                        isInGroup = grp != null,
                        trailDepth = trailDepthsByTabId[item.id] ?: 0
                    )
                )
            }
            return result
        }

        fun buildPinnedRows(
            pinnedTabs: List<BrowserTab>,
            activeTabId: String?,
            groups: List<TabGroup>,
        ): List<SidebarRow.TabRow> {
            val groupMap = if (groups.isEmpty()) emptyMap() else groups.associateBy { it.id }
            return pinnedTabs.map { tab ->
                val grp = tab.groupId?.let { groupMap[it] }
                SidebarRow.TabRow(
                    item = TabStripAdapter.TabUiItem(
                        id = tab.id,
                        title = tab.title,
                        favicon = tab.favicon,
                        isPrivate = tab.isPrivate,
                        isPinned = true,
                        isActive = tab.id == activeTabId,
                        isHibernated = tab.isHibernated,
                        isMediaPlaying = tab.isMediaPlaying,
                        isMuted = tab.isMuted,
                        hasCrashed = tab.hasCrashed,
                        url = tab.url,
                        groupColorHex = grp?.colorHex,
                        groupName = grp?.name
                    ),
                    isInGroup = grp != null
                )
            }
        }
    }
}
