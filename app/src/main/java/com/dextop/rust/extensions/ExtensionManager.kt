package com.dextop.rust.extensions

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.dextop.rust.RustCore
import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.profiles.ProxyConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.mozilla.gecko.EventDispatcher
import org.mozilla.gecko.util.GeckoBundle
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.WeakHashMap

data class RecommendedAddon(
    val title: String,
    val slug: String,
    val summary: String
)

/**
 * Coordinates user-installed Firefox WebExtensions (.xpi / addons.mozilla.org),
 * permission prompts, global + per-session extension actions/popups, and dashboard/options pages.
 */
class ExtensionManager(context: Context) {

    var localProxyProvider: (() -> Pair<ProxyConfig?, Int>)? = null

    interface UiHost {
        fun showExtensionInstallPrompt(
            extension: WebExtension,
            permissions: Array<out String>,
            origins: Array<out String>,
            dataCollectionPermissions: Array<out String>,
            result: GeckoResult<WebExtension.PermissionPromptResponse>
        )

        fun showExtensionPermissionPrompt(
            title: String,
            extension: WebExtension,
            permissions: Array<out String>,
            origins: Array<out String>,
            result: GeckoResult<AllowOrDeny>
        )

        fun openExtensionTab(url: String?, select: Boolean, openSession: Boolean = false): GeckoSession
        fun openExtensionPopupSession(
            extension: WebExtension,
            session: GeckoSession,
            initialUrl: String? = null
        )

        fun activateExtensionSessionTab(session: GeckoSession): Boolean
        fun closeExtensionSessionTab(session: GeckoSession): Boolean
        fun activeExtensionTargetSession(): GeckoSession?
        fun dismissExtensionPopup()
        fun notifyExtensionEvent(message: String)
    }

