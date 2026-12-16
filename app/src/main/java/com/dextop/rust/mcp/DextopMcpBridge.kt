package com.dextop.rust.mcp

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.dextop.rust.DextopApp
import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.tabs.BrowserTab
import com.dextop.rust.tabs.TabManager
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes Dextop MCP tools against the live browser UI, tabs, GeckoView sessions,
 * WebExtension JS bridge, AdShield, and Firefox Extensions manager.
 */
class DextopMcpBridge(private val app: DextopApp) {

    interface Host {
        fun browserTabManager(): TabManager
        fun captureViewportBitmap(): GeckoResult<Bitmap>?
        fun defaultDesktopMode(): Boolean
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostLock = Any()
    private val hosts = mutableListOf<java.lang.ref.WeakReference<Host>>()

    private val activeHost: Host?
        get() = synchronized(hostLock) {
            hosts.removeAll { it.get() == null }
            hosts.lastOrNull()?.get()
        }

    fun attachHost(host: Host?) {
        if (host == null) return
        synchronized(hostLock) {
            hosts.removeAll { it.get() == null || it.get() === host }
            hosts.add(java.lang.ref.WeakReference(host))
        }
    }

    fun detachHost(host: Host) {
        synchronized(hostLock) {
            hosts.removeAll { it.get() == null || it.get() === host }
        }
    }

    suspend fun executeTool(name: String, args: JSONObject): DextopMcpServer.ToolExecutionResult {
        val host = activeHost
        return when (name) {
            "browser_list_tabs" -> {
                if (host == null) return noUiError()
                val tabs = host.browserTabManager().tabs.value
                val activeId = host.browserTabManager().activeTabId.value
                val arr = JSONArray()
                tabs.forEach { t ->
                    arr.put(
                        JSONObject()
                            .put("tabId", t.id)
                            .put("title", t.title)
                            .put("url", t.url)
                            .put("isActive", t.id == activeId)
                            .put("isPrivate", t.isPrivate)
                            .put("isDesktopMode", t.isDesktopMode)
                            .put("isLoading", t.isLoading)
                            .put("progress", t.progress)
                    )
                }
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject()
                        .put("ok", true)
                        .put("activeTabId", activeId)
                        .put("count", tabs.size)
                        .put("tabs", arr)
                )
            }

            "browser_open_tab" -> {
                if (host == null) return noUiError()
                val rawUrl = args.optString("url", "").ifBlank { app.repository.homeUrl }
                val isPrivate = args.optBoolean("isPrivate", false)
                val desktopMode = if (args.has("desktopMode")) {
                    args.optBoolean("desktopMode", true)
                } else {
                    host.defaultDesktopMode()
                }
                val select = args.optBoolean("select", true)
                val waitForLoad = args.optBoolean("waitForLoad", true)
                val timeoutMs = args.optLong("timeoutMs", 15_000L).coerceIn(1_000L, 45_000L)

                val tab = runOnMainSync {
                    host.browserTabManager().openNewTab(
                        initialUrl = rawUrl,
                        isPrivate = isPrivate,
                        desktopMode = desktopMode,
                        select = select
                    )
                } ?: return DextopMcpServer.ToolExecutionResult.text("Failed to open tab", true)

                if (waitForLoad) {
                    waitForTabLoad(host.browserTabManager(), tab.id, timeoutMs)
                }
                val updated = host.browserTabManager().tabs.value.firstOrNull { it.id == tab.id } ?: tab
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject()
                        .put("ok", true)
                        .put("tabId", updated.id)
                        .put("title", updated.title)
                        .put("url", updated.url)
                        .put("isLoading", updated.isLoading)
                )
            }

            "browser_select_tab" -> {
                if (host == null) return noUiError()
                val tabId = args.optString("tabId", "")
                val found = host.browserTabManager().tabs.value.any { it.id == tabId }
                if (!found) return DextopMcpServer.ToolExecutionResult.text("Tab not found: $tabId", true)
                runOnMainSync { host.browserTabManager().selectTab(tabId) }
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", true).put("activeTabId", tabId)
                )
            }

