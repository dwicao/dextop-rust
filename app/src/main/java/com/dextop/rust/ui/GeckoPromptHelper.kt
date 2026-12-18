package com.dextop.rust.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.RustCore
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.BrowserRepository
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * Handles GeckoView JavaScript prompts (with dialog flood protection), popup prompts,
 * HTTP auth, file pickers, WebRTC media capture, and persistent site/Android permissions.
 */
class GeckoPromptHelper(
    private val activity: ComponentActivity,
    private val repository: BrowserRepository? = null
) {

    private var pendingPermissionCallback: GeckoSession.PermissionDelegate.Callback? = null

    companion object {
        // Process-wide pending file prompt: survives helper/activity
        // recreation while a picker is open, so the result callback can
        // always complete the prompt the web content is waiting on.
        @Volatile private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
        @Volatile private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

        private const val PREFS_FILE_PICKER = "dextop_file_picker"
        private const val KEY_TREE_URI = "tree_uri"
        private const val MAX_PICKER_ENTRIES = 500
    }

    private var onTreeChosen: (() -> Unit)? = null

    // Invoked by allFilesSettingsLauncher when the user returns from
    // the all-files access Settings page with the grant enabled; the
    // picker captures this closure to retry the pending paste.
    private var onAllFilesChecked: (() -> Unit)? = null

    private data class PickerEntry(
        val name: String,
        val size: Long,
        val mime: String,
        val modifiedMs: Long,
        val uri: Uri
    )

    private val dialogCounts = WeakHashMap<GeckoSession, Int>()
    private val suppressedSessions: MutableSet<GeckoSession> =
        Collections.newSetFromMap(WeakHashMap())

    private val requestPermissionsLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val cb = pendingPermissionCallback
            pendingPermissionCallback = null
            if (cb != null) {
                if (results.values.all { it }) cb.grant() else cb.reject()
            }
        }

    private val openFileLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            restorePip()
            WebDebugLogger.log("FILEPROMPT", "system single result uri=$uri")
            val prompt = pendingFilePrompt
            val result = pendingFileResult
            pendingFilePrompt = null
            pendingFileResult = null
            if (prompt != null && result != null) {
                if (uri != null) {
                    result.complete(prompt.confirm(activity, uri))
                } else {
                    result.complete(prompt.dismiss())
                }
            }
        }

    private val openMultipleFilesLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
            restorePip()
            WebDebugLogger.log("FILEPROMPT", "system multiple result count=${uris.size}")
            val prompt = pendingFilePrompt
            val result = pendingFileResult
            pendingFilePrompt = null
            pendingFileResult = null
            if (prompt != null && result != null) {
                if (uris.isNotEmpty()) {
                    result.complete(prompt.confirm(activity, uris.toTypedArray()))
                } else {
                    result.complete(prompt.dismiss())
                }
            }
        }

    private val openTreeLauncher: ActivityResultLauncher<Uri?> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    activity.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                treePrefs().edit().putString(KEY_TREE_URI, uri.toString()).apply()
                WebDebugLogger.log("FILEPROMPT", "tree granted uri=$uri")
            }
            val cb = onTreeChosen
            onTreeChosen = null
            cb?.invoke()
        }

    private val allFilesSettingsLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val granted = hasAllFilesAccess()
            WebDebugLogger.log("FILEPROMPT", "all-files access granted=$granted")
            val cb = onAllFilesChecked
            onAllFilesChecked = null
            if (granted) cb?.invoke()
        }

    fun attachToSession(session: GeckoSession) {
        session.promptDelegate = createPromptDelegate()
        session.permissionDelegate = createPermissionDelegate()
    }

    fun resetSessionPromptState(session: GeckoSession) {
        dialogCounts.remove(session)
        suppressedSessions.remove(session)
    }

    private fun nextDialogCount(session: GeckoSession): Int {
        val next = (dialogCounts[session] ?: 0) + 1
        dialogCounts[session] = next
        return next
    }

    private fun createPromptDelegate(): GeckoSession.PromptDelegate =
        object : GeckoSession.PromptDelegate {
            private fun canShowDialog(): Boolean = !activity.isFinishing && !activity.isDestroyed

            override fun onAlertPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AlertPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog() || session in suppressedSessions) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val count = nextDialogCount(session)
                var suppressBox: CheckBox? = null
                val container = if (count >= 2) {
                    CheckBox(activity).apply {
                        text = "Prevent this page from creating additional dialogs"
                    }.also { cb ->
                        suppressBox = cb
                    }.let { cb ->
                        LinearLayout(activity).apply {
                            setPadding(48, 8, 48, 0)
                            addView(cb)
                        }
                    }
                } else {
                    null
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(prompt.title ?: "Page Alert")
                    .setMessage(prompt.message.orEmpty())
                    .apply { if (container != null) setView(container) }
                    .setPositiveButton("OK") { _, _ ->
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.dismiss())
                    }
                    .setOnCancelListener {
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.dismiss())
                    }
                    .show()
                return res
            }

            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog() || session in suppressedSessions) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val count = nextDialogCount(session)
                var suppressBox: CheckBox? = null
                val container = if (count >= 2) {
                    CheckBox(activity).apply {
                        text = "Prevent this page from creating additional dialogs"
                    }.also { cb ->
                        suppressBox = cb
                    }.let { cb ->
                        LinearLayout(activity).apply {
                            setPadding(48, 8, 48, 0)
                            addView(cb)
                        }
                    }
                } else {
                    null
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(prompt.title ?: "Confirm")
                    .setMessage(prompt.message.orEmpty())
                    .apply { if (container != null) setView(container) }
                    .setPositiveButton("OK") { _, _ ->
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                    }
                    .setOnCancelListener {
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.dismiss())
                    }
                    .show()
                return res
            }

            override fun onTextPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.TextPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog() || session in suppressedSessions) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val count = nextDialogCount(session)
                val input = EditText(activity).apply {
                    setText(prompt.defaultValue.orEmpty())
                }
                var suppressBox: CheckBox? = null
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 16, 48, 0)
                    addView(input)
                    if (count >= 2) {
                        val cb = CheckBox(activity).apply {
                            text = "Prevent this page from creating additional dialogs"
                        }
                        suppressBox = cb
                        addView(cb)
                    }
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(prompt.title ?: "Prompt")
                    .setMessage(prompt.message.orEmpty())
                    .setView(container)
                    .setPositiveButton("OK") { _, _ ->
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.confirm(input.text.toString()))
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.dismiss())
                    }
                    .setOnCancelListener {
                        if (suppressBox?.isChecked == true) suppressedSessions.add(session)
                        res.complete(prompt.dismiss())
                    }
                    .show()
                return res
            }

            override fun onAuthPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AuthPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog()) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val userField = EditText(activity).apply {
                    hint = "Username"
                    setText(prompt.authOptions.username.orEmpty())
                }
                val passField = EditText(activity).apply {
                    hint = "Password"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 16, 48, 0)
                    if ((prompt.authOptions.flags and
                            GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) == 0
                    ) {
                        addView(userField)
                    }
                    addView(passField)
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(prompt.title ?: "Authentication Required")
                    .setMessage(prompt.message.orEmpty())
                    .setView(container)
                    .setPositiveButton("Sign in") { _, _ ->
                        val pass = passField.text.toString()
                        val user = userField.text.toString()
                        val response =
                            if ((prompt.authOptions.flags and
                                    GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0
                            ) {
                                prompt.confirm(pass)
                            } else {
                                prompt.confirm(user, pass)
                            }
                        res.complete(response)
                    }
                    .setNegativeButton("Cancel") { _, _ -> res.complete(prompt.dismiss()) }
                    .setOnCancelListener { res.complete(prompt.dismiss()) }
                    .show()
                return res
            }

            override fun onChoicePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ChoicePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog()) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val items = prompt.choices
                val labels = items.map { it.label }.toTypedArray()
                if (prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                    val checked = items.map { it.selected }.toBooleanArray()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title ?: "Select options")
                        .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                            checked[which] = isChecked
                        }
                        .setPositiveButton("OK") { _, _ ->
                            val selected = items.filterIndexed { idx, _ -> checked[idx] }.toTypedArray()
                            res.complete(prompt.confirm(selected))
                        }
                        .setNegativeButton("Cancel") { _, _ -> res.complete(prompt.dismiss()) }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                } else {
                    val selectedIdx = items.indexOfFirst { it.selected }
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(prompt.title ?: "Select")
                        .setSingleChoiceItems(labels, selectedIdx) { dialog, which ->
                            dialog.dismiss()
                            res.complete(prompt.confirm(items[which]))
                        }
                        .setNegativeButton("Cancel") { _, _ -> res.complete(prompt.dismiss()) }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                }
                return res
            }

            override fun onBeforeUnloadPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.BeforeUnloadPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog()) {
                    res.complete(prompt.confirm(AllowOrDeny.ALLOW))
                    return res
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Leave site?")
                    .setMessage("Changes you made may not be saved.")
                    .setPositiveButton("Leave") { _, _ -> res.complete(prompt.confirm(AllowOrDeny.ALLOW)) }
                    .setNegativeButton("Stay") { _, _ -> res.complete(prompt.confirm(AllowOrDeny.DENY)) }
                    .setOnCancelListener { res.complete(prompt.confirm(AllowOrDeny.DENY)) }
                    .show()
                return res
            }

            override fun onPopupPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.PopupPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                if (!canShowDialog()) {
                    res.complete(prompt.confirm(AllowOrDeny.DENY))
                    return res
                }
                val targetHost = prompt.targetUri?.let { raw ->
                    runCatching { Uri.parse(raw).host }.getOrNull()
                }?.takeIf { it.isNotBlank() } ?: prompt.targetUri.orEmpty()
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Popup Blocked")
                    .setMessage("Allow this site to open popup window:\n$targetHost")
                    .setPositiveButton("Allow") { _, _ -> res.complete(prompt.confirm(AllowOrDeny.ALLOW)) }
                    .setNegativeButton("Block") { _, _ -> res.complete(prompt.confirm(AllowOrDeny.DENY)) }
                    .setOnCancelListener { res.complete(prompt.confirm(AllowOrDeny.DENY)) }
                    .show()
                return res
            }

            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val res = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val prevPrompt = pendingFilePrompt
                val prevResult = pendingFileResult
                if (prevPrompt != null && prevResult != null) {
                    runCatching { prevResult.complete(prevPrompt.dismiss()) }
                }
                if (!canShowDialog()) {
                    res.complete(prompt.dismiss())
                    return res
                }
                pendingFilePrompt = prompt
                pendingFileResult = res
                val mimeTypes = sanitizeMimeTypes(prompt.mimeTypes)
                WebDebugLogger.log(
                    "FILEPROMPT",
                    "type=${prompt.type} mime=${mimeTypes.joinToString(",")}"
                )
                showInternalPicker(prompt, mimeTypes)
                return res
            }
        }

    private fun sanitizeMimeTypes(raw: Array<String>?): Array<String> {
        val cleaned = raw?.map { it.trim().lowercase(Locale.US) }
            ?.filter { it.isNotEmpty() && (it == "*/*" || it.contains('/')) }
            ?.distinct()
            .orEmpty()
        return if (cleaned.isEmpty()) arrayOf("*/*") else cleaned.toTypedArray()
    }

    private fun treePrefs() =
        activity.getSharedPreferences(PREFS_FILE_PICKER, Context.MODE_PRIVATE)

    private fun grantedTreeUri(): Uri? =
        treePrefs().getString(KEY_TREE_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    private fun loadTreeEntries(): List<PickerEntry> {
        val treeUri = grantedTreeUri() ?: return emptyList()
        val root = runCatching { DocumentFile.fromTreeUri(activity, treeUri) }.getOrNull()
            ?: return emptyList()
        if (!root.exists() || !root.canRead()) return emptyList()
        return root.listFiles().take(MAX_PICKER_ENTRIES).mapNotNull { f ->
            val nm = f.name ?: f.uri.lastPathSegment ?: return@mapNotNull null
            PickerEntry(
                name = nm,
                size = runCatching { f.length() }.getOrDefault(0L),
                mime = runCatching { activity.contentResolver.getType(f.uri) }.getOrNull().orEmpty(),
                modifiedMs = runCatching { f.lastModified() }.getOrDefault(0L),
                uri = f.uri
            )
        }
    }

    private fun rankPickerEntries(
        entries: List<PickerEntry>,
        mimeTypes: Array<String>,
        query: String
    ): List<PickerEntry> {
        if (RustCore.available && entries.isNotEmpty()) {
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("name", e.name)
                        .put("size", e.size)
                        .put("mime", e.mime)
                        .put("modifiedMs", e.modifiedMs)
                        .put("uri", e.uri.toString())
                )
            }
            val args = JSONObject()
                .put("entries", arr)
                .put("mimeTypes", JSONArray(mimeTypes.toList()))
                .put("query", query)
                .put("sort", "recent")
                .put("offset", 0)
                .put("limit", entries.size)
            val ranked = RustCore.callOrNull("files.rankEntries", args)?.optJSONArray("entries")
            if (ranked != null) {
                val byUri = entries.associateBy { it.uri.toString() }
                val out = ArrayList<PickerEntry>(ranked.length())
                for (i in 0 until ranked.length()) {
                    val u = ranked.optJSONObject(i)?.optString("uri").orEmpty()
                    byUri[u]?.let { out.add(it) }
                }
                return out
            }
        }
        // Local fallback mirrors the Rust ranking when the core is absent.
        val q = query.trim().lowercase(Locale.US)
        return entries
            .filter { e ->
                val m = e.mime.lowercase(Locale.US)
                val mimeOk = mimeTypes.isEmpty() || mimeTypes.any { f ->
                    f == "*/*" || (m.isNotEmpty() && (f.endsWith("/*") && m.startsWith(f.dropLast(1)) || m == f))
                }
                mimeOk && (q.isEmpty() || e.name.lowercase(Locale.US).contains(q))
            }
            .sortedByDescending { it.modifiedMs }
    }

    private fun resolvePastedToUri(text: String): Uri? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("content://")) {
            return runCatching { Uri.parse(trimmed) }.getOrNull()
        }
        val path = when {
            trimmed.startsWith("file://") -> runCatching { Uri.parse(trimmed).path }.getOrNull()
            trimmed.startsWith("/") -> trimmed
            else -> null
        } ?: return null
        return findInGrantedTree(path)
    }

    private fun findInGrantedTree(absPath: String): Uri? {
        val treeUri = grantedTreeUri() ?: return null
        val root = runCatching { DocumentFile.fromTreeUri(activity, treeUri) }.getOrNull()
            ?: return null
        val rel = absPath.removePrefix("/storage/emulated/0/")
            .trimStart('/')
            .split('/')
            .filter { it.isNotEmpty() }
        if (rel.isEmpty()) return null
        // Try the full relative path, then progressively shorter suffixes
        // (covers granted folders below the storage root, e.g. Downloads).
        for (start in rel.indices) {
            var cur: DocumentFile = root
            var ok = true
            for (seg in rel.subList(start, rel.size)) {
                val next = cur.listFiles().firstOrNull { it.name == seg }
                if (next == null) {
                    ok = false
                    break
                }
                cur = next
            }
            if (ok && cur.isFile) return cur.uri
        }
        return null
    }

    private fun hasAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
    }

    private fun launchAllFilesSettings(onChecked: () -> Unit) {
        onAllFilesChecked = onChecked
        val byPackage = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .setData(Uri.parse("package:${activity.packageName}"))
        runCatching { allFilesSettingsLauncher.launch(byPackage) }
            .recoverCatching {
                allFilesSettingsLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                )
            }
            .onFailure { err ->
                onAllFilesChecked = null
                WebDebugLogger.log("FILEPROMPT", "all-files settings launch failed: ${err.message}")
                Toast.makeText(activity, "Could not open all-files access settings", Toast.LENGTH_SHORT).show()
            }
    }

    // Extract the filesystem path from pasted text (file:// URI decoded,
    // one pair of surrounding quotes removed, first non-empty line).
    // Returns null for content:// URIs (handled by the sync path) and
    // for text that is not a path at all.
    private fun extractPastePathText(text: String): String? {
        var t = text.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        if (t.length >= 2 &&
            ((t.first() == '"' && t.last() == '"') || (t.first() == '\'' && t.last() == '\''))
        ) {
            t = t.substring(1, t.length - 1).trim()
        }
        return when {
            t.startsWith("content://") -> null
            t.startsWith("file://") -> runCatching { Uri.parse(t).path }.getOrNull()
            t.startsWith("/") -> t
            else -> null
        }
    }

    // Direct shared-storage resolution under all-files access: Rust owns
    // normalization, stat and the cache import. Must run off the main
    // thread (the import copies the file). Returns the FileProvider URI
    // for the imported cache copy, or a user-facing error message.
    private fun resolveDirectPathToUri(rawText: String): Pair<Uri?, String?> {
        val pathText = extractPastePathText(rawText)
            ?: return null to "That is not a file path or content URI."
        if (!RustCore.available) {
            return null to "Native core unavailable; use the system picker."
        }
        val normalized = RustCore.callOrNull(
            "files.normalizePath",
            JSONObject().put("path", pathText)
        )
        val candidates: List<String> =
            normalized?.optJSONArray("candidates")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
            }.orEmpty().ifEmpty { listOf(pathText) }
        var sawDirectory = false
        var sawPermission = false
        for (candidate in candidates) {
            val stat = RustCore.callOrNull(
                "files.statPath",
                JSONObject().put("path", candidate)
            ) ?: continue
            if (!stat.optBoolean("exists")) {
                if (stat.optString("errorKind") == "permission") sawPermission = true
                continue
            }
            if (!stat.optBoolean("isFile")) {
                sawDirectory = true
                continue
            }
            val imported = RustCore.callOrNull(
                "files.importToCache",
                JSONObject()
                    .put("path", candidate)
                    .put("cacheDir", activity.cacheDir.absolutePath)
            )?.optString("path").orEmpty()
            if (imported.isEmpty()) continue
            val uri = runCatching {
                FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    File(imported)
                )
            }.getOrNull()
            if (uri != null) {
                WebDebugLogger.log("FILEPROMPT", "paste resolved via direct path: $candidate")
                return uri to null
            }
        }
        val message = when {
            sawDirectory -> "That path is a folder, not a file: $pathText"
            sawPermission -> "No permission to read: $pathText"
            else -> "File not found: $pathText"
        }
        WebDebugLogger.log("FILEPROMPT", "paste direct resolution failed: $message")
        return null to message
    }

    private fun suppressPip() {
        (activity as? BrowserActivity)?.suppressPipAutoEnter()
    }

    private fun restorePip() {
        (activity as? BrowserActivity)?.restorePipAutoEnter()
    }

    private fun launchSystemPicker(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        mimeTypes: Array<String>
    ) {
        suppressPip()
        runCatching {
            if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                openMultipleFilesLauncher.launch(mimeTypes)
            } else {
                openFileLauncher.launch(mimeTypes)
            }
        }.onFailure { err ->
            restorePip()
            WebDebugLogger.log("FILEPROMPT", "system launch failed: ${err.message}")
            Toast.makeText(activity, "Could not open file picker", Toast.LENGTH_SHORT).show()
            val p = pendingFilePrompt
            val r = pendingFileResult
            pendingFilePrompt = null
            pendingFileResult = null
            if (p != null && r != null) {
                r.complete(p.dismiss())
            }
        }
    }

    private fun showInternalPicker(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        mimeTypes: Array<String>
    ) {
        val multiple =
            prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val searchBox = EditText(activity).apply {
            hint = "Search files"
            setSingleLine(true)
        }
        val statusView = TextView(activity)
        val listView = ListView(activity)
        if (multiple) listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        val pasteBox = EditText(activity).apply {
            hint = "Paste file path or content URI"
            setSingleLine(true)
        }
        container.addView(searchBox)
        container.addView(statusView)
        container.addView(listView)
        container.addView(pasteBox)

        var allEntries: List<PickerEntry> = loadTreeEntries()
        var shownUris: List<Uri> = emptyList()
        var dialog: androidx.appcompat.app.AlertDialog? = null

        fun completeWith(uris: List<Uri>) {
            val p = pendingFilePrompt
            val r = pendingFileResult
            pendingFilePrompt = null
            pendingFileResult = null
            if (p != null && r != null) {
                if (uris.isNotEmpty()) {
                    WebDebugLogger.log("FILEPROMPT", "confirm ${uris.size} uri(s)")
                    r.complete(p.confirm(activity, uris.toTypedArray()))
                } else {
                    r.complete(p.dismiss())
                }
            }
            runCatching { dialog?.dismiss() }
        }

        fun refresh() {
            val ranked = rankPickerEntries(allEntries, mimeTypes, searchBox.text.toString())
            shownUris = ranked.map { it.uri }
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val labels = ranked.map { e ->
                val date = if (e.modifiedMs > 0) fmt.format(Date(e.modifiedMs)) else "?"
                "${e.name}  •  ${e.size} B  •  $date"
            }
            listView.adapter = ArrayAdapter(
                activity,
                if (multiple) {
                    android.R.layout.simple_list_item_multiple_choice
                } else {
                    android.R.layout.simple_list_item_1
                },
                labels
            )
            statusView.text = when {
                grantedTreeUri() == null && !hasAllFilesAccess() ->
                    "No folder chosen yet. Grant all-files access, tap Browse folder, paste a path, or use System picker."
                grantedTreeUri() == null ->
                    "Paste a file path below, tap Browse folder, or use System picker."
                ranked.isEmpty() -> "No files match."
                else -> "${ranked.size} file(s)"
            }
        }

        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val browseButton = Button(activity).apply { text = "Browse folder…" }
        val pasteButton = Button(activity).apply { text = "Use pasted" }
        val grantAllFilesButton = Button(activity).apply {
            text = "Grant all-files access"
            visibility = if (hasAllFilesAccess()) View.GONE else View.VISIBLE
        }
        buttonRow.addView(browseButton)
        buttonRow.addView(pasteButton)
        buttonRow.addView(grantAllFilesButton)
        container.addView(buttonRow)
        var useSelectedButton: Button? = null
        if (multiple) {
            useSelectedButton = Button(activity).apply { text = "Use selected" }
            container.addView(useSelectedButton)
        }

        searchBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                refresh()
            }
        })

        listView.setOnItemClickListener { _, _, position, _ ->
            if (!multiple) {
                shownUris.getOrNull(position)?.let { completeWith(listOf(it)) }
            }
        }

        browseButton.setOnClickListener {
            onTreeChosen = {
                allEntries = loadTreeEntries()
                refresh()
            }
            runCatching { openTreeLauncher.launch(null) }
                .onFailure { err ->
                    onTreeChosen = null
                    WebDebugLogger.log("FILEPROMPT", "tree launch failed: ${err.message}")
                    Toast.makeText(activity, "Could not open folder picker", Toast.LENGTH_SHORT).show()
                }
        }

        fun tryPasteFromBox() {
            if (pasteBox.text.isNullOrBlank()) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
                if (clipText.isNotBlank()) pasteBox.setText(clipText)
            }
            val raw = pasteBox.text?.toString().orEmpty()
            val syncUri = resolvePastedToUri(raw)
            if (syncUri != null) {
                WebDebugLogger.log("FILEPROMPT", "paste resolved via content/tree path")
                completeWith(listOf(syncUri))
                return
            }
            if (!hasAllFilesAccess()) {
                WebDebugLogger.log("FILEPROMPT", "paste needs all-files access or tree grant")
                Toast.makeText(
                    activity,
                    "Grant all-files access (button above) or Browse folder so this path can be opened.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            Thread {
                val (uri, error) = resolveDirectPathToUri(raw)
                activity.runOnUiThread {
                    if (uri != null) {
                        completeWith(listOf(uri))
                    } else {
                        Toast.makeText(
                            activity,
                            error ?: "Could not resolve that path.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }

        pasteButton.setOnClickListener { tryPasteFromBox() }

        grantAllFilesButton.setOnClickListener {
            launchAllFilesSettings {
                grantAllFilesButton.visibility = View.GONE
                refresh()
                tryPasteFromBox()
            }
        }

        useSelectedButton?.setOnClickListener {
            val checked = listView.checkedItemPositions
            val picked = mutableListOf<Uri>()
            for (i in 0 until checked.size()) {
                if (checked.valueAt(i)) {
                    shownUris.getOrNull(checked.keyAt(i))?.let { picked.add(it) }
                }
            }
            if (picked.isEmpty()) {
                Toast.makeText(activity, "Select at least one file", Toast.LENGTH_SHORT).show()
            } else {
                completeWith(picked)
            }
        }

        val built = MaterialAlertDialogBuilder(activity)
            .setTitle(if (multiple) "Choose files" else "Choose a file")
            .setView(container)
            .setNegativeButton("Cancel") { _, _ -> completeWith(emptyList()) }
            .setNeutralButton("System picker") { _, _ -> launchSystemPicker(prompt, mimeTypes) }
            .setOnCancelListener { completeWith(emptyList()) }
            .create()
        dialog = built
        built.setOnDismissListener { restorePip() }
        refresh()
        suppressPip()
        runCatching { built.show() }.onFailure { err ->
            // Dialog never shown: no dismiss event will fire.
            restorePip()
            WebDebugLogger.log("FILEPROMPT", "picker show failed: ${err.message}")
            launchSystemPicker(prompt, mimeTypes)
        }
    }

    private fun createPermissionDelegate(): GeckoSession.PermissionDelegate =
        object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) {
                val perms = permissions?.filter {
                    ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
                } ?: emptyList()

                if (perms.isEmpty()) {
                    callback.grant()
                    return
                }
                pendingPermissionCallback?.reject()
                pendingPermissionCallback = callback
                requestPermissionsLauncher.launch(perms.toTypedArray())
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) {
                val selectedVideo = video?.firstOrNull()
                val selectedAudio = audio?.firstOrNull()
                if (selectedVideo == null && selectedAudio == null) {
                    callback.reject()
                    return
                }
                val isPrivate = session.settings.usePrivateMode
                val permKey = when {
                    selectedVideo != null && selectedAudio != null -> "media_camera_mic"
                    selectedVideo != null -> "media_camera"
                    else -> "media_mic"
                }
                if (!isPrivate) {
                    val saved = repository?.getSitePermissionDecision(uri, permKey)
                    if (saved != null) {
                        if (saved) callback.grant(selectedVideo, selectedAudio) else callback.reject()
                        return
                    }
                }
                if (activity.isFinishing || activity.isDestroyed) {
                    callback.reject()
                    return
                }
                val requestText = when {
                    selectedVideo != null && selectedAudio != null -> "use your camera and microphone"
                    selectedVideo != null -> "use your camera"
                    else -> "use your microphone"
                }
                val rememberBox = if (!isPrivate && repository != null) {
                    CheckBox(activity).apply {
                        text = "Remember decision for this site"
                    }
                } else {
                    null
                }
                val container = rememberBox?.let { cb ->
                    LinearLayout(activity).apply {
                        setPadding(48, 8, 48, 0)
                        addView(cb)
                    }
                }
                val hostLabel = runCatching { Uri.parse(uri).host }.getOrNull().orEmpty().ifBlank { uri }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Camera / Microphone Access")
                    .setMessage("$hostLabel wants to $requestText.")
                    .apply { if (container != null) setView(container) }
                    .setPositiveButton("Allow") { _, _ ->
                        if (!isPrivate && rememberBox?.isChecked == true) {
                            repository?.setSitePermissionDecision(uri, permKey, allow = true)
                        }
                        callback.grant(selectedVideo, selectedAudio)
                    }
                    .setNegativeButton("Block") { _, _ ->
                        if (!isPrivate && rememberBox?.isChecked == true) {
                            repository?.setSitePermissionDecision(uri, permKey, allow = false)
                        }
                        callback.reject()
                    }
                    .setOnCancelListener { callback.reject() }
                    .show()
            }

            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> {
                val isPrivate = session.settings.usePrivateMode
                if (!isPrivate && WebDebugLogger.isEnabled(activity)) {
                    WebDebugLogger.log("PERM", "req=${perm.permission} uri=${perm.uri}")
                }
                if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE) {
                    return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    )
                }
                if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE) {
                    val saved = if (!isPrivate) {
                        repository?.getSitePermissionDecision(perm.uri, "autoplay_audible")
                    } else {
                        null
                    }
                    return GeckoResult.fromValue(
                        if (saved == false) GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        else GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    )
                }

                // Google Identity Services embeds a cross-site
                // accounts.google.com iframe in the originating page and
                // needs unpartitioned storage access to recognize the
                // signed-in account. Prompting here hangs that iframe on a
                // spinner (and most users dismiss the jargon dialog), so
                // grant it the way desktop Firefox's storage-access
                // heuristics do — unless the user explicitly saved a deny.
                if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS &&
                    AdblockRuleMatcher.isGoogleSignInHost(perm.uri)
                ) {
                    val saved = if (!isPrivate) {
                        repository?.getSitePermissionDecision(perm.uri, "storage_access")
                    } else {
                        null
                    }
                    return GeckoResult.fromValue(
                        if (saved == false) {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        } else {
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                        }
                    )
                }

                val (permKey, label) = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "geolocation" to "access your location"
                    GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "notifications" to "show notifications"
                    GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> "persistent_storage" to "store persistent data"
                    GeckoSession.PermissionDelegate.PERMISSION_XR -> "xr" to "use XR devices"
                    GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS ->
                        "storage_access" to "access unpartitioned cookies and site data"
                    else -> "other_${perm.permission}" to "access restricted site permissions"
                }

                if (!isPrivate) {
                    val saved = repository?.getSitePermissionDecision(perm.uri, permKey)
                    if (saved != null) {
                        return GeckoResult.fromValue(
                            if (saved) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                            else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        )
                    }
                }

                val result = GeckoResult<Int>()
                if (activity.isFinishing || activity.isDestroyed) {
                    result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                    return result
                }
                val rememberBox = if (!isPrivate && repository != null) {
                    CheckBox(activity).apply {
                        text = "Remember decision for this site"
                    }
                } else {
                    null
                }
                val container = rememberBox?.let { cb ->
                    LinearLayout(activity).apply {
                        setPadding(48, 8, 48, 0)
                        addView(cb)
                    }
                }
                val hostLabel = runCatching { Uri.parse(perm.uri).host }.getOrNull().orEmpty().ifBlank { perm.uri }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Site Permission")
                    .setMessage("$hostLabel wants to $label.")
                    .apply { if (container != null) setView(container) }
                    .setPositiveButton("Allow") { _, _ ->
                        if (!isPrivate && rememberBox?.isChecked == true) {
                            repository?.setSitePermissionDecision(perm.uri, permKey, allow = true)
                        }
                        result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
                    }
                    .setNegativeButton("Block") { _, _ ->
                        if (!isPrivate && rememberBox?.isChecked == true) {
                            repository?.setSitePermissionDecision(perm.uri, permKey, allow = false)
                        }
                        result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                    }
                    .setOnCancelListener {
                        result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                    }
                    .show()
                return result
            }
        }
}
