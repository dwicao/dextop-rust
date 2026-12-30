package com.dextop.rust.mcp

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.dextop.rust.DextopApp
import com.dextop.rust.agent.LocalWorkspaceTools
import com.dextop.rust.RustCore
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
import java.util.concurrent.TimeoutException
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

    private val localWorkspaceTools = LocalWorkspaceTools {
        app.getSharedPreferences("dextop_workspace", Context.MODE_PRIVATE)
            .getString("workspace_root", "/sdcard/Projects") ?: "/sdcard/Projects"
    }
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
                      var __fn;
                      try {
                        __fn = new Function(${JSONObject.quote(script)});
                      } catch (syntaxErr) {
                        try {
                          var __exprVal = eval(${JSONObject.quote(script)});
                          return JSON.stringify({ ok: true, value: __exprVal === undefined ? null : __exprVal });
                        } catch (e2) {
                          return JSON.stringify({ ok: false, error: String(e2 && e2.message ? e2.message : e2) });
                        }
                      }
                      try {
                        var __val = __fn();
                        return JSON.stringify({ ok: true, value: __val === undefined ? null : __val });
                      } catch (runErr) {
                        return JSON.stringify({ ok: false, error: String(runErr && runErr.message ? runErr.message : runErr) });
                      }
                    })();
                """.trimIndent()
                val preferActive = target.id == host.browserTabManager().activeTab()?.id
                val res = app.adblockManager.executeScriptInTab(
                    targetUrl = target.url,
                    code = wrapped,
                    preferActive = preferActive,
                    targetIncognito = target.isPrivate
                )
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
                val preferActive = target.id == host.browserTabManager().activeTab()?.id
                val res = app.adblockManager.executeScriptInTab(
                    targetUrl = target.url,
                    code = js,
                    preferActive = preferActive,
                    targetIncognito = target.isPrivate
                )
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_click" -> {
                if (host == null) return noUiError()
                val selector = args.optString("selector", "")
                val text = args.optString("text", "")
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                if (target.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked click on private tab", true)
                }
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
                val preferActive = target.id == host.browserTabManager().activeTab()?.id
                val res = app.adblockManager.executeScriptInTab(
                    targetUrl = target.url,
                    code = js,
                    preferActive = preferActive,
                    targetIncognito = target.isPrivate
                )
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
                if (target.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked input on private tab", true)
                }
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
                val preferActive = target.id == host.browserTabManager().activeTab()?.id
                val res = app.adblockManager.executeScriptInTab(
                    targetUrl = target.url,
                    code = js,
                    preferActive = preferActive,
                    targetIncognito = target.isPrivate
                )
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_scroll" -> {
                if (host == null) return noUiError()
                val x = args.optInt("x", 0)
                val y = args.optInt("y", 500)
                val selector = args.optString("selector", "")
                val target = resolveTab(host.browserTabManager(), args.optString("tabId", ""))
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                if (target.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked scroll on private tab", true)
                }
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
                val preferActive = target.id == host.browserTabManager().activeTab()?.id
                val res = app.adblockManager.executeScriptInTab(
                    targetUrl = target.url,
                    code = js,
                    preferActive = preferActive,
                    targetIncognito = target.isPrivate
                )
                DextopMcpServer.ToolExecutionResult.json(res, isError = !res.optBoolean("ok", false))
            }

            "browser_wait_for" -> {
                if (host == null) return noUiError()
                val selector = args.optString("selector", "")
                val text = args.optString("text", "")
                val requestedTabId = args.optString("tabId", "")
                val timeoutMs = args.optLong("timeoutMs", 10_000L).coerceIn(200L, 30_000L)
                val initialTarget = resolveTab(host.browserTabManager(), requestedTabId)
                    ?: return DextopMcpServer.ToolExecutionResult.text("No active tab", true)
                if (initialTarget.isPrivate) {
                    return DextopMcpServer.ToolExecutionResult.text("Blocked wait on private tab", true)
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val probeJs = """
                    (function () {
                      var sel = ${JSONObject.quote(selector)};
                      var txt = ${JSONObject.quote(text)};
                      var matched = true;
                      if (!sel && !txt) matched = false;
                      if (sel && !document.querySelector(sel)) matched = false;
                      if (txt && !(document.body && (document.body.innerText || '').indexOf(txt) !== -1)) matched = false;
                      return JSON.stringify({ ok: true, matched: matched });
                    })();
                """.trimIndent()
                while (System.currentTimeMillis() < deadline) {
                    val currentTarget = resolveTab(host.browserTabManager(), requestedTabId)
                        ?: return DextopMcpServer.ToolExecutionResult.text("Target tab closed", true)
                    if (currentTarget.isPrivate) {
                        return DextopMcpServer.ToolExecutionResult.text("Blocked wait on private tab", true)
                    }
                    val preferActive = currentTarget.id == host.browserTabManager().activeTab()?.id
                    val res = app.adblockManager.executeScriptInTab(
                        targetUrl = currentTarget.url,
                        code = probeJs,
                        timeoutMs = 2_000L,
                        preferActive = preferActive,
                        targetIncognito = currentTarget.isPrivate
                    )
                    if (res.optBoolean("matched", false)) {
                        return DextopMcpServer.ToolExecutionResult.json(
                            JSONObject().put("ok", true).put("matched", true).put("url", currentTarget.url)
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
                val requestedTabId = args.optString("tabId", "")
                if (requestedTabId.isNotBlank()) {
                    val target = resolveTab(host.browserTabManager(), requestedTabId)
                        ?: return DextopMcpServer.ToolExecutionResult.text("Tab not found: $requestedTabId", true)
                    if (target.isPrivate) {
                        return DextopMcpServer.ToolExecutionResult.text("Blocked screenshot on private tab", true)
                    }
                    if (host.browserTabManager().activeTabId.value != target.id) {
                        runOnMainSync { host.browserTabManager().selectTab(target.id) }
                    }
                }
                val saveToFile = args.optBoolean("saveToFile", false)
                val bmp = captureBitmapSync(host)
                    ?: return DextopMcpServer.ToolExecutionResult.text("Screenshot unavailable", true)
                val width = bmp.width
                val height = bmp.height
                val bytes = try {
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)
                    baos.toByteArray()
                } finally {
                    runCatching { bmp.recycle() }
                }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

                var savedPath: String? = null
                if (saveToFile) {
                    val dir = File(app.cacheDir, "mcp_screenshots").apply { mkdirs() }
                    val file = File(dir, "dextop-${System.currentTimeMillis()}.png")
                    FileOutputStream(file).use { it.write(bytes) }
                    savedPath = file.absolutePath
                    runCatching {
                        dir.listFiles()
                            ?.filter { it.isFile && it.name.endsWith(".png") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.drop(5)
                            ?.forEach { it.delete() }
                    }
                }

                val meta = JSONObject()
                    .put("ok", true)
                    .put("width", width)
                    .put("height", height)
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
                val loaded = kotlinx.coroutines.CompletableDeferred<Unit>()
                app.extensionManager.refreshExtensions { loaded.complete(Unit) }
                kotlinx.coroutines.withTimeoutOrNull(2_000L) { loaded.await() }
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
                val res = localWorkspaceTools.execute(name, args)
                DextopMcpServer.ToolExecutionResult.text(res.output, isError = !res.ok)
            }

            else -> DextopMcpServer.ToolExecutionResult.text("Unknown tool: $name", true)
        }
    }

    private fun resolveTab(tabManager: TabManager, tabId: String): BrowserTab? {
        if (tabId.isNotBlank()) {
            return tabManager.tabs.value.firstOrNull { it.id == tabId }
        }
        return tabManager.activeTab()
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
            try {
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
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        val completed = latch.await(8, TimeUnit.SECONDS)
        if (!completed) return null
        return resultRef.get()
    }

    private fun <T> runOnMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val ref = AtomicReference<T?>(null)
        val errorRef = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                ref.set(block())
            } catch (err: Throwable) {
                errorRef.set(err)
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(5, TimeUnit.SECONDS)
        if (!completed) {
            throw TimeoutException("Timed out waiting for main thread action")
        }
        errorRef.get()?.let { throw it }
        return ref.get()
    }

    private fun noUiError(): DextopMcpServer.ToolExecutionResult =
        DextopMcpServer.ToolExecutionResult.text(
            "Dextop Browser UI is not active yet. Bring Dextop to foreground or open it in Samsung DeX.",
            isError = true
        )
}
