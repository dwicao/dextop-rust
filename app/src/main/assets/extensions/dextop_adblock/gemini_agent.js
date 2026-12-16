(function () {
  if (window.__dextopGeminiAgentLoaded) return;
  window.__dextopGeminiAgentLoaded = true;

  const MAX_AUTO_STEPS = 20;
  const READ_ONLY_TOOLS = new Set([
    "workspace_list_dir",
    "workspace_read_file",
    "workspace_search_files",
    "browser_list_tabs",
    "browser_get_page_snapshot",
    "browser_snapshot",
    "browser_read_page",
    "browser_adshield_status",
    "browser_extensions_list",
    "gemini_web_status",
    "gemini_web_poll",
    "var_inspect",
    "phone_device_info",
    "phone_screen_tree",
    "phone_shizuku_ui_dump",
    "phone_shizuku_logcat"
  ]);

  const state = {
    enabled: true,
    autoRunMode: "SAFE_READ",
    toolCount: 0,
    tools: [],
    systemPrompt: "",
    statusMessage: "Initializing Dextop Agent…",
    connected: false,
    collapsed: true,
    autoStepsUsed: 0,
    runningTool: false,
    pendingCall: null,
    executedKeys: new Set(),
    lastObservedText: "",
    stabilityTimer: null
  };

  function isReadOnly(toolName, args) {
    const t = String(toolName || "").trim().toLowerCase();
    if (READ_ONLY_TOOLS.has(t)) return true;
    if (t === "phone_clipboard") {
      return String((args && args.mode) || "").toLowerCase() === "get";
    }
    return false;
  }

  function extractBalancedJsonObject(text, startIndex) {
    if (startIndex >= text.length || text[startIndex] !== "{") return null;
    let depth = 0;
    let inString = false;
    let escaped = false;
    for (let i = startIndex; i < text.length; i++) {
      const ch = text[i];
      if (escaped) {
        escaped = false;
        continue;
      }
      if (inString) {
        if (ch === "\\") escaped = true;
        else if (ch === '"') inString = false;
        continue;
      }
      if (ch === '"') inString = true;
      else if (ch === "{") depth++;
      else if (ch === "}") {
        depth--;
        if (depth === 0) return text.slice(startIndex, i + 1);
      }
    }
    return null;
  }

  function extractToolCalls(text) {
    if (!text) return [];
    const results = [];
    const seenStarts = new Set();
    const openPatterns = [
      /(?:<|&lt;)(?:mcp_call|tool_call)(?:>|&gt;)\s*/gi,
      /```(?:mcp_call|tool_call|mcp)\s*\r?\n/gi
    ];
    for (const re of openPatterns) {
      let m;
      while ((m = re.exec(text)) !== null) {
        const jsonStart = m.index + m[0].length;
        if (seenStarts.has(jsonStart)) continue;
        const jsonStr = extractBalancedJsonObject(text, jsonStart);
        if (!jsonStr) continue;
        try {
          const parsed = JSON.parse(jsonStr);
          const tool = String(parsed.tool || parsed.name || "").trim();
          if (!tool) continue;
          const args = parsed.arguments || parsed.args || {};
          seenStarts.add(jsonStart);
          results.push({ tool, arguments: args, raw: jsonStr });
        } catch (e) {}
      }
    }
    return results;
  }

  function findComposer() {
    const selectors = [
      'rich-textarea div.ql-editor[contenteditable="true"]',
      'rich-textarea [contenteditable="true"]',
      'div.ql-editor[contenteditable="true"]',
      'div[role="textbox"][contenteditable="true"]',
      'textarea[aria-label*="prompt" i]',
      'textarea'
    ];
    for (const sel of selectors) {
      const el = document.querySelector(sel);
      if (el && el.offsetParent !== null) return el;
    }
    return null;
  }

  function findSendButton() {
    const selectors = [
      'button.send-button',
      'button[aria-label*="Send" i]',
      'button[aria-label*="Kirim" i]',
      'button[mattooltip*="Send" i]'
    ];
    for (const sel of selectors) {
      const btn = document.querySelector(sel);
      if (btn && !btn.disabled && btn.getAttribute("aria-disabled") !== "true") {
        return btn;
      }
    }
    return null;
  }

  function isStreamingActive() {
    const stopSelectors = [
      'button[aria-label*="Stop" i]',
      'button[aria-label*="Hentikan" i]',
      'button.stop-button',
      'mat-icon[fonticon="stop"]',
      '[data-test-id="stop-button"]'
    ];
    for (const sel of stopSelectors) {
      const el = document.querySelector(sel);
      if (el && el.offsetParent !== null) return true;
    }
    return false;
  }

  function extractCleanNodeText(node) {
    if (!node) return "";
    try {
      const clone = node.cloneNode(true);
      clone
        .querySelectorAll('.code-block-decoration, .code-execution-status, button, [aria-label*="Copy" i]')
        .forEach((el) => el.remove());
      clone.querySelectorAll("pre").forEach((pre) => {
        const codeEl = pre.querySelector("code");
        const cls = (codeEl && codeEl.className) || pre.className || "";
        const m = cls.match(/language-([a-zA-Z0-9_+-]+)/);
        const lang = m ? m[1] : "";
        const body = ((codeEl && codeEl.textContent) || pre.textContent || "").replace(/\n$/, "");
        pre.replaceWith(document.createTextNode(`\n\`\`\`${lang}\n${body}\n\`\`\`\n`));
      });
      return (clone.innerText || clone.textContent || "").trim();
    } catch (e) {
      return (node.innerText || node.textContent || "").trim();
    }
  }

  function getLatestResponseBlock() {
    const candidates = document.querySelectorAll(
      "model-response message-content, model-response .model-response-text, .response-container-content .markdown"
    );
    if (candidates.length > 0) {
      const last = candidates[candidates.length - 1];
      return { index: candidates.length - 1, text: extractCleanNodeText(last) };
    }
    const turns = document.querySelectorAll("model-response");
    if (turns.length > 0) {
      const last = turns[turns.length - 1];
      return { index: turns.length - 1, text: extractCleanNodeText(last) };
    }
    return null;
  }

  function setComposerText(text) {
    const composer = findComposer();
    if (!composer) return false;
    composer.focus();
    if (composer.tagName === "TEXTAREA" || composer.tagName === "INPUT") {
      composer.value = text;
      composer.dispatchEvent(new Event("input", { bubbles: true }));
      composer.dispatchEvent(new Event("change", { bubbles: true }));
      return true;
    }

    try {
      const sel = window.getSelection();
      const range = document.createRange();
      range.selectNodeContents(composer);
      sel.removeAllRanges();
      sel.addRange(range);
      const inserted = document.execCommand("insertText", false, text);
      if (!inserted) {
        composer.textContent = text;
      }
    } catch (e) {
      composer.textContent = text;
    }
    composer.dispatchEvent(
      new InputEvent("input", { bubbles: true, inputType: "insertText", data: text })
    );
    return true;
  }

  function readComposerText() {
    const composer = findComposer();
    if (!composer) return "";
    if (composer.tagName === "TEXTAREA" || composer.tagName === "INPUT") {
      return (composer.value || "").trim();
    }
    return (composer.innerText || composer.textContent || "").trim();
  }

  function sendComposerPrompt() {
    setTimeout(() => {
      const btn = findSendButton();
      if (btn) {
        btn.click();
      } else {
        const composer = findComposer();
        if (composer) {
          composer.dispatchEvent(
            new KeyboardEvent("keydown", { key: "Enter", code: "Enter", keyCode: 13, bubbles: true })
          );
        }
      }
    }, 180);
  }

  async function refreshAgentState() {
    try {
      const res = await browser.runtime.sendMessage({
        type: "geminiMcpAction",
        action: "getState"
      });
      if (res && res.ok) {
        state.enabled = res.enabled !== false;
        state.autoRunMode = res.autoRunMode || state.autoRunMode;
        state.toolCount = Number(res.toolCount) || 0;
        state.tools = Array.isArray(res.tools) ? res.tools : [];
        state.systemPrompt = res.systemPrompt || "";
        state.connected = Boolean(res.connected);
        state.statusMessage = res.statusMessage || "";
      }
    } catch (e) {
      state.statusMessage = "Bridge unavailable";
    }
    renderHud();
  }

  async function discoverToolsNow() {
    state.statusMessage = "Connecting MCP…";
    renderHud();
    try {
      const res = await browser.runtime.sendMessage({
        type: "geminiMcpAction",
        action: "discoverTools"
      });
      if (res) {
        state.toolCount = Number(res.toolCount) || state.toolCount;
        state.systemPrompt = res.systemPrompt || state.systemPrompt;
        state.statusMessage = res.output || "Updated";
        state.connected = Boolean(res.ok);
      }
    } catch (e) {
      state.statusMessage = "MCP discovery failed";
    }
    renderHud();
  }

  async function runToolBatchAndReply(items) {
    if (state.runningTool || !items || items.length === 0) return;
    state.pendingCall = null;
    state.runningTool = true;
    const blocks = [];

    for (let idx = 0; idx < items.length; idx++) {
      const { call, key } = items[idx];
      state.executedKeys.add(key);
      state.statusMessage = items.length > 1
        ? `Running ${call.tool} (${idx + 1}/${items.length})…`
        : `Running ${call.tool}…`;
      renderHud();

      let resultPayload;
      try {
        resultPayload = await browser.runtime.sendMessage({
          type: "geminiMcpAction",
          action: "callTool",
          tool: call.tool,
          arguments: call.arguments || {}
        });
      } catch (e) {
        resultPayload = { ok: false, output: String(e && e.message ? e.message : e) };
      }

      const ok = Boolean(resultPayload && resultPayload.ok);
      const outText = String((resultPayload && resultPayload.output) || "(empty output)");
      state.statusMessage = `${call.tool}: ${ok ? "OK" : "Error"} (${outText.length} chars)`;
      blocks.push(
        `<mcp_result tool="${call.tool}" ok="${ok}">\n` +
        `${outText}\n` +
        `</mcp_result>`
      );
    }

    state.runningTool = false;
    const replyMessage =
      `${blocks.join("\n")}\n` +
      `Continue toward finishing the user's coding task. Emit the next <mcp_call> if needed, or summarize your completed verified work.`;

    if (setComposerText(replyMessage)) {
      if (state.autoStepsUsed < MAX_AUTO_STEPS) {
        state.autoStepsUsed += 1;
        sendComposerPrompt();
      } else {
        state.statusMessage = `Paused after ${MAX_AUTO_STEPS} auto steps — click Send to continue`;
      }
    }
    renderHud();
  }

  function processLatestResponse() {
    if (!state.enabled || state.runningTool || state.pendingCall) return;
    if (isStreamingActive()) return;

    const latest = getLatestResponseBlock();
    if (!latest || !latest.text) return;

    const calls = extractToolCalls(latest.text);
    if (calls.length === 0) return;

    const unexecuted = [];
    for (let i = 0; i < calls.length; i++) {
      const c = calls[i];
      const key = `${latest.index}:${i}:${c.raw}`;
      if (!state.executedKeys.has(key)) {
        unexecuted.push({ call: c, key });
      }
    }
    if (unexecuted.length === 0) return;

    const first = unexecuted[0];
    const firstShouldAuto =
      state.autoRunMode === "FULL_AUTO" ||
      (state.autoRunMode === "SAFE_READ" && isReadOnly(first.call.tool, first.call.arguments));

    if (firstShouldAuto && state.autoStepsUsed < MAX_AUTO_STEPS) {
      if (isReadOnly(first.call.tool, first.call.arguments)) {
        const readBatch = [];
        for (const item of unexecuted) {
          if (!isReadOnly(item.call.tool, item.call.arguments)) break;
          readBatch.push(item);
        }
        runToolBatchAndReply(readBatch);
      } else {
        runToolBatchAndReply([first]);
      }
    } else {
      state.pendingCall = first;
      state.collapsed = false;
      state.statusMessage = `Awaiting approval: ${first.call.tool}`;
      renderHud();
    }
  }

  let lastCheckAt = 0;
  function scheduleStabilityCheck() {
    const now = Date.now();
    if (now - lastCheckAt < 180) return;
    lastCheckAt = now;
    const latest = getLatestResponseBlock();
    const currentText = latest ? latest.text : "";
    if (currentText !== state.lastObservedText) {
      state.lastObservedText = currentText;
      clearTimeout(state.stabilityTimer);
      state.stabilityTimer = setTimeout(processLatestResponse, 950);
    } else if (!isStreamingActive()) {
      clearTimeout(state.stabilityTimer);
      state.stabilityTimer = setTimeout(processLatestResponse, 450);
    }
  }

  // Shadow DOM HUD
  let shadowRoot = null;

  function ensureHud() {
    if (shadowRoot) return shadowRoot;
    const host = document.createElement("div");
    host.id = "dextop-gemini-agent-host";
    host.style.cssText =
      "position:fixed;bottom:84px;right:16px;z-index:2147483646;font-family:system-ui,-apple-system,sans-serif;";
    shadowRoot = host.attachShadow({ mode: "closed" });
    (document.body || document.documentElement).appendChild(host);
    return shadowRoot;
  }

  function escapeHtml(s) {
    return String(s || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;");
  }

  function renderHud() {
    if (!state.enabled) {
      const existing = document.getElementById("dextop-gemini-agent-host");
      if (existing) existing.style.display = "none";
      return;
    }
    const existing = document.getElementById("dextop-gemini-agent-host");
    if (existing) existing.style.display = "block";

    const root = ensureHud();
    if (state.collapsed && !state.pendingCall && !state.runningTool) {
      root.innerHTML = `
        <style>
          .pill { background:#0f172a; color:#f8fafc; border:1px solid #334155; border-radius:999px;
            padding:7px 12px; font-size:12px; font-weight:600; cursor:pointer; display:flex; align-items:center; gap:6px;
            box-shadow:0 6px 18px rgba(0,0,0,.35); }
          .dot { width:8px; height:8px; border-radius:50%; background:${state.toolCount > 0 ? "#22c55e" : "#f59e0b"}; }
        </style>
        <button class="pill" id="btnExpand"><span class="dot"></span>Dextop Agent (${state.toolCount})</button>
      `;
      root.getElementById("btnExpand").onclick = () => {
        state.collapsed = false;
        renderHud();
      };
      return;
    }

    const pendingHtml = state.pendingCall
      ? `
        <div class="pending">
          <div class="pending-title">Pending tool: <b>${escapeHtml(state.pendingCall.call.tool)}</b></div>
          <pre class="args">${escapeHtml(JSON.stringify(state.pendingCall.call.arguments || {}, null, 2)).slice(0, 320)}</pre>
          <div class="row">
            <button class="btn primary" id="btnApprove">Run Tool</button>
            <button class="btn" id="btnSkip">Skip</button>
          </div>
        </div>
      `
      : "";

    root.innerHTML = `
      <style>
        .card { width:292px; max-width:calc(100vw - 24px); background:#0f172a; color:#f1f5f9;
          border:1px solid #334155; border-radius:14px; padding:11px 12px; font-size:12px;
          box-shadow:0 12px 28px rgba(0,0,0,.45); }
        .hdr { display:flex; justify-content:space-between; align-items:center; margin-bottom:6px; }
        .title { font-weight:700; display:flex; align-items:center; gap:6px; }
        .dot { width:8px; height:8px; border-radius:50%; background:${state.toolCount > 0 ? "#22c55e" : "#f59e0b"}; }
        .status { color:#94a3b8; font-size:11px; margin-bottom:8px; line-height:1.35; word-break:break-word; }
        .row { display:flex; gap:6px; flex-wrap:wrap; margin-top:6px; }
        .btn { background:#1e293b; color:#e2e8f0; border:1px solid #334155; border-radius:8px;
          padding:6px 9px; font-size:11.5px; font-weight:600; cursor:pointer; }
        .btn.primary { background:#2563eb; border-color:#3b82f6; color:#fff; }
        .btn.danger { background:#7f1d1d; border-color:#991b1b; color:#fee2e2; }
        select { background:#1e293b; color:#e2e8f0; border:1px solid #334155; border-radius:8px;
          padding:5px 6px; font-size:11px; flex:1; }
        .pending { background:#1e293b; border:1px solid #475569; border-radius:10px; padding:8px; margin-top:8px; }
        .pending-title { font-size:11.5px; margin-bottom:4px; }
        .args { background:#020617; color:#cbd5e1; padding:6px; border-radius:6px; font-size:10.5px;
          max-height:100px; overflow:auto; margin:4px 0; white-space:pre-wrap; word-break:break-all; }
      </style>
      <div class="card">
        <div class="hdr">
          <div class="title"><span class="dot"></span>Dextop Agent • ${state.toolCount} tools</div>
          <button class="btn" id="btnCollapse">—</button>
        </div>
        <div class="status">${escapeHtml(state.statusMessage)} (steps: ${state.autoStepsUsed}/${MAX_AUTO_STEPS})</div>
        <div class="row">
          <button class="btn primary" id="btnInject">Inject Tools</button>
          <button class="btn" id="btnDiscover">Sync MCP</button>
          <button class="btn danger" id="btnReset">Reset</button>
        </div>
        <div class="row">
          <select id="selMode">
            <option value="ASK_EVERY" ${state.autoRunMode === "ASK_EVERY" ? "selected" : ""}>Ask Every Tool</option>
            <option value="SAFE_READ" ${state.autoRunMode === "SAFE_READ" ? "selected" : ""}>Auto-Run Safe Read</option>
            <option value="FULL_AUTO" ${state.autoRunMode === "FULL_AUTO" ? "selected" : ""}>Full Auto Loop</option>
          </select>
        </div>
        ${pendingHtml}
      </div>
    `;

    root.getElementById("btnCollapse").onclick = () => {
      state.collapsed = true;
      renderHud();
    };
    root.getElementById("btnInject").onclick = async () => {
      await refreshAgentState();
      const existing = readComposerText();
      const merged = existing && !existing.includes("<dextop_agent_system>")
        ? `${state.systemPrompt}\n\nUser request:\n${existing}`
        : state.systemPrompt;
      setComposerText(merged);
      state.autoStepsUsed = 0;
      state.statusMessage = "Tools prompt injected into composer";
      renderHud();
    };
    root.getElementById("btnDiscover").onclick = () => discoverToolsNow();
    root.getElementById("btnReset").onclick = () => {
      state.autoStepsUsed = 0;
      state.pendingCall = null;
      state.runningTool = false;
      state.statusMessage = "Loop counter reset";
      renderHud();
    };
    root.getElementById("selMode").onchange = (ev) => {
      state.autoRunMode = ev.target.value;
      renderHud();
    };

    if (state.pendingCall) {
      root.getElementById("btnApprove").onclick = () => {
        const pending = state.pendingCall;
        if (pending) runToolBatchAndReply([pending]);
      };
      root.getElementById("btnSkip").onclick = () => {
        if (state.pendingCall) {
          state.executedKeys.add(state.pendingCall.key);
          state.pendingCall = null;
          state.statusMessage = "Tool skipped";
          renderHud();
        }
      };
    }
  }

  function startObserver() {
    refreshAgentState();
    const target = document.body || document.documentElement;
    if (!target) return;
    const observer = new MutationObserver(() => scheduleStabilityCheck());
    observer.observe(target, { childList: true, subtree: true, characterData: true });
    setInterval(scheduleStabilityCheck, 1500);
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", startObserver, { once: true });
  } else {
    startObserver();
  }
})();
