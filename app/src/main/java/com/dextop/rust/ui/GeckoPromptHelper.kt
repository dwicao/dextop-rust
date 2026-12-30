package com.dextop.rust.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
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
import androidx.activity.result.PickVisualMediaRequest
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
import java.util.concurrent.ConcurrentHashMap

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
        @Volatile private var pendingFileIsPrivate: Boolean = false
        @Volatile private var pendingFolderPick: Boolean = false
        @Volatile private var pendingCaptureUri: Uri? = null
        @Volatile private var pendingCaptureFile: File? = null

        private const val PREFS_FILE_PICKER = "dextop_file_picker"
        private const val KEY_TREE_URI = "tree_uri"
        private const val MAX_PICKER_ENTRIES = 500
        private const val MAX_STAGE_BYTES = 250L * 1024L * 1024L

        private fun deleteOrphanedCaptureFile() {
            val orphan = pendingCaptureFile
            pendingCaptureUri = null
            pendingCaptureFile = null
            if (orphan != null) {
                runCatching { orphan.delete() }
            }
        }

        internal data class FlattenedChoice<T>(
            val item: T?,
            val displayLabel: String,
            val isSelectable: Boolean,
            val isSelected: Boolean,
            val isSeparator: Boolean,
            val depth: Int
        )

        internal fun <T> flattenChoices(
            choices: List<T>,
            labelOf: (T) -> String,
            childrenOf: (T) -> List<T>?,
            isDisabled: (T) -> Boolean,
            isSeparator: (T) -> Boolean,
            isSelected: (T) -> Boolean,
            depth: Int = 0,
            out: MutableList<FlattenedChoice<T>> = mutableListOf()
        ): List<FlattenedChoice<T>> {
            val indent = "    ".repeat(depth)
            for (choice in choices) {
                if (isSeparator(choice)) {
                    out.add(
                        FlattenedChoice(
                            item = null,
                            displayLabel = "────────",
                            isSelectable = false,
                            isSelected = false,
                            isSeparator = true,
                            depth = depth
                        )
                    )
                    continue
                }
                val children = childrenOf(choice)
                val isGroup = !children.isNullOrEmpty()
                if (isGroup) {
                    out.add(
                        FlattenedChoice(
                            item = null,
                            displayLabel = "$indent${labelOf(choice)}",
                            isSelectable = false,
                            isSelected = false,
                            isSeparator = false,
                            depth = depth
                        )
                    )
                    flattenChoices(
                        choices = children,
                        labelOf = labelOf,
                        childrenOf = childrenOf,
                        isDisabled = isDisabled,
                        isSeparator = isSeparator,
                        isSelected = isSelected,
                        depth = depth + 1,
                        out = out
                    )
                } else {
                    val disabled = isDisabled(choice)
                    out.add(
                        FlattenedChoice(
                            item = choice,
                            displayLabel = "$indent${labelOf(choice)}",
                            isSelectable = !disabled,
                            isSelected = isSelected(choice) && !disabled,
                            isSeparator = false,
                            depth = depth
                        )
                    )
                }
            }
            return out
        }

        private val DATA_USER_PREFIX_CACHE = ConcurrentHashMap<String, Regex>()

        internal fun isBlockedAppSandboxPath(
            rawPath: String,
            dataDir: String,
            packageName: String
        ): Boolean {
            val norm = runCatching { File(rawPath).canonicalPath }.getOrDefault(rawPath)
            val normDataDir = runCatching { File(dataDir).canonicalPath }.getOrDefault(dataDir)
            if (norm == normDataDir || norm.startsWith("$normDataDir/")) return true
            if (packageName.isBlank()) return false
            val dataData = "/data/data/$packageName"
            if (norm == dataData || norm.startsWith("$dataData/")) return true
            val userRegex = DATA_USER_PREFIX_CACHE.getOrPut(packageName) {
                Regex("^/data/user(?:_de)?/\\d+/${Regex.escape(packageName)}(?:/|$)")
            }
            return userRegex.containsMatchIn(norm)
        }
    }

    private fun dialogContext(): Context =
        (activity as? BrowserActivity)?.themeContext() ?: activity

    private fun logFilePrompt(message: String, isPrivate: Boolean = pendingFileIsPrivate) {
        if (isPrivate) return
        WebDebugLogger.log("FILEPROMPT", message)
    }

    private data class UploadPromptPlan(
        val mimeTypes: Array<String>,
        val androidPickerMimes: Array<String>,
        val acceptsImage: Boolean,
        val acceptsVideo: Boolean,
        val acceptsAny: Boolean,
        val offerPhotoPicker: Boolean,
        val offerCamera: Boolean,
        val offerVideoCapture: Boolean,
        val preferCamera: Boolean,
        val isMultiple: Boolean
    )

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
                if (results.isNotEmpty() && results.values.all { it }) cb.grant() else cb.reject()
            }
        }

    private val openFileLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            logFilePrompt("system single result uri=$uri")
            completePickedUris(if (uri != null) listOf(uri) else emptyList(), tryPersist = true)
        }

    private val openMultipleFilesLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
            logFilePrompt("system multiple result count=${uris.size}")
            completePickedUris(uris, tryPersist = true)
        }

    private val getContentLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            logFilePrompt("getContent single result uri=$uri")
            completePickedUris(if (uri != null) listOf(uri) else emptyList(), tryPersist = false)
        }

    private val getMultipleContentLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
            logFilePrompt("getContent multiple result count=${uris.size}")
            completePickedUris(uris, tryPersist = false)
        }

    private val pickMediaSingleLauncher: ActivityResultLauncher<PickVisualMediaRequest> =
        activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            logFilePrompt("photo picker single uri=$uri")
            completePickedUris(if (uri != null) listOf(uri) else emptyList(), tryPersist = false)
        }

    private val pickMediaMultipleLauncher: ActivityResultLauncher<PickVisualMediaRequest> =
        activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris: List<Uri> ->
            logFilePrompt("photo picker multiple count=${uris.size}")
            completePickedUris(uris, tryPersist = false)
        }

    private val takePictureLauncher: ActivityResultLauncher<Uri> =
        activity.registerForActivityResult(ActivityResultContracts.TakePicture()) { saved: Boolean ->
            val capFile = pendingCaptureFile
            pendingCaptureUri = null
            pendingCaptureFile = null
            logFilePrompt("camera picture saved=$saved file=${capFile?.name}")
            if (saved && capFile != null && capFile.exists() && capFile.length() > 0L) {
                completePickedUris(listOf(Uri.fromFile(capFile)), tryPersist = false, alreadyStaged = true)
            } else {
                runCatching { capFile?.delete() }
                completePickedUris(emptyList(), tryPersist = false)
            }
        }

    private val captureVideoLauncher: ActivityResultLauncher<Uri> =
        activity.registerForActivityResult(ActivityResultContracts.CaptureVideo()) { saved: Boolean ->
            val capFile = pendingCaptureFile
            pendingCaptureUri = null
            pendingCaptureFile = null
            logFilePrompt("camera video saved=$saved file=${capFile?.name}")
            if (saved && capFile != null && capFile.exists() && capFile.length() > 0L) {
                completePickedUris(listOf(Uri.fromFile(capFile)), tryPersist = false, alreadyStaged = true)
            } else {
                runCatching { capFile?.delete() }
                completePickedUris(emptyList(), tryPersist = false)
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
                logFilePrompt("tree granted uri=$uri")
            }
            if (pendingFolderPick) {
                pendingFolderPick = false
                completePickedUris(
                    if (uri != null) listOf(uri) else emptyList(),
                    tryPersist = false,
                    alreadyStaged = true
                )
                return@registerForActivityResult
            }
            val cb = onTreeChosen
            onTreeChosen = null
            cb?.invoke()
        }

    private val allFilesSettingsLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val granted = hasAllFilesAccess()
            logFilePrompt("all-files access granted=$granted")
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

    /**
     * Releases Activity/session references when the owning Activity is destroyed.
     * Clears process-wide pending file prompts when not recreating for a config change.
     */
    fun destroy() {
        pendingPermissionCallback?.let { runCatching { it.reject() } }
        pendingPermissionCallback = null
        onTreeChosen = null
        onAllFilesChecked = null
        dialogCounts.clear()
        suppressedSessions.clear()
        if (!activity.isChangingConfigurations) {
            pendingFileResult?.let { res ->
                pendingFilePrompt?.let { prompt ->
                    runCatching { res.complete(prompt.dismiss()) }
                }
            }
            pendingFilePrompt = null
            pendingFileResult = null
            pendingFileIsPrivate = false
            pendingFolderPick = false
            deleteOrphanedCaptureFile()
        }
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
                MaterialAlertDialogBuilder(dialogContext())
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
                MaterialAlertDialogBuilder(dialogContext())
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
                MaterialAlertDialogBuilder(dialogContext())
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
                MaterialAlertDialogBuilder(dialogContext())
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
                val themeCtx = dialogContext()
                val flattened = flattenChoices(
                    choices = prompt.choices.toList(),
                    labelOf = { it.label },
                    childrenOf = { it.items?.toList() },
                    isDisabled = { it.disabled },
                    isSeparator = { it.separator },
                    isSelected = { it.selected }
                )
                val labels = flattened.map { it.displayLabel }
                if (prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                    val checked = flattened.map { it.isSelectable && it.isSelected }.toBooleanArray()
                    val adapter = object : ArrayAdapter<String>(
                        themeCtx,
                        android.R.layout.simple_list_item_multiple_choice,
                        labels
                    ) {
                        override fun areAllItemsEnabled(): Boolean = false
                        override fun isEnabled(position: Int): Boolean =
                            flattened.getOrNull(position)?.isSelectable == true

                        override fun getView(
                            position: Int,
                            convertView: View?,
                            parent: android.view.ViewGroup
                        ): View {
                            val v = super.getView(position, convertView, parent)
                            val entry = flattened.getOrNull(position)
                            val selectable = entry?.isSelectable == true
                            v.isEnabled = selectable
                            v.alpha = if (selectable) 1f else 0.55f
                            if (v is android.widget.CheckedTextView) {
                                v.isChecked = selectable && checked[position]
                                if (!selectable) v.checkMarkDrawable = null
                            }
                            return v
                        }
                    }
                    val listView = ListView(themeCtx).apply {
                        choiceMode = ListView.CHOICE_MODE_MULTIPLE
                        this.adapter = adapter
                        for (i in checked.indices) {
                            if (flattened[i].isSelectable) setItemChecked(i, checked[i])
                        }
                        setOnItemClickListener { _, _, position, _ ->
                            if (flattened.getOrNull(position)?.isSelectable == true) {
                                checked[position] = !checked[position]
                                adapter.notifyDataSetChanged()
                            }
                        }
                    }
                    MaterialAlertDialogBuilder(themeCtx)
                        .setTitle(prompt.title ?: "Select options")
                        .setView(listView)
                        .setPositiveButton("OK") { _, _ ->
                            val selected = flattened.mapIndexedNotNull { idx, entry ->
                                if (entry.isSelectable && checked[idx]) entry.item else null
                            }.toTypedArray()
                            res.complete(prompt.confirm(selected))
                        }
                        .setNegativeButton("Cancel") { _, _ -> res.complete(prompt.dismiss()) }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .show()
                } else {
                    val selectedIdx = flattened.indexOfFirst { it.isSelectable && it.isSelected }
                    val adapter = object : ArrayAdapter<String>(
                        themeCtx,
                        android.R.layout.simple_list_item_single_choice,
                        labels
                    ) {
                        override fun areAllItemsEnabled(): Boolean = false
                        override fun isEnabled(position: Int): Boolean =
                            flattened.getOrNull(position)?.isSelectable == true

                        override fun getView(
                            position: Int,
                            convertView: View?,
                            parent: android.view.ViewGroup
                        ): View {
                            val v = super.getView(position, convertView, parent)
                            val entry = flattened.getOrNull(position)
                            val selectable = entry?.isSelectable == true
                            v.isEnabled = selectable
                            v.alpha = if (selectable) 1f else 0.55f
                            if (v is android.widget.CheckedTextView) {
                                v.isChecked = selectable && position == selectedIdx
                                if (!selectable) v.checkMarkDrawable = null
                            }
                            return v
                        }
                    }
                    val dlg = MaterialAlertDialogBuilder(themeCtx)
                        .setTitle(prompt.title ?: "Select")
                        .setSingleChoiceItems(adapter, selectedIdx) { dialog, which ->
                            val entry = flattened.getOrNull(which) ?: return@setSingleChoiceItems
                            val item = entry.item ?: return@setSingleChoiceItems
                            if (!entry.isSelectable) return@setSingleChoiceItems
                            dialog.dismiss()
                            res.complete(prompt.confirm(item))
                        }
                        .setNegativeButton("Cancel") { _, _ -> res.complete(prompt.dismiss()) }
                        .setOnCancelListener { res.complete(prompt.dismiss()) }
                        .create()
                    dlg.show()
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
                MaterialAlertDialogBuilder(dialogContext())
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
                MaterialAlertDialogBuilder(dialogContext())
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
                deleteOrphanedCaptureFile()
                pendingFolderPick = false
                if (!canShowDialog()) {
                    res.complete(prompt.dismiss())
                    return res
                }
                val isPrivate = session.settings.usePrivateMode
                pendingFilePrompt = prompt
                pendingFileResult = res
                pendingFileIsPrivate = isPrivate
                val plan = classifyUploadPrompt(prompt)
                logFilePrompt(
                    "type=${prompt.type} capture=${prompt.capture} mime=${plan.mimeTypes.joinToString(",")} picker=${plan.androidPickerMimes.joinToString(",")}",
                    isPrivate = isPrivate
                )
                if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.FOLDER) {
                    launchFolderPicker()
                } else {
                    showUploadChooser(prompt, plan)
                }
                return res
            }
        }

    private fun classifyUploadPrompt(prompt: GeckoSession.PromptDelegate.FilePrompt): UploadPromptPlan {
        val rawMimes = prompt.mimeTypes?.toList().orEmpty()
        val promptTypeCode = when (prompt.type) {
            GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE -> 1
            GeckoSession.PromptDelegate.FilePrompt.Type.FOLDER -> 2
            else -> 0
        }
        val captureCode = if (prompt.capture != GeckoSession.PromptDelegate.FilePrompt.Capture.NONE) 1 else 0
        if (RustCore.available) {
            val res = RustCore.callOrNull(
                "files.classifyUploadPrompt",
                JSONObject()
                    .put("mimeTypes", JSONArray(rawMimes))
                    .put("capture", captureCode)
                    .put("promptType", promptTypeCode)
            )
            if (res != null) {
                val mArr = res.optJSONArray("mime_types")
                val pArr = res.optJSONArray("android_picker_mimes")
                val mimes = if (mArr != null && mArr.length() > 0) {
                    Array(mArr.length()) { mArr.optString(it) }
                } else {
                    sanitizeMimeTypes(prompt.mimeTypes)
                }
                val pickerMimes = if (pArr != null && pArr.length() > 0) {
                    Array(pArr.length()) { pArr.optString(it) }
                } else {
                    arrayOf("*/*")
                }
                return UploadPromptPlan(
                    mimeTypes = mimes,
                    androidPickerMimes = pickerMimes,
                    acceptsImage = res.optBoolean("accepts_image", true),
                    acceptsVideo = res.optBoolean("accepts_video", true),
                    acceptsAny = res.optBoolean("accepts_any", false),
                    offerPhotoPicker = res.optBoolean("offer_photo_picker", false),
                    offerCamera = res.optBoolean("offer_camera", false),
                    offerVideoCapture = res.optBoolean("offer_video_capture", false),
                    preferCamera = res.optBoolean("prefer_camera", false),
                    isMultiple = res.optBoolean("is_multiple", promptTypeCode == 1)
                )
            }
        }
        val cleaned = sanitizeMimeTypes(prompt.mimeTypes)
        val any = cleaned.any { it == "*/*" }
        val img = any || cleaned.any { it.startsWith("image/") }
        val vid = any || cleaned.any { it.startsWith("video/") }
        return UploadPromptPlan(
            mimeTypes = cleaned,
            androidPickerMimes = if (cleaned.size > 1) arrayOf("*/*") else cleaned,
            acceptsImage = img,
            acceptsVideo = vid,
            acceptsAny = any,
            offerPhotoPicker = img || vid,
            offerCamera = img,
            offerVideoCapture = vid,
            preferCamera = captureCode > 0 && (img || vid),
            isMultiple = promptTypeCode == 1
        )
    }

    private fun completePickedUris(
        uris: List<Uri>,
        tryPersist: Boolean,
        alreadyStaged: Boolean = false
    ) {
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        val isPrivate = pendingFileIsPrivate
        pendingFilePrompt = null
        pendingFileResult = null
        pendingFileIsPrivate = false
        pendingFolderPick = false
        if (prompt == null || result == null) {
            restorePip()
            return
        }
        if (uris.isEmpty()) {
            restorePip()
            runCatching { result.complete(prompt.dismiss()) }
            return
        }
        if (tryPersist) {
            for (u in uris) {
                runCatching {
                    activity.contentResolver.takePersistableUriPermission(
                        u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
        }
        if (alreadyStaged) {
            finishConfirmUris(prompt, result, uris, isPrivate)
            return
        }
        // Stage content:// URIs into app-private FileProvider cache off the UI thread
        // so GeckoView's content process can reliably read cloud/Gallery/Samsung/Telegram
        // URIs and sites checking file extensions never reject the upload.
        Thread {
            val staged = uris.mapNotNull { uri -> stageContentUriIfPossible(uri, isPrivate) ?: uri }
            activity.runOnUiThread {
                finishConfirmUris(prompt, result, staged, isPrivate)
            }
        }.apply {
            isDaemon = true
            name = "DextopUploadStage"
            start()
        }
    }

    private fun finishConfirmUris(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        result: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>,
        uris: List<Uri>,
        isPrivate: Boolean
    ) {
        restorePip()
        if (uris.isEmpty()) {
            runCatching { result.complete(prompt.dismiss()) }
            return
        }
        logFilePrompt(
            "confirming ${uris.size} uri(s): ${uris.joinToString(",") { "${it.scheme}:${it.path?.substringAfterLast('/') ?: it.lastPathSegment}" }}",
            isPrivate = isPrivate
        )
        val confirmed = runCatching {
            if (uris.size == 1) {
                prompt.confirm(activity, uris[0])
            } else {
                prompt.confirm(activity, uris.toTypedArray())
            }
        }.onFailure { err ->
            logFilePrompt("prompt.confirm failed: ${err.message}", isPrivate = isPrivate)
            Toast.makeText(activity, "Could not attach selected file(s)", Toast.LENGTH_SHORT).show()
        }.getOrNull()
        runCatching {
            result.complete(confirmed ?: prompt.dismiss())
        }
    }

    private fun stageContentUriIfPossible(uri: Uri, isPrivate: Boolean): Uri? {
        if (uri.scheme == "file") return uri
        if (uri.scheme != "content") return null
        val resolver = activity.contentResolver
        val rawMime = runCatching { resolver.getType(uri) }.getOrNull().orEmpty()
        var displayName = ""
        var reportedSize = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx).orEmpty()
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        reportedSize = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (reportedSize > MAX_STAGE_BYTES) {
            // Very large video/archive: avoid duplicating hundreds of MB into cache.
            logFilePrompt("skip staging large file bytes=$reportedSize uri=$uri", isPrivate = isPrivate)
            return null
        }
        val safeName = sanitizeUploadFilename(
            displayName.ifBlank { uri.lastPathSegment.orEmpty() },
            rawMime
        )
        return runCatching {
            val importDir = File(activity.cacheDir, "picker-imports").apply { mkdirs() }
            cleanupOldImports(importDir)
            val destPath = if (RustCore.available) {
                RustCore.callOrNull(
                    "files.uniqueDestPath",
                    JSONObject().put("dir", importDir.absolutePath).put("name", safeName)
                )?.optString("path", "").takeIf { !it.isNullOrBlank() }
            } else null
            var dest = if (destPath != null) {
                File(destPath)
            } else {
                var f = File(importDir, safeName)
                val dot = safeName.lastIndexOf('.')
                val stem = if (dot > 0) safeName.substring(0, dot) else safeName
                val ext = if (dot > 0) safeName.substring(dot) else ""
                var idx = 1
                while (f.exists()) {
                    f = File(importDir, "$stem-$idx$ext")
                    idx++
                }
                f
            }
            val input = resolver.openInputStream(uri) ?: run {
                logFilePrompt("openInputStream returned null for $uri", isPrivate = isPrivate)
                return null
            }
            var total = 0L
            input.use { src ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_STAGE_BYTES) {
                            runCatching { dest.delete() }
                            return null
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
            if (total == 0L) {
                runCatching { dest.delete() }
                logFilePrompt("staged file empty (0 bytes) for $uri", isPrivate = isPrivate)
                return null
            }
            // CRITICAL: GeckoView's FilePrompt.confirm() only resolves:
            //   1) file:// URIs directly via uri.getPath()
            //   2) content:// URIs with a _data column (which FileProvider lacks!)
            //   3) com.android.externalstorage.documents tree/doc URIs
            // Returning Uri.fromFile(dest) avoids silent null resolution in
            // IntentUtils.resolveContentUri() and works reliably across all
            // Android pickers (Photo Picker, SAF, Downloads, Gallery, cloud).
            logFilePrompt("staged $total bytes -> ${dest.name}", isPrivate = isPrivate)
            Uri.fromFile(dest)
        }.onFailure { err ->
            logFilePrompt("stageContentUri failed for $uri: ${err.message}", isPrivate = isPrivate)
        }.getOrNull()
    }

    private fun cleanupOldImports(dir: File) {
        if (RustCore.available) {
            RustCore.callOrNull(
                "files.cleanupCache",
                JSONObject()
                    .put("dir", dir.absolutePath)
                    .put("maxAgeMs", 24L * 60L * 60L * 1000L)
                    .put("maxBytes", MAX_STAGE_BYTES)
            )
            return
        }
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val remaining = ArrayList<File>(files.size)
        var totalBytes = 0L
        for (f in files) {
            if (f.lastModified() < cutoff) {
                runCatching { f.delete() }
            } else {
                remaining.add(f)
                totalBytes += f.length()
            }
        }
        // Enforce LRU total-size cap so repeated large uploads never fill app cache.
        if (totalBytes > MAX_STAGE_BYTES) {
            remaining.sortBy { it.lastModified() }
            for (f in remaining) {
                if (totalBytes <= MAX_STAGE_BYTES) break
                val len = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    totalBytes -= len
                }
            }
        }
    }

    private fun sanitizeUploadFilename(rawName: String, mime: String): String {
        if (RustCore.available) {
            val r = RustCore.callOrNull(
                "files.sanitizeUploadFilename",
                JSONObject().put("name", rawName).put("mime", mime)
            )?.optString("name")
            if (!r.isNullOrBlank()) return r
        }
        val clean = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')
        return clean.ifBlank { "upload" }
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
                logFilePrompt("all-files settings launch failed: ${err.message}")
                Toast.makeText(activity, "Could not open all-files access settings", Toast.LENGTH_SHORT).show()
            }
    }

    private fun extractPastePathText(text: String): String? {
        if (RustCore.available) {
            val res = RustCore.callOrNull(
                "files.extractPastePath",
                JSONObject().put("text", text)
            )
            if (res != null) {
                return if (res.isNull("path")) null else res.optString("path").takeIf { it.isNotEmpty() }
            }
        }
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
        fun isBlockedInternalPath(rawPath: String): Boolean =
            isBlockedAppSandboxPath(
                rawPath = rawPath,
                dataDir = activity.applicationInfo.dataDir,
                packageName = activity.packageName
            )
        var sawDirectory = false
        var sawPermission = false
        for (candidate in candidates) {
            if (isBlockedInternalPath(candidate)) {
                sawPermission = true
                continue
            }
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
            val importedFile = File(imported)
            if (importedFile.exists() && importedFile.isFile) {
                logFilePrompt("paste resolved via direct path: $candidate -> ${importedFile.name}")
                // Use file:// so GeckoView FilePrompt.confirm() gets the path directly
                // (FileProvider lacks the _data column IntentUtils.resolveContentUri queries).
                return Uri.fromFile(importedFile) to null
            }
        }
        val message = when {
            sawDirectory -> "That path is a folder, not a file: $pathText"
            sawPermission -> "No permission to read: $pathText"
            else -> "File not found: $pathText"
        }
        logFilePrompt("paste direct resolution failed: $message")
        return null to message
    }

    private fun suppressPip() {
        (activity as? BrowserActivity)?.suppressPipAutoEnter()
    }

    private fun restorePip() {
        (activity as? BrowserActivity)?.restorePipAutoEnter()
    }

    private fun launchFolderPicker() {
        suppressPip()
        pendingFolderPick = true
        runCatching { openTreeLauncher.launch(null) }
            .onFailure { err ->
                pendingFolderPick = false
                logFilePrompt("folder picker launch failed: ${err.message}")
                Toast.makeText(activity, "Could not open folder picker", Toast.LENGTH_SHORT).show()
                completePickedUris(emptyList(), tryPersist = false)
            }
    }

    private fun launchPhotoPicker(plan: UploadPromptPlan, alreadySuppressed: Boolean = false) {
        if (!alreadySuppressed) suppressPip()
        val mediaType = when {
            plan.acceptsImage && plan.acceptsVideo -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
            plan.acceptsImage -> ActivityResultContracts.PickVisualMedia.ImageOnly
            plan.acceptsVideo -> ActivityResultContracts.PickVisualMedia.VideoOnly
            else -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }
        val req = PickVisualMediaRequest(mediaType)
        runCatching {
            if (plan.isMultiple) {
                pickMediaMultipleLauncher.launch(req)
            } else {
                pickMediaSingleLauncher.launch(req)
            }
        }.onFailure { err ->
            logFilePrompt("photo picker failed, falling back to system picker: ${err.message}")
            launchSystemPicker(plan, alreadySuppressed = true)
        }
    }

    private fun launchCameraCapture(isVideo: Boolean, alreadySuppressed: Boolean = false) {
        if (!alreadySuppressed) suppressPip()
        val ext = if (isVideo) "mp4" else "jpg"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(activity.cacheDir, "picker-imports").apply { mkdirs() }
        val file = File(dir, "capture_$stamp.$ext")
        val uri = runCatching {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(activity, "Could not prepare camera capture", Toast.LENGTH_SHORT).show()
            completePickedUris(emptyList(), tryPersist = false)
            return
        }
        deleteOrphanedCaptureFile()
        pendingCaptureFile = file
        pendingCaptureUri = uri
        runCatching {
            if (isVideo) {
                captureVideoLauncher.launch(uri)
            } else {
                takePictureLauncher.launch(uri)
            }
        }.onFailure { err ->
            pendingCaptureFile = null
            pendingCaptureUri = null
            runCatching { file.delete() }
            logFilePrompt("camera launch failed: ${err.message}")
            Toast.makeText(activity, "No camera app available", Toast.LENGTH_SHORT).show()
            completePickedUris(emptyList(), tryPersist = false)
        }
    }

    private fun launchSystemPicker(plan: UploadPromptPlan, alreadySuppressed: Boolean = false) {
        if (!alreadySuppressed) suppressPip()
        val mimes = plan.androidPickerMimes
        runCatching {
            if (plan.isMultiple) {
                openMultipleFilesLauncher.launch(mimes)
            } else {
                openFileLauncher.launch(mimes)
            }
        }.recoverCatching {
            // Fallback to ACTION_GET_CONTENT when OpenDocument is blocked/unavailable.
            val fallbackType = if (mimes.size == 1) mimes[0] else "*/*"
            if (plan.isMultiple) {
                getMultipleContentLauncher.launch(fallbackType)
            } else {
                getContentLauncher.launch(fallbackType)
            }
        }.onFailure { err ->
            logFilePrompt("system launch failed: ${err.message}")
            Toast.makeText(activity, "Could not open file picker", Toast.LENGTH_SHORT).show()
            completePickedUris(emptyList(), tryPersist = false)
        }
    }

    private fun showUploadChooser(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        plan: UploadPromptPlan
    ) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (plan.preferCamera && plan.offerCamera) {
            options.add("Take Photo" to { launchCameraCapture(isVideo = false, alreadySuppressed = true) })
        }
        if (plan.preferCamera && plan.offerVideoCapture) {
            options.add("Record Video" to { launchCameraCapture(isVideo = true, alreadySuppressed = true) })
        }
        if (plan.offerPhotoPicker) {
            val label = when {
                plan.acceptsImage && plan.acceptsVideo -> "Photos & Videos"
                plan.acceptsImage -> "Photos"
                else -> "Videos"
            }
            options.add(label to { launchPhotoPicker(plan, alreadySuppressed = true) })
        }
        options.add("Browse Files (System Picker)" to { launchSystemPicker(plan, alreadySuppressed = true) })
        if (!plan.preferCamera && plan.offerCamera) {
            options.add("Take Photo" to { launchCameraCapture(isVideo = false, alreadySuppressed = true) })
        }
        if (!plan.preferCamera && plan.offerVideoCapture) {
            options.add("Record Video" to { launchCameraCapture(isVideo = true, alreadySuppressed = true) })
        }
        options.add("Folder / Paste Path" to { showInternalPicker(prompt, plan, alreadySuppressed = true) })

        var handingOff = false
        val labels = options.map { it.first }.toTypedArray()
        suppressPip()
        val dialog = MaterialAlertDialogBuilder(dialogContext())
            .setTitle(if (plan.isMultiple) "Upload files" else "Upload file")
            .setItems(labels) { _, which ->
                handingOff = true
                options[which].second.invoke()
            }
            .setNegativeButton("Cancel") { _, _ ->
                handingOff = true
                completePickedUris(emptyList(), tryPersist = false)
            }
            .setOnCancelListener {
                handingOff = true
                completePickedUris(emptyList(), tryPersist = false)
            }
            .create()
        dialog.setOnDismissListener {
            if (!handingOff) restorePip()
        }
        runCatching { dialog.show() }.onFailure { err ->
            logFilePrompt("chooser show failed: ${err.message}")
            launchSystemPicker(plan, alreadySuppressed = true)
        }
    }

    private fun showInternalPicker(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        plan: UploadPromptPlan,
        alreadySuppressed: Boolean = false
    ) {
        val mimeTypes = plan.mimeTypes
        val multiple = plan.isMultiple
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val searchBox = EditText(activity).apply {
            hint = "Search files"
            setSingleLine(true)
        }
        val statusView = TextView(activity).apply {
            text = "Loading folder..."
        }
        val listView = ListView(activity)
        if (multiple) listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        val pasteBox = EditText(activity).apply {
            hint = "Paste file path or content URI"
            setSingleLine(true)
        }
        container.addView(searchBox)
        container.addView(statusView)
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        container.addView(pasteBox)

        var allEntries: List<PickerEntry> = emptyList()
        var shownUris: List<Uri> = emptyList()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        var handingOffToSystem = false

        fun completeWith(uris: List<Uri>, stage: Boolean = true) {
            handingOffToSystem = true
            runCatching { dialog?.dismiss() }
            if (uris.isEmpty()) {
                completePickedUris(emptyList(), tryPersist = false)
            } else if (stage) {
                completePickedUris(uris, tryPersist = false)
            } else {
                completePickedUris(uris, tryPersist = false, alreadyStaged = true)
            }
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
                statusView.text = "Loading folder..."
                Thread {
                    val loaded = loadTreeEntries()
                    activity.runOnUiThread {
                        allEntries = loaded
                        refresh()
                    }
                }.apply { isDaemon = true; name = "DextopTreeLoad"; start() }
            }
            runCatching { openTreeLauncher.launch(null) }
                .onFailure { err ->
                    onTreeChosen = null
                    logFilePrompt("tree launch failed: ${err.message}")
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
            if (raw.trim().startsWith("content://")) {
                val uri = runCatching { Uri.parse(raw.trim()) }.getOrNull()
                val blockedAuthority = uri?.authority.orEmpty()
                if (blockedAuthority == "${activity.packageName}.fileprovider" ||
                    blockedAuthority.startsWith("${activity.packageName}.")
                ) {
                    Toast.makeText(activity, "Cannot upload internal app files", Toast.LENGTH_SHORT).show()
                    return
                }
                if (uri != null) {
                    logFilePrompt("paste resolved via content URI")
                    completeWith(listOf(uri), stage = true)
                    return
                }
            }
            Thread {
                val treeUri = resolvePastedToUri(raw)
                if (treeUri != null) {
                    activity.runOnUiThread {
                        logFilePrompt("paste resolved via tree path")
                        completeWith(listOf(treeUri), stage = true)
                    }
                    return@Thread
                }
                if (!hasAllFilesAccess()) {
                    activity.runOnUiThread {
                        logFilePrompt("paste needs all-files access or tree grant")
                        Toast.makeText(
                            activity,
                            "Grant all-files access (button above) or Browse folder so this path can be opened.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@Thread
                }
                val (uri, error) = resolveDirectPathToUri(raw)
                activity.runOnUiThread {
                    if (uri != null) {
                        completeWith(listOf(uri), stage = false)
                    } else {
                        Toast.makeText(
                            activity,
                            error ?: "Could not resolve that path.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.apply { isDaemon = true; name = "DextopPasteResolve"; start() }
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

        val built = MaterialAlertDialogBuilder(dialogContext())
            .setTitle(if (multiple) "Choose files" else "Choose a file")
            .setView(container)
            .setNegativeButton("Cancel") { _, _ -> completeWith(emptyList()) }
            .setNeutralButton("System picker") { _, _ ->
                handingOffToSystem = true
                launchSystemPicker(plan, alreadySuppressed = true)
            }
            .setOnCancelListener { completeWith(emptyList()) }
            .create()
        dialog = built
        built.setOnDismissListener {
            if (!handingOffToSystem) restorePip()
        }
        refresh()
        if (!alreadySuppressed) suppressPip()
        runCatching { built.show() }.onFailure { err ->
            // Dialog never shown: no dismiss event will fire.
            logFilePrompt("picker show failed: ${err.message}")
            launchSystemPicker(plan, alreadySuppressed = true)
        }
        if (grantedTreeUri() != null) {
            Thread {
                val loaded = loadTreeEntries()
                activity.runOnUiThread {
                    allEntries = loaded
                    refresh()
                }
            }.apply { isDaemon = true; name = "DextopTreeLoad"; start() }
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
                MaterialAlertDialogBuilder(dialogContext())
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
                if (!isPrivate &&
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS &&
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
                MaterialAlertDialogBuilder(dialogContext())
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
