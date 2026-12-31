package com.dextop.rust.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dextop.rust.R
import com.dextop.rust.RustCore
import com.dextop.rust.databinding.DialogCommandPaletteBinding
import com.dextop.rust.databinding.ItemCommandPaletteRowBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject

data class CommandPaletteEntry(
    val kindLabel: String,
    val title: String,
    val subtitle: String,
    val shortcut: String = "",
    val onExecute: () -> Unit
)

/**
 * Keyboard-first unified Command Palette (Ctrl+Space / Ctrl+Shift+K).
 * Scores actions, open tabs, bookmarks, and history via Rust `tabs.scorePalette`.
 */
object CommandPaletteDialog {

    fun rankIndices(entries: List<CommandPaletteEntry>, query: String, maxResults: Int = 32): List<Int> {
        if (entries.isEmpty() || maxResults <= 0) return emptyList()
        val q = query.trim()
        if (q.isEmpty()) return (0 until minOf(entries.size, maxResults)).toList()
        if (RustCore.available) {
            val titles = JSONArray().apply { entries.forEach { put(it.title) } }
            val subtitles = JSONArray().apply { entries.forEach { put(it.subtitle) } }
            val res = RustCore.callOrNull(
                "tabs.scorePalette",
                JSONObject()
                    .put("titles", titles)
                    .put("subtitles", subtitles)
                    .put("query", q)
                    .put("maxResults", maxResults)
            )
            val arr = res?.optJSONArray("indices")
            if (arr != null) {
                return buildList {
                    for (i in 0 until arr.length()) {
                        val idx = arr.optInt(i, -1)
                        if (idx in entries.indices) add(idx)
                    }
                }
            }
        }
        val lower = q.lowercase()
        return entries.indices
            .filter { i ->
                entries[i].title.lowercase().contains(lower) ||
                    entries[i].subtitle.lowercase().contains(lower)
            }
            .take(maxResults)
    }

    fun show(
        activity: BrowserActivity,
        entries: List<CommandPaletteEntry>,
        onNavigateQuery: (String) -> Unit
    ) {
        val inflater = LayoutInflater.from(activity.themeContext())
        val viewBinding = DialogCommandPaletteBinding.inflate(inflater)
        var results: List<CommandPaletteEntry> = emptyList()
        var selectedIdx = 0

        lateinit var dialog: androidx.appcompat.app.AlertDialog

        val adapter = object : RecyclerView.Adapter<PaletteVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PaletteVH {
                val b = ItemCommandPaletteRowBinding.inflate(inflater, parent, false)
                return PaletteVH(b)
            }

            override fun getItemCount(): Int = results.size

            override fun onBindViewHolder(holder: PaletteVH, position: Int) {
                val item = results[position]
                val b = holder.binding
                b.tvCommandKindBadge.text = item.kindLabel
                b.tvCommandTitle.text = item.title
                b.tvCommandSubtitle.text = item.subtitle
                b.tvCommandSubtitle.visibility = if (item.subtitle.isBlank()) View.GONE else View.VISIBLE
                b.tvCommandShortcut.text = item.shortcut
                b.tvCommandShortcut.visibility = if (item.shortcut.isBlank()) View.GONE else View.VISIBLE

                val selected = position == selectedIdx
                if (selected) {
                    b.commandRowRoot.setBackgroundColor(
                        ContextCompat.getColor(activity.themeContext(), R.color.dextop_accent_soft)
                    )
                } else {
                    b.commandRowRoot.setBackgroundResource(0)
                }

                b.commandRowRoot.setOnClickListener {
                    dialog.dismiss()
                    item.onExecute()
                }
            }
        }

        fun updateResults(query: String) {
            val ranked = rankIndices(entries, query, maxResults = 32).map { entries[it] }.toMutableList()
            val clean = query.trim()
            if (clean.isNotEmpty()) {
                ranked += CommandPaletteEntry(
                    kindLabel = "WEB",
                    title = if (clean.contains(".") && !clean.contains(" ")) "Open $clean" else "Search \"$clean\"",
                    subtitle = "Open in active tab",
                    onExecute = { onNavigateQuery(clean) }
                )
            }
            results = ranked
            selectedIdx = 0
            viewBinding.tvCommandEmpty.visibility = if (results.isEmpty()) View.VISIBLE else View.GONE
            adapter.notifyDataSetChanged()
        }

        viewBinding.rvCommandResults.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.VERTICAL, false)
            this.adapter = adapter
            itemAnimator = null
        }

        updateResults("")

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Command Palette")
            .setView(viewBinding.root)
            .setNegativeButton("Close", null)
            .show()
        ResponsiveDialog.apply(dialog)

        viewBinding.etCommandQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateResults(s?.toString().orEmpty())
            }
        })

        viewBinding.etCommandQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                val item = results.getOrNull(selectedIdx)
                dialog.dismiss()
                if (item != null) item.onExecute()
                true
            } else {
                false
            }
        }

        viewBinding.etCommandQuery.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (results.isNotEmpty()) {
                        val old = selectedIdx
                        selectedIdx = (selectedIdx + 1).coerceAtMost(results.lastIndex)
                        if (old != selectedIdx) {
                            adapter.notifyItemChanged(old)
                            adapter.notifyItemChanged(selectedIdx)
                            viewBinding.rvCommandResults.scrollToPosition(selectedIdx)
                        }
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (results.isNotEmpty()) {
                        val old = selectedIdx
                        selectedIdx = (selectedIdx - 1).coerceAtLeast(0)
                        if (old != selectedIdx) {
                            adapter.notifyItemChanged(old)
                            adapter.notifyItemChanged(selectedIdx)
                            viewBinding.rvCommandResults.scrollToPosition(selectedIdx)
                        }
                    }
                    true
                }
                KeyEvent.KEYCODE_ENTER -> {
                    val item = results.getOrNull(selectedIdx)
                    dialog.dismiss()
                    item?.onExecute()
                    true
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    dialog.dismiss()
                    true
                }
                else -> false
            }
        }

        viewBinding.etCommandQuery.post {
            viewBinding.etCommandQuery.requestFocus()
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(viewBinding.etCommandQuery, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private class PaletteVH(val binding: ItemCommandPaletteRowBinding) : RecyclerView.ViewHolder(binding.root)
}
