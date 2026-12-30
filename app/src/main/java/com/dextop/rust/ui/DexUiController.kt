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
    private val isDesktopEnvProvider: () -> Boolean,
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
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("DeX & Viewport Mode")
            .setSingleChoiceItems(options, currentIdx) { dialog, which ->
                val chosen = prefEntries[which]
                app.repository.desktopModePreference = chosen
                // Explicit mode-dialog selection resets per-environment overrides so
                // the new global preference applies immediately everywhere.
                app.repository.setDesktopSiteChoiceFor(isDesktopEnv = false, value = null)
                app.repository.setDesktopSiteChoiceFor(isDesktopEnv = true, value = null)
                app.repository.desktopSiteChoice = null
                refreshDexEnvironment()
                val targetDesktop = effectiveDesktopModeProvider()
                tabManager.applyPreferenceDesktopModeToAllTabs(targetDesktop)
                tabManager.syncGlobalDesktopPrefs(targetDesktop) {
                    val activeSession = tabManager.activeTab()?.session
                    if (activeSession != null && activeSession.isOpen) {
                        activeSession.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun toggleDesktopModeFromUi() {
        val enabled = tabManager.toggleDesktopModeForActiveTab() ?: return
        // Scope the remembered choice to the current environment (phone vs DeX)
        // so unchecking Desktop on a portrait phone never forces a Samsung DeX
        // monitor into mobile view after a force-close or update.
        app.repository.setDesktopSiteChoiceFor(isDesktopEnvProvider(), enabled)
        Toast.makeText(
            activity,
            if (enabled) "Desktop site enabled" else "Mobile site enabled",
            Toast.LENGTH_SHORT
        ).show()
    }
}
