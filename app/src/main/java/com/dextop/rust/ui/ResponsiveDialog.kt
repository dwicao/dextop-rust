package com.dextop.rust.ui

import android.view.KeyEvent
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog

/**
 * Shared responsive sizing & keyboard helper for secondary dialogs across
 * portrait mobile phones and wide Samsung DeX / tablet windows.
 *
 * - Wide windows (DeX / tablets): caps width to [maxWidthDp] (92% max on smaller
 *   windows) so forms and lists never stretch uncomfortably across 1920px.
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

    fun apply(
        dialog: AlertDialog,
        maxWidthDp: Int = DEFAULT_MAX_WIDTH_DP,
    ): AlertDialog {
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
