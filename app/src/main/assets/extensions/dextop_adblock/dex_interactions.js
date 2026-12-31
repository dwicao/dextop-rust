// Captures mouse middle-click (wheel click) and Ctrl/Cmd+Click on links to open them in new tabs.
(function () {
  if (window.__dextopInteractionsInstalled) return;
  window.__dextopInteractionsInstalled = true;

  function findLinkFromEvent(ev) {
    if (typeof ev.composedPath === "function") {
      const path = ev.composedPath();
      for (let i = 0; i < path.length; i++) {
        const node = path[i];
        if (
          node &&
          node.nodeType === 1 &&
          (String(node.tagName || "").toUpperCase() === "A" || String(node.tagName || "").toUpperCase() === "AREA") &&
          node.href
        ) {
          return node;
        }
      }
    }
    const target = ev.target;
    if (target && typeof target.closest === "function") {
      return target.closest("a[href], area[href]");
    }
    return null;
  }

  function extractHttpUrl(link) {
    if (!link) return "";
    const href = typeof link.href === "string" ? link.href : (link.href && link.href.baseVal) || "";
    if (!href) return "";
    if (!/^https?:\/\//i.test(href)) return "";
    return href;
  }

  function isEditableTarget(ev) {
    const checkNode = (t) => {
      if (!t || t.nodeType !== 1) return false;
      if (t.isContentEditable) return true;
      const tag = String(t.tagName || "").toUpperCase();
      return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";
    };
    if (ev && typeof ev.composedPath === "function") {
      const path = ev.composedPath();
      for (let i = 0; i < path.length; i++) {
        if (checkNode(path[i])) return true;
      }
    }
    return checkNode(ev && ev.target);
  }

  function openLinkInNewTab(ev) {
    if (!ev || !ev.isTrusted || ev.defaultPrevented || isEditableTarget(ev)) return false;
    const link = findLinkFromEvent(ev);
    const url = extractHttpUrl(link);
    if (!url) return false;
    ev.preventDefault();
    ev.stopPropagation();
    try {
      browser.runtime
        .sendMessage({
          type: "openInNewTab",
          url,
          active: Boolean(ev.shiftKey)
        })
        .catch(() => {});
    } catch (e) {}
    return true;
  }

  // Prevent middle-click autoscroll hijack when middle-clicking directly on a link
  document.addEventListener(
    "mousedown",
    (ev) => {
      if (!ev || !ev.isTrusted || ev.button !== 1 || isEditableTarget(ev)) return;
      const link = findLinkFromEvent(ev);
      if (extractHttpUrl(link)) {
        ev.preventDefault();
      }
    },
    false
  );

  // Mouse wheel click (middle button) in bubble phase so web apps can handle clicks first
  document.addEventListener(
    "auxclick",
    (ev) => {
      if (ev.button === 1) {
        openLinkInNewTab(ev);
      }
    },
    false
  );

  // Ctrl + Left Click (or Meta + Left Click)
  document.addEventListener(
    "click",
    (ev) => {
      if (ev.button === 0 && (ev.ctrlKey || ev.metaKey) && !ev.altKey) {
        openLinkInNewTab(ev);
      }
    },
    false
  );

  // --- Vim-style Link Hints (triggered on demand by Ctrl+Shift+F) -----------
  const HINT_CHARS = "asdfghjkl";
  const HINT_LAYER_ID = "dextop-link-hints-layer";
  let hintsActive = false;
  let hintLayer = null;
  let hintItems = []; // [{ el, badge, label }]
  let hintBuffer = "";

  function generateHintLabels(count) {
    const out = [];
    if (count <= 0) return out;
    const base = HINT_CHARS.length;
    if (count <= base) {
      for (let i = 0; i < count; i++) out.push(HINT_CHARS[i]);
      return out;
    }
    const len = count <= base * base ? 2 : 3;
    for (let i = 0; i < count; i++) {
      let n = i;
      let label = "";
      for (let d = 0; d < len; d++) {
        label = HINT_CHARS[n % base] + label;
        n = Math.floor(n / base);
      }
      out.push(label);
    }
    return out;
  }

  function isElementVisibleInViewport(el) {
    if (!el || typeof el.getBoundingClientRect !== "function") return false;
    const r = el.getBoundingClientRect();
    if (r.width < 4 || r.height < 4) return false;
    const vw = window.innerWidth || document.documentElement.clientWidth || 0;
    const vh = window.innerHeight || document.documentElement.clientHeight || 0;
    return r.bottom >= 0 && r.right >= 0 && r.top <= vh && r.left <= vw;
  }

  function stopHints() {
    if (!hintsActive) return;
    hintsActive = false;
    hintBuffer = "";
    hintItems = [];
    document.removeEventListener("keydown", onHintKeyDown, true);
    window.removeEventListener("scroll", stopHints, true);
    window.removeEventListener("resize", stopHints, true);
    if (hintLayer) {
      hintLayer.remove();
      hintLayer = null;
    }
  }

  function activateHintItem(item, openInBgTab) {
    const el = item.el;
    stopHints();
    if (openInBgTab && el.tagName && String(el.tagName).toUpperCase() === "A") {
      const url = extractHttpUrl(el);
      if (url && typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
        browser.runtime.sendMessage({ type: "openInNewTab", url, active: false }).catch(() => {});
        return;
      }
    }
    try {
      if (typeof el.focus === "function") el.focus();
      if (typeof el.click === "function") el.click();
    } catch (e) {}
  }

  function onHintKeyDown(ev) {
    if (!hintsActive) return;
    if (ev.key === "Escape") {
      ev.preventDefault();
      ev.stopPropagation();
      stopHints();
      return;
    }
    if (ev.key === "Backspace") {
      ev.preventDefault();
      ev.stopPropagation();
      hintBuffer = hintBuffer.slice(0, -1);
      refreshHintBadges();
      return;
    }
    if (ev.ctrlKey || ev.metaKey || ev.altKey) return;
    const ch = String(ev.key || "").toLowerCase();
    if (ch.length !== 1 || HINT_CHARS.indexOf(ch) < 0) {
      stopHints();
      return;
    }
    ev.preventDefault();
    ev.stopPropagation();
    hintBuffer += ch;
    const matches = hintItems.filter((it) => it.label.startsWith(hintBuffer));
    if (matches.length === 0) {
      stopHints();
      return;
    }
    if (matches.length === 1 && matches[0].label === hintBuffer) {
      activateHintItem(matches[0], Boolean(ev.shiftKey));
      return;
    }
    refreshHintBadges();
  }

  function refreshHintBadges() {
    for (let i = 0; i < hintItems.length; i++) {
      const it = hintItems[i];
      if (!it.label.startsWith(hintBuffer)) {
        it.badge.style.display = "none";
      } else {
        it.badge.style.display = "block";
        it.badge.textContent = it.label.slice(hintBuffer.length).toUpperCase();
      }
    }
  }

  function startHints() {
    if (hintsActive) {
      stopHints();
      return;
    }
    const candidates = Array.from(
      document.querySelectorAll(
        "a[href], button:not([disabled]), [role=\"button\"], input:not([type=\"hidden\"]):not([disabled]), select:not([disabled]), summary"
      )
    ).filter(isElementVisibleInViewport).slice(0, 120);
    if (candidates.length === 0) return;

    const labels = generateHintLabels(candidates.length);
    hintLayer = document.createElement("div");
    hintLayer.id = HINT_LAYER_ID;
    hintLayer.style.cssText =
      "position:fixed;inset:0;pointer-events:none;z-index:2147483647;";

    hintItems = [];
    for (let i = 0; i < candidates.length; i++) {
      const el = candidates[i];
      const r = el.getBoundingClientRect();
      const badge = document.createElement("div");
      badge.textContent = labels[i].toUpperCase();
      badge.style.cssText =
        "position:fixed;left:" + Math.max(0, Math.round(r.left)) + "px;" +
        "top:" + Math.max(0, Math.round(r.top)) + "px;" +
        "background:#facc15;color:#0f172a;font:700 10px/1.2 monospace;" +
        "padding:1px 4px;border-radius:3px;border:1px solid #713f12;" +
        "box-shadow:0 1px 4px rgba(0,0,0,0.45);";
      hintLayer.appendChild(badge);
      hintItems.push({ el, badge, label: labels[i] });
    }
    document.documentElement.appendChild(hintLayer);
    hintsActive = true;
    hintBuffer = "";
    document.addEventListener("keydown", onHintKeyDown, true);
    window.addEventListener("scroll", stopHints, true);
    window.addEventListener("resize", stopHints, true);
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    browser.runtime.onMessage.addListener((msg) => {
      if (msg && msg.type === "dextopToggleLinkHints") {
        startHints();
      }
    });
  }

  window.__dextopHintsHelpers = {
    generateHintLabels,
    stopHints,
    isActive: () => hintsActive
  };
})();
