package com.dextop.rust.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.dextop.rust.DextopApp
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.WebRtcPolicy
import com.dextop.rust.databinding.DialogProfileEditorBinding
import com.dextop.rust.databinding.DialogProfilesManagerBinding
import com.dextop.rust.profiles.BrowserProfile
import com.dextop.rust.profiles.BrowserProfileGenerator
import com.dextop.rust.profiles.CountryLocaleMapper
import com.dextop.rust.profiles.DesktopGpuCatalog
import com.dextop.rust.profiles.GeolocationSpoof
import com.dextop.rust.profiles.ProfileColorTag
import com.dextop.rust.profiles.ProfileExportBundle
import com.dextop.rust.profiles.ProfileManager
import com.dextop.rust.profiles.ProxyCheckResult
import com.dextop.rust.profiles.ProxyChecker
import com.dextop.rust.profiles.ProxyConfig
import com.dextop.rust.profiles.ProxyParser
import com.dextop.rust.profiles.ProxyType
import com.dextop.rust.profiles.SavedProxyItem
import com.dextop.rust.tabs.TabManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoSession

/**
 * GoLogin-style Multi-Profile & Proxy Manager UI controller for Dextop.
 */
class ProfileUiController(
    private val activity: BrowserActivity,
    private val app: DextopApp,
    private val tabManager: TabManager,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val defaultDesktopModeProvider: () -> Boolean
) {

    fun showProfilesManagerDialog() {
        val binding = DialogProfilesManagerBinding.inflate(LayoutInflater.from(activity.themeContext()))
        var dialogRef: AlertDialog? = null
        var searchQuery = ""

        lateinit var adapter: ProfilesAdapter
        fun refreshManagerUi() {
            val active = app.profileManager.activeProfile.value
            val all = ProfileManager.filterProfiles(app.profileManager.profiles.value, searchQuery)
            binding.viewActiveProfileDot.backgroundTintList = ColorStateList.valueOf(active.colorTag.colorHex)
            binding.tvActiveProfileTitle.text = "Active: ${active.name}"
            binding.tvActiveProxyBadge.text = if (active.proxy.isEnabled) {
                active.proxy.compactBadgeLabel()
            } else {
                "Direct"
            }
            val tzLabel = active.timezoneOverride.ifBlank { "System TZ" }
            val localeLabel = active.localeOverride.ifBlank { "System Locale" }
            binding.tvActiveProfileMeta.text = "${active.hardwareSummary()} · $tzLabel · $localeLabel"
            binding.tvActiveProfileIsolation.text = buildString {
                append("Storage Partition: ")
                append(active.geckoContextId ?: "default (primary)")
                if (active.proxy.isEnabled) {
                    append("  ·  Bridge 127.0.0.1:")
                    append(app.localProxyBridge.boundPort)
                }
            }
            adapter.submit(all, active.id)
        }

        adapter = ProfilesAdapter(
            onLaunch = { target ->
                dialogRef?.dismiss()
                switchToProfile(target)
            },
            onEdit = { target ->
                showProfileEditorDialog(
                    existing = target,
                    isNew = false,
                    onSaved = { refreshManagerUi() }
                )
            },
            onMore = { target, anchor ->
                showProfileRowMenu(target, anchor, onChanged = { refreshManagerUi() }, dismissParent = {
                    dialogRef?.dismiss()
                })
            }
        )

        binding.rvProfiles.apply {
            layoutManager = LinearLayoutManager(activity)
            setHasFixedSize(true)
            this.adapter = adapter
            itemAnimator = null
        }

        binding.btnQuickStealthProfile.setOnClickListener {
            val nextNum = app.profileManager.profiles.value.size + 1
            val generated = BrowserProfileGenerator.generateStealthProfile(name = "Stealth #$nextNum")
            val created = app.profileManager.createProfile(generated)
            refreshManagerUi()
            Toast.makeText(
                activity,
                "Created ${created.name} (${created.identityPreset.shortLabel} · ${created.effectiveGpuLabel})",
                Toast.LENGTH_SHORT
            ).show()
            showProfileEditorDialog(
                existing = created,
                isNew = false,
                onSaved = { refreshManagerUi() }
            )
        }

        binding.btnCreateCustomProfile.setOnClickListener {
            val nextNum = app.profileManager.profiles.value.size + 1
            val draft = BrowserProfileGenerator.generateStealthProfile(name = "Profile $nextNum")
            showProfileEditorDialog(
                existing = draft,
                isNew = true,
                onSaved = { refreshManagerUi() }
            )
        }

        binding.btnBulkImportProxies.setOnClickListener {
            showBulkImportProxiesDialog(onImported = { refreshManagerUi() })
        }

        binding.btnImportProfileJson.setOnClickListener {
            showImportProfileBundleDialog(onImported = { refreshManagerUi() })
        }

        binding.etProfileSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                refreshManagerUi()
            }
        })

        refreshManagerUi()

        dialogRef = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Stealth Profiles & Proxies")
            .setView(binding.root)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showProfileRowMenu(
        profile: BrowserProfile,
        anchor: View,
        onChanged: () -> Unit,
        dismissParent: () -> Unit
    ) {
        val isActive = profile.id == app.profileManager.activeProfile.value.id
        val menu = PopupMenu(activity, anchor)
        menu.menu.add(0, 1, 0, "Edit Profile & Proxy")
        menu.menu.add(0, 2, 1, "Clone Profile (Fresh Storage)")
        menu.menu.add(0, 7, 2, "Export Profile Bundle (JSON)")
        if (isActive) {
            menu.menu.add(0, 3, 3, "Export Cookies (JSON)")
            menu.menu.add(0, 4, 4, "Import Cookies (JSON)")
        }
        menu.menu.add(0, 5, 5, "Wipe Cookies & Storage")
        if (!profile.isDefault) {
            menu.menu.add(0, 6, 6, "Delete Profile")
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    showProfileEditorDialog(profile, isNew = false, onSaved = onChanged)
                    true
                }
                2 -> {
                    val cloned = app.profileManager.duplicateProfile(profile.id)
                    if (cloned != null) {
                        onChanged()
                        Toast.makeText(activity, "Cloned as ${cloned.name}", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                7 -> {
                    showExportProfileBundleDialog(profile, isActive)
                    true
                }
                3 -> {
                    showExportCookiesDialog(profile)
                    true
                }
                4 -> {
                    showImportCookiesDialog(profile)
                    true
                }
                5 -> {
                    confirmWipeStorage(profile, isActive)
                    true
                }
                6 -> {
                    confirmDeleteProfile(profile, isActive, onChanged, dismissParent)
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    fun showProfileEditorDialog(
        existing: BrowserProfile,
        isNew: Boolean,
        onSaved: () -> Unit = {}
    ) {
        val binding = DialogProfileEditorBinding.inflate(LayoutInflater.from(activity.themeContext()))
        var draft = existing
        var lastCheckResult: ProxyCheckResult? = null

        fun readProxyFieldsIntoDraft(): ProxyConfig {
            val host = binding.etProxyHost.text?.toString()?.trim().orEmpty()
            val port = binding.etProxyPort.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 65535) ?: 0
            val user = binding.etProxyUser.text?.toString().orEmpty()
            val pass = binding.etProxyPass.text?.toString().orEmpty()
            val base = draft.proxy
            val endpointChanged = host != base.host || port != base.port
            return base.copy(
                host = host,
                port = port,
                username = user,
                password = pass,
                lastCheckedIp = if (endpointChanged) "" else base.lastCheckedIp,
                lastCheckedCountry = if (endpointChanged) "" else base.lastCheckedCountry,
                lastCheckedCountryCode = if (endpointChanged) "" else base.lastCheckedCountryCode,
                lastCheckedCity = if (endpointChanged) "" else base.lastCheckedCity,
                lastCheckedTimezone = if (endpointChanged) "" else base.lastCheckedTimezone,
                lastCheckedIsp = if (endpointChanged) "" else base.lastCheckedIsp,
                lastCheckedLat = if (endpointChanged) null else base.lastCheckedLat,
                lastCheckedLon = if (endpointChanged) null else base.lastCheckedLon,
                lastCheckedLatencyMs = if (endpointChanged) -1L else base.lastCheckedLatencyMs
            )
        }

        fun renderDraft() {
            binding.btnProfileColor.text = "Color: ${draft.colorTag.label}"
            binding.btnProxyType.text = "Proxy: ${draft.proxy.type.shortLabel}"
            binding.btnPickSavedProxy.text = "Saved Pool (${app.profileManager.savedProxies.value.size})"
            binding.proxyFieldsContainer.visibility =
                if (draft.proxy.type == ProxyType.DIRECT) View.GONE else View.VISIBLE

            binding.btnEditorOsPreset.text = "OS: ${draft.identityPreset.label}"
            binding.btnEditorGpu.text = "WebGL GPU: ${draft.effectiveGpuLabel}"
            binding.btnEditorCores.text = "CPU: ${draft.effectiveHardwareConcurrency} cores"
            binding.btnEditorScreen.text = "Screen: ${draft.screenPreset.label}"
            binding.btnEditorTimezone.text = "TZ: ${draft.timezoneOverride.ifBlank { "System Default" }}"
            binding.btnEditorLocale.text = "Locale: ${draft.localeOverride.ifBlank { "System Default" }}"
            binding.btnEditorFpTier.text = "Tier: ${
                when (draft.fingerprintingMode) {
                    FingerprintingMode.OFF -> "Off"
                    FingerprintingMode.STANDARD -> "Zero-Tamper"
                    FingerprintingMode.NATIVE_HARDENED -> "C++ RFP"
                    FingerprintingMode.STRICT -> "Strict RFP"
                }
            }"
            binding.btnEditorWebRtc.text = "WebRTC: ${
                if (draft.proxy.isEnabled && draft.webRtcPolicy != WebRtcPolicy.DISABLED) "Proxy-Locked"
                else when (draft.webRtcPolicy) {
                    WebRtcPolicy.PUBLIC_INTERFACE_ONLY -> "Public Only"
                    WebRtcPolicy.DISABLE_NON_PROXIED_UDP -> "Proxy Only"
                    WebRtcPolicy.DEFAULT_OBFUSCATED -> "mDNS"
                    WebRtcPolicy.DISABLED -> "Disabled"
                }
            }"
            binding.btnEditorColorScheme.text = "Color Scheme: ${draft.colorSchemeOverride.label}"
            binding.switchEditorGeoSpoof.isChecked = draft.geolocation.enabled
            binding.tvEditorGeoCoords.text = if (draft.geolocation.isValid()) {
                "Coordinates: %.4f, %.4f (±%.0fm)".format(
                    draft.geolocation.latitude,
                    draft.geolocation.longitude,
                    draft.geolocation.accuracyMeters
                )
            } else {
                "Coordinates: Disabled (use Sync TZ & Geo after proxy check)"
            }
            binding.switchEditorDetNoise.isChecked = draft.deterministicNoiseEnabled
            binding.tvEditorSeed.text = "Seed: ${draft.profileSeed.take(14)}…"

            val p = draft.proxy
            binding.tvProxyCheckStatus.text = when {
                lastCheckResult != null && lastCheckResult!!.ok -> {
                    val r = lastCheckResult!!
                    "✓ Exit IP: ${r.exitIp} (${r.latencyMs}ms)\n" +
                        "Location: ${listOf(r.city, r.country).filter { it.isNotBlank() }.joinToString(", ")} [${r.countryCode}]\n" +
                        "ISP: ${r.isp.ifBlank { "—" }} · TZ: ${r.timezone.ifBlank { "—" }}"
                }
                lastCheckResult != null && !lastCheckResult!!.ok -> {
                    "✗ Proxy check failed: ${lastCheckResult!!.errorMessage}"
                }
                p.lastCheckedIp.isNotBlank() -> {
                    "Last Check: ${p.lastCheckedIp} (${p.lastCheckedCountryCode}) · ${p.lastCheckedLatencyMs}ms\n" +
                        "TZ: ${p.lastCheckedTimezone.ifBlank { "—" }} · ISP: ${p.lastCheckedIsp.ifBlank { "—" }}"
                }
                p.type == ProxyType.DIRECT -> "Direct Connection (tap Check Proxy / IP to verify exit IP)"
                else -> "Proxy configured — tap Check Proxy / IP to test & auto-sync TZ/Locale"
            }
            binding.btnSyncProxyGeo.isEnabled =
                (lastCheckResult?.ok == true) || p.lastCheckedTimezone.isNotBlank() || p.lastCheckedCountryCode.isNotBlank()
        }

        // Populate initial EditText values
        binding.etProfileName.setText(draft.name)
        binding.etProfileNotes.setText(draft.notes)
        binding.etProxyHost.setText(draft.proxy.host)
        if (draft.proxy.port > 0) binding.etProxyPort.setText(draft.proxy.port.toString())
        binding.etProxyUser.setText(draft.proxy.username)
        binding.etProxyPass.setText(draft.proxy.password)
        binding.etEditorCustomUa.setText(draft.customUserAgent)
        renderDraft()

        binding.btnProfileColor.setOnClickListener {
            val colors = ProfileColorTag.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Profile Color Tag")
                .setSingleChoiceItems(colors.map { it.label }.toTypedArray(), colors.indexOf(draft.colorTag).coerceAtLeast(0)) { dlg, which ->
                    draft = draft.copy(colorTag = colors[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnRandomizeStealth.setOnClickListener {
            draft = BrowserProfileGenerator.randomizeFingerprint(draft.copy(proxy = readProxyFieldsIntoDraft()))
            renderDraft()
            Toast.makeText(
                activity,
                "Randomized: ${draft.identityPreset.shortLabel} · ${draft.effectiveGpuLabel} · ${draft.effectiveHardwareConcurrency}c",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnParseProxy.setOnClickListener {
            val raw = binding.etProxyQuickPaste.text?.toString().orEmpty()
            val parsed = ProxyParser.parse(raw, defaultType = draft.proxy.type.takeIf { it != ProxyType.DIRECT } ?: ProxyType.SOCKS5)
            if (parsed == null) {
                Toast.makeText(activity, "Could not parse proxy string", Toast.LENGTH_SHORT).show()
            } else {
                draft = draft.copy(proxy = parsed)
                lastCheckResult = null
                binding.etProxyHost.setText(parsed.host)
                binding.etProxyPort.setText(parsed.port.toString())
                binding.etProxyUser.setText(parsed.username)
                binding.etProxyPass.setText(parsed.password)
                binding.etProxyQuickPaste.setText("")
                renderDraft()
                Toast.makeText(activity, "Parsed ${parsed.type.shortLabel} proxy ${parsed.host}:${parsed.port}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnProxyType.setOnClickListener {
            val types = ProxyType.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Select Proxy Protocol")
                .setSingleChoiceItems(types.map { it.label }.toTypedArray(), types.indexOf(draft.proxy.type).coerceAtLeast(0)) { dlg, which ->
                    val nextProxy = readProxyFieldsIntoDraft().copy(type = types[which])
                    draft = draft.copy(proxy = nextProxy)
                    lastCheckResult = null
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnPickSavedProxy.setOnClickListener {
            showSavedProxyPoolPicker(
                onPicked = { picked ->
                    draft = draft.copy(proxy = picked.proxy)
                    lastCheckResult = null
                    binding.etProxyHost.setText(picked.proxy.host)
                    binding.etProxyPort.setText(picked.proxy.port.toString())
                    binding.etProxyUser.setText(picked.proxy.username)
                    binding.etProxyPass.setText(picked.proxy.password)
                    renderDraft()
                },
                onDeleted = { renderDraft() }
            )
        }

        var proxyCheckJob: kotlinx.coroutines.Job? = null
        var suppressGeoChecked = false

        binding.btnCheckProxy.setOnClickListener {
            val proxyToTest = readProxyFieldsIntoDraft()
            draft = draft.copy(proxy = proxyToTest)
            if (proxyToTest.type != ProxyType.DIRECT && !proxyToTest.isEnabled) {
                Toast.makeText(activity, "Enter valid proxy host and port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            proxyCheckJob?.cancel()
            binding.btnCheckProxy.isEnabled = false
            binding.tvProxyCheckStatus.text = "Testing ${proxyToTest.type.shortLabel} tunnel & resolving exit IP…"
            proxyCheckJob = lifecycleScope.launch {
                val res = ProxyChecker.check(proxyToTest)
                if (activity.isFinishing || activity.isDestroyed) return@launch
                val currentFields = readProxyFieldsIntoDraft()
                val unchanged = currentFields.type == proxyToTest.type &&
                    currentFields.host == proxyToTest.host &&
                    currentFields.port == proxyToTest.port &&
                    currentFields.username == proxyToTest.username &&
                    currentFields.password == proxyToTest.password
                if (unchanged) {
                    lastCheckResult = res
                    if (res.ok) {
                        draft = draft.copy(proxy = res.applyTo(proxyToTest))
                    }
                    binding.btnCheckProxy.isEnabled = true
                    renderDraft()
                } else {
                    binding.btnCheckProxy.isEnabled = true
                }
            }
        }

        binding.btnSyncProxyGeo.setOnClickListener {
            val p = draft.proxy
            val tz = lastCheckResult?.timezone?.takeIf { it.isNotBlank() } ?: p.lastCheckedTimezone
            val cc = lastCheckResult?.countryCode?.takeIf { it.isNotBlank() } ?: p.lastCheckedCountryCode
            val locale = lastCheckResult?.suggestedLocale?.takeIf { it.isNotBlank() }
                ?: CountryLocaleMapper.localeForCountryCode(cc)
            val lat = lastCheckResult?.latitude ?: p.lastCheckedLat
            val lon = lastCheckResult?.longitude ?: p.lastCheckedLon
            draft = draft.copy(
                timezoneOverride = FingerprintProfileEngine.normalizeTimezoneId(tz).ifBlank { draft.timezoneOverride },
                localeOverride = FingerprintProfileEngine.normalizeLocaleTag(locale).ifBlank { draft.localeOverride },
                geolocation = if (lat != null && lon != null) {
                    GeolocationSpoof(enabled = true, latitude = lat, longitude = lon, accuracyMeters = 120.0)
                } else {
                    draft.geolocation
                }
            )
            renderDraft()
            Toast.makeText(activity, "Synced TZ ($tz), Locale ($locale), & Geolocation to proxy!", Toast.LENGTH_SHORT).show()
        }

        binding.btnEditorOsPreset.setOnClickListener {
            val presets = IdentityProfilePreset.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("OS / Browser Identity Preset")
                .setSingleChoiceItems(presets.map { it.label }.toTypedArray(), presets.indexOf(draft.identityPreset).coerceAtLeast(0)) { dlg, which ->
                    val nextOs = presets[which]
                    val defaultGpu = DesktopGpuCatalog.optionsForPreset(nextOs).first().renderer
                    draft = draft.copy(identityPreset = nextOs, webglRendererOverride = defaultGpu)
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorGpu.setOnClickListener {
            val gpus = DesktopGpuCatalog.optionsForPreset(draft.identityPreset)
            val currentIdx = gpus.indexOfFirst { it.renderer == draft.webglRendererOverride }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Select OS-Matched WebGL GPU")
                .setSingleChoiceItems(gpus.map { "${it.shortLabel}\n${it.renderer}" }.toTypedArray(), currentIdx) { dlg, which ->
                    draft = draft.copy(spoofWebGlEnabled = true, webglRendererOverride = gpus[which].renderer)
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorCores.setOnClickListener {
            val opts = DesktopGpuCatalog.CPU_CORE_OPTIONS
            val curIdx = opts.indexOf(draft.effectiveHardwareConcurrency).coerceAtLeast(2)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Hardware Concurrency (CPU Cores)")
                .setSingleChoiceItems(opts.map { "$it logical cores" }.toTypedArray(), curIdx) { dlg, which ->
                    draft = draft.copy(spoofDeviceSpecsEnabled = true, hardwareConcurrencyOverride = opts[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorScreen.setOnClickListener {
            val presets = ScreenProfilePreset.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Native Screen Resolution")
                .setSingleChoiceItems(presets.map { it.label }.toTypedArray(), presets.indexOf(draft.screenPreset).coerceAtLeast(0)) { dlg, which ->
                    draft = draft.copy(screenPreset = presets[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorTimezone.setOnClickListener {
            val zones = FingerprintProfileEngine.COMMON_TIMEZONES
            val curIdx = zones.indexOfFirst { it.first.equals(draft.timezoneOverride, ignoreCase = true) }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Profile Timezone (Native C++ TZ)")
                .setSingleChoiceItems(zones.map { it.second }.toTypedArray(), curIdx) { dlg, which ->
                    draft = draft.copy(timezoneOverride = zones[which].first)
                    renderDraft()
                    dlg.dismiss()
                }
                .setNeutralButton("Custom IANA") { dlg, _ ->
                    dlg.dismiss()
                    val input = EditText(activity).apply {
                        hint = "e.g. America/New_York or Europe/London"
                        setText(draft.timezoneOverride)
                        setSingleLine(true)
                    }
                    MaterialAlertDialogBuilder(activity.themeContext())
                        .setTitle("Custom IANA Timezone")
                        .setView(input)
                        .setPositiveButton("Apply") { _, _ ->
                            val norm = FingerprintProfileEngine.normalizeTimezoneId(input.text?.toString())
                            if (input.text.isNullOrBlank() || norm.isNotEmpty()) {
                                draft = draft.copy(timezoneOverride = norm)
                                renderDraft()
                            } else {
                                Toast.makeText(activity, "Invalid IANA timezone ID", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                .show()
        }

        binding.btnEditorLocale.setOnClickListener {
            val locales = FingerprintProfileEngine.COMMON_LOCALES
            val curIdx = locales.indexOfFirst { it.first.equals(draft.localeOverride, ignoreCase = true) }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Profile Locale & Accept-Language")
                .setSingleChoiceItems(locales.map { it.second }.toTypedArray(), curIdx) { dlg, which ->
                    draft = draft.copy(localeOverride = locales[which].first)
                    renderDraft()
                    dlg.dismiss()
                }
                .setNeutralButton("Custom BCP-47") { dlg, _ ->
                    dlg.dismiss()
                    val input = EditText(activity).apply {
                        hint = "e.g. nl-NL, pt-BR, es-ES"
                        setText(draft.localeOverride)
                        setSingleLine(true)
                    }
                    MaterialAlertDialogBuilder(activity.themeContext())
                        .setTitle("Custom Locale Tag")
                        .setView(input)
                        .setPositiveButton("Apply") { _, _ ->
                            val norm = FingerprintProfileEngine.normalizeLocaleTag(input.text?.toString())
                            if (input.text.isNullOrBlank() || norm.isNotEmpty()) {
                                draft = draft.copy(localeOverride = norm)
                                renderDraft()
                            } else {
                                Toast.makeText(activity, "Invalid locale tag (expected e.g. en-US)", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                .show()
        }

        binding.btnEditorFpTier.setOnClickListener {
            val tiers = FingerprintingMode.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Fingerprint Protection Tier")
                .setSingleChoiceItems(tiers.map { it.label }.toTypedArray(), tiers.indexOf(draft.fingerprintingMode).coerceAtLeast(0)) { dlg, which ->
                    draft = draft.copy(fingerprintingMode = tiers[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorWebRtc.setOnClickListener {
            val policies = WebRtcPolicy.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("WebRTC IP Leak Policy")
                .setSingleChoiceItems(policies.map { it.label }.toTypedArray(), policies.indexOf(draft.webRtcPolicy).coerceAtLeast(0)) { dlg, which ->
                    draft = draft.copy(webRtcPolicy = policies[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnEditorColorScheme.setOnClickListener {
            val schemes = ColorSchemeOverride.entries
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Color Scheme Override")
                .setSingleChoiceItems(schemes.map { it.label }.toTypedArray(), schemes.indexOf(draft.colorSchemeOverride).coerceAtLeast(0)) { dlg, which ->
                    draft = draft.copy(colorSchemeOverride = schemes[which])
                    renderDraft()
                    dlg.dismiss()
                }
                .show()
        }

        binding.switchEditorGeoSpoof.setOnCheckedChangeListener { _, isChecked ->
            if (suppressGeoChecked) return@setOnCheckedChangeListener
            if (isChecked && !draft.geolocation.isValid()) {
                val lat = draft.proxy.lastCheckedLat ?: 40.7128
                val lon = draft.proxy.lastCheckedLon ?: -74.0060
                draft = draft.copy(geolocation = GeolocationSpoof(true, lat, lon, 120.0))
            } else {
                draft = draft.copy(geolocation = draft.geolocation.copy(enabled = isChecked))
            }
            suppressGeoChecked = true
            try { renderDraft() } finally { suppressGeoChecked = false }
        }

        binding.tvEditorGeoCoords.setOnClickListener {
            val input = EditText(activity).apply {
                hint = "lat, lon (e.g. 40.7128, -74.0060)"
                if (draft.geolocation.isValid()) {
                    setText("${draft.geolocation.latitude}, ${draft.geolocation.longitude}")
                }
                setSingleLine(true)
            }
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Custom Native Geolocation")
                .setView(input)
                .setPositiveButton("Apply") { _, _ ->
                    val parts = input.text?.toString().orEmpty().split(',')
                    val lat = parts.getOrNull(0)?.trim()?.toDoubleOrNull()
                    val lon = parts.getOrNull(1)?.trim()?.toDoubleOrNull()
                    if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                        draft = draft.copy(geolocation = GeolocationSpoof(true, lat, lon, 120.0))
                        renderDraft()
                    } else {
                        Toast.makeText(activity, "Enter valid lat, lon coordinates", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.switchEditorDetNoise.setOnCheckedChangeListener { _, isChecked ->
            draft = draft.copy(deterministicNoiseEnabled = isChecked)
            renderDraft()
        }

        binding.btnEditorNewSeed.setOnClickListener {
            draft = draft.copy(profileSeed = FingerprintProfileEngine.generateProfileSeed())
            renderDraft()
        }

        fun buildFinalProfile(): BrowserProfile? {
            val name = binding.etProfileName.text?.toString()?.trim().orEmpty().ifBlank { draft.name }
            val notes = binding.etProfileNotes.text?.toString()?.trim().orEmpty()
            val customUa = binding.etEditorCustomUa.text?.toString()?.trim().orEmpty()
            val finalProxy = readProxyFieldsIntoDraft()
            if (finalProxy.type != ProxyType.DIRECT && !finalProxy.isEnabled) {
                Toast.makeText(activity, "Proxy requires valid host and port (1-65535), or select Direct", Toast.LENGTH_LONG).show()
                return null
            }
            if (finalProxy.isEnabled) {
                app.profileManager.saveProxyToPool(finalProxy, label = name)
            }
            return draft.copy(
                name = name,
                notes = notes,
                customUserAgent = customUa,
                proxy = finalProxy
            )
        }

        val dialogTitle = if (isNew) "New Stealth Profile" else "Edit Profile · ${draft.name}"
        val builder = MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle(dialogTitle)
            .setView(binding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (isNew) "Save & Launch" else "Save", null)

        if (!isNew && draft.id != app.profileManager.activeProfile.value.id) {
            builder.setNeutralButton("Save & Launch", null)
        }

        val dlg = builder.create()
        dlg.setOnDismissListener { proxyCheckJob?.cancel() }
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val finalProfile = buildFinalProfile() ?: return@setOnClickListener
                val saved = if (isNew) {
                    app.profileManager.createProfile(finalProfile)
                } else {
                    app.profileManager.updateProfile(finalProfile)
                }
                dlg.dismiss()
                onSaved()
                val isActiveNow = saved.id == app.profileManager.activeProfile.value.id
                if (isNew) {
                    switchToProfile(saved)
                } else if (isActiveNow) {
                    applyUpdatedActiveProfile(saved)
                } else {
                    Toast.makeText(activity, "Saved ${saved.name}", Toast.LENGTH_SHORT).show()
                }
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                val finalProfile = buildFinalProfile() ?: return@setOnClickListener
                val saved = app.profileManager.updateProfile(finalProfile)
                dlg.dismiss()
                onSaved()
                switchToProfile(saved)
            }
        }
        dlg.show()
    }

    private fun applyUpdatedActiveProfile(updated: BrowserProfile) {
        if (app.profileManager.requiresRestartForNativeCoherence(updated)) {
            tabManager.persistOpenTabsSync()
            Toast.makeText(
                activity,
                "Relaunching Dextop to apply native C++ Timezone/Screen for ${updated.name}…",
                Toast.LENGTH_SHORT
            ).show()
            relaunchAppCleanly()
            return
        }
        app.adblockManager.applyProfile(updated, app.geckoRuntime)
        tabManager.refreshDesktopSettingsForAllTabs()
        tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
        Toast.makeText(
            activity,
            "Applied ${updated.name} · ${updated.proxy.displaySummary()}",
            Toast.LENGTH_SHORT
        ).show()
    }

    fun switchToProfile(target: BrowserProfile, persistOutgoing: Boolean = true, force: Boolean = false) {
        val current = app.profileManager.activeProfile.value
        if (!force && current.id == target.id) return

        if (persistOutgoing) {
            tabManager.persistOpenTabsSync()
        }
        val activated = app.profileManager.setActiveProfile(target.id) ?: return

        if (app.profileManager.requiresRestartForNativeCoherence(activated)) {
            Toast.makeText(
                activity,
                "Launching ${activated.name} (applying native C++ TZ & Screen)…",
                Toast.LENGTH_SHORT
            ).show()
            relaunchAppCleanly()
            return
        }

        // Instant zero-restart switch when TZ & Screen match current runtime boot values
        app.adblockManager.applyProfile(activated, app.geckoRuntime)
        app.repository.switchProfile(activated.id)
        app.downloader.reloadForActiveProfile()
        tabManager.switchToProfileContext(
            newContextId = activated.geckoContextId,
            defaultDesktopMode = defaultDesktopModeProvider(),
            persistOutgoing = false
        )
        tabManager.refreshDesktopSettingsForAllTabs()
        Toast.makeText(
            activity,
            "Switched to ${activated.name} · ${activated.proxy.displaySummary()}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showSavedProxyPoolPicker(
        onPicked: (SavedProxyItem) -> Unit,
        onDeleted: () -> Unit
    ) {
        val pool = app.profileManager.savedProxies.value
        if (pool.isEmpty()) {
            Toast.makeText(
                activity,
                "Saved Proxy Pool is empty. Save a proxy in any profile or use Bulk Proxies.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = pool.map { item ->
            val authFlag = if (item.proxy.hasAuth) " [auth]" else ""
            "${item.displayTitle()}$authFlag\n${item.proxy.host}:${item.proxy.port}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Saved Proxy Pool (${pool.size})")
            .setItems(labels) { _, which ->
                onPicked(pool[which])
            }
            .setNeutralButton("Manage / Delete") { _, _ ->
                val selected = BooleanArray(pool.size)
                MaterialAlertDialogBuilder(activity.themeContext())
                    .setTitle("Remove Saved Proxies")
                    .setMultiChoiceItems(labels, selected) { _, idx, isChecked ->
                        selected[idx] = isChecked
                    }
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete Selected") { _, _ ->
                        var removed = 0
                        pool.forEachIndexed { idx, item ->
                            if (selected[idx] && app.profileManager.removeSavedProxy(item.id)) removed++
                        }
                        if (removed > 0) {
                            onDeleted()
                            Toast.makeText(activity, "Removed $removed saved proxies", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBulkImportProxiesDialog(onImported: () -> Unit) {
        var defaultType = ProxyType.SOCKS5
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val btnType = com.google.android.material.button.MaterialButton(
            activity,
            null,
            com.google.android.material.R.attr.materialButtonTonalStyle
        ).apply {
            text = "Default Protocol (when no scheme): ${defaultType.shortLabel}"
            setOnClickListener {
                val choices = arrayOf(ProxyType.SOCKS5, ProxyType.HTTP, ProxyType.HTTPS, ProxyType.SOCKS4A)
                MaterialAlertDialogBuilder(activity.themeContext())
                    .setTitle("Default Protocol")
                    .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), choices.indexOf(defaultType).coerceAtLeast(0)) { dlg, w ->
                        defaultType = choices[w]
                        text = "Default Protocol (when no scheme): ${defaultType.shortLabel}"
                        dlg.dismiss()
                    }
                    .show()
            }
        }
        val cbCreateProfiles = CheckBox(activity).apply {
            text = "Auto-create a Stealth Profile for each imported proxy"
            isChecked = true
        }
        val input = EditText(activity).apply {
            hint = "One proxy per line:\nsocks5://user:pass@ip:port\nip:port:user:pass\nhttp://ip:port"
            minLines = 6
            maxLines = 12
            textSize = 12f
        }
        container.addView(btnType)
        container.addView(cbCreateProfiles)
        container.addView(input)

        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Bulk Import Proxies")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val (saved, created) = app.profileManager.bulkImportProxies(
                    rawLines = raw,
                    defaultType = defaultType,
                    createProfiles = cbCreateProfiles.isChecked
                )
                if (saved == 0) {
                    Toast.makeText(activity, "No valid proxies found", Toast.LENGTH_SHORT).show()
                } else {
                    onImported()
                    val msg = if (created > 0) {
                        "Imported $saved proxies & created $created stealth profiles"
                    } else {
                        "Saved $saved proxies to pool"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun showExportProfileBundleDialog(profile: BrowserProfile, isActive: Boolean) {
        lifecycleScope.launch {
            val cookiesJson = if (isActive) {
                val res = app.adblockManager.exportProfileCookiesJson()
                if (res.optBoolean("ok", false)) res.optString("cookiesJson", "[]") else "[]"
            } else {
                "[]"
            }
            val bundleJson = ProfileExportBundle(profile, cookiesJson).toJsonString()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val preview = EditText(activity).apply {
                setText(bundleJson)
                isFocusable = false
                maxLines = 12
                textSize = 11f
            }
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Export Profile · ${profile.name}")
                .setView(preview)
                .setPositiveButton("Copy JSON") { _, _ ->
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("dextop_profile_${profile.name}", bundleJson))
                    Toast.makeText(activity, "Copied profile bundle to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Share") { _, _ ->
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_SUBJECT, "Dextop Profile: ${profile.name}")
                        putExtra(Intent.EXTRA_TEXT, bundleJson)
                    }
                    runCatching { activity.startActivity(Intent.createChooser(share, "Share Profile JSON")) }
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showImportProfileBundleDialog(onImported: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Paste exported Dextop Profile JSON bundle"
            minLines = 6
            maxLines = 12
            textSize = 11.5f
        }
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Import Profile Bundle")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                val bundle = ProfileExportBundle.fromJsonString(input.text?.toString().orEmpty())
                if (bundle == null) {
                    Toast.makeText(activity, "Invalid Dextop profile JSON", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val created = app.profileManager.createProfile(bundle.profile)
                if (created.proxy.isEnabled) {
                    app.profileManager.saveProxyToPool(created.proxy, label = created.name)
                }
                onImported()
                Toast.makeText(activity, "Imported profile: ${created.name}", Toast.LENGTH_SHORT).show()
                val hasCookies = bundle.cookiesJson.trim().let { it.startsWith("[") && it.length > 4 }
                if (hasCookies) {
                    MaterialAlertDialogBuilder(activity.themeContext())
                        .setTitle("Launch & Restore Cookies?")
                        .setMessage("This profile bundle contains cookies. Switch to ${created.name} now to import them into its isolated storage?")
                        .setNegativeButton("Later", null)
                        .setPositiveButton("Switch & Import") { _, _ ->
                            switchToProfile(created)
                            if (!app.profileManager.requiresRestartForNativeCoherence(created)) {
                                lifecycleScope.launch {
                                    app.adblockManager.importProfileCookiesJson(bundle.cookiesJson)
                                    tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                                }
                            }
                        }
                        .show()
                }
            }
            .show()
    }

    private fun relaunchAppCleanly() {
        val launchIntent = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
        if (launchIntent != null) {
            val restartIntent = Intent.makeRestartActivityTask(launchIntent.component)
            activity.startActivity(restartIntent)
        }
        activity.finishAffinity()
        Process.killProcess(Process.myPid())
    }

    private fun showExportCookiesDialog(profile: BrowserProfile) {
        Toast.makeText(activity, "Exporting cookies for ${profile.name}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = app.adblockManager.exportProfileCookiesJson()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (!result.optBoolean("ok", false)) {
                Toast.makeText(
                    activity,
                    "Export failed: ${result.optString("error", "Unknown error")}",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val json = result.optString("cookiesJson", "[]")
            val count = result.optInt("count", 0)
            val preview = EditText(activity).apply {
                setText(json)
                isFocusable = false
                maxLines = 12
                textSize = 11f
            }
            MaterialAlertDialogBuilder(activity.themeContext())
                .setTitle("Exported $count Cookies (${profile.name})")
                .setView(preview)
                .setPositiveButton("Copy JSON") { _, _ ->
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("dextop_cookies_${profile.name}", json))
                    Toast.makeText(activity, "Copied $count cookies to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showImportCookiesDialog(profile: BrowserProfile) {
        val input = EditText(activity).apply {
            hint = "Paste GoLogin / EditThisCookie JSON array [{\"domain\":...,\"name\":...,\"value\":...}]"
            minLines = 6
            maxLines = 12
            textSize = 11.5f
        }
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Import Cookies into ${profile.name}")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val result = app.adblockManager.importProfileCookiesJson(raw)
                    if (result.optBoolean("ok", false)) {
                        val imported = result.optInt("imported", 0)
                        val failed = result.optInt("failed", 0)
                        Toast.makeText(
                            activity,
                            "Imported $imported cookies" + if (failed > 0) " ($failed skipped)" else "",
                            Toast.LENGTH_LONG
                        ).show()
                        tabManager.activeTab()?.session?.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                    } else {
                        Toast.makeText(
                            activity,
                            "Import error: ${result.optString("error", "Invalid JSON")}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmWipeStorage(profile: BrowserProfile, isActive: Boolean) {
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Wipe Storage for ${profile.name}?")
            .setMessage("Clears all cookies, localStorage, IndexedDB, and cache isolated to this profile. Other profiles are untouched.")
            .setPositiveButton("Wipe Storage") { _, _ ->
                if (isActive) {
                    tabManager.releaseSessionsForWipe()
                }
                val ok = app.profileManager.wipeProfileStorage(profile.id, app.geckoRuntime)
                if (isActive) {
                    tabManager.switchToProfileContext(profile.geckoContextId, defaultDesktopModeProvider(), persistOutgoing = false)
                }
                Toast.makeText(
                    activity,
                    if (ok) "Cleared isolated storage for ${profile.name}" else "Failed to clear storage",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteProfile(
        profile: BrowserProfile,
        isActive: Boolean,
        onChanged: () -> Unit,
        dismissParent: () -> Unit
    ) {
        MaterialAlertDialogBuilder(activity.themeContext())
            .setTitle("Delete ${profile.name}?")
            .setMessage("Permanently removes this profile, its proxy configuration, saved tabs, bookmarks, history, and isolated Gecko cookies/storage.")
            .setPositiveButton("Delete") { _, _ ->
                if (isActive) {
                    val defaultProfile = app.profileManager.profiles.value.firstOrNull { it.isDefault }
                        ?: app.profileManager.profiles.value.firstOrNull()
                    dismissParent()
                    // Delete and wipe profile data BEFORE switchToProfile(), because switching
                    // to a profile with a different TZ/screen calls relaunchAppCleanly() (killProcess).
                    app.profileManager.deleteProfile(profile.id, app.geckoRuntime)
                    app.repository.clearProfileData(profile.id)
                    app.adblockManager.clearProfileAdblockData(profile.id)
                    if (defaultProfile != null && defaultProfile.id != profile.id) {
                        switchToProfile(defaultProfile, persistOutgoing = false, force = true)
                    }
                } else {
                    app.repository.clearProfileData(profile.id)
                    app.adblockManager.clearProfileAdblockData(profile.id)
                    app.profileManager.deleteProfile(profile.id, app.geckoRuntime)
                    onChanged()
                }
                Toast.makeText(activity, "Deleted profile ${profile.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
