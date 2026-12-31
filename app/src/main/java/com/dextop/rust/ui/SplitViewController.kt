package com.dextop.rust.ui

import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.tabs.BrowserTab
import com.dextop.rust.tabs.TabManager
import org.mozilla.geckoview.GeckoView

/**
 * Opt-in Samsung DeX Split-Screen controller.
 * Lazily inflates a secondary GeckoView inside the viewport host only when opened,
 * clamps splitter ratio to 30%..70%, never mutates GeckoView background drawables,
 * and releases the secondary session cleanly on close to reclaim RAM.
 */
class SplitViewController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val viewportHost: ViewGroup,
    private val primaryGeckoView: GeckoView
) {
    private var splitActive: Boolean = false
    private var splitRatio: Float = 0.5f
    private var secondaryContainer: FrameLayout? = null
    private var secondaryGeckoView: GeckoView? = null
    private var dividerView: View? = null
    private var headerBar: LinearLayout? = null
    private var secondaryTab: BrowserTab? = null
    private var originalPrimaryLp: ViewGroup.LayoutParams? = null

    val isActive: Boolean get() = splitActive

    fun toggle(initialUrl: String? = null) {
        if (splitActive) {
            close()
        } else {
            open(initialUrl ?: app.repository.homeUrl)
        }
    }

    fun open(url: String) {
        if (splitActive) {
            secondaryTab?.session?.loadUri(url)
            return
        }
        val parentRow = primaryGeckoView.parent as? ViewGroup ?: return
        if (parentRow !== viewportHost) return

        val density = activity.resources.displayMetrics.density
        val dividerPx = (6 * density).toInt().coerceAtLeast(4)
        originalPrimaryLp = primaryGeckoView.layoutParams

        val secTab = tabManager.openNewTab(
            initialUrl = url,
            isPrivate = tabManager.activeTab()?.isPrivate == true,
            desktopMode = true,
            select = false,
            openerTabId = tabManager.activeTab()?.id
        )
        secondaryTab = secTab

        val secWrapper = FrameLayout(activity)
        val secView = GeckoView(activity).apply {
            defaultFocusHighlightEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setSession(secTab.session)
        }
        secWrapper.addView(secView)

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(210, 15, 23, 42))
            val hp = (8 * density).toInt()
            setPadding(hp, 2, hp, 2)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (28 * density).toInt(),
                Gravity.TOP or Gravity.END
            ).apply {
                val m = (8 * density).toInt()
                setMargins(m, m, m, m)
            }
        }
        val btnSwap = TextView(activity).apply {
            text = "Swap"
            textSize = 11.5f
            setTextColor(Color.WHITE)
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            setOnClickListener { swapPanes() }
        }
        val btnClose = TextView(activity).apply {
            text = "✕"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding((8 * density).toInt(), 0, (6 * density).toInt(), 0)
            setOnClickListener { close() }
        }
        bar.addView(btnSwap)
        bar.addView(btnClose)
        secWrapper.addView(bar)

        val handle = View(activity).apply {
            setBackgroundColor(Color.argb(120, 148, 163, 184))
            var startX = 0f
            var startRatio = splitRatio
            setOnTouchListener { _, ev ->
                val hostW = viewportHost.width.coerceAtLeast(1)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = ev.rawX
                        startRatio = splitRatio
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val delta = (ev.rawX - startX) / hostW.toFloat()
                        splitRatio = (startRatio + delta).coerceIn(0.30f, 0.70f)
                        applySplitGeometry(dividerPx)
                        true
                    }
                    else -> false
                }
            }
        }

        secondaryContainer = secWrapper
        secondaryGeckoView = secView
        dividerView = handle
        headerBar = bar
        splitActive = true

        viewportHost.addView(handle)
        viewportHost.addView(secWrapper)
        viewportHost.post { applySplitGeometry(dividerPx) }
        Toast.makeText(activity, "Split View opened (drag divider 30–70%)", Toast.LENGTH_SHORT).show()
    }

    private fun applySplitGeometry(dividerPx: Int) {
        if (!splitActive) return
        val w = viewportHost.width
        val h = viewportHost.height
        if (w <= 0 || h <= 0) return
        val leftW = ((w - dividerPx) * splitRatio).toInt().coerceAtLeast(1)
        val rightW = (w - dividerPx - leftW).coerceAtLeast(1)

        primaryGeckoView.layoutParams = FrameLayout.LayoutParams(leftW, h, Gravity.START or Gravity.TOP)
        dividerView?.layoutParams = FrameLayout.LayoutParams(dividerPx, h, Gravity.START or Gravity.TOP).apply {
            marginStart = leftW
        }
        secondaryContainer?.layoutParams = FrameLayout.LayoutParams(rightW, h, Gravity.START or Gravity.TOP).apply {
            marginStart = leftW + dividerPx
        }
    }

    private fun swapPanes() {
        val sec = secondaryTab ?: return
        val primary = tabManager.activeTab() ?: return
        val secView = secondaryGeckoView ?: return
        secondaryTab = primary
        primaryGeckoView.releaseSession()
        secView.releaseSession()
        tabManager.selectTab(sec.id)
        primaryGeckoView.setSession(sec.session)
        secView.setSession(primary.session)
    }

    fun close() {
        if (!splitActive) return
        splitActive = false
        val secView = secondaryGeckoView
        val secTab = secondaryTab
        secView?.releaseSession()
        secondaryContainer?.let { viewportHost.removeView(it) }
        dividerView?.let { viewportHost.removeView(it) }
        originalPrimaryLp?.let { primaryGeckoView.layoutParams = it }
        primaryGeckoView.requestLayout()

        secondaryContainer = null
        secondaryGeckoView = null
        dividerView = null
        headerBar = null
        secondaryTab = null
        if (secTab != null) {
            val defaultDesktop = app.repository.desktopModePreference != com.dextop.rust.dex.DesktopModePreference.MOBILE
            tabManager.closeTab(secTab.id, defaultDesktop)
        }
    }
}