    companion object {
        private const val MAX_XPI_BYTES = 100L * 1024 * 1024

        val RECOMMENDED_ADDONS = listOf(
            RecommendedAddon("Dark Reader", "darkreader", "Dark mode for every website"),
            RecommendedAddon("uBlock Origin", "ublock-origin", "Wide-spectrum content blocker"),
            RecommendedAddon("Bitwarden", "bitwarden-password-manager", "Open-source password manager"),
            RecommendedAddon("Enhancer for YouTube", "enhancer-for-youtube", "Extra player controls & tweaks"),
            RecommendedAddon("Stylus", "styl-us", "Custom CSS themes for websites"),
            RecommendedAddon("Violentmonkey", "violentmonkey", "Open-source userscript manager")
        )

        fun isXpiDownload(url: String, mimeType: String?): Boolean {
            if (RustCore.available) {
                val args = JSONObject().apply {
                    put("url", url)
                    if (mimeType != null) put("mime", mimeType)
                }
                val result = RustCore.callOrNull("ext.isXpiDownload", args)
                if (result != null) return result.optBoolean("result")
            }
            return false
        }

        fun resolveExtensionPageUri(rawUri: String?, baseUrl: String?): String? {
            if (RustCore.available) {
                val args = JSONObject().apply {
                    if (rawUri != null) put("raw", rawUri)
                    if (baseUrl != null) put("base", baseUrl)
                }
                val result = RustCore.callOrNull("ext.resolvePageUri", args)
                if (result != null) {
                    return if (result.has("uri") && !result.isNull("uri")) result.optString("uri") else null
                }
            }
            return null
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var runtime: GeckoRuntime? = null
    private val uiHosts = mutableListOf<java.lang.ref.WeakReference<UiHost>>()
    private val uiHost: UiHost?
        get() {
            uiHosts.removeAll { it.get() == null }
            return uiHosts.lastOrNull()?.get()
        }
    private var lastProcessRespawnAt = 0L

    /**
     * Returns the active profile's GeckoView contextId so extension popups run inside the
     * active profile's isolated cookie/storage container.
     */
    @Volatile
    var activeContextIdProvider: (() -> String?)? = null

    private val _extensions = MutableStateFlow<List<WebExtension>>(emptyList())
    val extensions: StateFlow<List<WebExtension>> = _extensions.asStateFlow()

    private val defaultActions = mutableMapOf<String, WebExtension.Action>()
    private val sessionActions = WeakHashMap<GeckoSession, MutableMap<String, WebExtension.Action>>()
    private val managedSessions: MutableSet<GeckoSession> =
        Collections.newSetFromMap(WeakHashMap())
    private var activePopupSession: GeckoSession? = null

    private val _actions = MutableStateFlow<Map<String, WebExtension.Action>>(emptyMap())
    val actions: StateFlow<Map<String, WebExtension.Action>> = _actions.asStateFlow()

    fun setUiHost(host: UiHost?) {
        if (host == null) return
        uiHosts.removeAll { it.get() == null || it.get() === host }
        uiHosts.add(java.lang.ref.WeakReference(host))
    }

    fun detachUiHost(host: UiHost) {
        uiHosts.removeAll { it.get() == null || it.get() === host }
    }

    fun attach(geckoRuntime: GeckoRuntime) {
        runtime = geckoRuntime
        val controller = geckoRuntime.webExtensionController

        controller.setPromptDelegate(object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>,
                dataCollectionPermissions: Array<out String>
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val res = GeckoResult<WebExtension.PermissionPromptResponse>()
                val host = uiHost
                if (host == null) {
                    res.complete(
                        WebExtension.PermissionPromptResponse(false, false, false)
                    )
                    return res
                }
                host.showExtensionInstallPrompt(
                    extension = extension,
                    permissions = permissions,
                    origins = origins,
                    dataCollectionPermissions = dataCollectionPermissions,
                    result = res
                )
                return res
            }

            override fun onUpdatePrompt(
                extension: WebExtension,
                newPermissions: Array<out String>,
                newOrigins: Array<out String>,
                newDataCollectionPermissions: Array<out String>
            ): GeckoResult<AllowOrDeny> {
                val res = GeckoResult<AllowOrDeny>()
                val host = uiHost
                if (host == null) {
                    res.complete(AllowOrDeny.DENY)
                    return res
                }
                host.showExtensionPermissionPrompt(
                    title = "Update Permissions",
                    extension = extension,
                    permissions = newPermissions,
                    origins = newOrigins,
                    result = res
                )
                return res
            }

            override fun onOptionalPrompt(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>,
                dataCollectionPermissions: Array<out String>
            ): GeckoResult<AllowOrDeny> {
                val res = GeckoResult<AllowOrDeny>()
                val host = uiHost
                if (host == null) {
                    res.complete(AllowOrDeny.DENY)
                    return res
                }
                host.showExtensionPermissionPrompt(
                    title = "Additional Permissions",
                    extension = extension,
                    permissions = permissions,
                    origins = origins,
                    result = res
                )
                return res
            }
        })

        controller.setAddonManagerDelegate(object : WebExtensionController.AddonManagerDelegate {
            override fun onInstalling(extension: WebExtension) {
                bindDelegates(extension)
            }

            override fun onInstalled(extension: WebExtension) {
                bindDelegates(extension)
                refreshExtensions()
            }

            override fun onUninstalled(extension: WebExtension) {
                defaultActions.remove(extension.id)
                sessionActions.values.forEach { it.remove(extension.id) }
                publishEffectiveActions()
                refreshExtensions()
            }

            override fun onEnabled(extension: WebExtension) {
                bindDelegates(extension)
                refreshExtensions()
            }

            override fun onDisabled(extension: WebExtension) {
                refreshExtensions()
            }

            override fun onReady(extension: WebExtension) {
                bindDelegates(extension)
                refreshExtensions()
            }

            override fun onOptionalPermissionsChanged(extension: WebExtension) {
                refreshExtensions()
            }

            override fun onInstallationFailed(
                extension: WebExtension?,
                installException: WebExtension.InstallException
            ) {
                CrashLogger.logNonFatal(
                    appContext,
                    "WebExtensionInstallFailed",
                    installException,
                    "ext=${extension?.id}, code=${installException.code}"
                )
                uiHost?.notifyExtensionEvent("Extension install failed (code ${installException.code})")
            }
        })

        controller.setDebuggerDelegate(object : WebExtensionController.DebuggerDelegate {
            override fun onExtensionListUpdated() {
                refreshExtensions()
            }
        })

        controller.setExtensionProcessDelegate(object : WebExtensionController.ExtensionProcessDelegate {
            override fun onDisabledProcessSpawning() {
                CrashLogger.logNonFatal(
                    appContext,
                    "ExtensionProcess",
                    null,
                    "Remote extension process spawning disabled"
                )
                val now = System.currentTimeMillis()
                if (now - lastProcessRespawnAt > 15_000L) {
                    lastProcessRespawnAt = now
                    controller.enableExtensionProcessSpawning()
                }
            }
        })

        refreshExtensions()
    }

