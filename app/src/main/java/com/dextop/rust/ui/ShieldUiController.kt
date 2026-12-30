package com.dextop.rust.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.adblock.AdblockStatus
import com.dextop.rust.adblock.BuiltinFilterList
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FilterListSummaryState
import com.dextop.rust.adblock.FilterUpdateInterval
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.HttpsOnlyMode
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ObliviousDnsPreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.SecureDnsMode
import com.dextop.rust.adblock.SecureDnsProvider
import com.dextop.rust.adblock.WebRtcPolicy
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.databinding.DialogAdshieldBinding
import com.dextop.rust.databinding.DialogFilterListsBinding
import com.dextop.rust.databinding.DialogFingerprintSuiteBinding
import com.dextop.rust.databinding.DialogPrivacyStatsBinding
import com.dextop.rust.databinding.DialogSecureDnsBinding
import com.dextop.rust.databinding.DialogWebDebugBinding
import com.dextop.rust.databinding.IncludeShieldImpactStatsBinding
import com.dextop.rust.tabs.TabManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings

/**
 * Modular UI controller for Dextop AdShield, Filter Lists, 13-Vector Fingerprint Suite,
 * Secure DNS (DoH / Oblivious HTTP), Privacy Impact Stats, and Web Debug Logger dialogs.
 */
