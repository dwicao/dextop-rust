// Interactive Element Zapper ("Hide Distracting Items") for Dextop Browser.
// Zero listeners or DOM nodes exist until activated via message from native UI.
(function () {
  if (window.__dextopZapperInstalled) return;
  window.__dextopZapperInstalled = true;

  const OUTLINE_ID = "dextop-zapper-outline";
  const BAR_ID = "dextop-zapper-bar";
  const BANNED_SELECTORS = new Set(["*", "html", "body", ":root", "head", "html > body", "html>body"]);
  const HASH_CLASS_RE = /(^[a-f0-9]{8,}$|^css-[a-z0-9]{4,}$|^sc-[a-z0-9]{4,}$|^_[a-zA-Z0-9]{6,}$|\d{5,})/;

  function sanitizeSelector(raw) {
    const s = String(raw || "").trim();
    if (!s || s.length > 256) return null;
    if (/[{};\r\n]/.test(s)) return null;
    if (BANNED_SELECTORS.has(s.toLowerCase())) return null;
    return s;
  }

  function escapeIdent(ident) {
    if (typeof CSS !== "undefined" && typeof CSS.escape === "function") {
      return CSS.escape(ident);
    }
    return String(ident || "").replace(/[^a-zA-Z0-9_-]/g, "\\$&");
  }

  function isZapperUiNode(el) {
    let cur = el;
    while (cur && cur.nodeType === 1) {
      if (cur.id === OUTLINE_ID || cur.id === BAR_ID) return true;
      cur = cur.parentElement;
    }
    return false;
  }

  function buildSelector(el) {
    if (!el || el.nodeType !== 1) return null;
    const tag = String(el.tagName || "").toLowerCase();
    if (!tag || tag === "html" || tag === "body" || tag === "head") return null;

    if (el.id && !HASH_CLASS_RE.test(el.id) && el.id.length <= 48) {
      return sanitizeSelector("#" + escapeIdent(el.id));
    }

    const parts = [];
    let cur = el;
    let depth = 0;
    while (cur && cur.nodeType === 1 && depth < 4) {
      const cTag = String(cur.tagName || "").toLowerCase();
      if (cTag === "html" || cTag === "body") break;

      if (cur.id && !HASH_CLASS_RE.test(cur.id) && cur.id.length <= 48) {
        parts.unshift("#" + escapeIdent(cur.id));
        break;
      }

      let seg = cTag;
      const clsList = Array.from(cur.classList || [])
        .filter((c) => c && c.length <= 36 && !HASH_CLASS_RE.test(c) && !c.startsWith("dextop-"))
        .slice(0, 2);
      if (clsList.length > 0) {
        seg += "." + clsList.map(escapeIdent).join(".");
      } else if (cur.parentElement) {
        const siblings = Array.from(cur.parentElement.children || []).filter(
          (child) => String(child.tagName || "").toLowerCase() === cTag
        );
        if (siblings.length > 1) {
          const idx = siblings.indexOf(cur) + 1;
          if (idx > 0) seg += ":nth-of-type(" + idx + ")";
        }
      }
      parts.unshift(seg);
      cur = cur.parentElement;
      depth++;
    }

    return sanitizeSelector(parts.join(" > "));
  }

  let active = false;
  let selectedEl = null;
  let selectedSelector = null;
  let outlineEl = null;
  let barEl = null;
  let statusEl = null;
  let btnHide = null;
  let btnUndo = null;
  const hiddenStack = []; // [{ el, prevDisplay, prevPriority, selector }]

  function isIncognito() {
    return Boolean(typeof browser !== "undefined" && browser.extension && browser.extension.inIncognitoContext);
  }

  function updateStatusText(text) {
    if (statusEl) statusEl.textContent = text;
  }

  function positionOutline(el) {
    if (!outlineEl) return;
    if (!el || isZapperUiNode(el)) {
      outlineEl.style.display = "none";
      return;
    }
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) {
      outlineEl.style.display = "none";
      return;
    }
    outlineEl.style.display = "block";
    outlineEl.style.top = rect.top + "px";
    outlineEl.style.left = rect.left + "px";
    outlineEl.style.width = rect.width + "px";
    outlineEl.style.height = rect.height + "px";
  }

  function selectTarget(el) {
    if (!el || isZapperUiNode(el)) return;
    const sel = buildSelector(el);
    if (!sel) {
      updateStatusText("Cannot hide root element");
      return;
    }
    selectedEl = el;
    selectedSelector = sel;
    positionOutline(el);
    updateStatusText(sel.length > 34 ? sel.slice(0, 33) + "…" : sel);
    if (btnHide) btnHide.disabled = false;
  }

  function hideSelected() {
    if (!selectedEl || !selectedSelector) return;
    const el = selectedEl;
    const sel = selectedSelector;
    const prevDisplay = el.style.getPropertyValue("display");
    const prevPriority = el.style.getPropertyPriority("display");
    el.style.setProperty("display", "none", "important");
    hiddenStack.push({ el, prevDisplay, prevPriority, selector: sel });
    selectedEl = null;
    selectedSelector = null;
    if (outlineEl) outlineEl.style.display = "none";
    if (btnHide) btnHide.disabled = true;
    if (btnUndo) btnUndo.disabled = false;
    updateStatusText("Hidden · " + hiddenStack.length + (isIncognito() ? " (session)" : ""));

    try {
      browser.runtime
        .sendMessage({
          type: "zapperRuleAdd",
          host: window.location.hostname || "",
          selector: sel,
          persist: !isIncognito()
        })
        .catch(() => {});
    } catch (e) {}
  }

  function undoLast() {
    const item = hiddenStack.pop();
    if (!item) return;
    try {
      if (item.prevDisplay) {
        item.el.style.setProperty("display", item.prevDisplay, item.prevPriority || "");
      } else {
        item.el.style.removeProperty("display");
      }
    } catch (e) {}
    if (btnUndo) btnUndo.disabled = hiddenStack.length === 0;
    updateStatusText("Restored " + (item.selector || "element"));
    try {
      browser.runtime
        .sendMessage({
          type: "zapperRuleUndo",
          host: window.location.hostname || "",
          selector: item.selector,
          persist: !isIncognito()
        })
        .catch(() => {});
    } catch (e) {}
  }

  function resetSite() {
    while (hiddenStack.length > 0) {
      const item = hiddenStack.pop();
      try {
        if (item.prevDisplay) {
          item.el.style.setProperty("display", item.prevDisplay, item.prevPriority || "");
        } else {
          item.el.style.removeProperty("display");
        }
      } catch (e) {}
    }
    if (btnUndo) btnUndo.disabled = true;
    updateStatusText("Reset rules for site");
    try {
      browser.runtime
        .sendMessage({
          type: "zapperRuleReset",
          host: window.location.hostname || "",
          persist: !isIncognito()
        })
        .catch(() => {});
    } catch (e) {}
  }

  function onPointerMove(ev) {
    if (!active || isZapperUiNode(ev.target)) return;
    if (ev.pointerType === "mouse") {
      positionOutline(ev.target);
    }
  }

  function onClickCapture(ev) {
    if (!active) return;
    if (isZapperUiNode(ev.target)) return;
    ev.preventDefault();
    ev.stopPropagation();
    selectTarget(ev.target);
  }

  function onKeyDown(ev) {
    if (!active) return;
    if (ev.key === "Escape") {
      ev.preventDefault();
      stop();
    } else if (ev.key === "Enter" && selectedEl) {
      ev.preventDefault();
      hideSelected();
    } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "z") {
      ev.preventDefault();
      undoLast();
    }
  }

  function onScrollOrResize() {
    if (active && selectedEl) positionOutline(selectedEl);
  }

  function makePillButton(label, primary, onClick) {
    const b = document.createElement("button");
    b.type = "button";
    b.textContent = label;
    b.style.cssText =
      "border:none;border-radius:14px;padding:6px 12px;font:600 12px system-ui,sans-serif;cursor:pointer;" +
      (primary
        ? "background:#ef4444;color:#fff;"
        : "background:rgba(255,255,255,0.14);color:#f8fafc;");
    b.addEventListener("click", (e) => {
      e.preventDefault();
      e.stopPropagation();
      onClick();
    });
    return b;
  }

  function start() {
    if (active) return;
    active = true;
    outlineEl = document.createElement("div");
    outlineEl.id = OUTLINE_ID;
    outlineEl.style.cssText =
      "position:fixed;pointer-events:none;z-index:2147483646;display:none;" +
      "border:2px solid #ef4444;background:rgba(239,68,68,0.16);border-radius:4px;box-sizing:border-box;";
    document.documentElement.appendChild(outlineEl);

    barEl = document.createElement("div");
    barEl.id = BAR_ID;
    barEl.style.cssText =
      "position:fixed;left:50%;bottom:18px;transform:translateX(-50%);z-index:2147483647;" +
      "display:flex;align-items:center;gap:6px;padding:8px 10px;border-radius:20px;" +
      "background:rgba(15,23,42,0.94);color:#f8fafc;border:1px solid rgba(255,255,255,0.16);" +
      "box-shadow:0 8px 28px rgba(0,0,0,0.45);font:500 12px system-ui,sans-serif;max-width:94vw;";

    statusEl = document.createElement("span");
    statusEl.textContent = "Tap an element to hide";
    statusEl.style.cssText =
      "padding:0 6px;max-width:160px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:#cbd5e1;";

    btnHide = makePillButton("Hide", true, hideSelected);
    btnHide.disabled = true;
    btnUndo = makePillButton("Undo", false, undoLast);
    btnUndo.disabled = hiddenStack.length === 0;
    const btnReset = makePillButton("Reset", false, resetSite);
    const btnDone = makePillButton("Done", false, stop);

    barEl.appendChild(statusEl);
    barEl.appendChild(btnHide);
    barEl.appendChild(btnUndo);
    barEl.appendChild(btnReset);
    barEl.appendChild(btnDone);
    document.documentElement.appendChild(barEl);

    document.addEventListener("pointermove", onPointerMove, true);
    document.addEventListener("click", onClickCapture, true);
    document.addEventListener("keydown", onKeyDown, true);
    window.addEventListener("scroll", onScrollOrResize, true);
    window.addEventListener("resize", onScrollOrResize, true);
  }

  function stop() {
    if (!active) return;
    active = false;
    selectedEl = null;
    selectedSelector = null;
    document.removeEventListener("pointermove", onPointerMove, true);
    document.removeEventListener("click", onClickCapture, true);
    document.removeEventListener("keydown", onKeyDown, true);
    window.removeEventListener("scroll", onScrollOrResize, true);
    window.removeEventListener("resize", onScrollOrResize, true);
    if (outlineEl) {
      outlineEl.remove();
      outlineEl = null;
    }
    if (barEl) {
      barEl.remove();
      barEl = null;
    }
    statusEl = null;
    btnHide = null;
    btnUndo = null;
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    browser.runtime.onMessage.addListener((msg) => {
      if (!msg || !msg.type) return;
      if (msg.type === "dextopStartZapper") {
        start();
      } else if (msg.type === "dextopStopZapper") {
        stop();
      }
    });
  }

  window.__dextopZapperHelpers = {
    sanitizeSelector,
    buildSelector,
    start,
    stop,
    isActive: () => active
  };
})();