            "browser_close_tab" -> {
                if (host == null) return noUiError()
                val tabId = args.optString("tabId", "").ifBlank {
                    host.browserTabManager().activeTabId.value.orEmpty()
                }
                if (tabId.isBlank()) return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val closed = runOnMainSync {
                    host.browserTabManager().closeTab(tabId, host.defaultDesktopMode())
                } ?: false
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", closed).put("closedTabId", tabId),
                    isError = !closed
                )
            }

            "browser_navigate" -> {
                if (host == null) return noUiError()
                val url = args.optString("url", "")
                if (url.isBlank()) return DextopMcpServer.ToolExecutionResult.text("Missing url", true)
                val targetTab = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No matching tab", true)
                val waitForLoad = args.optBoolean("waitForLoad", true)
                val timeoutMs = args.optLong("timeoutMs", 15_000L).coerceIn(1_000L, 45_000L)

                runOnMainSync {
                    if (host.browserTabManager().activeTabId.value != targetTab.id) {
                        host.browserTabManager().selectTab(targetTab.id)
                    }
                    host.browserTabManager().loadInActiveTab(url)
                }
                if (waitForLoad) {
                    waitForTabLoad(host.browserTabManager(), targetTab.id, timeoutMs)
                }
                val updated = host.browserTabManager().tabs.value.firstOrNull { it.id == targetTab.id } ?: targetTab
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject()
                        .put("ok", true)
                        .put("tabId", updated.id)
                        .put("title", updated.title)
                        .put("url", updated.url)
                        .put("isLoading", updated.isLoading)
                )
            }

            "browser_back" -> {
                if (host == null) return noUiError()
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                runOnMainSync { target.session.goBack() }
                DextopMcpServer.ToolExecutionResult.json(JSONObject().put("ok", true).put("tabId", target.id))
            }

            "browser_forward" -> {
                if (host == null) return noUiError()
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                runOnMainSync { target.session.goForward() }
                DextopMcpServer.ToolExecutionResult.json(JSONObject().put("ok", true).put("tabId", target.id))
            }

            "browser_reload" -> {
                if (host == null) return noUiError()
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val bypass = args.optBoolean("bypassCache", false)
                runOnMainSync {
                    if (bypass) target.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
                    else target.session.reload()
                }
                DextopMcpServer.ToolExecutionResult.json(JSONObject().put("ok", true).put("tabId", target.id))
            }

            "browser_eval_js" -> {
                if (host == null) return noUiError()
                val script = args.optString("script", "")
                if (script.isBlank()) return DextopMcpServer.ToolExecutionResult.text("Missing script", true)
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                if (target.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked JS evaluation on private tab", true)
                }
                val wrapped = """
                    (function () {
                      try {
                        var __fn = (function () { $script });
                        var __val = __fn();
                        if (__val === undefined) {
                          __val = eval(${JSONObject.quote(script)});
                        }
                        return JSON.stringify({ ok: true, value: __val === undefined ? null : __val });
                      } catch (e) {
                        try {
                          var __exprVal = eval(${JSONObject.quote(script)});
                          return JSON.stringify({ ok: true, value: __exprVal === undefined ? null : __exprVal });
                        } catch (e2) {
                          return JSON.stringify({ ok: false, error: String(e2 && e2.message ? e2.message : e2) });
                        }
                      }
                    })();
                """.trimIndent()
                val res = app.adblockManager.executeScriptInTab(target.url, wrapped)
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_get_page_snapshot" -> {
                if (host == null) return noUiError()
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                if (target.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked snapshot on private tab", true)
                }
                val maxChars = args.optInt("maxChars", 12_000).coerceIn(500, 40_000)
                val js = """
                    (function () {
                      try {
                        var headings = Array.from(document.querySelectorAll('h1,h2,h3')).slice(0, 30)
                          .map(function (el) { return { tag: el.tagName, text: (el.innerText || '').trim().slice(0, 200) }; })
                          .filter(function (x) { return x.text.length > 0; });
                        var links = Array.from(document.querySelectorAll('a[href]')).slice(0, 60)
                          .map(function (a) { return { text: (a.innerText || a.getAttribute('aria-label') || '').trim().slice(0, 120), href: a.href }; })
                          .filter(function (x) { return x.href && x.href.indexOf('http') === 0; });
                        var inputs = Array.from(document.querySelectorAll('input,textarea,select,button')).slice(0, 50)
                          .map(function (el) {
                            return {
                              tag: el.tagName,
                              type: el.type || '',
                              name: el.name || '',
                              id: el.id || '',
                              placeholder: el.placeholder || '',
                              text: (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().slice(0, 100)
                            };
                          });
                        var text = (document.body && document.body.innerText ? document.body.innerText : '').trim().slice(0, $maxChars);
                        return JSON.stringify({
                          ok: true,
                          title: document.title || '',
                          url: window.location.href || '',
                          headings: headings,
                          links: links,
                          interactive: inputs,
                          text: text
                        });
                      } catch (e) {
                        return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
                      }
                    })();
                """.trimIndent()
                val res = app.adblockManager.executeScriptInTab(target.url, js)
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_click" -> {
                if (host == null) return noUiError()
                val selector = args.optString("selector", "")
                val text = args.optString("text", "")
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val js = """
                    (function () {
                      try {
                        var el = null;
                        var sel = ${JSONObject.quote(selector)};
                        var txt = ${JSONObject.quote(text)}.toLowerCase();
                        if (sel) {
                          el = document.querySelector(sel);
                        }
                        if (!el && txt) {
                          var candidates = Array.from(document.querySelectorAll('a,button,[role="button"],input[type="submit"],input[type="button"]'));
                          el = candidates.find(function (c) {
                            return (c.innerText || c.value || c.getAttribute('aria-label') || '').toLowerCase().indexOf(txt) !== -1;
                          });
                        }
                        if (!el) return JSON.stringify({ ok: false, error: 'Element not found' });
                        el.scrollIntoView({ block: 'center', inline: 'center' });
                        el.click();
                        return JSON.stringify({ ok: true, clickedTag: el.tagName, clickedText: (el.innerText || el.value || '').trim().slice(0, 120) });
                      } catch (e) {
                        return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
                      }
                    })();
                """.trimIndent()
                val res = app.adblockManager.executeScriptInTab(target.url, js)
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_type" -> {
                if (host == null) return noUiError()
                val selector = args.optString("selector", "")
                val text = args.optString("text", "")
                val clearFirst = args.optBoolean("clearFirst", true)
                val submit = args.optBoolean("submit", false)
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val js = """
                    (function () {
                      try {
                        var el = document.querySelector(${JSONObject.quote(selector)});
                        if (!el) return JSON.stringify({ ok: false, error: 'Selector not found' });
                        el.focus();
                        var val = ${JSONObject.quote(text)};
                        var nextVal = ${if (clearFirst) "val" else "(el.value || '') + val"};
                        var desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');
                        if (desc && desc.set) {
                          desc.set.call(el, nextVal);
                        } else if ('value' in el) {
                          el.value = nextVal;
                        } else if (el.isContentEditable) {
                          el.textContent = nextVal;
                        }
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        if ($submit) {
                          if (el.form && typeof el.form.requestSubmit === 'function') {
                            el.form.requestSubmit();
                          } else if (el.form) {
                            el.form.submit();
                          } else {
                            el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                            el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                          }
                        }
                        return JSON.stringify({ ok: true, length: nextVal.length });
                      } catch (e) {
                        return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
                      }
                    })();
                """.trimIndent()
                val res = app.adblockManager.executeScriptInTab(target.url, js)
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_scroll" -> {
                if (host == null) return noUiError()
                val x = args.optInt("x", 0)
                val y = args.optInt("y", 500)
                val selector = args.optString("selector", "")
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val js = """
                    (function () {
                      try {
                        var sel = ${JSONObject.quote(selector)};
                        if (sel) {
                          var el = document.querySelector(sel);
                          if (!el) return JSON.stringify({ ok: false, error: 'Selector not found' });
                          el.scrollIntoView({ block: 'center', behavior: 'smooth' });
                        } else {
                          window.scrollBy($x, $y);
                        }
                        return JSON.stringify({ ok: true, scrollX: window.scrollX, scrollY: window.scrollY });
                      } catch (e) {
                        return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
                      }
                    })();
                """.trimIndent()
                val res = app.adblockManager.executeScriptInTab(target.url, js)
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_wait_for" -> {
                if (host == null) return noUiError()
                val selector = args.optString("selector", "")
                val text = args.optString("text", "")
                val timeoutMs = args.optLong("timeoutMs", 10_000L).coerceIn(200L, 30_000L)
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val probeJs = """
                        (function () {
                          var sel = ${JSONObject.quote(selector)};
                          var txt = ${JSONObject.quote(text)};
                          var matched = false;
                          if (sel && document.querySelector(sel)) matched = true;
                          if (!sel && txt && document.body && (document.body.innerText || '').indexOf(txt) !== -1) matched = true;
                          return JSON.stringify({ ok: true, matched: matched });
                        })();
                    """.trimIndent()
                    val res = app.adblockManager.executeScriptInTab(target.url, probeJs, 2_000L)
                    if (res.optBoolean("matched", false)) {
                        return DextopMcpServer.ToolExecutionResult.json(
                            JSONObject().put("ok", true).put("matched", true).put("url", target.url)
                        )
                    }
                    delay(250L)
                }
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", false).put("matched", false).put("error", "Timed out waiting for condition"),
                    isError = true
                )
            }

            "browser_screenshot" -> {
                if (host == null) return noUiError()
                val saveToFile = args.optBoolean("saveToFile", false)
                val bmp = captureBitmapSync(host)
                    ?: return DextopMcpServer.ToolExecutionResult.text("Screenshot unavailable", true)
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)
                val bytes = baos.toByteArray()
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

                var savedPath: String? = null
                if (saveToFile) {
                    val dir = File(app.cacheDir, "mcp_screenshots").apply { mkdirs() }
                    val file = File(dir, "dextop-${System.currentTimeMillis()}.png")
                    FileOutputStream(file).use { it.write(bytes) }
                    savedPath = file.absolutePath
                }

                val meta = JSONObject()
                    .put("ok", true)
                    .put("width", bmp.width)
                    .put("height", bmp.height)
                    .put("bytes", bytes.size)
                if (savedPath != null) meta.put("path", savedPath)

                val content = JSONArray()
                    .put(
                        JSONObject()
                            .put("type", "image")
                            .put("data", b64)
                            .put("mimeType", "image/png")
                    )
                    .put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", meta.toString())
                    )
                DextopMcpServer.ToolExecutionResult(content, isError = false)
            }

            "browser_adshield_status" -> {
                val action = args.optString("action", "status")
                val enabled = args.optBoolean("enabled", true)
                val targetUrl = args.optString("url", host?.browserTabManager()?.activeTab()?.url.orEmpty())
                when (action) {
                    "set_global" -> app.adblockManager.setGlobalEnabled(enabled)
                    "set_sponsorblock" -> app.adblockManager.setSponsorBlockEnabled(enabled)
                    "set_indonesian" -> app.adblockManager.setIndonesianEnabled(enabled)
                    "toggle_site" -> if (targetUrl.isNotBlank()) app.adblockManager.toggleSiteAllowlist(targetUrl)
                }
                val snap = app.adblockManager.status.value
                val stats = app.adblockManager.statsForUrl(targetUrl)
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject()
                        .put("ok", true)
                        .put("globalEnabled", snap.globalEnabled)
                        .put("cosmeticEnabled", snap.cosmeticEnabled)
                        .put("indonesianEnabled", snap.indonesianEnabled)
                        .put("sponsorBlockEnabled", snap.sponsorBlockEnabled)
                        .put("totalBlockedSession", snap.totalBlockedSession)
                        .put("siteProtected", AdblockRuleMatcher.isSiteProtected(targetUrl, snap.globalEnabled, snap.allowlistedHosts))
                        .put("siteBlockedCount", stats.count)
                        .put("siteRecentBlocked", JSONArray(stats.recentDomains))
                )
            }

            "browser_extensions_list" -> {
                app.extensionManager.refreshExtensions()
                val arr = JSONArray()
                app.extensionManager.extensions.value.forEach { ext ->
                    val meta = ext.metaData
                    arr.put(
                        JSONObject()
                            .put("id", ext.id)
                            .put("name", meta.name)
                            .put("version", meta.version)
                            .put("enabled", meta.enabled)
                            .put("allowedInPrivateBrowsing", meta.allowedInPrivateBrowsing)
                    )
                }
                DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", true).put("count", arr.length()).put("extensions", arr)
                )
            }

            "workspace_list_dir",
            "workspace_read_file",
            "workspace_edit_file",
            "workspace_write_file",
            "workspace_search_files",
            "workspace_run_command" -> {
                val res = app.geminiMcpBridge.executeWorkspaceTool(name, args)
                DextopMcpServer.ToolExecutionResult.text(res.output, isError = !res.ok)
            }

            "gemini_web_status" -> executeGeminiWebStatus(host, args)

            "gemini_web_prompt" -> executeGeminiWebPrompt(host, args)

            "gemini_web_poll" -> executeGeminiWebPoll(host, args)

            "gemini_web_stop" -> executeGeminiWebStop(host, args)

            else -> DextopMcpServer.ToolExecutionResult.text("Unknown tool: $name", true)
        }
    }

    private suspend fun resolveOrOpenGeminiTab(
        host: Host,
        openIfMissing: Boolean,
        navigateFreshApp: Boolean,
        preferredTabId: String = ""
    ): BrowserTab? {
        val tm = host.browserTabManager()
        val pinned = if (preferredTabId.isNotBlank()) {
            tm.tabs.value.firstOrNull {
                it.id == preferredTabId && !it.isPrivate && isGeminiWebUrl(it.url)
            }
        } else {
            null
        }
        val active = tm.activeTab()
        val existing = pinned ?: if (preferredTabId.isBlank() && active != null && !active.isPrivate && isGeminiWebUrl(active.url)) {
            active
        } else if (preferredTabId.isBlank()) {
            tm.tabs.value.lastOrNull { !it.isPrivate && isGeminiWebUrl(it.url) }
        } else {
            null
        }

        if (existing != null) {
            if (navigateFreshApp && !isFreshGeminiAppUrl(existing.url)) {
                runOnMainSync {
                    tm.selectTab(existing.id)
                    existing.session.loadUri("https://gemini.google.com/app")
                }
                waitForTabLoad(tm, existing.id, 15_000L)
                delay(600L)
            }
            return tm.tabs.value.firstOrNull { it.id == existing.id } ?: existing
        }

        if (!openIfMissing) return null
        val opened = runOnMainSync {
            tm.openNewTab(
                initialUrl = "https://gemini.google.com/app",
                isPrivate = false,
                desktopMode = host.defaultDesktopMode(),
                select = true
            )
        } ?: return null
        waitForTabLoad(tm, opened.id, 20_000L)
        delay(900L)
        return tm.tabs.value.firstOrNull { it.id == opened.id } ?: opened
    }

    private fun isGeminiWebUrl(url: String?): Boolean {
        val u = url?.lowercase().orEmpty()
        return u.startsWith("https://gemini.google.com")
    }

    private fun isFreshGeminiAppUrl(url: String?): Boolean {
        val clean = url?.substringBefore('?')?.trimEnd('/')?.lowercase().orEmpty()
        return clean == "https://gemini.google.com/app" || clean == "https://gemini.google.com"
    }

    private suspend fun executeGeminiWebStatus(
        host: Host?,
        args: JSONObject
    ): DextopMcpServer.ToolExecutionResult {
        if (host == null) return noUiError()
        val openIfMissing = args.optBoolean("openIfMissing", false)
        val preferredTabId = args.optString("tabId", "").trim()
        val tab = resolveOrOpenGeminiTab(
            host = host,
            openIfMissing = openIfMissing,
            navigateFreshApp = false,
            preferredTabId = preferredTabId
        ) ?: return DextopMcpServer.ToolExecutionResult.json(
            JSONObject()
                .put("ok", true)
                .put("tabFound", false)
                .put("loggedIn", false)
                .put("composerReady", false)
                .put("message", "No gemini.google.com tab open in Dextop")
        )

        val statusRes = app.adblockManager.executeScriptInTab(tab.url, GEMINI_SNAPSHOT_JS, 10_000L)
        val resolvedUrl = statusRes.optString("url", tab.url)
        val payload = JSONObject()
            .put("ok", statusRes.optBoolean("ok", true))
            .put("tabFound", true)
            .put("tabId", tab.id)
            .put("url", resolvedUrl)
            .put("isFreshChat", isFreshGeminiAppUrl(resolvedUrl))
            .put("loggedIn", !statusRes.optBoolean("needsSignIn", false))
            .put("composerReady", statusRes.optBoolean("composerReady", false))
            .put("streaming", statusRes.optBoolean("streaming", false))
            .put("responseCount", statusRes.optInt("responseCount", 0))
        return DextopMcpServer.ToolExecutionResult.json(payload)
    }

    private suspend fun executeGeminiWebPrompt(
        host: Host?,
        args: JSONObject
    ): DextopMcpServer.ToolExecutionResult {
        if (host == null) return noUiError()
        val prompt = args.optString("prompt", "")
        if (prompt.isBlank()) {
            return DextopMcpServer.ToolExecutionResult.text("Missing required argument: prompt", true)
        }
        val preferredTabId = args.optString("tabId", "").trim()
        val newChat = args.optBoolean("newChat", false)
        val openIfMissing = args.optBoolean("openIfMissing", true)
        val asyncMode = args.optBoolean("async", false)
        val timeoutMs = args.optLong("timeoutMs", 120_000L).coerceIn(5_000L, 140_000L)

        val tab = resolveOrOpenGeminiTab(
            host = host,
            openIfMissing = openIfMissing,
            navigateFreshApp = newChat,
            preferredTabId = preferredTabId
        ) ?: return DextopMcpServer.ToolExecutionResult.text(
            "Unable to locate or open gemini.google.com in Dextop",
            isError = true
        )

        val startAt = System.currentTimeMillis()
        // Wait briefly for SPA hydration if composer isn't mounted immediately after navigation
        var readyCheck = app.adblockManager.executeScriptInTab(tab.url, GEMINI_SNAPSHOT_JS, 8_000L)
        while (!readyCheck.optBoolean("composerReady", false) &&
            !readyCheck.optBoolean("needsSignIn", false) &&
            System.currentTimeMillis() - startAt < 10_000L
        ) {
            delay(450L)
            readyCheck = app.adblockManager.executeScriptInTab(tab.url, GEMINI_SNAPSHOT_JS, 8_000L)
        }

        if (readyCheck.optBoolean("needsSignIn", false)) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", "Gemini Web requires Google sign-in in Dextop before sending prompts.")
                    .put("url", readyCheck.optString("url", tab.url)),
                isError = true
            )
        }
        if (!readyCheck.optBoolean("composerReady", false)) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", "Gemini Web composer input was not ready on tab ${tab.url}")
                    .put("url", readyCheck.optString("url", tab.url)),
                isError = true
            )
        }

        val submitJs = buildGeminiSubmitJs(prompt)
        val submitRes = app.adblockManager.executeScriptInTab(tab.url, submitJs, 12_000L)
        if (!submitRes.optBoolean("ok", false)) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", submitRes.optString("error", "Failed to submit prompt to Gemini Web")),
                isError = true
            )
        }

        val prevCount = submitRes.optInt("prevResponseCount", 0)
        val prevText = submitRes.optString("prevLastText", "")

        if (asyncMode) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", true)
                    .put("submitted", true)
                    .put("tabId", tab.id)
                    .put("url", readyCheck.optString("url", tab.url))
                    .put("prevResponseCount", prevCount)
                    .put("prevLastText", prevText)
            )
        }

        var latestText = ""
        var sawNewResponse = false
        var stablePolls = 0
        var lastPolledText = ""

        while (System.currentTimeMillis() - startAt < timeoutMs) {
            delay(650L)
            val snap = app.adblockManager.executeScriptInTab(tab.url, GEMINI_SNAPSHOT_JS, 8_000L)
            if (snap.optBoolean("needsSignIn", false)) {
                return DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", false).put("error", "Session redirected to sign-in."),
                    isError = true
                )
            }
            val curCount = snap.optInt("responseCount", 0)
            val curText = snap.optString("text", "")
            val streaming = snap.optBoolean("streaming", false)
            val pageErr = snap.optString("pageError", "").trim()

            if (!streaming && pageErr.isNotEmpty() && !sawNewResponse) {
                return DextopMcpServer.ToolExecutionResult.json(
                    JSONObject().put("ok", false).put("error", "Gemini Web error: $pageErr"),
                    isError = true
                )
            }

            if (curCount > prevCount || (curText.isNotBlank() && curText != prevText)) {
                sawNewResponse = true
            }
            if (sawNewResponse) {
                latestText = curText
                if (!streaming && curText.isNotBlank() && curText == lastPolledText) {
                    stablePolls++
                    if (stablePolls >= 2) {
                        val elapsed = System.currentTimeMillis() - startAt
                        return DextopMcpServer.ToolExecutionResult.json(
                            JSONObject()
                                .put("ok", true)
                                .put("replyText", latestText)
                                .put("url", snap.optString("url", tab.url))
                                .put("tabId", tab.id)
                                .put("streamingComplete", true)
                                .put("elapsedMs", elapsed)
                        )
                    }
                } else {
                    stablePolls = 0
                }
                lastPolledText = curText
            }
        }

        val elapsed = System.currentTimeMillis() - startAt
        return if (latestText.isNotBlank()) {
            DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", true)
                    .put("replyText", latestText)
                    .put("url", tab.url)
                    .put("tabId", tab.id)
                    .put("streamingComplete", false)
                    .put("elapsedMs", elapsed)
            )
        } else {
            DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", "Timed out after ${elapsed}ms waiting for Gemini Web response"),
                isError = true
            )
        }
    }

    private suspend fun executeGeminiWebPoll(
        host: Host?,
        args: JSONObject
    ): DextopMcpServer.ToolExecutionResult {
        if (host == null) return noUiError()
        val preferredTabId = args.optString("tabId", "").trim()
        val tab = resolveOrOpenGeminiTab(
            host = host,
            openIfMissing = false,
            navigateFreshApp = false,
            preferredTabId = preferredTabId
        ) ?: return DextopMcpServer.ToolExecutionResult.json(
            JSONObject()
                .put("ok", false)
                .put("error", "Gemini Web tab not found"),
            isError = true
        )

        val snap = app.adblockManager.executeScriptInTab(tab.url, GEMINI_SNAPSHOT_JS, 8_000L)
        if (snap.optBoolean("needsSignIn", false)) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", "Session redirected to sign-in."),
                isError = true
            )
        }
        val curCount = snap.optInt("responseCount", 0)
        val curText = snap.optString("text", "")
        val streaming = snap.optBoolean("streaming", false)
        val pageError = snap.optString("pageError", "").trim()
        val prevCount = args.optInt("prevResponseCount", -1)
        val prevText = args.optString("prevLastText", "")
        val sawNewResponse = if (prevCount >= 0) {
            curCount > prevCount || (curText.isNotBlank() && curText != prevText)
        } else {
            curText.isNotBlank()
        }
        if (!streaming && pageError.isNotEmpty() && !sawNewResponse) {
            return DextopMcpServer.ToolExecutionResult.json(
                JSONObject()
                    .put("ok", false)
                    .put("error", "Gemini Web error: $pageError"),
                isError = true
            )
        }
        return DextopMcpServer.ToolExecutionResult.json(
            JSONObject()
                .put("ok", true)
                .put("tabId", tab.id)
                .put("url", snap.optString("url", tab.url))
                .put("responseCount", curCount)
                .put("streaming", streaming)
                .put("sawNewResponse", sawNewResponse)
                .put("streamingComplete", sawNewResponse && !streaming && curText.isNotBlank())
                .put("replyText", if (sawNewResponse) curText else "")
                .put("pageError", pageError)
        )
    }

    private suspend fun executeGeminiWebStop(
        host: Host?,
        args: JSONObject
    ): DextopMcpServer.ToolExecutionResult {
        if (host == null) return noUiError()
        val preferredTabId = args.optString("tabId", "").trim()
        val tab = resolveOrOpenGeminiTab(
            host = host,
            openIfMissing = false,
            navigateFreshApp = false,
            preferredTabId = preferredTabId
        ) ?: return DextopMcpServer.ToolExecutionResult.json(
            JSONObject().put("ok", false).put("stopped", false).put("error", "Gemini Web tab not found"),
            isError = true
        )
        val res = app.adblockManager.executeScriptInTab(tab.url, GEMINI_STOP_JS, 5_000L)
        return DextopMcpServer.ToolExecutionResult.json(
            JSONObject()
                .put("ok", res.optBoolean("ok", true))
                .put("stopped", res.optBoolean("stopped", false))
                .put("tabId", tab.id)
                .put("url", tab.url)
        )
    }

    private fun buildGeminiSubmitJs(prompt: String): String {
        val quotedPrompt = JSONObject.quote(prompt)
        return """
            (function () {
              try {
                var blocks = document.querySelectorAll('model-response message-content, model-response .model-response-text, .response-container-content .markdown');
                if (blocks.length === 0) blocks = document.querySelectorAll('model-response');
                var prevResponseCount = blocks.length;
                var prevLastText = prevResponseCount > 0 ? (blocks[prevResponseCount - 1].innerText || '').trim() : '';

                var selectors = [
                  'rich-textarea div.ql-editor[contenteditable="true"]',
                  'rich-textarea [contenteditable="true"]',
                  'div.ql-editor[contenteditable="true"]',
                  'div[role="textbox"][contenteditable="true"]',
                  'textarea[aria-label*="prompt" i]',
                  'textarea'
                ];
                var composer = null;
                for (var i = 0; i < selectors.length; i++) {
                  var el = document.querySelector(selectors[i]);
                  if (el && el.offsetParent !== null) { composer = el; break; }
                }
                if (!composer) return JSON.stringify({ ok: false, error: 'Composer not found on gemini.google.com' });

                var text = $quotedPrompt;
                composer.focus();
                if (composer.tagName === 'TEXTAREA' || composer.tagName === 'INPUT') {
                  var desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(composer), 'value');
                  if (desc && desc.set) desc.set.call(composer, text);
                  else composer.value = text;
                  composer.dispatchEvent(new Event('input', { bubbles: true }));
                  composer.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                  try {
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(composer);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    if (!document.execCommand('insertText', false, text)) {
                      composer.textContent = text;
                    }
                  } catch (e) {
                    composer.textContent = text;
                  }
                  composer.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
                }

                var sendSelectors = [
                  'button.send-button',
                  'button[aria-label*="Send" i]',
                  'button[aria-label*="Kirim" i]',
                  'button[mattooltip*="Send" i]'
                ];
                var sendBtn = null;
                for (var j = 0; j < sendSelectors.length; j++) {
                  var b = document.querySelector(sendSelectors[j]);
                  if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { sendBtn = b; break; }
                }
                if (sendBtn) {
                  sendBtn.click();
                } else {
                  composer.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                }
                return JSON.stringify({ ok: true, prevResponseCount: prevResponseCount, prevLastText: prevLastText });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
              }
            })();
        """.trimIndent()
    }

    companion object {
        private val GEMINI_STOP_JS = """
            (function () {
              try {
                var stopSelectors = [
                  'button[aria-label*="Stop" i]',
                  'button[aria-label*="Hentikan" i]',
                  'button.stop-button',
                  '[data-test-id="stop-button"]'
                ];
                for (var j = 0; j < stopSelectors.length; j++) {
                  var s = document.querySelector(stopSelectors[j]);
                  if (s && s.offsetParent !== null) {
                    s.click();
                    return JSON.stringify({ ok: true, stopped: true });
                  }
                }
                var icon = document.querySelector('mat-icon[fonticon="stop"]');
                if (icon && icon.closest('button')) {
                  icon.closest('button').click();
                  return JSON.stringify({ ok: true, stopped: true });
                }
                return JSON.stringify({ ok: true, stopped: false });
              } catch (e) {
                return JSON.stringify({ ok: false, stopped: false, error: String(e && e.message ? e.message : e) });
              }
            })();
        """.trimIndent()

        private val GEMINI_SNAPSHOT_JS = """
            (function () {
              try {
                var href = String(window.location.href || '');
                var needsSignIn = href.indexOf('accounts.google.com') !== -1 ||
                  Boolean(document.querySelector('a[href*="accounts.google.com/ServiceLogin"]'));

                var compSelectors = [
                  'rich-textarea div.ql-editor[contenteditable="true"]',
                  'rich-textarea [contenteditable="true"]',
                  'div.ql-editor[contenteditable="true"]',
                  'div[role="textbox"][contenteditable="true"]',
                  'textarea[aria-label*="prompt" i]',
                  'textarea'
                ];
                var composerReady = false;
                for (var i = 0; i < compSelectors.length; i++) {
                  var c = document.querySelector(compSelectors[i]);
                  if (c && c.offsetParent !== null) { composerReady = true; break; }
                }

                var stopSelectors = [
                  'button[aria-label*="Stop" i]',
                  'button[aria-label*="Hentikan" i]',
                  'button.stop-button',
                  'mat-icon[fonticon="stop"]',
                  '[data-test-id="stop-button"]'
                ];
                var streaming = false;
                for (var j = 0; j < stopSelectors.length; j++) {
                  var s = document.querySelector(stopSelectors[j]);
                  if (s && s.offsetParent !== null) { streaming = true; break; }
                }

                var blocks = document.querySelectorAll('model-response message-content, model-response .model-response-text, .response-container-content .markdown');
                if (blocks.length === 0) blocks = document.querySelectorAll('model-response');
                var responseCount = blocks.length;
                var text = '';
                if (responseCount > 0) {
                  var clone = blocks[responseCount - 1].cloneNode(true);
                  var junk = clone.querySelectorAll('.code-block-decoration, .code-execution-status, button, [aria-label*="Copy" i], [aria-label*="Salin" i]');
                  for (var k = 0; k < junk.length; k++) {
                    if (junk[k] && junk[k].parentNode) junk[k].parentNode.removeChild(junk[k]);
                  }
                  var pres = clone.querySelectorAll('pre');
                  for (var p = 0; p < pres.length; p++) {
                    var codeEl = pres[p].querySelector('code');
                    var cls = codeEl ? (codeEl.className || '') : (pres[p].className || '');
                    var langMatch = cls.match(/language-([a-zA-Z0-9_+-]+)/);
                    var lang = langMatch ? langMatch[1] : '';
                    var codeBody = codeEl ? (codeEl.textContent || '') : (pres[p].textContent || '');
                    var replacement = document.createTextNode('\n```' + lang + '\n' + codeBody.replace(/\n$/, '') + '\n```\n');
                    pres[p].parentNode.replaceChild(replacement, pres[p]);
                  }
                  text = (clone.innerText || clone.textContent || '').trim();
                }

                var pageError = '';
                var errEl = document.querySelector('.error-message, [data-test-id="error-banner"]');
                if (errEl && errEl.offsetParent !== null) {
                  pageError = (errEl.innerText || errEl.textContent || '').trim().slice(0, 240);
                }

                return JSON.stringify({
                  ok: true,
                  url: href,
                  needsSignIn: needsSignIn && !composerReady,
                  composerReady: composerReady,
                  streaming: streaming,
                  responseCount: responseCount,
                  text: text,
                  pageError: pageError
                });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) });
              }
            })();
        """.trimIndent()
    }

    private fun resolveTab(tabManager: TabManager, tabId: String): BrowserTab? {
        return if (tabId.isNotBlank()) {
            tabManager.tabs.value.firstOrNull { it.id == tabId }
        } else {
            tabManager.activeTab()
        }
    }

    private suspend fun waitForTabLoad(tabManager: TabManager, tabId: String, timeoutMs: Long) {
        val start = System.currentTimeMillis()
        delay(200L)
        while (System.currentTimeMillis() - start < timeoutMs) {
            val t = tabManager.tabs.value.firstOrNull { it.id == tabId } ?: break
            if (!t.isLoading && t.progress >= 100 && t.url.isNotBlank()) {
                break
            }
            delay(200L)
        }
    }

    private fun captureBitmapSync(host: Host): Bitmap? {
        val resultRef = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            val gr = host.captureViewportBitmap()
            if (gr == null) {
                latch.countDown()
            } else {
                gr.accept(
                    { bmp ->
                        resultRef.set(bmp)
                        latch.countDown()
                    },
                    { _ ->
                        latch.countDown()
                    }
                )
            }
        }
        latch.await(8, TimeUnit.SECONDS)
        return resultRef.get()
    }

    private fun <T> runOnMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val ref = AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                ref.set(block())
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return ref.get()
    }

    private fun noUiError(): DextopMcpServer.ToolExecutionResult =
        DextopMcpServer.ToolExecutionResult.text(
            "Dextop Browser UI is not active yet. Bring Dextop to foreground or open it in Samsung DeX.",
            isError = true
        )
}
