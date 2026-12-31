package com.dextop.rust.ui

import android.text.InputType
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.data.BoostTintPreset
import com.dextop.rust.data.SiteBoostConfig
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Per-Site Tweaks ("Boosts" Lite): font zoom (75-150%), tint preset,
 * banner hiding, and capped custom CSS. Private tabs apply ephemerally only.
 */
object SiteBoostDialog {

    fun show(activity: BrowserActivity, app: DextopApp, host: String, isPrivate: Boolean) {
        val ctx = activity.themeContext()
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val existing = if (isPrivate) SiteBoostConfig() else (app.repository.getSiteBoost(host) ?: SiteBoostConfig())

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        scroll.addView(root)

        if (isPrivate) {
            root.addView(TextView(ctx).apply {
                text = "Private tab: tweaks apply to this session only and are never saved."
                textSize = 12f
                setPadding(0, 0, 0, pad / 2)
            })
        }

        val tvZoom = TextView(ctx).apply {
            text = "Font Zoom: ${existing.fontZoomPct}%"
            textSize = 13.5f
        }
        root.addView(tvZoom)

        var currentZoom = existing.fontZoomPct
        val seekZoom = SeekBar(ctx).apply {
            max = 75 // 75..150 mapped as 0..75
            progress = (existing.fontZoomPct - 75).coerceIn(0, 75)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentZoom = 75 + progress
                    tvZoom.text = "Font Zoom: $currentZoom%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        root.addView(seekZoom)

        root.addView(TextView(ctx).apply {
            text = "Visual Tint"
            textSize = 13.5f
            setPadding(0, pad / 2, 0, 4)
        })

        val tintGroup = RadioGroup(ctx).apply { orientation = RadioGroup.VERTICAL }
        val presets = BoostTintPreset.entries
        val radioByPreset = mutableMapOf<BoostTintPreset, RadioButton>()
        presets.forEach { preset ->
            val rb = RadioButton(ctx).apply {
                text = preset.label
                isChecked = preset == existing.tintPreset
            }
            radioByPreset[preset] = rb
            tintGroup.addView(rb)
        }
        root.addView(tintGroup)

        val cbBanners = CheckBox(ctx).apply {
            text = "Hide common cookie & newsletter banners"
            isChecked = existing.hideBanners
            setPadding(0, pad / 3, 0, pad / 3)
        }
        root.addView(cbBanners)

        root.addView(TextView(ctx).apply {
            text = "Custom CSS (optional, max 8 KB)"
            textSize = 12.5f
            setPadding(0, pad / 3, 0, 4)
        })

        val etCss = EditText(ctx).apply {
            hint = ".promo-bar { display: none !important; }"
            setText(existing.customCss)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(etCss)

        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle("Site Tweaks · $host")
            .setView(scroll)
            .setPositiveButton("Apply") { _, _ ->
                val chosenTint = radioByPreset.entries.firstOrNull { it.value.isChecked }?.key
                    ?: BoostTintPreset.DEFAULT
                val cfg = SiteBoostConfig(
                    fontZoomPct = currentZoom,
                    tintPreset = chosenTint,
                    hideBanners = cbBanners.isChecked,
                    customCss = etCss.text?.toString().orEmpty()
                ).normalized()
                if (!isPrivate) {
                    app.repository.setSiteBoost(host, cfg)
                }
                app.adblockManager.sendApplySiteBoost(host, cfg)
                Toast.makeText(
                    activity,
                    if (isPrivate) "Applied tweaks for this session" else "Saved tweaks for $host",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNeutralButton("Reset") { _, _ ->
                val empty = SiteBoostConfig()
                if (!isPrivate) {
                    app.repository.setSiteBoost(host, empty)
                }
                app.adblockManager.sendApplySiteBoost(host, empty)
                Toast.makeText(activity, "Reset tweaks for $host", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
        ResponsiveDialog.apply(dlg)
    }
}
