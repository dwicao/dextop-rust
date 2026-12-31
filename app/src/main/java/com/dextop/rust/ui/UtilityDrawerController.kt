package com.dextop.rust.ui

import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.dextop.rust.DextopApp
import com.dextop.rust.data.CollectionItem
import com.dextop.rust.data.QuickNote
import com.dextop.rust.data.ResearchCollection
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Opt-in utility drawer dialogs for Quick Notes and Research Collections,
 * persisted per profile in Rust atomic JSON store (`store.rs`).
 */
object UtilityDrawerController {

    fun showMenu(
        activity: BrowserActivity,
        app: DextopApp,
        currentTitle: String,
        currentUrl: String,
        onOpenUrl: (String) -> Unit
    ) {
        val items = arrayOf("Quick Notes", "Research Collections", "Save Current Page to Collection")
        MaterialAlertDialogBuilder(activity)
            .setTitle("Utility Drawer")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showNotesDialog(activity, app, currentUrl)
                    1 -> showCollectionsDialog(activity, app, onOpenUrl)
                    2 -> saveCurrentPageToCollection(activity, app, currentTitle, currentUrl)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun showNotesDialog(activity: BrowserActivity, app: DextopApp, currentUrl: String) {
        val notes = app.repository.loadQuickNotes().toMutableList()
        val labels = notes.map { n ->
            if (n.url.isNotBlank()) "${n.text}\n(${n.url})" else n.text
        }.toTypedArray()

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Quick Notes (${notes.size})")
            .setPositiveButton("+ New Note") { _, _ ->
                promptNewNote(activity, app, currentUrl)
            }
            .setNegativeButton("Close", null)

        if (notes.isEmpty()) {
            builder.setMessage("No notes yet. Tap + New Note to save a quick thought.")
        } else {
            builder.setItems(labels) { _, which ->
                val note = notes[which]
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Note")
                    .setMessage(if (note.url.isNotBlank()) "${note.text}\n\n${note.url}" else note.text)
                    .setPositiveButton("Delete") { _, _ ->
                        notes.removeAt(which)
                        app.repository.saveQuickNotes(notes)
                        Toast.makeText(activity, "Note deleted", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
        val dlg = builder.show()
        ResponsiveDialog.apply(dlg)
    }

    private fun promptNewNote(activity: BrowserActivity, app: DextopApp, currentUrl: String) {
        val ctx = activity.themeContext()
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val et = EditText(ctx).apply {
            hint = "Write a quick note…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        box.addView(et)

        MaterialAlertDialogBuilder(activity)
            .setTitle("New Note")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val text = et.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val existing = app.repository.loadQuickNotes().toMutableList()
                    existing.add(0, QuickNote(text = text, url = currentUrl))
                    app.repository.saveQuickNotes(existing)
                    Toast.makeText(activity, "Note saved", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showCollectionsDialog(
        activity: BrowserActivity,
        app: DextopApp,
        onOpenUrl: (String) -> Unit
    ) {
        val collections = app.repository.loadCollections().toMutableList()
        val labels = collections.map { "${it.name} (${it.items.size} items)" }.toTypedArray()

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Collections (${collections.size})")
            .setPositiveButton("+ New") { _, _ ->
                promptNewCollection(activity, app)
            }
            .setNegativeButton("Close", null)

        if (collections.isEmpty()) {
            builder.setMessage("No research collections yet.")
        } else {
            builder.setItems(labels) { _, which ->
                val col = collections[which]
                if (col.items.isEmpty()) {
                    Toast.makeText(activity, "${col.name} is empty", Toast.LENGTH_SHORT).show()
                } else {
                    val itemLabels = col.items.map { "${it.title}\n${it.url}" }.toTypedArray()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(col.name)
                        .setItems(itemLabels) { _, idx ->
                            onOpenUrl(col.items[idx].url)
                        }
                        .setNeutralButton("Delete Collection") { _, _ ->
                            collections.removeAt(which)
                            app.repository.saveCollections(collections)
                            Toast.makeText(activity, "Deleted ${col.name}", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
        }
        val dlg = builder.show()
        ResponsiveDialog.apply(dlg)
    }

    private fun promptNewCollection(activity: BrowserActivity, app: DextopApp) {
        val et = EditText(activity.themeContext()).apply {
            hint = "Collection name (e.g. Weekend Trip)"
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("New Collection")
            .setView(et)
            .setPositiveButton("Create") { _, _ ->
                val name = et.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    val list = app.repository.loadCollections().toMutableList()
                    list.add(0, ResearchCollection(name = name))
                    app.repository.saveCollections(list)
                    Toast.makeText(activity, "Created $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveCurrentPageToCollection(
        activity: BrowserActivity,
        app: DextopApp,
        title: String,
        url: String
    ) {
        if (url.isBlank()) {
            Toast.makeText(activity, "No active page URL", Toast.LENGTH_SHORT).show()
            return
        }
        val collections = app.repository.loadCollections().toMutableList()
        if (collections.isEmpty()) {
            val defaultCol = ResearchCollection(
                name = "Saved Links",
                items = listOf(CollectionItem(title = title.ifBlank { url }, url = url))
            )
            app.repository.saveCollections(listOf(defaultCol))
            Toast.makeText(activity, "Saved to \"Saved Links\"", Toast.LENGTH_SHORT).show()
            return
        }
        val names = collections.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("Add to Collection")
            .setItems(names) { _, which ->
                val col = collections[which]
                collections[which] = col.copy(
                    items = listOf(CollectionItem(title = title.ifBlank { url }, url = url)) + col.items
                )
                app.repository.saveCollections(collections)
                Toast.makeText(activity, "Saved to \"${col.name}\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
