package com.dextop.rust.ui

import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.dex.DesktopModePreference
import com.dextop.rust.tabs.TabManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.geckoview.GeckoSession

/**
 * DeX & viewport-mode dialog controller for Dextop.
 *
 * Owns the DeX mode picker dialog and the toolbar desktop-site toggle.
 * Reads live desktop state through [effectiveDesktopModeProvider] and applies
 * preference changes through [refreshDexEnvironment], both owned by the host
 * activity.
 */
class DexUiController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val effectiveDesktopModeProvider: () -> Boolean,
    private val refreshDexEnvironment: () -> Unit
) {

    fun showDexModeDialog() {
        // Labels derive from the enum entries themselves so the dialog cannot drift
        // out of sync with DesktopModePreference ordering.
        val prefEntries = DesktopModePreference.entries
        val options = prefEntries.map { entry ->
            when (entry) {
                DesktopModePreference.AUTO_DEX -> "Auto (Desktop on Samsung DeX / wide displays)"
                DesktopModePreference.ALWAYS_DESKTOP -> "Always Desktop (Default)"
                DesktopModePreference.MOBILE -> "Mobile"
            }
        }.toTypedArray()
        val currentIdx = prefEntries.indexOf(app.repository.desktopModePreference)
        MaterialAlertDialogBuilder(activity)
            .setTitle("DeX & Viewport Mode")
            .setSingleChoiceItems(options, currentIdx) { dialog, which ->
                app.repository.desktopModePreference = prefEntries[which]
                refreshDexEnvironment()
                tabManager.applyPreferenceDesktopModeToAllTabs(effectiveDesktopModeProvider())
                tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun toggleDesktopModeFromUi() {
        val enabled = tabManager.toggleDesktopModeForActiveTab() ?: return
        // Remember the choice across relaunches (applied to restored
        // and newly opened tabs in TabManager).
        app.repository.desktopSiteChoice = enabled
        if (enabled &&
            app.repository.desktopModePreference == DesktopModePreference.AUTO_DEX &&
            !effectiveDesktopModeProvider()
        ) {
            app.repository.desktopModePreference = DesktopModePreference.ALWAYS_DESKTOP
            refreshDexEnvironment()
        }
        Toast.makeText(
            activity,
            if (enabled) "Desktop site enabled" else "Mobile site enabled",
            Toast.LENGTH_SHORT
        ).show()
    }
}
