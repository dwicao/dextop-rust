/* global DextopDarkEngine */
// Dextop Smart Dark Mode content script (document_start, isolated world).
// Zero filter: invert() — uses OKLab CSS rewriting + multi-signal native dark
// detection + phone theme awareness + one-shot idle contrast safety net.
(function () {
  "use strict";

  const engine = typeof DextopDarkEngine !== "undefined" ? DextopDarkEngine : null;
  if (!engine) return;

  const isTopFrame = (() => {
    try {
      return window === window.top;
    } catch (e) {
      return false;
    }
  })();

  if (!isTopFrame) return;

  const DM_CLASS = "dextop-dm";
  const DM_OFF_CLASS = "dextop-dm-off";
  const HINT_KEY = "__dextop_dm_hint";
  const BASE_STYLE_ID = "dextop-smart-dark-base";
  const DYN_STYLE_ID = "dextop-smart-dark-dyn";
  const EXT_STYLE_ID = "dextop-smart-dark-ext";
  const ORIG_STYLE_ATTR = "data-dextop-orig-style";
  const DM_BG_ATTR = "data-dextop-dm-bg";
  const DM_FG_ATTR = "data-dextop-dm-fg";

  const state = {
    globalPolicy: "AUTO",
    systemIsDark: false,
    siteOverride: "AUTO",
    cachedNativeDark: false,
    detectedTheme: "unknown",
    active: false,
    effectiveState: "AUTO_OFF",
    externalFetched: false,
    lastReportedKey: ""
  };

  const processedStyleNodes = new WeakSet();
  let attrObserver = null;
  let observedRoot = false;
  let observedBody = false;
  let measuringTheme = false;
  let reevalRaf = 0;
  let contrastTimer = 0;
  let dynamicCssChunks = [];
  const host = (window.location.hostname || "").toLowerCase();

  function wantsDarkBeforeDetection() {
    if (state.siteOverride === "OFF") return false;
    if (state.siteOverride === "ON") return true;
    if (state.globalPolicy === "ALWAYS_ON") return true;
    if (state.globalPolicy === "OFF") return false;
    return Boolean(state.systemIsDark);
  }

  function ensureStyleEl(id, css) {
    const parent = document.head || document.documentElement;
    if (!parent) return null;
    let el = document.getElementById(id);
    if (!el) {
      el = document.createElement("style");
      el.id = id;
      parent.appendChild(el);
    }
    if (css !== undefined && el.textContent !== css) {
      el.textContent = css;
    }
    return el;
  }

  function removeStyleEl(id) {
    const el = document.getElementById(id);
    if (el) el.remove();
  }

  function sampleBgColor(el) {
    let cur = el;
    let steps = 0;
    while (cur && cur.nodeType === 1 && steps < 8) {
      let bg = "";
      try {
        bg = getComputedStyle(cur).backgroundColor;
      } catch (e) {
        return null;
      }
      const parsed = engine.parseColor(bg);
      if (parsed && parsed.a >= 0.25) return parsed;
      cur = cur.parentElement;
      steps++;
    }
    return null;
  }

  function hasExplicitDarkAttr(el) {
    if (!el || el.nodeType !== 1) return false;
    const attrs = ["data-theme", "data-color-mode", "data-bs-theme", "theme"];
    for (let i = 0; i < attrs.length; i++) {
      const v = (el.getAttribute(attrs[i]) || "").toLowerCase();
      if (v === "dark" || v === "night" || v === "dim") return true;
    }
    if (el.hasAttribute("dark")) return true;
    const cls = el.classList;
    if (cls && cls.length > 0) {
      for (let i = 0; i < cls.length; i++) {
        if (/^(dark|dark-mode|dark-theme|theme-dark|night|night-mode|is-dark)$/i.test(cls[i])) {
          return true;
        }
      }
    }
    return false;
  }

  function readHint() {
    try {
      return window.sessionStorage ? window.sessionStorage.getItem(HINT_KEY) : null;
    } catch (e) {
      return null;
    }
  }

  function writeHint(val) {
    try {
      if (window.sessionStorage) {
        window.sessionStorage.setItem(HINT_KEY, val);
      }
    } catch (e) {}
  }

  function applySynchronousHint() {
    const root = document.documentElement;
    if (!root) return;
    const hint = readHint();
    if (hint === "1") {
      root.classList.remove(DM_OFF_CLASS);
      root.classList.add(DM_CLASS);
      ensureStyleEl(BASE_STYLE_ID, engine.BASE_DARK_CSS);
      state.active = true;
      state.effectiveState = "FORCE_DARK_ACTIVE";
    } else if (hint === "0") {
      root.classList.add(DM_OFF_CLASS);
      root.classList.remove(DM_CLASS);
    }
  }

  // Apply same-origin hint synchronously at document_start BEFORE any async IPC
  // so clicking internal links on a light site never flashes white for a frame.
  applySynchronousHint();

  function detectSiteTheme() {
    const root = document.documentElement;
    const body = document.body;
    if (!root) return "unknown";

    // Temporarily disable our classes and styles (including background.js prepaint CSS)
    // so we measure the site's TRUE native colors.
    const hadClass = root.classList.contains(DM_CLASS);
    const hadOffClass = root.classList.contains(DM_OFF_CLASS);
    const baseEl = document.getElementById(BASE_STYLE_ID);
    const dynEl = document.getElementById(DYN_STYLE_ID);
    const extEl = document.getElementById(EXT_STYLE_ID);
    const baseWasDisabled = baseEl ? Boolean(baseEl.disabled) : false;
    const dynWasDisabled = dynEl ? Boolean(dynEl.disabled) : false;
    const extWasDisabled = extEl ? Boolean(extEl.disabled) : false;
    if (hadClass) root.classList.remove(DM_CLASS);
    if (!hadOffClass) root.classList.add(DM_OFF_CLASS);
    if (baseEl) baseEl.disabled = true;
    if (dynEl) dynEl.disabled = true;
    if (extEl) extEl.disabled = true;
    measuringTheme = true;

    let backdropColor = null;
    let textLum = null;
    let metaDarkOnly = false;
    let attrDark = false;

    try {
      const meta = document.querySelector('meta[name="color-scheme"]');
      if (meta) {
        const content = (meta.getAttribute("content") || "").toLowerCase().trim();
        if (content === "dark" || content === "only dark") {
          metaDarkOnly = true;
        }
      }

      const ytd = document.querySelector("ytd-app");
      attrDark =
        hasExplicitDarkAttr(root) ||
        hasExplicitDarkAttr(body) ||
        (ytd ? hasExplicitDarkAttr(ytd) : false);

      // O(1) multi-point backdrop sampling (no full DOM walk)
      const candidates = [
        body,
        root,
        document.querySelector("main"),
        document.querySelector('[role="main"]'),
        document.getElementById("root"),
        document.getElementById("app"),
        document.getElementById("__next")
      ];
      for (let i = 0; i < candidates.length; i++) {
        const c = sampleBgColor(candidates[i]);
        if (c) {
          backdropColor = c;
          break;
        }
      }
      if (!backdropColor && typeof document.elementsFromPoint === "function") {
        const vw = window.innerWidth || 0;
        const vh = window.innerHeight || 0;
        if (vw > 0 && vh > 0) {
          const pts = [[vw * 0.5, vh * 0.35], [vw * 0.5, vh * 0.65]];
          for (let p = 0; p < pts.length && !backdropColor; p++) {
            const stack = document.elementsFromPoint(pts[p][0], pts[p][1]) || [];
            for (let s = 0; s < Math.min(stack.length, 5); s++) {
              const el = stack[s];
              if (!el || /^(IMG|VIDEO|CANVAS|SVG|IFRAME)$/i.test(el.tagName)) continue;
              const c = sampleBgColor(el);
              if (c) {
                backdropColor = c;
                break;
              }
            }
          }
        }
      }

      // Cross-check primary foreground text luminance
      const textEls = [
        body,
        document.querySelector("main p, article p, p, h1, h2, a")
      ];
      for (let i = 0; i < textEls.length; i++) {
        const el = textEls[i];
        if (!el) continue;
        const c = engine.parseColor(getComputedStyle(el).color);
        if (c) {
          textLum = engine.relativeLuminance(c);
          break;
        }
      }
    } catch (e) {
      // Leave unknown on error
    } finally {
      if (baseEl) baseEl.disabled = baseWasDisabled;
      if (dynEl) dynEl.disabled = dynWasDisabled;
      if (extEl) extEl.disabled = extWasDisabled;
      if (hadClass) root.classList.add(DM_CLASS);
      if (hadOffClass) {
        root.classList.add(DM_OFF_CLASS);
      } else {
        root.classList.remove(DM_OFF_CLASS);
      }
      // Drain MutationRecords generated by our own class toggle above so
      // attrObserver never triggers an infinite rAF -> detectSiteTheme loop.
      if (attrObserver && typeof attrObserver.takeRecords === "function") {
        try { attrObserver.takeRecords(); } catch (e) {}
      }
      measuringTheme = false;
    }

    const bgLum = backdropColor ? engine.relativeLuminance(backdropColor) : null;

    if (metaDarkOnly && (bgLum === null || bgLum < 0.42)) {
      return "dark";
    }
    if (bgLum !== null && bgLum < 0.25) {
      return "dark";
    }
    if (bgLum !== null && bgLum < 0.38 && textLum !== null && textLum > 0.55) {
      return "dark";
    }
    if (attrDark && (bgLum === null || bgLum < 0.35)) {
      return "dark";
    }
    if (bgLum !== null && bgLum >= 0.50) {
      return "light";
    }
    if (bgLum === null && textLum !== null && textLum < 0.40) {
      return "light";
    }
    return "unknown";
  }

  function processStyleNode(styleEl) {
    if (!styleEl || processedStyleNodes.has(styleEl)) return false;
    if (
      styleEl.id === BASE_STYLE_ID ||
      styleEl.id === DYN_STYLE_ID ||
      styleEl.id === EXT_STYLE_ID ||
      styleEl.id === "dextop-adshield-abp-generic" ||
      styleEl.id === "dextop-adshield-abp-site" ||
      styleEl.id === "dextop-selection-highlight" ||
      styleEl.id === "dextop-anti-fouc" ||
      styleEl.id === "dextop-perf-containment"
    ) {
      return false;
    }
    let text = styleEl.textContent || "";
    if (!text && styleEl.sheet) {
      try {
        const rules = styleEl.sheet.cssRules;
        if (rules && rules.length > 0) {
          const parts = [];
          for (let i = 0; i < rules.length; i++) parts.push(rules[i].cssText);
          text = parts.join("\n");
        }
      } catch (e) {}
    }
    if (!text) return false;
    processedStyleNodes.add(styleEl);
    const transformed = engine.transformStylesheet(text);
    if (transformed) {
      dynamicCssChunks.push(transformed);
      return true;
    }
    return false;
  }

  function transformInlineStyles() {
    const nodes = document.querySelectorAll('[style*="color"], [style*="background"]');
    const cap = Math.min(nodes.length, 400);
    for (let i = 0; i < cap; i++) {
      const el = nodes[i];
      if (!el || el.hasAttribute(ORIG_STYLE_ATTR)) continue;
      if (/^(IMG|VIDEO|CANVAS|SVG|IFRAME)$/i.test(el.tagName)) continue;
      const orig = el.getAttribute("style") || "";
      if (!orig) continue;
      const res = engine.transformInlineStyle(orig);
      if (res.changed) {
        el.setAttribute(ORIG_STYLE_ATTR, orig);
        el.setAttribute("style", res.text);
      }
    }
  }

  function restoreInlineStyles() {
    const nodes = document.querySelectorAll(`[${ORIG_STYLE_ATTR}]`);
    for (let i = 0; i < nodes.length; i++) {
      const el = nodes[i];
      el.setAttribute("style", el.getAttribute(ORIG_STYLE_ATTR) || "");
      el.removeAttribute(ORIG_STYLE_ATTR);
    }
    document.querySelectorAll(`[${DM_BG_ATTR}]`).forEach((el) => el.removeAttribute(DM_BG_ATTR));
    document.querySelectorAll(`[${DM_FG_ATTR}]`).forEach((el) => el.removeAttribute(DM_FG_ATTR));
  }

  function scanAndTransformSameOriginStyles() {
    let added = false;
    const styles = document.querySelectorAll("style");
    for (let i = 0; i < styles.length; i++) {
      if (processStyleNode(styles[i])) added = true;
    }
    // Check accessible same-origin <link> sheets not rewritten in stream
    if (document.styleSheets) {
      for (let i = 0; i < document.styleSheets.length; i++) {
        const sheet = document.styleSheets[i];
        const owner = sheet && sheet.ownerNode;
        if (!owner || owner.tagName !== "LINK" || processedStyleNodes.has(owner)) continue;
        try {
          const rules = sheet.cssRules;
          if (!rules || rules.length === 0) continue;
          processedStyleNodes.add(owner);
          let buf = "";
          for (let r = 0; r < rules.length; r++) {
            buf += rules[r].cssText + "\n";
          }
          const transformed = engine.transformStylesheet(buf);
          if (transformed) {
            dynamicCssChunks.push(transformed);
            added = true;
          }
        } catch (e) {
          // Cross-origin stylesheet — handled by filterResponseData or transformExternalCss.
        }
      }
    }
    if (added && dynamicCssChunks.length > 0) {
      ensureStyleEl(DYN_STYLE_ID, dynamicCssChunks.join("\n"));
    }
  }

  function requestExternalCssFallback() {
    if (state.externalFetched || typeof browser === "undefined" || !browser.runtime) return;
    const links = document.querySelectorAll('link[rel~="stylesheet"][href]');
    const urls = [];
    for (let i = 0; i < links.length && urls.length < 10; i++) {
      const href = links[i].href;
      if (!href || !/^https?:\/\//i.test(href)) continue;
      // Only fetch cross-origin sheets that we couldn't read via cssRules.
      try {
        const u = new URL(href);
        if (u.origin === window.location.origin) continue;
      } catch (e) {
        continue;
      }
      urls.push(href);
    }
    if (urls.length === 0) {
      state.externalFetched = true;
      return;
    }
    state.externalFetched = true;
    browser.runtime
      .sendMessage({
        type: "transformExternalCss",
        urls
      })
      .then((res) => {
        if (!state.active || !res || typeof res.css !== "string" || !res.css) return;
        ensureStyleEl(EXT_STYLE_ID, res.css);
        scheduleContrastSafetyNet();
      })
      .catch(() => {});
  }

  // One-shot idle safety net: catches any visible white card or dark-on-dark
  // invisible text produced by CSS-in-JS, Shadow DOM, or dynamic inline colors.
  function runContrastSafetyNet() {
    if (!state.active || !document.body) return;
    const vh = window.innerHeight || 900;
    const elements = document.body.querySelectorAll(
      "div, section, article, main, aside, header, footer, nav, ul, ol, li, table, tr, th, td, form, p, h1, h2, h3, h4, h5, h6, span, a, label, button, pre, code"
    );
    const limit = Math.min(elements.length, 280);
    for (let i = 0; i < limit; i++) {
      const el = elements[i];
      if (!el || el.nodeType !== 1) continue;
      let rect;
      try {
        rect = el.getBoundingClientRect();
      } catch (e) {
        continue;
      }
      if (rect.width <= 0 || rect.height <= 0 || rect.bottom < 0 || rect.top > vh * 1.5) continue;
      let cs;
      try {
        cs = getComputedStyle(el);
      } catch (e) {
        continue;
      }
      const bg = engine.parseColor(cs.backgroundColor);
      if (bg && bg.a >= 0.6) {
        const bgLum = engine.relativeLuminance(bg);
        if (bgLum > 0.45 && rect.width >= 60 && rect.height >= 24) {
          el.setAttribute(DM_BG_ATTR, "1");
        }
      }
      const fg = engine.parseColor(cs.color);
      if (fg) {
        const effBg = (bg && bg.a >= 0.4 ? bg : sampleBgColor(el)) || { r: 20, g: 23, b: 29, a: 1 };
        const bgLum = engine.relativeLuminance(effBg);
        const fgLum = engine.relativeLuminance(fg);
        // Dark-on-dark invisible text or contrast below WCAG AA floor
        if (bgLum < 0.25 && (fgLum < 0.28 || engine.contrastRatio(fg, effBg) < 3.6)) {
          el.setAttribute(DM_FG_ATTR, "1");
        }
      }
    }
  }

  function scheduleContrastSafetyNet() {
    if (contrastTimer) clearTimeout(contrastTimer);
    const run = () => {
      contrastTimer = 0;
      if (!state.active) return;
      if (typeof requestIdleCallback === "function") {
        requestIdleCallback(runContrastSafetyNet, { timeout: 300 });
      } else {
        runContrastSafetyNet();
      }
    };
    contrastTimer = setTimeout(run, 180);
  }

  function reportState() {
    if (typeof browser === "undefined" || !browser.runtime) return;
    const key = `${state.effectiveState}|${state.detectedTheme}|${host}`;
    if (key === state.lastReportedKey) return;
    state.lastReportedKey = key;
    browser.runtime
      .sendMessage({
        type: "reportDarkModeState",
        host,
        state: state.effectiveState,
        detectedTheme: state.detectedTheme
      })
      .catch(() => {});
  }

  function activateDark() {
    const root = document.documentElement;
    if (!root) return;
    state.active = true;
    state.effectiveState = "FORCE_DARK_ACTIVE";
    writeHint("1");
    ensureStyleEl(BASE_STYLE_ID, engine.BASE_DARK_CSS);
    root.classList.remove(DM_OFF_CLASS);
    root.classList.add(DM_CLASS);
    scanAndTransformSameOriginStyles();
    if (document.body) {
      transformInlineStyles();
      scheduleContrastSafetyNet();
    }
  }

  function deactivateDark(reasonState) {
    state.active = false;
    state.effectiveState = reasonState;
    writeHint("0");
    const root = document.documentElement;
    if (root) {
      root.classList.remove(DM_CLASS);
      root.classList.add(DM_OFF_CLASS);
    }
    removeStyleEl(BASE_STYLE_ID);
    const dyn = document.getElementById(DYN_STYLE_ID);
    if (dyn) dyn.disabled = true;
    const ext = document.getElementById(EXT_STYLE_ID);
    if (ext) ext.disabled = true;
    restoreInlineStyles();
    if (reasonState === "NATIVE_DARK" || reasonState === "USER_OFF") {
      stopRootThemeObserver();
    }
  }

  function evaluate(allowFallbackFetch) {
    const wants = wantsDarkBeforeDetection();
    if (!wants) {
      const detected = state.siteOverride === "OFF" ? state.detectedTheme : detectSiteTheme();
      state.detectedTheme = detected;
      const reason =
        state.siteOverride === "OFF"
          ? "USER_OFF"
          : detected === "dark"
            ? "NATIVE_DARK"
            : "AUTO_OFF";
      deactivateDark(reason);
      reportState();
      return;
    }

    // If not yet parsed (document_start), apply base dark immediately to prevent white flash
    // unless we already know this host has a native dark theme.
    if (document.readyState === "loading" && !document.body) {
      if (state.cachedNativeDark) {
        deactivateDark("NATIVE_DARK");
      } else {
        state.active = true;
        state.effectiveState = "FORCE_DARK_ACTIVE";
        writeHint("1");
        ensureStyleEl(BASE_STYLE_ID, engine.BASE_DARK_CSS);
        if (document.documentElement) {
          document.documentElement.classList.remove(DM_OFF_CLASS);
          document.documentElement.classList.add(DM_CLASS);
        }
      }
      return;
    }

    const detected = detectSiteTheme();
    state.detectedTheme = detected;
    if (detected === "dark") {
      deactivateDark("NATIVE_DARK");
      reportState();
      return;
    }

    // Re-enable previously built dynamic/ext stylesheets if toggling back ON
    const dyn = document.getElementById(DYN_STYLE_ID);
    if (dyn) dyn.disabled = false;
    const ext = document.getElementById(EXT_STYLE_ID);
    if (ext) ext.disabled = false;

    activateDark();
    if (allowFallbackFetch) {
      requestExternalCssFallback();
    }
    reportState();
  }

  function scheduleReeval(allowFallbackFetch) {
    if (reevalRaf) return;
    reevalRaf = requestAnimationFrame(() => {
      reevalRaf = 0;
      evaluate(Boolean(allowFallbackFetch));
    });
  }

  function startRootThemeObserver() {
    if (typeof MutationObserver === "undefined") return;
    if (!attrObserver) {
      attrObserver = new MutationObserver(() => {
        if (measuringTheme) return;
        scheduleReeval(false);
      });
    }
    const opts = {
      attributes: true,
      subtree: false,
      attributeFilter: ["class", "style", "data-theme", "data-color-mode", "data-bs-theme", "dark"]
    };
    if (document.documentElement && !observedRoot) {
      attrObserver.observe(document.documentElement, opts);
      observedRoot = true;
    }
    if (document.body && !observedBody) {
      attrObserver.observe(document.body, opts);
      observedBody = true;
    }
  }

  function stopRootThemeObserver() {
    if (attrObserver) {
      try { attrObserver.disconnect(); } catch (e) {}
      attrObserver = null;
    }
    observedRoot = false;
    observedBody = false;
  }

  function applyConfig(cfg, allowFallbackFetch) {
    if (!cfg || typeof cfg !== "object") return;
    if (typeof cfg.globalPolicy === "string") state.globalPolicy = cfg.globalPolicy;
    if (typeof cfg.systemIsDark === "boolean") state.systemIsDark = cfg.systemIsDark;
    if (typeof cfg.siteOverride === "string") state.siteOverride = cfg.siteOverride;
    if (typeof cfg.cachedNativeDark === "boolean") state.cachedNativeDark = cfg.cachedNativeDark;

    if (wantsDarkBeforeDetection()) {
      startRootThemeObserver();
    } else {
      stopRootThemeObserver();
    }
    evaluate(Boolean(allowFallbackFetch));
  }

  // Listen for live updates from background.js (phone theme flips, URL-bar toggle, settings)
  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    try {
      browser.runtime.onMessage.addListener((msg) => {
        if (!msg || typeof msg !== "object" || msg.type !== "dextopDarkModeConfig") return;
        const wasActive = state.active;
        applyConfig(msg, !wasActive && msg.forceFallbackFetch !== false);
      });
    } catch (e) {}
  }

  // Bootstrap from background.js at document_start
  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
    browser.runtime
      .sendMessage({ type: "getDarkModeConfig", host })
      .then((cfg) => {
        if (!cfg) return;
        applyConfig(cfg, false);
        if (document.readyState === "loading") {
          document.addEventListener("DOMContentLoaded", () => {
            if (wantsDarkBeforeDetection()) startRootThemeObserver();
            evaluate(false);
          }, { once: true });
          window.addEventListener("load", () => {
            if (wantsDarkBeforeDetection()) evaluate(false);
          }, { once: true });
        }
      })
      .catch(() => {});
  }

  // Track bfcache Back/Forward restores and prefers-color-scheme changes
  window.addEventListener("pageshow", (ev) => {
    if (ev && ev.persisted) {
      if (typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
        browser.runtime
          .sendMessage({ type: "getDarkModeConfig", host })
          .then((cfg) => {
            if (cfg) applyConfig(cfg, false);
          })
          .catch(() => {});
      } else {
        evaluate(false);
      }
    } else if (wantsDarkBeforeDetection()) {
      scheduleReeval(false);
    }
  });

  try {
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    if (mq && typeof mq.addEventListener === "function") {
      mq.addEventListener("change", () => scheduleReeval(false));
    }
  } catch (e) {}
})();
