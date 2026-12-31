package com.dextop.rust.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.data.TabGroup
import com.dextop.rust.databinding.ActivityBrowserBinding
import com.dextop.rust.dex.DexEnvironment
import com.dextop.rust.dex.SidebarSide
import com.dextop.rust.dex.SidebarTabMode
import com.dextop.rust.profiles.BrowserProfile
import com.dextop.rust.tabs.BrowserTab
import com.dextop.rust.tabs.TabManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Owns Samsung DeX vertical Sidebar Tabs & Compact Sidebar Rail UX.
 *
 * Uses a single [ActivityBrowserBinding.tabSidebarPanel] placed over a fixed
 * layout spacer (`sidebarLayoutSpacerStart` / `sidebarLayoutSpacerEnd`), so
 * hover-expanding the compact rail smoothly overlays the web viewport without
 * reflowing GeckoView's SurfaceView or duplicating adapters.
 */
class SidebarUiController(
    private val activity: BrowserActivity,
    private val binding: ActivityBrowserBinding,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val onOpenNewTab: () -> Unit,
    private val onOpenNewPrivateTab: () -> Unit,
    private val onCloseTab: (String) -> Unit,
    private val onShowTabContextMenu: (tabId: String, anchor: View) -> Unit,
    private val onShowSearchTabs: () -> Unit,
    private val onShowDexModeDialog: () -> Unit,
    private val onShowProfilesDialog: () -> Unit,
    private val onLayoutChanged: () -> Unit,
) {
    private val pinnedAdapter = SidebarTabAdapter(
        isPinnedGrid = true,
        onSelectTab = { tabId -> tabManager.selectTab(tabId) },
        onCloseTab = onCloseTab,
        onTabContextMenu = { tabId, anchor -> openContextMenuKeepingExpanded(tabId, anchor) },
        onToggleMuteTab = { tabId -> toggleMuteWithToast(tabId) },
    )

    private val tabsAdapter = SidebarTabAdapter(
        isPinnedGrid = false,
        onSelectTab = { tabId -> tabManager.selectTab(tabId) },
        onCloseTab = onCloseTab,
        onTabContextMenu = { tabId, anchor -> openContextMenuKeepingExpanded(tabId, anchor) },
        onToggleMuteTab = { tabId -> toggleMuteWithToast(tabId) },
        onToggleGroupCollapsed = { groupId -> tabManager.toggleGroupCollapsed(groupId) },
    )

    private var pinnedLayoutManager: GridLayoutManager? = null
    private var sidebarActive: Boolean = false
    private var currentMode: SidebarTabMode = SidebarTabMode.TOP
    private var currentSide: SidebarSide = SidebarSide.LEFT
    private var currentWidthDp: Int = DexEnvironment.SIDEBAR_WIDTH_DEFAULT_DP
    private var hoverExpandEnabled: Boolean = true
    private var isHoverExpanded: Boolean = false
    private var isPointerOverSidebar: Boolean = false
    private var isResizing: Boolean = false
    private var isContextMenuOpen: Boolean = false
    private var lastScrolledActiveTabId: String? = null
    private var widthAnimator: ValueAnimator? = null

    private val hoverEnterRunnable = Runnable {
        if (sidebarActive && currentMode == SidebarTabMode.COMPACT && hoverExpandEnabled && isPointerOverSidebar) {
            setHoverExpanded(true)
        }
    }

    private val hoverExitRunnable = Runnable {
        if (sidebarActive && currentMode == SidebarTabMode.COMPACT && !isPointerOverSidebar &&
            !tabsAdapter.isDragging && !pinnedAdapter.isDragging && !isContextMenuOpen
        ) {
            setHoverExpanded(false)
        }
    }

    fun setup() {
        val gridLm = GridLayoutManager(activity, 4)
        pinnedLayoutManager = gridLm
        binding.sidebarPinnedRecycler.apply {
            layoutManager = gridLm
            adapter = pinnedAdapter
            itemAnimator = null
            defaultFocusHighlightEnabled = false
        }
        binding.sidebarTabsRecycler.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.VERTICAL, false)
            adapter = tabsAdapter
            itemAnimator = null
            defaultFocusHighlightEnabled = false
        }

        attachDragHelper(
            recyclerView = binding.sidebarPinnedRecycler,
            adapter = pinnedAdapter,
            movementFlags = ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        )
        attachDragHelper(
            recyclerView = binding.sidebarTabsRecycler,
            adapter = tabsAdapter,
            movementFlags = ItemTouchHelper.UP or ItemTouchHelper.DOWN
        )

        binding.sidebarDexBadge.setOnClickListener { onShowDexModeDialog() }
        binding.sidebarProfilePill.setOnClickListener { onShowProfilesDialog() }
        binding.btnSidebarCompactProfile.setOnClickListener { onShowProfilesDialog() }
        binding.btnSidebarSearchTabs.setOnClickListener { onShowSearchTabs() }
        binding.btnSidebarUtilityDrawer.setOnClickListener {
            val active = tabManager.activeTab()
            UtilityDrawerController.showMenu(
                activity = activity,
                app = app,
                currentTitle = active?.title.orEmpty(),
                currentUrl = active?.url.orEmpty(),
                onOpenUrl = { url -> tabManager.loadInActiveTab(url) }
            )
        }
        binding.btnSidebarCompactSearch.setOnClickListener { onShowSearchTabs() }
        binding.btnSidebarCollapse.setOnClickListener {
            app.repository.sidebarTabMode = SidebarTabMode.COMPACT
            onLayoutChanged()
        }
        binding.btnSidebarCompactExpand.setOnClickListener {
            setHoverExpanded(false)
            app.repository.sidebarTabMode = SidebarTabMode.SIDEBAR
            onLayoutChanged()
        }
        binding.btnSidebarNewTab.setOnClickListener { onOpenNewTab() }
        binding.btnSidebarNewTab.setOnLongClickListener { v ->
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onOpenNewPrivateTab()
            true
        }

        setupResizeHandle()
        binding.tabSidebarPanel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                updatePinnedSectionMaxHeight()
            }
        }
    }

    private fun setupResizeHandle() {
        var startRawX = 0f
        var startWidthDp = currentWidthDp
        binding.sidebarResizeHandle.setOnTouchListener { _, event ->
            if (!sidebarActive || currentMode != SidebarTabMode.SIDEBAR) return@setOnTouchListener false
            val density = activity.resources.displayMetrics.density
            if (density <= 0f) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isResizing = true
                    startRawX = event.rawX
                    startWidthDp = currentWidthDp
                    binding.sidebarResizeHandle.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaPx = event.rawX - startRawX
                    val signedDeltaDp = ((if (currentSide == SidebarSide.LEFT) deltaPx else -deltaPx) / density).roundToInt()
                    val clamped = DexEnvironment.clampSidebarWidthDp(startWidthDp + signedDeltaDp)
                    if (clamped != currentWidthDp) {
                        currentWidthDp = clamped
                        applyWidthImmediate(clamped, updateSpacer = true)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isResizing = false
                    app.repository.sidebarWidthDp = currentWidthDp
                    binding.sidebarResizeHandle.parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

    private fun attachDragHelper(
        recyclerView: RecyclerView,
        adapter: SidebarTabAdapter,
        movementFlags: Int,
    ) {
        val helper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || !adapter.isTabRow(pos)) return 0
                return makeMovementFlags(movementFlags, 0)
            }

            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = vh.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                return adapter.swapDuringDrag(from, to)
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun isItemViewSwipeEnabled(): Boolean = false

            override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(vh, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    adapter.beginDragSession()
                }
            }

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                val orderedIds = adapter.endDragSession()
                val reordered = orderedIds.size > 1 && tabManager.reorderTabsByIds(orderedIds)
                if (!reordered) {
                    adapter.flushPendingAfterDrag()
                }
                scheduleHoverExitIfNeeded()
            }
        })
        helper.attachToRecyclerView(recyclerView)
    }

    private fun openContextMenuKeepingExpanded(tabId: String, anchor: View) {
        isContextMenuOpen = true
        binding.tabSidebarPanel.removeCallbacks(hoverExitRunnable)
        onShowTabContextMenu(tabId, anchor)
        // Clear menu guard once the UI loop returns from click/dismiss; PopupMenu doesn't expose an
        // external listener via our shared helper, so use a short post-release fallback.
        binding.tabSidebarPanel.postDelayed({
            isContextMenuOpen = false
            scheduleHoverExitIfNeeded()
        }, 600L)
    }

    private fun toggleMuteWithToast(tabId: String) {
        val muted = tabManager.toggleMuteTab(tabId)
        if (muted != null) {
            Toast.makeText(
                activity,
                if (muted) "Tab muted" else "Tab unmuted",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun toggleFromShortcutOrButton() {
        val next = when (app.repository.sidebarTabMode) {
            SidebarTabMode.TOP -> SidebarTabMode.SIDEBAR
            SidebarTabMode.SIDEBAR -> SidebarTabMode.COMPACT
            SidebarTabMode.COMPACT -> SidebarTabMode.SIDEBAR
        }
        app.repository.sidebarTabMode = next
        setHoverExpanded(false)
        onLayoutChanged()
    }

    fun applyState(
        active: Boolean,
        mode: SidebarTabMode,
        side: SidebarSide,
        widthDp: Int,
        hoverExpand: Boolean,
    ) {
        val wasCompact = currentMode == SidebarTabMode.COMPACT
        sidebarActive = active
        currentMode = mode
        currentSide = side
        currentWidthDp = DexEnvironment.clampSidebarWidthDp(widthDp)
        hoverExpandEnabled = hoverExpand

        if (!active) {
            cancelHoverCallbacks()
            isHoverExpanded = false
            isPointerOverSidebar = false
            tabsAdapter.setHoveredTabId(null)
            binding.sidebarLayoutSpacerStart.visibility = View.GONE
            binding.sidebarLayoutSpacerEnd.visibility = View.GONE
            binding.tabSidebarPanel.visibility = View.GONE
            binding.tabSidebarPanel.elevation = 0f
            return
        }

        if (!hoverExpand || mode != SidebarTabMode.COMPACT) {
            cancelHoverCallbacks()
            isHoverExpanded = false
        }

        binding.tabSidebarPanel.visibility = View.VISIBLE
        val isLeft = side == SidebarSide.LEFT
        val visualExpanded = mode == SidebarTabMode.SIDEBAR || isHoverExpanded
        val spacerDp = if (mode == SidebarTabMode.SIDEBAR) currentWidthDp else DexEnvironment.SIDEBAR_COMPACT_WIDTH_DP
        val spacerPx = dpToPx(spacerDp)

        val startSpacer = binding.sidebarLayoutSpacerStart
        val endSpacer = binding.sidebarLayoutSpacerEnd
        startSpacer.visibility = if (isLeft) View.VISIBLE else View.GONE
        endSpacer.visibility = if (isLeft) View.GONE else View.VISIBLE
        val activeSpacer = if (isLeft) startSpacer else endSpacer
        if (activeSpacer.layoutParams.width != spacerPx) {
            activeSpacer.layoutParams = activeSpacer.layoutParams.apply { width = spacerPx }
        }

        val panelLp = binding.tabSidebarPanel.layoutParams as FrameLayout.LayoutParams
        val targetGravity = if (isLeft) Gravity.START else Gravity.END
        if (panelLp.gravity != targetGravity) {
            panelLp.gravity = targetGravity
            binding.tabSidebarPanel.layoutParams = panelLp
        }

        val dividerLp = binding.sidebarEdgeDivider.layoutParams as FrameLayout.LayoutParams
        val handleLp = binding.sidebarResizeHandle.layoutParams as FrameLayout.LayoutParams
        val edgeGravity = if (isLeft) Gravity.END else Gravity.START
        if (dividerLp.gravity != edgeGravity) {
            dividerLp.gravity = edgeGravity
            binding.sidebarEdgeDivider.layoutParams = dividerLp
        }
        if (handleLp.gravity != edgeGravity) {
            handleLp.gravity = edgeGravity
            binding.sidebarResizeHandle.layoutParams = handleLp
        }

        binding.btnSidebarCollapse.setImageResource(
            if (isLeft) R.drawable.ic_chevron_left else R.drawable.ic_chevron_right
        )
        binding.btnSidebarCompactExpand.setImageResource(
            if (isLeft) R.drawable.ic_chevron_right else R.drawable.ic_chevron_left
        )

        binding.tabSidebarPanel.elevation = if (isHoverExpanded) dpToPx(10).toFloat() else 0f
        binding.sidebarResizeHandle.visibility =
            if (mode == SidebarTabMode.SIDEBAR) View.VISIBLE else View.GONE

        applyVisualChrome(expanded = visualExpanded)
        val panelTargetDp = if (visualExpanded) currentWidthDp else DexEnvironment.SIDEBAR_COMPACT_WIDTH_DP
        if (!wasCompact || !isHoverExpanded) {
            applyWidthImmediate(panelTargetDp, updateSpacer = false)
        }
    }

    private fun applyVisualChrome(expanded: Boolean) {
        binding.sidebarHeaderRow.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.sidebarCompactHeader.visibility = if (expanded) View.GONE else View.VISIBLE
        binding.tvSidebarNewTabLabel.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.tvSidebarTabCount.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.btnSidebarCompactSearch.visibility = if (expanded) View.GONE else View.VISIBLE

        val newTabRoot = binding.btnSidebarNewTab
        newTabRoot.gravity = if (expanded) Gravity.CENTER_VERTICAL else Gravity.CENTER
        val newTabPad = dpToPx(if (expanded) 8 else 0)
        newTabRoot.setPaddingRelative(newTabPad, 0, newTabPad, 0)

        val span = if (expanded) DexEnvironment.computePinnedGridSpan(currentWidthDp) else 1
        pinnedLayoutManager?.spanCount = span
        // Match sidebarPinnedRecycler's 4dp horizontal padding in compact mode so unpinned
        // compact tiles center identically inside the 48dp rail instead of hugging the left edge.
        val tabsHorizPad = dpToPx(if (expanded) 0 else 4)
        if (binding.sidebarTabsRecycler.paddingStart != tabsHorizPad ||
            binding.sidebarTabsRecycler.paddingEnd != tabsHorizPad
        ) {
            binding.sidebarTabsRecycler.setPaddingRelative(
                tabsHorizPad,
                binding.sidebarTabsRecycler.paddingTop,
                tabsHorizPad,
                binding.sidebarTabsRecycler.paddingBottom
            )
        }
        if (!expanded) {
            tabsAdapter.setHoveredTabId(null)
        }
        pinnedAdapter.setCompactMode(!expanded)
        tabsAdapter.setCompactMode(!expanded)
        updatePinnedSectionMaxHeight()
    }

    private fun applyWidthImmediate(widthDp: Int, updateSpacer: Boolean) {
        val widthPx = dpToPx(widthDp)
        val panelLp = binding.tabSidebarPanel.layoutParams
        if (panelLp.width != widthPx) {
            panelLp.width = widthPx
            binding.tabSidebarPanel.layoutParams = panelLp
        }
        if (updateSpacer) {
            val activeSpacer = if (currentSide == SidebarSide.LEFT) {
                binding.sidebarLayoutSpacerStart
            } else {
                binding.sidebarLayoutSpacerEnd
            }
            if (activeSpacer.layoutParams.width != widthPx) {
                activeSpacer.layoutParams = activeSpacer.layoutParams.apply { width = widthPx }
            }
        }
        if (currentMode == SidebarTabMode.SIDEBAR || isHoverExpanded) {
            pinnedLayoutManager?.spanCount = DexEnvironment.computePinnedGridSpan(widthDp)
        }
        updatePinnedSectionMaxHeight()
    }

    private fun setHoverExpanded(expand: Boolean) {
        if (isHoverExpanded == expand) return
        if (expand && (!sidebarActive || currentMode != SidebarTabMode.COMPACT || !hoverExpandEnabled)) return
        isHoverExpanded = expand
        val startPx = binding.tabSidebarPanel.width.takeIf { it > 0 }
            ?: dpToPx(if (expand) DexEnvironment.SIDEBAR_COMPACT_WIDTH_DP else currentWidthDp)
        val endPx = dpToPx(if (expand) currentWidthDp else DexEnvironment.SIDEBAR_COMPACT_WIDTH_DP)

        widthAnimator?.cancel()
        if (expand) {
            binding.tabSidebarPanel.elevation = dpToPx(10).toFloat()
            applyVisualChrome(expanded = true)
        }
        widthAnimator = ValueAnimator.ofInt(startPx, endPx).apply {
            duration = 120L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val lp = binding.tabSidebarPanel.layoutParams
                lp.width = anim.animatedValue as Int
                binding.tabSidebarPanel.layoutParams = lp
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!expand && !isHoverExpanded && currentMode == SidebarTabMode.COMPACT) {
                        applyVisualChrome(expanded = false)
                        binding.tabSidebarPanel.elevation = 0f
                    }
                }
            })
            start()
        }
    }

    /**
     * Routes mouse/trackpad ACTION_SCROLL strictly based on pointer window coordinates:
     * - Outside [ActivityBrowserBinding.tabSidebarPanel]: returns false so GeckoView scrolls the website.
     * - Inside the sidebar panel: scrolls the hovered tab list (pinned grid or open tabs) and always
     *   consumes the event so scrolling never leaks through to the website underneath.
     */
    fun handleScrollEvent(event: MotionEvent): Boolean {
        if (!sidebarActive || binding.tabSidebarPanel.visibility != View.VISIBLE) return false
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return false
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return false

        val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (vScroll == 0f && hScroll == 0f) return false

        val x = event.x
        val y = event.y
        val panelLoc = IntArray(2)
        binding.tabSidebarPanel.getLocationInWindow(panelLoc)
        val insidePanel = containsPoint(
            panelLoc[0], panelLoc[1],
            binding.tabSidebarPanel.width, binding.tabSidebarPanel.height,
            x, y
        )
        if (!insidePanel) return false

        isPointerOverSidebar = true
        if (vScroll != 0f) {
            val pinnedVisible = binding.sidebarPinnedRecycler.visibility == View.VISIBLE
            val insidePinned = if (pinnedVisible) {
                val pinnedLoc = IntArray(2)
                binding.sidebarPinnedRecycler.getLocationInWindow(pinnedLoc)
                containsPoint(
                    pinnedLoc[0], pinnedLoc[1],
                    binding.sidebarPinnedRecycler.width, binding.sidebarPinnedRecycler.height,
                    x, y
                )
            } else {
                false
            }
            val dy = computeWheelScrollDy(vScroll, dpToPx(64))
            if (dy != 0) {
                when (resolveScrollTarget(insidePanel = true, insidePinned = insidePinned, pinnedVisible = pinnedVisible)) {
                    ScrollTarget.PINNED -> binding.sidebarPinnedRecycler.scrollBy(0, dy)
                    ScrollTarget.TABS -> {
                        binding.sidebarTabsRecycler.scrollBy(0, dy)
                        if (currentMode == SidebarTabMode.SIDEBAR || isHoverExpanded) {
                            updateHoveredTabAt(x, y)
                        }
                    }
                    ScrollTarget.NONE -> Unit
                }
            }
        }
        // Always consume wheel events inside the sidebar so they never chain into the website.
        return true
    }

    /**
     * Hit-tests the outer bounds of visible tab rows in window coordinates so hovering over
     * a row's close button or clickable audio favicon never triggers HOVER_EXIT flicker.
     */
    private fun updateHoveredTabAt(windowX: Float, windowY: Float) {
        if (!sidebarActive || (currentMode != SidebarTabMode.SIDEBAR && !isHoverExpanded)) {
            tabsAdapter.setHoveredTabId(null)
            return
        }
        val rv = binding.sidebarTabsRecycler
        val rvLoc = IntArray(2)
        rv.getLocationInWindow(rvLoc)
        if (!containsPoint(rvLoc[0], rvLoc[1], rv.width, rv.height, windowX, windowY)) {
            tabsAdapter.setHoveredTabId(null)
            return
        }
        var hitTabId: String? = null
        val childLoc = IntArray(2)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            child.getLocationInWindow(childLoc)
            if (containsPoint(childLoc[0], childLoc[1], child.width, child.height, windowX, windowY)) {
                val pos = rv.getChildAdapterPosition(child)
                val row = if (pos != RecyclerView.NO_POSITION) {
                    tabsAdapter.currentRows.getOrNull(pos) as? SidebarTabAdapter.SidebarRow.TabRow
                } else {
                    null
                }
                hitTabId = row?.item?.id
                break
            }
        }
        tabsAdapter.setHoveredTabId(hitTabId)
    }

    /** Called from BrowserActivity.dispatchGenericMotionEvent so hover works smoothly over child rows. */
    fun handlePointerMotion(event: MotionEvent) {
        if (!sidebarActive || isResizing) return

        // Update single-source-of-truth hoveredTabId in both expanded and hover-expanded compact modes.
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                updateHoveredTabAt(event.x, event.y)
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val rv = binding.sidebarTabsRecycler
                val rvLoc = IntArray(2)
                rv.getLocationInWindow(rvLoc)
                if (!containsPoint(rvLoc[0], rvLoc[1], rv.width, rv.height, event.x, event.y)) {
                    tabsAdapter.setHoveredTabId(null)
                }
            }
        }

        if (currentMode != SidebarTabMode.COMPACT || !hoverExpandEnabled) {
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val loc = IntArray(2)
                binding.tabSidebarPanel.getLocationInWindow(loc)
                val inside = containsPoint(
                    loc[0], loc[1],
                    binding.tabSidebarPanel.width, binding.tabSidebarPanel.height,
                    event.x, event.y
                )
                if (inside != isPointerOverSidebar) {
                    isPointerOverSidebar = inside
                    if (inside) {
                        binding.tabSidebarPanel.removeCallbacks(hoverExitRunnable)
                        if (!isHoverExpanded) {
                            binding.tabSidebarPanel.removeCallbacks(hoverEnterRunnable)
                            binding.tabSidebarPanel.postDelayed(hoverEnterRunnable, 180L)
                        }
                    } else {
                        binding.tabSidebarPanel.removeCallbacks(hoverEnterRunnable)
                        scheduleHoverExitIfNeeded()
                    }
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                // Only collapse if pointer really exited the panel (not just entering a child).
                val loc = IntArray(2)
                binding.tabSidebarPanel.getLocationInWindow(loc)
                val stillInside = containsPoint(
                    loc[0], loc[1],
                    binding.tabSidebarPanel.width, binding.tabSidebarPanel.height,
                    event.x, event.y
                )
                if (!stillInside) {
                    isPointerOverSidebar = false
                    binding.tabSidebarPanel.removeCallbacks(hoverEnterRunnable)
                    scheduleHoverExitIfNeeded()
                }
            }
        }
    }

    private fun scheduleHoverExitIfNeeded() {
        if (currentMode != SidebarTabMode.COMPACT || !isHoverExpanded || isPointerOverSidebar) return
        if (tabsAdapter.isDragging || pinnedAdapter.isDragging || isContextMenuOpen) return
        binding.tabSidebarPanel.removeCallbacks(hoverExitRunnable)
        binding.tabSidebarPanel.postDelayed(hoverExitRunnable, 220L)
    }

    fun submitTabs(tabs: List<BrowserTab>, activeId: String?, groups: List<TabGroup>) {
        binding.tvSidebarTabCount.text = tabs.size.toString()
        val pinnedTabs = tabs.filter { it.isPinned }
        val unpinnedTabs = tabs.filterNot { it.isPinned }
        val pinnedRows = SidebarTabAdapter.buildPinnedRows(pinnedTabs, activeId, groups)
        val unpinnedRows = SidebarTabAdapter.buildRows(
            unpinnedTabs,
            activeId,
            groups,
            tabTrailsEnabled = app.repository.tabTrailsEnabled
        )

        val hasPinned = pinnedRows.isNotEmpty()
        binding.sidebarPinnedRecycler.visibility = if (hasPinned) View.VISIBLE else View.GONE
        binding.sidebarPinnedDivider.visibility = if (hasPinned) View.VISIBLE else View.GONE
        binding.btnSidebarUtilityDrawer.visibility =
            if ((currentMode == SidebarTabMode.SIDEBAR || isHoverExpanded) && app.repository.dexUtilityDrawerEnabled) {
                View.VISIBLE
            } else {
                View.GONE
            }

        pinnedAdapter.submitList(pinnedRows)
        tabsAdapter.submitList(unpinnedRows) {
            if (activeId != null && activeId != lastScrolledActiveTabId) {
                lastScrolledActiveTabId = activeId
                val activePos = unpinnedRows.indexOfFirst {
                    it is SidebarTabAdapter.SidebarRow.TabRow && it.item.id == activeId
                }
                if (activePos in unpinnedRows.indices) {
                    binding.sidebarTabsRecycler.smoothScrollToPosition(activePos)
                }
            }
        }
        updatePinnedSectionMaxHeight()
    }

    private fun updatePinnedSectionMaxHeight() {
        val pinnedCount = pinnedAdapter.itemCount
        if (pinnedCount <= 0) return
        val panelHeight = binding.tabSidebarPanel.height
        if (panelHeight <= 0) return
        val headerHeight = if (binding.sidebarHeaderRow.visibility == View.VISIBLE) {
            binding.sidebarHeaderRow.height.takeIf { it > 0 } ?: dpToPx(38)
        } else {
            binding.sidebarCompactHeader.height.takeIf { it > 0 } ?: dpToPx(70)
        }
        val footerHeight = (binding.sidebarFooterRow.height.takeIf { it > 0 } ?: dpToPx(40)) +
            (if (binding.btnSidebarCompactSearch.visibility == View.VISIBLE) dpToPx(38) else 0) +
            dpToPx(10)
        val spanCount = (pinnedLayoutManager?.spanCount ?: 1).coerceAtLeast(1)
        val targetHeight = computePinnedSectionHeightPx(
            panelHeightPx = panelHeight,
            chromeHeightPx = headerHeight + footerHeight,
            pinnedCount = pinnedCount,
            spanCount = spanCount,
            rowHeightPx = dpToPx(38),
            unpinnedCount = tabsAdapter.itemCount,
            minTabsHeightPx = dpToPx(96),
            minPinnedHeightPx = dpToPx(76)
        )
        val lp = binding.sidebarPinnedRecycler.layoutParams
        if (lp != null && lp.height != targetHeight) {
            lp.height = targetHeight
            binding.sidebarPinnedRecycler.layoutParams = lp
        }
    }

    fun bindProfile(profile: BrowserProfile) {
        val colorList = ColorStateList.valueOf(profile.colorTag.colorHex)
        binding.viewSidebarProfileDot.backgroundTintList = colorList
        binding.viewSidebarCompactProfileDot.backgroundTintList = colorList
        val proxyBadge = profile.proxy.compactBadgeLabel()
        val label = if (proxyBadge.isNotEmpty()) "${profile.name} · $proxyBadge" else profile.name
        binding.tvSidebarProfileName.text = label
        binding.btnSidebarCompactProfile.tooltipText = "Profile: $label (click to switch)"
    }

    fun updateDexBadgeText(text: CharSequence) {
        binding.sidebarDexBadge.text = text
    }

    fun applyLiveTheme(themeCtx: Context, isPrivate: Boolean) {
        val surfaceBg = ContextCompat.getColor(
            themeCtx,
            if (isPrivate) R.color.dextop_private_surface else R.color.dextop_tab_strip_bg
        )
        val dividerColor = ContextCompat.getColor(themeCtx, R.color.dextop_divider)
        val textPrimary = ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
        val textSecondary = ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
        val accent = ContextCompat.getColor(themeCtx, R.color.dextop_accent)
        val textPrimaryList = ColorStateList.valueOf(textPrimary)

        binding.tabSidebarPanel.setBackgroundColor(surfaceBg)
        binding.sidebarPinnedDivider.setBackgroundColor(dividerColor)
        binding.sidebarFooterDivider.setBackgroundColor(dividerColor)
        binding.sidebarEdgeDivider.setBackgroundColor(dividerColor)

        binding.sidebarDexBadge.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_dex_badge)
        binding.sidebarDexBadge.setTextColor(accent)
        binding.sidebarProfilePill.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_profile_pill)
        binding.tvSidebarProfileName.setTextColor(textPrimary)
        binding.btnSidebarNewTab.background = ContextCompat.getDrawable(themeCtx, R.drawable.bg_sidebar_tab_inactive)
        binding.ivSidebarNewTabIcon.imageTintList = textPrimaryList
        binding.tvSidebarNewTabLabel.setTextColor(textPrimary)
        binding.tvSidebarTabCount.setTextColor(textSecondary)

        listOf(
            binding.btnSidebarSearchTabs,
            binding.btnSidebarCollapse,
            binding.btnSidebarCompactExpand,
            binding.btnSidebarCompactSearch
        ).forEach { it.imageTintList = textPrimaryList }

        pinnedAdapter.setThemeContext(themeCtx)
        tabsAdapter.setThemeContext(themeCtx)
    }

    fun showQuickModeMenu(anchor: View) {
        val menu = PopupMenu(activity, anchor)
        val mode = app.repository.sidebarTabMode
        val side = app.repository.sidebarSide
        val hover = app.repository.sidebarHoverExpand
        menu.menu.add(0, 1, 0, "Top tabs").apply { isCheckable = true; isChecked = mode == SidebarTabMode.TOP }
        menu.menu.add(0, 2, 1, "Sidebar tabs (Expanded)").apply { isCheckable = true; isChecked = mode == SidebarTabMode.SIDEBAR }
        menu.menu.add(0, 3, 2, "Compact sidebar (Icons only)").apply { isCheckable = true; isChecked = mode == SidebarTabMode.COMPACT }
        menu.menu.add(1, 4, 3, if (side == SidebarSide.LEFT) "Move sidebar to right" else "Move sidebar to left")
        menu.menu.add(1, 5, 4, "Expand compact sidebar on hover").apply { isCheckable = true; isChecked = hover }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { app.repository.sidebarTabMode = SidebarTabMode.TOP; setHoverExpanded(false); onLayoutChanged(); true }
                2 -> { app.repository.sidebarTabMode = SidebarTabMode.SIDEBAR; setHoverExpanded(false); onLayoutChanged(); true }
                3 -> { app.repository.sidebarTabMode = SidebarTabMode.COMPACT; setHoverExpanded(false); onLayoutChanged(); true }
                4 -> {
                    app.repository.sidebarSide = if (side == SidebarSide.LEFT) SidebarSide.RIGHT else SidebarSide.LEFT
                    onLayoutChanged()
                    true
                }
                5 -> {
                    app.repository.sidebarHoverExpand = !hover
                    onLayoutChanged()
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    fun showTabLayoutDialog() {
        val modes = SidebarTabMode.entries
        val currentModeNow = app.repository.sidebarTabMode
        val currentSideNow = app.repository.sidebarSide
        val currentHoverNow = app.repository.sidebarHoverExpand
        val options = arrayOf(
            "Top tabs (Default)",
            "Sidebar tabs (Expanded, resizable)",
            "Compact sidebar tabs (48dp icons only)",
            "Sidebar side: ${currentSideNow.label} (tap to flip)",
            "Expand compact sidebar on hover: ${if (currentHoverNow) "On" else "Off"}"
        )
        val checkedIdx = modes.indexOf(currentModeNow).coerceAtLeast(0)
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle("Tab Layout (Samsung DeX)")
            .setSingleChoiceItems(options, checkedIdx) { dialog, which ->
                when (which) {
                    0 -> { app.repository.sidebarTabMode = SidebarTabMode.TOP; setHoverExpanded(false); onLayoutChanged() }
                    1 -> { app.repository.sidebarTabMode = SidebarTabMode.SIDEBAR; setHoverExpanded(false); onLayoutChanged() }
                    2 -> { app.repository.sidebarTabMode = SidebarTabMode.COMPACT; setHoverExpanded(false); onLayoutChanged() }
                    3 -> {
                        val next = if (currentSideNow == SidebarSide.LEFT) SidebarSide.RIGHT else SidebarSide.LEFT
                        app.repository.sidebarSide = next
                        onLayoutChanged()
                        Toast.makeText(activity, "Sidebar moved to ${next.label}", Toast.LENGTH_SHORT).show()
                    }
                    4 -> {
                        val next = !currentHoverNow
                        app.repository.sidebarHoverExpand = next
                        onLayoutChanged()
                        Toast.makeText(
                            activity,
                            if (next) "Hover-expand enabled" else "Hover-expand disabled",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
        ResponsiveDialog.apply(dlg)
    }

    fun onPause() {
        cancelHoverCallbacks()
        tabsAdapter.setHoveredTabId(null)
        if (isHoverExpanded) {
            isHoverExpanded = false
            isPointerOverSidebar = false
            if (sidebarActive && currentMode == SidebarTabMode.COMPACT) {
                applyVisualChrome(expanded = false)
                applyWidthImmediate(DexEnvironment.SIDEBAR_COMPACT_WIDTH_DP, updateSpacer = false)
                binding.tabSidebarPanel.elevation = 0f
            }
        }
    }

    fun onDestroy() {
        cancelHoverCallbacks()
        widthAnimator?.cancel()
        widthAnimator = null
    }

    private fun cancelHoverCallbacks() {
        binding.tabSidebarPanel.removeCallbacks(hoverEnterRunnable)
        binding.tabSidebarPanel.removeCallbacks(hoverExitRunnable)
    }

    private fun dpToPx(dp: Int): Int = (dp * activity.resources.displayMetrics.density).roundToInt()

    internal enum class ScrollTarget { NONE, PINNED, TABS }

    companion object {
        internal const val WRAP_CONTENT_PX = ViewGroup.LayoutParams.WRAP_CONTENT

        internal fun containsPoint(
            left: Int,
            top: Int,
            width: Int,
            height: Int,
            x: Float,
            y: Float,
        ): Boolean {
            if (width <= 0 || height <= 0) return false
            return x >= left && x < left + width && y >= top && y < top + height
        }

        /**
         * Converts Android MotionEvent.AXIS_VSCROLL (positive = scroll up, negative = scroll down)
         * into RecyclerView.scrollBy dy pixels, preserving tiny non-zero trackpad deltas.
         */
        internal fun computeWheelScrollDy(vScroll: Float, stepPx: Int): Int {
            if (vScroll == 0f || stepPx <= 0) return 0
            val dy = (-vScroll * stepPx).roundToInt()
            return if (dy == 0) {
                if (vScroll > 0f) -1 else 1
            } else {
                dy
            }
        }

        internal fun resolveScrollTarget(
            insidePanel: Boolean,
            insidePinned: Boolean,
            pinnedVisible: Boolean,
        ): ScrollTarget = when {
            !insidePanel -> ScrollTarget.NONE
            pinnedVisible && insidePinned -> ScrollTarget.PINNED
            else -> ScrollTarget.TABS
        }

        /**
         * Caps the pinned-tabs grid height so many pinned tabs scroll independently instead of
         * starving the unpinned tabs list below them.
         */
        internal fun computePinnedSectionHeightPx(
            panelHeightPx: Int,
            chromeHeightPx: Int,
            pinnedCount: Int,
            spanCount: Int,
            rowHeightPx: Int,
            unpinnedCount: Int,
            minTabsHeightPx: Int,
            minPinnedHeightPx: Int,
        ): Int {
            if (panelHeightPx <= 0 || pinnedCount <= 0 || rowHeightPx <= 0) return WRAP_CONTENT_PX
            val safeSpan = spanCount.coerceAtLeast(1)
            val rows = ceil(pinnedCount.toDouble() / safeSpan.toDouble()).toInt().coerceAtLeast(1)
            val contentPx = rows * rowHeightPx
            val availablePx = (panelHeightPx - chromeHeightPx).coerceAtLeast(rowHeightPx)
            val capPx = if (unpinnedCount > 0) {
                val maxSharePx = maxOf((panelHeightPx * 0.38f).roundToInt(), minPinnedHeightPx)
                val reserveForTabsPx = (availablePx - minTabsHeightPx).coerceAtLeast(rowHeightPx)
                minOf(maxSharePx, reserveForTabsPx)
            } else {
                availablePx
            }
            return if (contentPx > capPx) capPx else WRAP_CONTENT_PX
        }
    }
}