class ShieldUiController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val defaultDesktopModeProvider: () -> Boolean
) {
    private val layoutInflater: LayoutInflater
        get() = LayoutInflater.from(activity.themeContext())

    fun showAdShieldDialog() {
        val tab = tabManager.activeTab()
        val currentUrl = tab?.url.orEmpty()
        val currentHost = AdblockRuleMatcher.normalizeHost(currentUrl)
        val status = app.adblockManager.status.value
        val stats = app.adblockManager.statsForUrl(currentUrl)

        val dialogBinding = DialogAdshieldBinding.inflate(layoutInflater)
        dialogBinding.tvAdShieldSummary.text =
            "Blocked ${maxOf(stats.count, tab?.nativeBlockedCount ?: 0)} on this page · ${status.totalBlockedSession} total"
        dialogBinding.tvAdShieldSiteSubtitle.text =
            currentHost?.let { "Site: $it" } ?: "Site: (no active domain)"

        dialogBinding.switchSiteProtection.isEnabled = currentHost != null
        dialogBinding.switchSiteProtection.isChecked = app.adblockManager.isProtectedForUrl(currentUrl)
        dialogBinding.switchGlobalAdblock.isChecked = status.globalEnabled
        dialogBinding.switchSponsorBlock.isChecked = status.sponsorBlockEnabled
        dialogBinding.switchPreventLangFp.isChecked = status.preventLanguageFingerprinting
        dialogBinding.switchStealthMode.isChecked = status.stealthModeEnabled
        dialogBinding.switchStrictEtp.isChecked = status.strictEtpEnabled

        dialogBinding.btnAdvancedShieldToggle.setOnClickListener {
            val show = dialogBinding.containerAdvancedShield.visibility != View.VISIBLE
            dialogBinding.containerAdvancedShield.visibility = if (show) View.VISIBLE else View.GONE
            dialogBinding.btnAdvancedShieldToggle.text =
                if (show) "Hide advanced shield options" else "Show advanced shield options…"
        }

        fun refreshShieldActionLabels() {
            val latest = app.adblockManager.status.value
            val fpLabel = when (latest.fingerprintingMode) {
                FingerprintingMode.OFF -> "Off"
                FingerprintingMode.STANDARD -> "Zero-Tamper"
                FingerprintingMode.NATIVE_HARDENED -> "C++ RFP"
                FingerprintingMode.STRICT -> "Strict"
            }
            val dnsLabel = when (latest.secureDnsMode) {
                SecureDnsMode.OFF -> "Off"
                SecureDnsMode.AUTOMATIC -> if (latest.isOhttpDnsActive) {
                    "OHTTP (${latest.obliviousDnsPreset.shortLabel})"
                } else {
                    latest.secureDnsProvider.label
                }
                SecureDnsMode.STRICT -> if (latest.isOhttpDnsActive) {
                    "OHTTP (${latest.obliviousDnsPreset.shortLabel}, Strict)"
                } else {
                    "${latest.secureDnsProvider.label} (Strict)"
                }
            }
            dialogBinding.btnFingerprintingMode.text = "Fingerprinting: $fpLabel"
            dialogBinding.btnSecureDns.text = "Secure DNS: $dnsLabel"
            val flState = app.adblockManager.filterListState.value
            val flSummary = if (flState.isUpdating) {
                "Filter Lists: Updating..."
            } else if (flState.totalRuleCount > 0) {
                "Filter Lists: ${flState.enabledCount} active · ${flState.totalRuleCount} rules"
            } else {
                "Filter Lists: ${flState.enabledCount} enabled"
            }
            dialogBinding.btnFilterLists.text = flSummary
            dialogBinding.btnFingerprintSuite.text =
                "13-Vector Suite · ${latest.identityPreset.shortLabel}${if (latest.deterministicNoiseEnabled) " + Noise" else ""}"
        }
        refreshShieldActionLabels()

        dialogBinding.tvRecentBlockedList.text =
            if (stats.recentDomains.isEmpty()) "No ads or trackers blocked yet on this page."
            else stats.recentDomains.joinToString("\n") { "• $it" }

        var reloadNeeded = false

        dialogBinding.switchSiteProtection.setOnCheckedChangeListener { _, _ ->
            app.adblockManager.toggleSiteAllowlist(currentUrl)
            tabManager.refreshTrackingProtectionForUrl(currentUrl)
            reloadNeeded = true
        }

        dialogBinding.switchGlobalAdblock.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setGlobalEnabled(isChecked)
            tabManager.refreshTrackingProtectionForUrl(currentUrl)
            reloadNeeded = true
        }

        dialogBinding.switchSponsorBlock.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setSponsorBlockEnabled(isChecked)
            reloadNeeded = true
        }

        dialogBinding.switchPreventLangFp.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setPreventLanguageFingerprinting(isChecked)
            reloadNeeded = true
        }

        dialogBinding.switchStealthMode.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setStealthModeEnabled(isChecked)
            tabManager.refreshDesktopSettingsForAllTabs()
            reloadNeeded = true
        }

        dialogBinding.switchStrictEtp.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setStrictEtpEnabled(isChecked)
            reloadNeeded = true
        }

        dialogBinding.btnFingerprintingMode.setOnClickListener {
            showFingerprintingModeDialog {
                reloadNeeded = true
                refreshShieldActionLabels()
            }
        }

        dialogBinding.btnSecureDns.setOnClickListener {
            showSecureDnsDialog {
                refreshShieldActionLabels()
            }
        }

        val customRuleCount = app.adblockManager.status.value.customBlockedDomains.size
        val shieldDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Dextop AdShield")
            .setView(dialogBinding.root)
            .setNeutralButton("Custom Rules ($customRuleCount)", null)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                if (reloadNeeded) {
                    tab?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                }
            }
            .create()

        dialogBinding.btnAddCustomDomain.setOnClickListener {
            val raw = dialogBinding.etCustomDomain.text?.toString().orEmpty()
            if (app.adblockManager.addCustomBlockedDomain(raw)) {
                dialogBinding.etCustomDomain.setText("")
                reloadNeeded = true
                shieldDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.text =
                    "Custom Rules (${app.adblockManager.status.value.customBlockedDomains.size})"
                Toast.makeText(activity, "Added block rule", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "Enter a valid domain (e.g. ads.site.com)", Toast.LENGTH_SHORT).show()
            }
        }

        dialogBinding.btnFilterLists.setOnClickListener {
            showFilterListsDialog {
                reloadNeeded = true
                refreshShieldActionLabels()
            }
        }

        dialogBinding.btnFingerprintSuite.setOnClickListener {
            showFingerprintSuiteDialog(
                onUpdated = {
                    reloadNeeded = true
                    refreshShieldActionLabels()
                },
                reloadOnDismiss = false
            )
        }

        dialogBinding.btnViewPrivacyStats.setOnClickListener {
            showPrivacyStatsDialog()
        }

        shieldDialog.show()
        ResponsiveDialog.apply(shieldDialog)
        shieldDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            showCustomBlocklistDialog {
                reloadNeeded = true
                shieldDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.text =
                    "Custom Rules (${app.adblockManager.status.value.customBlockedDomains.size})"
            }
        }
    }

    private fun showCustomBlocklistDialog(onChanged: () -> Unit) {
        val domains = app.adblockManager.status.value.customBlockedDomains.sorted()
        if (domains.isEmpty()) {
            Toast.makeText(activity, "No custom blocked domains yet", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = BooleanArray(domains.size)
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Custom Blocked Domains")
            .setMultiChoiceItems(domains.toTypedArray(), selected) { _, which, isChecked ->
                selected[which] = isChecked
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove Selected") { _, _ ->
                var removedAny = false
                domains.forEachIndexed { idx, domain ->
                    if (selected[idx] && app.adblockManager.removeCustomBlockedDomain(domain)) {
                        removedAny = true
                    }
                }
                if (removedAny) {
                    Toast.makeText(activity, "Removed selected domain rules", Toast.LENGTH_SHORT).show()
                    onChanged()
                }
            }
            .show()
    }

    fun showHttpsOnlyModeDialog(onChanged: () -> Unit = {}) {
        val modes = HttpsOnlyMode.entries
        val currentIdx = modes.indexOf(app.adblockManager.status.value.httpsOnlyMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("HTTPS-Only Mode")
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), currentIdx) { dlg, which ->
                app.adblockManager.setHttpsOnlyMode(modes[which])
                onChanged()
                dlg.dismiss()
                tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showFilterListsDialog(onChanged: () -> Unit = {}) {
        val flBinding = DialogFilterListsBinding.inflate(layoutInflater)
        var changed = false

        val updateIntervals = FilterUpdateInterval.entries
        flBinding.spinnerFilterUpdateInterval.adapter = ArrayAdapter(
            activity,
            android.R.layout.simple_spinner_dropdown_item,
            updateIntervals.map { it.label }
        )
        flBinding.spinnerFilterUpdateInterval.setSelection(
            updateIntervals.indexOf(app.adblockManager.filterListState.value.autoUpdateInterval)
                .coerceAtLeast(0)
        )
        flBinding.spinnerFilterUpdateInterval.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    val selected = updateIntervals[position]
                    if (selected != app.adblockManager.filterListState.value.autoUpdateInterval) {
                        app.adblockManager.setFilterUpdateInterval(selected)
                        changed = true
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>) = Unit
            }

        val themeCtx = activity.themeContext()
        val builtinSwitches = LinkedHashMap<String, MaterialSwitch>()
        var lastCustomSignature: List<String>? = null

        fun renderFilterLists(flState: FilterListSummaryState) {
            flBinding.tvFilterListsSummary.text = if (flState.isUpdating) {
                "Updating enabled filter lists..."
            } else {
                "${flState.enabledCount} active lists · ${flState.networkRuleCount} network + ${flState.cosmeticRuleCount} cosmetic rules"
            }
            flBinding.btnUpdateFilterLists.isEnabled = !flState.isUpdating
            flBinding.btnUpdateFilterLists.text = if (flState.isUpdating) "Updating..." else "Update Filter Lists Now"
            if (!flState.lastSyncError.isNullOrBlank()) {
                flBinding.tvFilterListsError.visibility = View.VISIBLE
                flBinding.tvFilterListsError.text = "Last sync note: ${flState.lastSyncError}"
            } else {
                flBinding.tvFilterListsError.visibility = View.GONE
            }

            val builtins = flState.items.filter { it.isBuiltin }
            val builtinIds = builtins.map { it.id }
            if (builtinSwitches.keys.toList() != builtinIds) {
                flBinding.containerBuiltinLists.removeAllViews()
                builtinSwitches.clear()
                for (item in builtins) {
                    val builtinEnum = BuiltinFilterList.byId(item.id) ?: continue
                    val sizeLabel = if (item.downloaded) {
                        " · ${AdblockRuleMatcher.formatDataSaved(item.byteSize)}"
                    } else {
                        " · pending download"
                    }
                    val sw = MaterialSwitch(themeCtx).apply {
                        text = "${item.label}$sizeLabel\n${item.description}"
                        isChecked = item.enabled
                        setOnCheckedChangeListener { _, isChecked ->
                            app.adblockManager.setBuiltinFilterListEnabled(builtinEnum, isChecked)
                            changed = true
                        }
                    }
                    builtinSwitches[item.id] = sw
                    flBinding.containerBuiltinLists.addView(sw)
                }
            } else {
                for (item in builtins) {
                    val builtinEnum = BuiltinFilterList.byId(item.id) ?: continue
                    val sw = builtinSwitches[item.id] ?: continue
                    val sizeLabel = if (item.downloaded) {
                        " · ${AdblockRuleMatcher.formatDataSaved(item.byteSize)}"
                    } else {
                        " · pending download"
                    }
                    val desiredText = "${item.label}$sizeLabel\n${item.description}"
                    if (sw.text?.toString() != desiredText) sw.text = desiredText
                    if (sw.isChecked != item.enabled) {
                        sw.setOnCheckedChangeListener(null)
                        sw.isChecked = item.enabled
                        sw.setOnCheckedChangeListener { _, isChecked ->
                            app.adblockManager.setBuiltinFilterListEnabled(builtinEnum, isChecked)
                            changed = true
                        }
                    }
                }
            }

            val customs = flState.items.filter { !it.isBuiltin }
            val customSig = customs.map { "${it.url}|${it.label}|${it.enabled}|${it.downloaded}|${it.byteSize}" }
            if (customSig != lastCustomSignature) {
                lastCustomSignature = customSig
                flBinding.containerCustomLists.removeAllViews()
                if (customs.isEmpty()) {
                    val emptyTv = TextView(themeCtx).apply {
                        text = "No custom filter list URLs added yet."
                        textSize = 12f
                        setPadding(0, 6, 0, 6)
                        setTextColor(ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary))
                    }
                    flBinding.containerCustomLists.addView(emptyTv)
                } else {
                    for (item in customs) {
                        val row = LinearLayout(themeCtx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                        }
                        val sizeLabel = if (item.downloaded) {
                            " (${AdblockRuleMatcher.formatDataSaved(item.byteSize)})"
                        } else {
                            " (pending)"
                        }
                        val sw = MaterialSwitch(themeCtx).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            text = "${item.label}$sizeLabel"
                            isChecked = item.enabled
                            setOnCheckedChangeListener { _, isChecked ->
                                app.adblockManager.setCustomFilterListEnabled(item.url, isChecked)
                                changed = true
                            }
                        }
                        val removeBtn = Button(themeCtx, null, android.R.attr.borderlessButtonStyle).apply {
                            text = "Remove"
                            textSize = 11.5f
                            setOnClickListener {
                                app.adblockManager.removeCustomFilterList(item.url)
                                changed = true
                            }
                        }
                        row.addView(sw)
                        row.addView(removeBtn)
                        flBinding.containerCustomLists.addView(row)
                    }
                }
            }
        }

        flBinding.btnUpdateFilterLists.setOnClickListener {
            app.adblockManager.refreshFilterListsNow(force = true)
            changed = true
        }

        flBinding.btnAddCustomFilterList.setOnClickListener {
            val rawUrl = flBinding.etCustomFilterListUrl.text?.toString().orEmpty().trim()
            if (app.adblockManager.addCustomFilterList(rawUrl)) {
                flBinding.etCustomFilterListUrl.setText("")
                changed = true
                Toast.makeText(activity, "Added filter list & started download", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "Enter a valid https:// filter list URL", Toast.LENGTH_SHORT).show()
            }
        }

        renderFilterLists(app.adblockManager.filterListState.value)
        val collectJob = lifecycleScope.launch {
            app.adblockManager.filterListState.collect { st ->
                renderFilterLists(st)
            }
        }

        val filterListsDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Filter Lists (EasyList / ABP)")
            .setView(flBinding.root)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                collectJob.cancel()
                if (changed) onChanged()
            }
            .show()
        ResponsiveDialog.apply(filterListsDialog)
    }

    fun showFingerprintSuiteDialog(
        onUpdated: () -> Unit = {},
        reloadOnDismiss: Boolean = true
    ) {
        val suiteBinding = DialogFingerprintSuiteBinding.inflate(layoutInflater)
        var reloadNeeded = false
        var anyUpdated = false

        fun renderSuite() {
            val s = app.adblockManager.status.value
            val activeDesktop = tabManager.activeTab()?.isDesktopMode ?: true
            val shieldCfg = s.toShieldConfig(activeDesktop)
            val resolved = FingerprintProfileEngine.resolveDesktopIdentity(
                desktopMode = activeDesktop,
                stealthModeEnabled = s.stealthModeEnabled,
                requestedPreset = s.identityPreset,
                fingerprintingMode = s.fingerprintingMode,
                customUserAgent = s.customUserAgent
            )
            val effectiveLocale = FingerprintProfileEngine.resolveEffectiveLocaleTag(shieldCfg)
            val effectiveTz = if (s.fingerprintingMode == FingerprintingMode.STRICT) {
                "UTC (RFP)"
            } else {
                s.timezoneOverride.ifBlank { "System Default" }
            }

            suiteBinding.btnFpIdentityPreset.text = "Identity Profile: ${s.identityPreset.label}"
            suiteBinding.btnFpTierMode.text = "Protection Tier: ${s.fingerprintingMode.label}"
            suiteBinding.switchDeterministicNoise.isChecked = s.deterministicNoiseEnabled
            suiteBinding.tvProfileSeed.text = "Seed: ${s.profileSeed.take(12)}…"
            suiteBinding.btnFpScreenPreset.text = "Screen: ${s.screenPreset.label}"
            suiteBinding.btnFpColorScheme.text = "Theme: ${s.colorSchemeOverride.label}"
            suiteBinding.btnFpLocale.text =
                "Locale: ${s.localeOverride.ifBlank { "System ($effectiveLocale)" }}"
            suiteBinding.btnFpTimezone.text = "TZ: $effectiveTz"
            suiteBinding.btnFpWebRtcPolicy.text = "WebRTC: ${s.webRtcPolicy.label}"
            suiteBinding.switchSpoofWebGl.isChecked = s.spoofWebGlEnabled
            suiteBinding.switchSpoofDeviceSpecs.isChecked = s.spoofDeviceSpecsEnabled
            suiteBinding.switchBlockSensorsBattery.isChecked = s.blockSensorsAndBattery

            val noiseModeLabel = when {
                s.deterministicNoiseEnabled -> "Deterministic Seeded (${s.profileSeed.take(8)})"
                s.fingerprintingMode == FingerprintingMode.NATIVE_HARDENED -> "C++ Engine Randomization"
                s.fingerprintingMode == FingerprintingMode.STRICT -> "C++ Strict RFP"
                else -> "Zero-Tamper Genuine Native"
            }

            suiteBinding.tvFingerprintMatrix.text = buildString {
                val identityLabel = when {
                    resolved != null -> "${resolved.platform} · ${resolved.oscpu} (C++)"
                    activeDesktop -> "Native GeckoView Desktop"
                    else -> "Native Android Mobile"
                }
                val activeGpu = s.webglRendererOverride.ifBlank { resolved?.webglRenderer.orEmpty() }
                val activeCores = if (s.fingerprintingMode == FingerprintingMode.STRICT) 2
                else (s.hardwareConcurrencyOverride.takeIf { it in 2..32 } ?: resolved?.hardwareConcurrency ?: 8)
                append("01 Identity: $identityLabel\n")
                append("02 Display: ${s.screenPreset.label} · 24-bit · ${s.colorSchemeOverride.label}\n")
                append("03 WebGL/GPU: ${if (s.spoofWebGlEnabled && resolved?.webglVendor != null && activeGpu.isNotBlank()) "${resolved.webglVendor} · $activeGpu" else "Native Hardware"}\n")
                append("04 Canvas: $noiseModeLabel\n")
                append("05 Audio DSP: $noiseModeLabel\n")
                append("06 Specs/Quota: ${if (s.spoofDeviceSpecsEnabled) "$activeCores cores · 10 GiB quota (C++)" else "Device native"}\n")
                append("07 Net/Media: Proxy=${s.activeProxy.displaySummary()} · WebRTC=${if (s.activeProxy.isEnabled) "PROXY_LOCKED" else s.webRtcPolicy.name}\n")
                append("08 Locale/TZ: $effectiveLocale · $effectiveTz\n")
                append("09 Headers/CH: Firefox UA · No Sec-CH-UA · Referer=origin\n")
                append("10 Text Metrics: ${if (s.deterministicNoiseEnabled) "Deterministic Seeded" else if (s.fingerprintingMode != FingerprintingMode.STANDARD && s.fingerprintingMode != FingerprintingMode.OFF) "C++ Font Visibility" else "Zero-Tamper Native"}\n")
                append("11 Client Rects: ${if (s.deterministicNoiseEnabled) "Deterministic Coherent" else "Zero-Tamper Native"}\n")
                append("12 CAPTCHA Trust: ${if (!s.deterministicNoiseEnabled && s.stealthModeEnabled) "Maximum (0 JS Hooks)" else "Noise/Compat Active"}\n")
                append("13 Audit Integrity: ${if (!s.deterministicNoiseEnabled && s.stealthModeEnabled) "Clean Native Prototypes" else "Stealth-Masked Prototypes"}")
            }
        }
        renderSuite()

        suiteBinding.btnFpIdentityPreset.setOnClickListener {
            val presets = IdentityProfilePreset.entries
            val current = app.adblockManager.status.value.identityPreset
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Select OS / Browser Identity Profile")
                .setSingleChoiceItems(presets.map { it.label }.toTypedArray(), presets.indexOf(current).coerceAtLeast(0)) { dlg, which ->
                    app.adblockManager.setIdentityPreset(presets[which])
                    tabManager.refreshDesktopSettingsForAllTabs()
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.btnFpTierMode.setOnClickListener {
            showFingerprintingModeDialog {
                reloadNeeded = true
                anyUpdated = true
                renderSuite()
            }
        }

        suiteBinding.switchDeterministicNoise.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setDeterministicNoiseEnabled(isChecked)
            reloadNeeded = true
            anyUpdated = true
            renderSuite()
        }

        suiteBinding.btnRegenerateSeed.setOnClickListener {
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Regenerate profile seed?")
                .setMessage("This changes the deterministic fingerprint seed for this profile and cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Regenerate") { _, _ ->
                    val newSeed = app.adblockManager.regenerateProfileSeed()
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    Toast.makeText(activity, "Generated new profile seed: ${newSeed.take(12)}…", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        suiteBinding.btnFpScreenPreset.setOnClickListener {
            val presets = ScreenProfilePreset.entries
            val current = app.adblockManager.status.value.screenPreset
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Screen & Display Model (restart for native dimensions)")
                .setSingleChoiceItems(presets.map { it.label }.toTypedArray(), presets.indexOf(current).coerceAtLeast(0)) { dlg, which ->
                    app.adblockManager.setScreenPreset(presets[which])
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    Toast.makeText(activity, "Screen profile updated (restart app for native window size)", Toast.LENGTH_SHORT).show()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.btnFpColorScheme.setOnClickListener {
            val schemes = ColorSchemeOverride.entries
            val current = app.adblockManager.status.value.colorSchemeOverride
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Color Scheme Override")
                .setSingleChoiceItems(schemes.map { it.label }.toTypedArray(), schemes.indexOf(current).coerceAtLeast(0)) { dlg, which ->
                    app.adblockManager.setColorSchemeOverride(schemes[which])
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.btnFpLocale.setOnClickListener {
            val locales = FingerprintProfileEngine.COMMON_LOCALES
            val current = app.adblockManager.status.value.localeOverride
            val idx = locales.indexOfFirst { it.first.equals(current, ignoreCase = true) }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Profile Locale & Accept-Language")
                .setSingleChoiceItems(locales.map { it.second }.toTypedArray(), idx) { dlg, which ->
                    app.adblockManager.setLocaleOverride(locales[which].first)
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.btnFpTimezone.setOnClickListener {
            val zones = FingerprintProfileEngine.COMMON_TIMEZONES
            val current = app.adblockManager.status.value.timezoneOverride
            val idx = zones.indexOfFirst { it.first.equals(current, ignoreCase = true) }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Profile Timezone (applied at engine startup)")
                .setSingleChoiceItems(zones.map { it.second }.toTypedArray(), idx) { dlg, which ->
                    app.adblockManager.setTimezoneOverride(zones[which].first)
                    anyUpdated = true
                    renderSuite()
                    Toast.makeText(activity, "Timezone saved — restart Dextop to apply to all Gecko workers", Toast.LENGTH_LONG).show()
                    dlg.dismiss()
                }
                .setNeutralButton("Custom IANA") { dlg, _ ->
                    dlg.dismiss()
                    val input = EditText(activity.themeContext()).apply {
                        hint = "e.g. Europe/Paris or Asia/Tokyo"
                        setText(current)
                        setSingleLine(true)
                    }
                    MaterialAlertDialogBuilder(activity.themeContext())
                        .setTitle("Custom IANA Timezone")
                        .setView(input)
                        .setPositiveButton("Apply") { _, _ ->
                            val raw = input.text?.toString().orEmpty()
                            if (app.adblockManager.setTimezoneOverride(raw)) {
                                anyUpdated = true
                                renderSuite()
                                Toast.makeText(activity, "Timezone saved — restart Dextop to apply", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(activity, "Invalid IANA timezone ID", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.btnFpWebRtcPolicy.setOnClickListener {
            val policies = WebRtcPolicy.entries
            val current = app.adblockManager.status.value.webRtcPolicy
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("WebRTC IP Leak Protection")
                .setSingleChoiceItems(policies.map { it.label }.toTypedArray(), policies.indexOf(current).coerceAtLeast(0)) { dlg, which ->
                    app.adblockManager.setWebRtcPolicy(policies[which])
                    reloadNeeded = true
                    anyUpdated = true
                    renderSuite()
                    dlg.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        suiteBinding.switchSpoofWebGl.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setSpoofWebGlEnabled(isChecked)
            reloadNeeded = true
            anyUpdated = true
            renderSuite()
        }

        suiteBinding.switchSpoofDeviceSpecs.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setSpoofDeviceSpecsEnabled(isChecked)
            reloadNeeded = true
            anyUpdated = true
            renderSuite()
        }

        suiteBinding.switchBlockSensorsBattery.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setBlockSensorsAndBattery(isChecked)
            reloadNeeded = true
            anyUpdated = true
            renderSuite()
        }

        val suiteDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("13-Vector Fingerprint Suite")
            .setView(suiteBinding.root)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                if (anyUpdated) {
                    onUpdated()
                }
                if (reloadOnDismiss && reloadNeeded) {
                    tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                }
            }
            .show()
        ResponsiveDialog.apply(suiteDialog)
    }

    fun showFingerprintingModeDialog(onSelected: () -> Unit = {}) {
        val modes = FingerprintingMode.entries
        val current = app.adblockManager.status.value.fingerprintingMode
        val checkedIdx = modes.indexOf(current).coerceAtLeast(0)
        val labels = modes.map { it.label }.toTypedArray()

        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Block Fingerprinting (Brave-style)")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = modes[which]
                app.adblockManager.setFingerprintingMode(chosen)
                tabManager.refreshDesktopSettingsForAllTabs()
                Toast.makeText(activity, "Fingerprinting Shield: ${chosen.label}", Toast.LENGTH_SHORT).show()
                onSelected()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSecureDnsDialog(onUpdated: () -> Unit = {}) {
        val status = app.adblockManager.status.value
        val dnsBinding = DialogSecureDnsBinding.inflate(layoutInflater)

        when (status.secureDnsMode) {
            SecureDnsMode.AUTOMATIC -> dnsBinding.rbDohAuto.isChecked = true
            SecureDnsMode.STRICT -> dnsBinding.rbDohStrict.isChecked = true
            SecureDnsMode.OFF -> dnsBinding.rbDohOff.isChecked = true
        }
        when (status.secureDnsProvider) {
            SecureDnsProvider.CLOUDFLARE -> dnsBinding.rbProviderCloudflare.isChecked = true
            SecureDnsProvider.QUAD9 -> dnsBinding.rbProviderQuad9.isChecked = true
            SecureDnsProvider.ADGUARD -> dnsBinding.rbProviderAdGuard.isChecked = true
            SecureDnsProvider.NEXTDNS -> dnsBinding.rbProviderNextDns.isChecked = true
            SecureDnsProvider.GOOGLE -> dnsBinding.rbProviderGoogle.isChecked = true
            SecureDnsProvider.CUSTOM -> dnsBinding.rbProviderCustom.isChecked = true
        }
        dnsBinding.etCustomDohUri.setText(status.customDohUri)
        dnsBinding.switchObliviousHttp.isChecked = status.obliviousHttpDnsEnabled
        when (status.obliviousDnsPreset) {
            ObliviousDnsPreset.FASTLY_CLOUDFLARE -> dnsBinding.rbOhttpFastlyCloudflare.isChecked = true
            ObliviousDnsPreset.CUSTOM -> dnsBinding.rbOhttpCustom.isChecked = true
        }
        dnsBinding.etCustomOhttpRelayUri.setText(status.customOhttpRelayUri)
        dnsBinding.etCustomOhttpConfigUri.setText(status.customOhttpConfigUri)
        dnsBinding.etCustomOhttpTargetUri.setText(status.customOhttpTargetUri)

        fun updateProviderFieldState() {
            val dnsEnabled = dnsBinding.rgDohMode.checkedRadioButtonId != R.id.rbDohOff
            val ohttpEnabled = dnsEnabled && dnsBinding.switchObliviousHttp.isChecked
            dnsBinding.switchObliviousHttp.isEnabled = dnsEnabled
            dnsBinding.tvOhttpDescription.alpha = if (dnsEnabled) 1f else 0.5f

            val directDohEnabled = dnsEnabled && !ohttpEnabled
            for (i in 0 until dnsBinding.rgDohProvider.childCount) {
                dnsBinding.rgDohProvider.getChildAt(i).isEnabled = directDohEnabled
            }
            val isCustomDoh = dnsBinding.rgDohProvider.checkedRadioButtonId == R.id.rbProviderCustom
            dnsBinding.etCustomDohUri.isEnabled = directDohEnabled && isCustomDoh
            dnsBinding.etCustomDohUri.visibility = if (isCustomDoh && !ohttpEnabled) View.VISIBLE else View.GONE

            for (i in 0 until dnsBinding.rgOhttpPreset.childCount) {
                dnsBinding.rgOhttpPreset.getChildAt(i).isEnabled = ohttpEnabled
            }
            dnsBinding.rgOhttpPreset.visibility = if (dnsBinding.switchObliviousHttp.isChecked) View.VISIBLE else View.GONE
            val isCustomOhttp = dnsBinding.rbOhttpCustom.isChecked
            dnsBinding.layoutCustomOhttp.visibility =
                if (dnsBinding.switchObliviousHttp.isChecked && isCustomOhttp) View.VISIBLE else View.GONE
            dnsBinding.etCustomOhttpRelayUri.isEnabled = ohttpEnabled && isCustomOhttp
            dnsBinding.etCustomOhttpConfigUri.isEnabled = ohttpEnabled && isCustomOhttp
            dnsBinding.etCustomOhttpTargetUri.isEnabled = ohttpEnabled && isCustomOhttp
        }
        updateProviderFieldState()

        dnsBinding.rgDohMode.setOnCheckedChangeListener { _, _ -> updateProviderFieldState() }
        dnsBinding.rgDohProvider.setOnCheckedChangeListener { _, _ -> updateProviderFieldState() }
        dnsBinding.switchObliviousHttp.setOnCheckedChangeListener { _, _ -> updateProviderFieldState() }
        dnsBinding.rgOhttpPreset.setOnCheckedChangeListener { _, _ -> updateProviderFieldState() }

        val dnsDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Use Secure DNS (DoH / Oblivious HTTP)")
            .setView(dnsBinding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply", null)
            .create()
        dnsDialog.setOnShowListener {
            dnsDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val mode = when (dnsBinding.rgDohMode.checkedRadioButtonId) {
                    R.id.rbDohStrict -> SecureDnsMode.STRICT
                    R.id.rbDohOff -> SecureDnsMode.OFF
                    else -> SecureDnsMode.AUTOMATIC
                }
                val provider = when (dnsBinding.rgDohProvider.checkedRadioButtonId) {
                    R.id.rbProviderQuad9 -> SecureDnsProvider.QUAD9
                    R.id.rbProviderAdGuard -> SecureDnsProvider.ADGUARD
                    R.id.rbProviderNextDns -> SecureDnsProvider.NEXTDNS
                    R.id.rbProviderGoogle -> SecureDnsProvider.GOOGLE
                    R.id.rbProviderCustom -> SecureDnsProvider.CUSTOM
                    else -> SecureDnsProvider.CLOUDFLARE
                }
                val customUri = dnsBinding.etCustomDohUri.text?.toString().orEmpty().trim()
                val ohttpEnabled = dnsBinding.switchObliviousHttp.isChecked
                val ohttpPreset = if (dnsBinding.rbOhttpCustom.isChecked) {
                    ObliviousDnsPreset.CUSTOM
                } else {
                    ObliviousDnsPreset.FASTLY_CLOUDFLARE
                }
                val customOhttpRelay = dnsBinding.etCustomOhttpRelayUri.text?.toString().orEmpty().trim()
                val customOhttpConfig = dnsBinding.etCustomOhttpConfigUri.text?.toString().orEmpty().trim()
                val customOhttpTarget = dnsBinding.etCustomOhttpTargetUri.text?.toString().orEmpty().trim()

                if (mode != SecureDnsMode.OFF && ohttpEnabled && ohttpPreset == ObliviousDnsPreset.CUSTOM) {
                    if (!AdblockManager.isValidHttpsEndpoint(customOhttpRelay) ||
                        !AdblockManager.isValidHttpsEndpoint(customOhttpConfig) ||
                        !AdblockManager.isValidHttpsEndpoint(customOhttpTarget)
                    ) {
                        Toast.makeText(
                            activity,
                            "Enter valid https:// URLs for OHTTP Relay, Config, and Target",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                } else if (mode != SecureDnsMode.OFF &&
                    !ohttpEnabled &&
                    provider == SecureDnsProvider.CUSTOM &&
                    !AdblockManager.isValidHttpsEndpoint(customUri)
                ) {
                    dnsBinding.etCustomDohUri.error = "Enter a valid https:// DoH URL"
                    return@setOnClickListener
                }
                dnsBinding.etCustomDohUri.error = null
                app.adblockManager.setSecureDns(
                    mode = mode,
                    provider = provider,
                    customUri = customUri,
                    obliviousHttpEnabled = ohttpEnabled,
                    obliviousPreset = ohttpPreset,
                    customOhttpRelayUri = customOhttpRelay,
                    customOhttpConfigUri = customOhttpConfig,
                    customOhttpTargetUri = customOhttpTarget
                )
                onUpdated()
                val msg = when {
                    mode == SecureDnsMode.OFF -> "Secure DNS disabled (using system DNS)"
                    ohttpEnabled -> "Oblivious HTTP DNS active (${mode.name}): ${ohttpPreset.label}"
                    else -> "Secure DNS active: ${provider.label}"
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                dnsDialog.dismiss()
            }
        }
        dnsDialog.show()
        ResponsiveDialog.apply(dnsDialog)
    }

    fun bindShieldImpactSection(
        section: IncludeShieldImpactStatsBinding,
        s: AdblockStatus
    ) {
        section.tvStatTotalBlocked.text = s.lifetimeTotalBlocked.toString()
        section.tvStatDataSaved.text = AdblockRuleMatcher.formatDataSaved(s.lifetimeBytesSaved)
        section.tvStatTimeSaved.text = AdblockRuleMatcher.formatTimeSaved(s.lifetimeTimeSavedMs)
        section.tvStatBreakdown.text =
            "Ads blocked: ${s.lifetimeAdsBlocked} · Trackers blocked: ${s.lifetimeTrackersBlocked} · Fingerprinting attempts neutralized: ${s.lifetimeFingerprintingBlocked}"
        section.tvStatSessionSummary.text =
            "Current session: ${s.totalBlockedSession} blocked (${AdblockRuleMatcher.formatDataSaved(s.sessionBytesSaved)}, ${AdblockRuleMatcher.formatTimeSaved(s.sessionTimeSavedMs)})"
    }

    fun showPrivacyStatsDialog() {
        val statsBinding = DialogPrivacyStatsBinding.inflate(layoutInflater)
        lateinit var dialog: AlertDialog

        fun renderStats() {
            val s = app.adblockManager.status.value
            bindShieldImpactSection(statsBinding.shieldImpactSection, s)

            val dnsSummary = when {
                s.secureDnsMode == SecureDnsMode.OFF -> "Off (System DNS)"
                s.isOhttpDnsActive -> "${s.secureDnsMode.label} — Oblivious HTTP (${s.obliviousDnsPreset.label})"
                else -> "${s.secureDnsMode.label} — ${s.secureDnsProvider.label}"
            }
            statsBinding.tvStatProtectionsSummary.text = buildString {
                append("• AdShield Blocker: ${if (s.globalEnabled) "Active" else "Paused"}\n")
                append("• Identity Profile: ${s.identityPreset.label}\n")
                append("• True Stealth Mode: ${if (s.stealthModeEnabled) "Active (native C++ shield, zero JS tampering)" else "Off (JS compatibility overrides)"}\n")
                append("• Block Fingerprinting: ${s.fingerprintingMode.label}\n")
                append("• Deterministic Noise: ${if (s.deterministicNoiseEnabled) "Active (Seed ${s.profileSeed.take(8)}…)" else "Off"}\n")
                append("• WebRTC IP Policy: ${s.webRtcPolicy.label}\n")
                append("• Locale / Timezone: ${s.localeOverride.ifBlank { "System" }} / ${s.timezoneOverride.ifBlank { "System" }}\n")
                append("• Language Privacy: ${if (s.preventLanguageFingerprinting) "Active (synced HTTP Accept-Language)" else "Off"}\n")
                append("• YouTube Shorts Filter: ${if (s.blockYoutubeShortsEnabled) "Active" else "Off"}\n")
                append("• Secure DNS (DoH): $dnsSummary")
            }

            statsBinding.tvStatTopDomains.text = if (s.topBlockedDomains.isEmpty()) {
                "Browse websites with AdShield active to collect blocked domain statistics."
            } else {
                s.topBlockedDomains.entries
                    .sortedByDescending { it.value }
                    .take(15)
                    .joinToString("\n") { (domain, hits) -> "• $domain  ($hits)" }
            }
        }

        renderStats()

        val observerJob = lifecycleScope.launch {
            app.adblockManager.status.collect {
                renderStats()
            }
        }

        statsBinding.btnStatConfigureShields.setOnClickListener {
            dialog.dismiss()
            showAdShieldDialog()
        }
        statsBinding.btnStatReset.setOnClickListener {
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Reset Privacy Statistics?")
                .setMessage("Clear lifetime blocked ads, trackers, data saved, and time saved counters?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset") { _, _ ->
                    app.adblockManager.resetPrivacyStats()
                    Toast.makeText(activity, "Privacy stats reset", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        dialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Privacy & Shield Stats")
            .setView(statsBinding.root)
            .setPositiveButton("Close", null)
            .setOnDismissListener { observerJob.cancel() }
            .show()
        ResponsiveDialog.apply(dialog)
    }

    private fun buildWebDebugReport(): String {
        val active = tabManager.activeTab()
        val s = app.adblockManager.status.value
        val allowlisted = active?.url?.let { !app.adblockManager.isProtectedForUrl(it) } ?: false
        val uaOvr = active?.session?.settings?.userAgentOverride ?: "native"
        val tp = active?.session?.settings?.useTrackingProtection
        val vpMode = active?.session?.settings?.viewportMode
        val uaMode = active?.session?.settings?.userAgentMode
        val viewportLabel = when (vpMode) {
            GeckoSessionSettings.VIEWPORT_MODE_DESKTOP -> "desktop"
            GeckoSessionSettings.VIEWPORT_MODE_MOBILE -> "mobile"
            else -> "unknown"
        }
        val cfg = activity.resources.configuration
        val ohttpLabel = if (s.isOhttpDnsActive) ", ohttp=true(${s.obliviousDnsPreset.name}, bypass=[${s.ohttpBypassDomains.joinToString(",")}])" else ", ohttp=false"
        val env = "Shields: global=${s.globalEnabled}, strictEtp=${s.strictEtpEnabled}, fp=${s.fingerprintingMode.name}, stealth=${s.stealthModeEnabled}, preset=${s.identityPreset.name}, langFp=${s.preventLanguageFingerprinting}, dns=${s.secureDnsMode.name}(${s.secureDnsProvider.name})$ohttpLabel, siteAllowlisted=$allowlisted, tp=$tp, uaOverride=$uaOvr, " +
            "window=${cfg.screenWidthDp}x${cfg.screenHeightDp}dp density=${cfg.densityDpi}, screen=${s.screenPreset.name}, " +
            "viewport=$viewportLabel(${vpMode ?: -1}), uaMode=${uaMode ?: -1}"
        return WebDebugLogger.buildReport(
            activeUrl = redactPrivateDebugUrl(active?.isPrivate == true, active?.url),
            isDesktopMode = active?.isDesktopMode ?: defaultDesktopModeProvider(),
            envSummary = env
        )
    }

    fun showWebDebugDialog() {
        val dbgBinding = DialogWebDebugBinding.inflate(layoutInflater)
        dbgBinding.switchWebDebugCapture.isChecked = WebDebugLogger.isEnabled(activity)
        val nearBottomPx = (48f * activity.resources.displayMetrics.density).toInt()

        fun renderLog(forceScrollToBottom: Boolean = false) {
            val sv = dbgBinding.svWebDebugLog
            val child = sv.getChildAt(0)
            val wasNearBottom = forceScrollToBottom || child == null ||
                (child.bottom - (sv.scrollY + sv.height)) <= nearBottomPx
            dbgBinding.tvWebDebugLog.text = buildWebDebugReport()
            if (wasNearBottom) {
                sv.post { sv.fullScroll(View.FOCUS_DOWN) }
            }
        }
        renderLog(forceScrollToBottom = true)

        dbgBinding.switchWebDebugCapture.setOnCheckedChangeListener { _, isChecked ->
            app.adblockManager.setWebDebugEnabled(isChecked)
            renderLog()
            if (isChecked) {
                Toast.makeText(
                    activity,
                    "Web debug capture ON — reload tab and reproduce the error",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        dbgBinding.btnWebDebugCopy.setOnClickListener {
            val report = buildWebDebugReport()
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Dextop Web Debug Log", report))
            Toast.makeText(activity, "Copied Web Debug Log to clipboard", Toast.LENGTH_SHORT).show()
        }

        dbgBinding.btnWebDebugSave.setOnClickListener {
            val report = buildWebDebugReport()
            lifecycleScope.launch(Dispatchers.IO) {
                val savedPath = runCatching {
                    CrashLogger.saveToDownloadsFolder(
                        context = activity,
                        fileName = "dextop-web-debug-${System.currentTimeMillis()}.txt",
                        content = report
                    )
                }.getOrElse { err ->
                    "Failed: ${err.message}"
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, "Saved: $savedPath", Toast.LENGTH_LONG).show()
                }
            }
        }

        dbgBinding.btnWebDebugClear.setOnClickListener {
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Clear web debug log?")
                .setMessage("All captured network and console entries will be cleared.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    WebDebugLogger.clear()
                    renderLog()
                }
                .show()
        }

        val collectJob = lifecycleScope.launch {
            var lastRenderAt = 0L
            WebDebugLogger.logVersion.collect {
                val now = android.os.SystemClock.uptimeMillis()
                val elapsed = now - lastRenderAt
                if (elapsed < 250L) {
                    kotlinx.coroutines.delay(250L - elapsed)
                }
                lastRenderAt = android.os.SystemClock.uptimeMillis()
                renderLog()
            }
        }

        val dbgDialog = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Web Debug Log")
            .setView(dbgBinding.root)
            .setPositiveButton("Reload Tab") { _, _ ->
                tabManager.reloadActiveTab(bypassCache = true)
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener {
                collectJob.cancel()
            }
            .show()
        ResponsiveDialog.apply(dbgDialog)
    }

    internal companion object {
        internal fun redactPrivateDebugUrl(isPrivate: Boolean, url: String?): String? =
            if (isPrivate) null else url
    }
}
