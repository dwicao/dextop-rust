package com.dextop.rust.ui

import android.content.pm.PackageManager
import android.net.Uri
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.BrowserRepository
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import java.util.Collections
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
    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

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
                val mimeTypes = prompt.mimeTypes?.takeIf { it.isNotEmpty() } ?: arrayOf("*/*")
                runCatching {
                    if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                        openMultipleFilesLauncher.launch(mimeTypes)
                    } else {
                        openFileLauncher.launch(mimeTypes)
                    }
                }.onFailure {
                    pendingFilePrompt = null
                    pendingFileResult = null
                    res.complete(prompt.dismiss())
                }
                return res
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
