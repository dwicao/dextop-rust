package com.dextop.rust.ui

import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.data.SwipeGestureAction
import com.dextop.rust.data.ToolbarSlots
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Dialogs for customizing DeX/Mobile quick toolbar button slots and mobile swipe gestures.
 */
object ToolbarAndGesturesDialog {

    fun showToolbarCustomizer(
        activity: BrowserActivity,
        app: DextopApp,
        onChanged: () -> Unit
    ) {
        val options = arrayOf("DeX Top Toolbar Buttons", "Mobile Bottom Bar Buttons")
        MaterialAlertDialogBuilder(activity)
            .setTitle("Customize Toolbar")
            .setItems(options) { _, which ->
                if (which == 0) {
                    showSlotMultiChoice(
                        activity = activity,
                        title = "DeX Toolbar Buttons",
                        allOptions = ToolbarSlots.ALL_DEX_OPTIONS,
                        current = app.repository.dexToolbarSlots,
                        onSave = {
                            app.repository.dexToolbarSlots = it
                            onChanged()
                        }
                    )
                } else {
                    showSlotMultiChoice(
                        activity = activity,
                        title = "Mobile Bottom Bar Buttons",
                        allOptions = ToolbarSlots.ALL_MOBILE_OPTIONS,
                        current = app.repository.mobileToolbarSlots,
                        onSave = {
                            app.repository.mobileToolbarSlots = it
                            onChanged()
                        }
                    )
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSlotMultiChoice(
        activity: BrowserActivity,
        title: String,
        allOptions: List<Pair<String, String>>,
        current: Set<String>,
        onSave: (Set<String>) -> Unit
    ) {
        val labels = allOptions.map { it.second }.toTypedArray()
        val checked = BooleanArray(allOptions.size) { i -> allOptions[i].first in current }
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMultiChoiceItems(labels, checked) { _, idx, isChecked ->
                checked[idx] = isChecked
            }
            .setPositiveButton("Save") { _, _ ->
                val next = allOptions.indices
                    .filter { checked[it] }
                    .map { allOptions[it].first }
                    .toSet()
                onSave(next)
                Toast.makeText(activity, "Toolbar updated", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
        ResponsiveDialog.apply(dlg)
    }

    fun showMobileGestures(activity: BrowserActivity, app: DextopApp) {
        val items = arrayOf(
            "Horizontal omnibox swipe: ${if (app.repository.mobileHorizontalTabSwipeEnabled) "Switch tabs (ON)" else "OFF"}",
            "Swipe up on bottom bar: ${app.repository.mobileSwipeUpAction.label}",
            "Swipe down on bottom bar: ${app.repository.mobileSwipeDownAction.label}",
            "Edge swipe back/forward: ${if (app.repository.mobileEdgeSwipeBackEnabled) "ON" else "OFF"}"
        )
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle("Mobile Swipe Gestures")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val next = !app.repository.mobileHorizontalTabSwipeEnabled
                        app.repository.mobileHorizontalTabSwipeEnabled = next
                        Toast.makeText(
                            activity,
                            if (next) "Horizontal tab swipe enabled" else "Horizontal tab swipe disabled",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    1 -> pickSwipeAction(
                        activity,
                        "Swipe Up Action",
                        app.repository.mobileSwipeUpAction
                    ) { app.repository.mobileSwipeUpAction = it }
                    2 -> pickSwipeAction(
                        activity,
                        "Swipe Down Action",
                        app.repository.mobileSwipeDownAction
                    ) { app.repository.mobileSwipeDownAction = it }
                    3 -> {
                        val next = !app.repository.mobileEdgeSwipeBackEnabled
                        app.repository.mobileEdgeSwipeBackEnabled = next
                        Toast.makeText(
                            activity,
                            if (next) "Edge swipe back/forward enabled" else "Edge swipe back/forward disabled",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("Done", null)
            .show()
        ResponsiveDialog.apply(dlg)
    }

    private fun pickSwipeAction(
        activity: BrowserActivity,
        title: String,
        current: SwipeGestureAction,
        onPicked: (SwipeGestureAction) -> Unit
    ) {
        val all = SwipeGestureAction.entries
        val labels = all.map { it.label }.toTypedArray()
        val idx = all.indexOf(current).coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setSingleChoiceItems(labels, idx) { dlg, which ->
                onPicked(all[which])
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
