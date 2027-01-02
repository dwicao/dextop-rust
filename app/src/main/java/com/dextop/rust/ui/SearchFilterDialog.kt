package com.dextop.rust.ui

import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.RustCore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject

/**
 * Configures Tier 1 discovery & cleanup tools:
 * - `iorate/ublacklist` (MIT) search-result spam blocker rules (`serp_filter.js` + `search_filter.rs`)
 * - `IndieWikiBuddy` (MIT) Fandom -> independent community wiki redirect (`indie_wiki.rs`)
 */
object SearchFilterDialog {

    private const val PREFS_NAME = "dextop_tier1_prefs"
    private const val KEY_UBL_ENABLED = "ublacklist_enabled"
    private const val KEY_UBL_RULES = "ublacklist_rules"
    private const val KEY_INDIE_ENABLED = "indie_wiki_enabled"
    private const val KEY_BREEZEWIKI_HOST = "breezewiki_host"

    fun isSearchFilterEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_UBL_ENABLED, false)

    fun getSearchFilterRules(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_UBL_RULES, "").orEmpty()

    fun appendSearchFilterRule(ctx: Context, rule: String) {
        val clean = rule.trim()
        if (clean.isEmpty()) return
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cur = sp.getString(KEY_UBL_RULES, "").orEmpty().trim()
        val lines = if (cur.isEmpty()) mutableListOf() else cur.lines().toMutableList()
        if (clean !in lines) lines.add(clean)
        sp.edit()
            .putBoolean(KEY_UBL_ENABLED, true)
            .putString(KEY_UBL_RULES, lines.joinToString("\n"))
            .apply()
    }

    fun isIndieWikiEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_INDIE_ENABLED, false)

    fun getBreezeWikiHost(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_BREEZEWIKI_HOST, "").orEmpty()

    fun resolveIndieWikiIfEnabled(ctx: Context, url: String): Pair<String, String>? {
        if (!isIndieWikiEnabled(ctx) || !RustCore.available) return null
        val args = JSONObject().put("url", url)
        val bw = getBreezeWikiHost(ctx).trim()
        if (bw.isNotEmpty()) args.put("breezeWikiHost", bw)
        val res = RustCore.callOrNull("wiki.resolveIndie", args) ?: return null
        if (!res.optBoolean("matched", false)) return null
        val target = res.optString("targetUrl")
        val name = res.optString("targetName")
        if (target.isBlank() || target == url) return null
        return target to name
    }

    fun show(activity: BrowserActivity, app: DextopApp) {
        if (activity.isFinishing || activity.isDestroyed) return
        val ctx = activity.themeContext()
        val pad = (18 * activity.resources.displayMetrics.density).toInt()
        val sp = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        scroll.addView(root)

        val cbUbl = CheckBox(ctx).apply {
            text = "Enable Search Spam Blocker (uBlacklist)"
            isChecked = sp.getBoolean(KEY_UBL_ENABLED, false)
        }
        root.addView(cbUbl)

        root.addView(TextView(ctx).apply {
            text = "Rules (one per line: *://*.spam.com/*, domain.com, @allow, /regex/)"
            textSize = 12f
            setPadding(0, 6, 0, 4)
        })
        val rulesInput = EditText(ctx).apply {
            minLines = 4
            maxLines = 8
            hint = "*://*.content-farm.example/*"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(sp.getString(KEY_UBL_RULES, "").orEmpty())
        }
        root.addView(rulesInput)

        val cbIndie = CheckBox(ctx).apply {
            text = "Redirect Fandom wikis to independent wikis (Indie Wiki Buddy)"
            isChecked = sp.getBoolean(KEY_INDIE_ENABLED, false)
            setPadding(0, pad / 2, 0, 4)
        }
        root.addView(cbIndie)

        val bwInput = EditText(ctx).apply {
            hint = "Optional BreezeWiki host (e.g. breezewiki.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(sp.getString(KEY_BREEZEWIKI_HOST, "").orEmpty())
        }
        root.addView(bwInput)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Search Filter & Indie Wiki")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val enabled = cbUbl.isChecked
                val rulesText = rulesInput.text?.toString().orEmpty()
                val indieEnabled = cbIndie.isChecked
                val bwHost = bwInput.text?.toString().orEmpty().trim()
                val ruleCount = if (RustCore.available && rulesText.isNotBlank()) {
                    RustCore.callOrNull("search.validateRules", JSONObject().put("text", rulesText))
                        ?.optInt("count", 0) ?: 0
                } else {
                    rulesText.lines().count { it.isNotBlank() && !it.trim().startsWith("#") }
                }
                sp.edit()
                    .putBoolean(KEY_UBL_ENABLED, enabled)
                    .putString(KEY_UBL_RULES, rulesText)
                    .putBoolean(KEY_INDIE_ENABLED, indieEnabled)
                    .putString(KEY_BREEZEWIKI_HOST, bwHost)
                    .apply()
                app.adblockManager.pushSearchFilterConfig(enabled, rulesText)
                Toast.makeText(
                    activity,
                    "Saved ($ruleCount search rule${if (ruleCount == 1) "" else "s"}, Indie Wiki ${if (indieEnabled) "ON" else "OFF"})",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }
}
