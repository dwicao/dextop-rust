package com.dextop.rust.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.dextop.rust.RustCore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * On-demand local KeePass `.kdbx` 3/4 vault reader backed by Rust `vault.openAndQuery`
 * (`sseemayer/keepass-rs`, MIT) and `vault.totp` (RFC 6238).
 *
 * Strictly unavailable in Private tabs; master password and decrypted entries are
 * never written to disk or logged.
 */
object VaultDialog {

    private data class Entry(
        val title: String,
        val username: String,
        val password: String,
        val url: String,
        val otpCode: String,
        val otpRemaining: Int
    )

    fun showUnlockForUri(
        activity: BrowserActivity,
        scope: CoroutineScope,
        uri: Uri,
        initialQuery: String,
        isPrivate: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (isPrivate) {
            Toast.makeText(activity, "KeePass Vault is disabled in Private tabs", Toast.LENGTH_LONG).show()
            return
        }
        if (!RustCore.available) {
            Toast.makeText(activity, "Rust core unavailable", Toast.LENGTH_SHORT).show()
            return
        }

        val ctx = activity.themeContext()
        val pad = (18 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val pwInput = EditText(ctx).apply {
            hint = "Master password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val queryInput = EditText(ctx).apply {
            hint = "Filter by site/title (optional)"
            setText(initialQuery)
        }
        box.addView(pwInput)
        box.addView(queryInput)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Unlock KeePass Vault (.kdbx)")
            .setView(box)
            .setNegativeButton("Cancel") { _, _ -> pwInput.setText("") }
            .setPositiveButton("Unlock") { _, _ ->
                val password = pwInput.text?.toString().orEmpty()
                val query = queryInput.text?.toString().orEmpty().trim()
                pwInput.setText("")
                if (password.isEmpty()) {
                    Toast.makeText(activity, "Enter master password", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        var tmp: File? = null
                        try {
                            tmp = File.createTempFile("dextop_vault_", ".kdbx", activity.cacheDir)
                            activity.contentResolver.openInputStream(uri)?.use { input ->
                                tmp.outputStream().use { out -> input.copyTo(out) }
                            } ?: return@withContext Result.failure<List<Entry>>(Exception("Cannot read selected file"))
                            val res = RustCore.call(
                                "vault.openAndQuery",
                                JSONObject()
                                    .put("path", tmp.absolutePath)
                                    .put("password", password)
                                    .put("query", query)
                            )
                            val arr = res.optJSONArray("entries")
                            val entries = buildList {
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val o = arr.optJSONObject(i) ?: continue
                                        add(
                                            Entry(
                                                title = o.optString("title"),
                                                username = o.optString("username"),
                                                password = o.optString("password"),
                                                url = o.optString("url"),
                                                otpCode = o.optString("otp_code"),
                                                otpRemaining = o.optInt("otp_remaining_sec", 0)
                                            )
                                        )
                                    }
                                }
                            }
                            Result.success(entries)
                        } catch (t: Throwable) {
                            Result.failure(t)
                        } finally {
                            tmp?.delete()
                        }
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    result.onSuccess { entries ->
                        showEntries(activity, entries, query)
                    }.onFailure { err ->
                        Toast.makeText(
                            activity,
                            "Vault unlock failed: ${err.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    private fun showEntries(activity: BrowserActivity, entries: List<Entry>, query: String) {
        if (entries.isEmpty()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("KeePass Vault")
                .setMessage(
                    if (query.isNotBlank()) "No entries matched \"$query\"."
                    else "Vault is empty."
                )
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val labels = entries.map { e ->
            buildString {
                append(e.title.ifBlank { e.url.ifBlank { "(Untitled)" } })
                if (e.username.isNotBlank()) append("\n${e.username}")
                if (e.otpCode.isNotBlank()) append("  •  OTP: ${e.otpCode} (${e.otpRemaining}s)")
            }
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("KeePass Vault (${entries.size})")
            .setItems(labels) { _, idx -> showEntryActions(activity, entries[idx]) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showEntryActions(activity: BrowserActivity, e: Entry) {
        val actions = mutableListOf<Pair<String, String>>()
        if (e.username.isNotBlank()) actions += "Copy Username (${e.username})" to e.username
        if (e.password.isNotBlank()) actions += "Copy Password" to e.password
        if (e.otpCode.isNotBlank()) actions += "Copy TOTP (${e.otpCode} • ${e.otpRemaining}s)" to e.otpCode
        if (e.url.isNotBlank()) actions += "Copy URL" to e.url
        if (actions.isEmpty()) return

        val ctx = activity.themeContext()
        val scroll = ScrollView(ctx)
        val info = TextView(ctx).apply {
            val pad = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            text = buildString {
                if (e.username.isNotBlank()) append("User: ${e.username}\n")
                if (e.url.isNotBlank()) append("URL: ${e.url}\n")
                if (e.otpCode.isNotBlank()) append("TOTP: ${e.otpCode} (${e.otpRemaining}s left)")
            }.trim()
        }
        scroll.addView(info)

        MaterialAlertDialogBuilder(activity)
            .setTitle(e.title.ifBlank { "Vault Entry" })
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                val (label, value) = actions[which]
                copyToClipboard(activity, label, value)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyToClipboard(ctx: Context, label: String, value: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(ctx, "Copied $label", Toast.LENGTH_SHORT).show()
    }
}