    fun refreshExtensions(onLoaded: (List<WebExtension>) -> Unit = {}) {
        val controller = runtime?.webExtensionController ?: run {
            onLoaded(emptyList())
            return
        }
        mainHandler.post {
            controller.list().accept(
                { list ->
                    val userExtensions = list.orEmpty()
                        .filterNot { it.isBuiltIn || it.id == AdblockManager.EXTENSION_ID }
                        .sortedBy { (it.metaData.name ?: it.id).lowercase() }
                    userExtensions.forEach { bindDelegates(it) }
                    _extensions.value = userExtensions
                    publishEffectiveActions()
                    onLoaded(userExtensions)
                },
                { err ->
                    CrashLogger.logNonFatal(appContext, "ExtensionList", err)
                    onLoaded(_extensions.value)
                }
            )
        }
    }

    fun bindSessionDelegates(session: GeckoSession) {
        managedSessions.add(session)
        _extensions.value.forEach { ext ->
            bindDelegatesOnSession(ext, session)
        }
    }

    fun unbindSessionDelegates(session: GeckoSession) {
        managedSessions.remove(session)
        sessionActions.remove(session)
        if (activePopupSession === session) {
            activePopupSession = null
        }
        publishEffectiveActions()
    }

    fun onActiveTabSessionChanged() {
        publishEffectiveActions()
    }

    private fun bindDelegates(extension: WebExtension) {
        if (extension.isBuiltIn || extension.id == AdblockManager.EXTENSION_ID) return

        extension.setTabDelegate(object : WebExtension.TabDelegate {
            override fun onNewTab(
                source: WebExtension,
                createDetails: WebExtension.CreateTabDetails
            ): GeckoResult<GeckoSession>? {
                val host = uiHost ?: return null
                // WebExtensionController.newTab requires an unopened GeckoSession and loads the URI itself.
                val resolvedUrl = resolveExtensionPageUri(createDetails.url, source.metaData.baseUrl)
                    ?: createDetails.url
                val session = host.openExtensionTab(
                    url = resolvedUrl,
                    select = createDetails.active != false,
                    openSession = false
                )
                return GeckoResult.fromValue(session)
            }

            override fun onOpenOptionsPage(source: WebExtension) {
                openOptionsPage(source, fallbackToPopup = false)
            }
        })

        extension.setActionDelegate(createActionDelegate())

        managedSessions.forEach { session ->
            bindDelegatesOnSession(extension, session)
        }
    }

    private fun bindDelegatesOnSession(extension: WebExtension, session: GeckoSession) {
        if (extension.isBuiltIn || extension.id == AdblockManager.EXTENSION_ID) return

        val controller = session.webExtensionController
        controller.setActionDelegate(extension, createActionDelegate())
        controller.setTabDelegate(extension, object : WebExtension.SessionTabDelegate {
            override fun onUpdateTab(
                ext: WebExtension,
                targetSession: GeckoSession,
                details: WebExtension.UpdateTabDetails
            ): GeckoResult<AllowOrDeny> {
                val host = uiHost ?: return GeckoResult.deny()
                if (details.active == true || details.highlighted == true) {
                    host.activateExtensionSessionTab(targetSession)
                }
                return GeckoResult.allow()
            }

            override fun onCloseTab(
                source: WebExtension?,
                targetSession: GeckoSession
            ): GeckoResult<AllowOrDeny> {
                val host = uiHost ?: return GeckoResult.deny()
                if (targetSession === activePopupSession) {
                    mainHandler.post { host.dismissExtensionPopup() }
                    return GeckoResult.allow()
                }
                val closed = host.closeExtensionSessionTab(targetSession)
                return if (closed) GeckoResult.allow() else GeckoResult.deny()
            }
        })
    }

