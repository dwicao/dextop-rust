package com.dextop.rust.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.tabs.TabManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.geckoview.StorageController

/**
 * DuckDuckGo-style "Fire" burn action: animated sweep curtain (respects reduced motion),
 * defaults to clearing ONLY the active profile so separate work/personal profiles stay safe.
 */
class FireBurnController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val overlayParent: ViewGroup,
    private val onAfterBurn: () -> Unit
) {

    fun trigger() {
        if (app.repository.fireSkipConfirm) {
            executeBurn(allProfiles = false, closePinnedToo = false)
            return
        }

        val ctx = activity.themeContext()
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val desc = TextView(ctx).apply {
            text = "Close tabs and clear cookies, cache, site storage, and browsing history."
            textSize = 13.5f
        }
        container.addView(desc)

        val scopeGroup = RadioGroup(ctx).apply {
            orientation = RadioGroup.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = pad / 2 }
            layoutParams = lp
        }
        val rbActive = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "Active profile only (${app.profileManager.activeProfile.value.name})"
            isChecked = true
        }
        val rbAll = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "All profiles"
        }
        scopeGroup.addView(rbActive)
        scopeGroup.addView(rbAll)
        container.addView(scopeGroup)

        val cbClosePinned = CheckBox(ctx).apply {
            text = "Also close pinned tabs"
            isChecked = false
        }
        container.addView(cbClosePinned)

        val cbSkip = CheckBox(ctx).apply {
            text = "Don't ask again (always burn active profile)"
            isChecked = false
        }
        container.addView(cbSkip)

        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle("Burn Tabs & Data?")
            .setView(container)
            .setPositiveButton("Burn") { _, _ ->
                if (cbSkip.isChecked && !rbAll.isChecked) {
                    app.repository.fireSkipConfirm = true
                }
                executeBurn(
                    allProfiles = rbAll.isChecked,
                    closePinnedToo = cbClosePinned.isChecked
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
        ResponsiveDialog.apply(dlg)
    }

    private fun executeBurn(allProfiles: Boolean, closePinnedToo: Boolean) {
        val runClear = {
            if (closePinnedToo) {
                tabManager.tabs.value.filter { it.isPinned }.forEach {
                    tabManager.togglePinTab(it.id)
                }
            }
            val tabsToClose = tabManager.tabs.value.filter { closePinnedToo || !it.isPinned }.map { it.id }
            val defaultDesktop = app.repository.desktopModePreference != com.dextop.rust.dex.DesktopModePreference.MOBILE
            tabsToClose.forEach { tabManager.closeTab(it, defaultDesktop) }

            val flags = StorageController.ClearFlags.COOKIES or
                StorageController.ClearFlags.ALL_CACHES or
                StorageController.ClearFlags.SITE_DATA or
                StorageController.ClearFlags.SITE_SETTINGS or
                StorageController.ClearFlags.AUTH_SESSIONS
            runCatching { app.geckoRuntime.storageController.clearData(flags) }

            app.repository.clearHistory()
            if (allProfiles) {
                app.profileManager.profiles.value.forEach { profile ->
                    runCatching { app.adblockManager.clearProfileAdblockData(profile.id) }
                }
            }
            onAfterBurn()
            Toast.makeText(
                activity,
                if (allProfiles) "Burned tabs & data across all profiles" else "Burned active profile tabs & data",
                Toast.LENGTH_SHORT
            ).show()
        }

        val animScale = runCatching {
            Settings.Global.getFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)

        if (animScale <= 0f) {
            runClear()
            return
        }

        val curtain = View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(
                    Color.argb(235, 239, 68, 68),
                    Color.argb(215, 249, 115, 22),
                    Color.argb(0, 250, 204, 21)
                )
            )
            alpha = 0f
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
        }
        overlayParent.addView(curtain)
        curtain.translationY = overlayParent.height.coerceAtLeast(300).toFloat() * 0.4f
        curtain.animate()
            .alpha(0.92f)
            .translationY(0f)
            .setDuration(220L)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    runClear()
                    curtain.animate()
                        .alpha(0f)
                        .setDuration(260L)
                        .setListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(a2: Animator) {
                                overlayParent.removeView(curtain)
                            }
                        })
                        .start()
                }
            })
            .start()
    }
}
