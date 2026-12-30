package com.dextop.rust.ui

import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.dextop.rust.R

/**
 * Shared responsive sizing & keyboard helper for secondary dialogs across
 * portrait mobile phones and wide Samsung DeX / tablet windows.
 *
 * - Wide windows (DeX / tablets): caps width to [maxWidthDp] (92% max on smaller
 *   windows) so forms and lists never stretch uncomfortably across 1920px.
 * - Live theme: tints dialog chrome (surface, title, message, buttons) using
 *   [BrowserActivity.themeContext] while keeping the Activity window token intact.
 * - Keyboard: explicitly dismisses on ESC when not consumed by an input view.
 */
object ResponsiveDialog {
    const val DEFAULT_MAX_WIDTH_DP = 560
    const val WIDE_MAX_WIDTH_DP = 720

    internal fun computeTargetWidthPx(
        widthPixels: Int,
        density: Float,
        maxWidthDp: Int = DEFAULT_MAX_WIDTH_DP
    ): Int {
        val maxPx = (maxWidthDp * density).toInt()
        return (widthPixels * 0.92f).toInt().coerceAtMost(maxPx)
    }

    private fun findBrowserActivity(ctx: android.content.Context?): BrowserActivity? {
        var cur = ctx
        while (cur is android.content.ContextWrapper) {
            if (cur is BrowserActivity) return cur
            cur = cur.baseContext
        }
        return cur as? BrowserActivity
    }

    fun applyLiveTheme(dialog: AlertDialog) {
        val activity = (dialog.ownerActivity as? BrowserActivity)
            ?: findBrowserActivity(dialog.context)
            ?: return
        val themeCtx = activity.themeContext()
        val surface = ContextCompat.getColor(themeCtx, R.color.dextop_surface_elevated)
        val textPrimary = ContextCompat.getColor(themeCtx, R.color.dextop_text_primary)
        val textSecondary = ContextCompat.getColor(themeCtx, R.color.dextop_text_secondary)
        val accent = ContextCompat.getColor(themeCtx, R.color.dextop_accent)
        val radiusPx = 16f * themeCtx.resources.displayMetrics.density
        runCatching {
            dialog.window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
                    setColor(surface)
                }
            )
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)
                ?.setTextColor(textPrimary)
            dialog.findViewById<TextView>(android.R.id.message)
                ?.setTextColor(textSecondary)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(accent)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(accent)
        }
    }

    fun apply(
        dialog: AlertDialog,
        maxWidthDp: Int = DEFAULT_MAX_WIDTH_DP,
    ): AlertDialog {
        applyLiveTheme(dialog)
        val ctx = dialog.context
        val dm = ctx.resources.displayMetrics
        val targetWidth = computeTargetWidthPx(dm.widthPixels, dm.density, maxWidthDp)
        dialog.window?.setLayout(targetWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.setOnKeyListener { d, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
                d.dismiss()
                true
            } else {
                false
            }
        }
        return dialog
    }
}