    private fun createActionDelegate(): WebExtension.ActionDelegate {
        return object : WebExtension.ActionDelegate {
            override fun onBrowserAction(
                extension: WebExtension,
                session: GeckoSession?,
                action: WebExtension.Action
            ) {
                recordActionUpdate(extension.id, session, action)
            }

            override fun onPageAction(
                extension: WebExtension,
                session: GeckoSession?,
                action: WebExtension.Action
            ) {
                recordActionUpdate(extension.id, session, action)
            }

            override fun onTogglePopup(
                extension: WebExtension,
                action: WebExtension.Action
            ): GeckoResult<GeckoSession>? = openPopupForExtension(extension)

            override fun onOpenPopup(
                extension: WebExtension,
                action: WebExtension.Action
            ): GeckoResult<GeckoSession>? = openPopupForExtension(extension)
        }
    }

    private fun recordActionUpdate(
        extensionId: String,
        session: GeckoSession?,
        action: WebExtension.Action
    ) {
        if (session == null) {
            defaultActions[extensionId] = action
        } else {
            val map = sessionActions.getOrPut(session) { mutableMapOf() }
            map[extensionId] = action
        }
        publishEffectiveActions()
    }

    private fun resolveEffectiveAction(
        extensionId: String,
        activeSession: GeckoSession?
    ): WebExtension.Action? {
        val def = defaultActions[extensionId]
        val override = activeSession?.let { sessionActions[it]?.get(extensionId) }
        return when {
            override != null && def != null -> runCatching { override.withDefault(def) }.getOrDefault(override)
            override != null -> override
            else -> def
        }
    }

    private fun publishEffectiveActions() {
        val activeSession = uiHost?.activeExtensionTargetSession()
        val ids = buildSet {
            addAll(defaultActions.keys)
            activeSession?.let { addAll(sessionActions[it]?.keys.orEmpty()) }
        }
        val merged = mutableMapOf<String, WebExtension.Action>()
        ids.forEach { id ->
            resolveEffectiveAction(id, activeSession)?.let { merged[id] = it }
        }
        _actions.value = merged
    }

    private fun openPopupForExtension(
        extension: WebExtension,
        initialUrl: String? = null
    ): GeckoResult<GeckoSession>? {
        val rt = runtime ?: return null
        val host = uiHost ?: return null
        val ctxId = activeContextIdProvider?.invoke()?.takeIf { it.isNotBlank() }
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .apply {
                if (ctxId != null) contextId(ctxId)
            }
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
            .allowJavascript(true)
            .build()
        val popupSession = GeckoSession(settings)
        popupSession.open(rt)
        val previousPopupSession = activePopupSession
        activePopupSession = popupSession
        // A rapid second popup open must not strand the previous opened session;
        // its dialog dismiss listener re-runs release/close idempotently.
        if (previousPopupSession != null && previousPopupSession !== popupSession) {
            unbindSessionDelegates(previousPopupSession)
            runCatching { previousPopupSession.close() }
        }
        return try {
            bindSessionDelegates(popupSession)
            host.openExtensionPopupSession(extension, popupSession, initialUrl)
            GeckoResult.fromValue(popupSession)
        } catch (err: Throwable) {
            unbindSessionDelegates(popupSession)
            if (activePopupSession === popupSession) {
                activePopupSession = null
            }
            runCatching { popupSession.close() }
            CrashLogger.logNonFatal(appContext, "ExtensionPopupOpen", err)
            null
        }
    }

    fun installFromUri(
        uriString: String,
        fromFile: Boolean = false,
        onComplete: (Result<WebExtension>) -> Unit = {}
    ) {
        val controller = runtime?.webExtensionController ?: run {
            onComplete(Result.failure(IllegalStateException("Runtime unavailable")))
            return
        }
        val method = if (fromFile) {
            WebExtensionController.INSTALLATION_METHOD_FROM_FILE
        } else {
            WebExtensionController.INSTALLATION_METHOD_MANAGER
        }
        mainHandler.post {
            controller.install(uriString, method).accept(
                { ext ->
                    if (ext != null) {
                        bindDelegates(ext)
                        refreshExtensions()
                        onComplete(Result.success(ext))
                    } else {
                        onComplete(Result.failure(IllegalStateException("Install returned null")))
                    }
                },
                { err ->
                    onComplete(Result.failure(err ?: RuntimeException("Install failed")))
                }
            )
        }
    }

    private val activeTempXpis: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    suspend fun installFromContentUri(
        contentUri: Uri,
        onComplete: (Result<WebExtension>) -> Unit
    ) {
        val tempXpi = withContext(Dispatchers.IO) {
            val cacheDir = File(appContext.cacheDir, "extensions").apply { mkdirs() }
            // Clear temp XPIs orphaned by earlier interrupted installs (never active ones).
            cacheDir.listFiles()?.forEach { stale ->
                if (stale.isFile
                    && stale.name.startsWith("addon-")
                    && stale.name.endsWith(".xpi")
                    && stale.name !in activeTempXpis
                ) {
                    stale.delete()
                }
            }
            val tempFile = File(cacheDir, "addon-${System.nanoTime()}.xpi")
            activeTempXpis.add(tempFile.name)
            try {
                appContext.contentResolver.openInputStream(contentUri)?.use { input ->
                    FileOutputStream(tempFile).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_XPI_BYTES) {
                                throw IllegalStateException("Extension archive exceeds 100 MiB limit")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                } ?: throw IllegalStateException("Cannot open selected file")
            } catch (t: Throwable) {
                activeTempXpis.remove(tempFile.name)
                runCatching { tempFile.delete() }
                throw t
            }
            tempFile
        }
        installFromUri(Uri.fromFile(tempXpi).toString(), fromFile = true) { result ->
            // Gecko has consumed the file by completion time; don't accumulate temps.
            activeTempXpis.remove(tempXpi.name)
            runCatching { tempXpi.delete() }
            onComplete(result)
        }
    }

    suspend fun resolveAmoXpiUrl(slugOrUrl: String): String? = withContext(Dispatchers.IO) {
        val trimmed = slugOrUrl.trim()
        if (trimmed.isEmpty() || !RustCore.available) return@withContext null
        val activeProxy = localProxyProvider?.invoke()?.first
        val args = JSONObject().put("slugOrUrl", trimmed)
        if (activeProxy?.isEnabled == true) {
            if (activeProxy.host.isBlank() || activeProxy.port !in 1..65535) {
                return@withContext null
            }
            args.put(
                "proxy",
                JSONObject()
                    .put("type", activeProxy.type.name)
                    .put("host", activeProxy.host)
                    .put("port", activeProxy.port)
                    .put("username", activeProxy.username)
                    .put("password", activeProxy.password)
            )
        }
        val res = RustCore.callOrNull("ext.resolveAmoXpiUrl", args) ?: return@withContext null
        res.optString("url", "").takeIf { it.isNotBlank() && it != "null" }
    }

    fun setEnabled(extension: WebExtension, enabled: Boolean, onDone: (Boolean) -> Unit = {}) {
        val controller = runtime?.webExtensionController ?: run {
            onDone(false)
            return
        }
        mainHandler.post {
            val op = if (enabled) {
                controller.enable(extension, WebExtensionController.EnableSource.USER)
            } else {
                controller.disable(extension, WebExtensionController.EnableSource.USER)
            }
            op.accept(
                { updated ->
                    refreshExtensions()
                    onDone(updated != null)
                },
                { err ->
                    CrashLogger.logNonFatal(appContext, "ExtensionToggle", err)
                    onDone(false)
                }
            )
        }
    }

    fun setAllowedInPrivate(
        extension: WebExtension,
        allowed: Boolean,
        onDone: (Boolean) -> Unit = {}
    ) {
        val controller = runtime?.webExtensionController ?: run {
            onDone(false)
            return
        }
        mainHandler.post {
            controller.setAllowedInPrivateBrowsing(extension, allowed).accept(
                { updated ->
                    refreshExtensions()
                    onDone(updated != null)
                },
                { err ->
                    CrashLogger.logNonFatal(appContext, "ExtensionPrivateToggle", err)
                    onDone(false)
                }
            )
        }
    }

    fun uninstall(extension: WebExtension, onDone: (Boolean) -> Unit = {}) {
        val controller = runtime?.webExtensionController ?: run {
            onDone(false)
            return
        }
        mainHandler.post {
            controller.uninstall(extension).accept(
                {
                    defaultActions.remove(extension.id)
                    sessionActions.values.forEach { it.remove(extension.id) }
                    publishEffectiveActions()
                    refreshExtensions()
                    onDone(true)
                },
                { err ->
                    CrashLogger.logNonFatal(appContext, "ExtensionUninstall", err)
                    onDone(false)
                }
            )
        }
    }

    fun triggerActionOrOptions(extension: WebExtension) {
        mainHandler.post {
            bindDelegates(extension)
            val activeSession = uiHost?.activeExtensionTargetSession()
            if (activeSession != null && activeSession.isOpen) {
                runCatching { runtime?.webExtensionController?.setTabActive(activeSession, true) }
            }

            val cachedAction = resolveEffectiveAction(extension.id, activeSession)
            if (cachedAction != null) {
                cachedAction.click()
                return@post
            }

            // Fallback when BrowserAction:Update fired at startup before setActionDelegate was registered.
            val bundle = GeckoBundle(1).apply { putString("extensionId", extension.id) }
            EventDispatcher.getInstance().queryString("GeckoView:BrowserAction:Click", bundle).accept(
                { uri ->
                    val clean = resolveExtensionPageUri(uri, extension.metaData.baseUrl)
                    if (!clean.isNullOrBlank()) {
                        openPopupForExtension(extension, initialUrl = clean)
                    } else {
                        queryPageActionOrFallback(extension, bundle)
                    }
                },
                {
                    queryPageActionOrFallback(extension, bundle)
                }
            )
        }
    }

    private fun queryPageActionOrFallback(extension: WebExtension, bundle: GeckoBundle) {
        EventDispatcher.getInstance().queryString("GeckoView:PageAction:Click", bundle).accept(
            { pageUri ->
                val clean = resolveExtensionPageUri(pageUri, extension.metaData.baseUrl)
                if (!clean.isNullOrBlank()) {
                    openPopupForExtension(extension, initialUrl = clean)
                } else if (!openOptionsDirectly(extension)) {
                    uiHost?.notifyExtensionEvent("Action triggered; no popup UI reported by extension.")
                }
            },
            {
                if (!openOptionsDirectly(extension)) {
                    uiHost?.notifyExtensionEvent("This extension runs automatically in the background.")
                }
            }
        )
    }

    private fun openOptionsDirectly(extension: WebExtension): Boolean {
        val optionsUrl = resolveExtensionPageUri(
            extension.metaData.optionsPageUrl,
            extension.metaData.baseUrl
        ) ?: return false
        val host = uiHost ?: return false
        host.openExtensionTab(url = optionsUrl, select = true, openSession = true)
        return true
    }

    fun openOptionsPage(extension: WebExtension, fallbackToPopup: Boolean = false): Boolean {
        if (openOptionsDirectly(extension)) {
            return true
        }
        // Refresh list once in case optionsPageUrl resolved on onReady after initial fetch.
        refreshExtensions { latestList ->
            val updated = latestList.firstOrNull { it.id == extension.id } ?: extension
            if (!openOptionsDirectly(updated)) {
                if (fallbackToPopup) {
                    uiHost?.notifyExtensionEvent("Opening extension popup for settings…")
                    triggerActionOrOptions(updated)
                } else {
                    uiHost?.notifyExtensionEvent("This extension has no standalone dashboard page.")
                }
            }
        }
        return true
    }
}
