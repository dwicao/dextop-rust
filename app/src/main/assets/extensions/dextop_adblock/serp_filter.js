// Opt-in search result blocker inspired by iorate/ublacklist (MIT).
// Runs at document_idle on Google, DuckDuckGo, Brave Search, and Bing.
// Rules are managed in Dextop Rust (search_filter.rs) and stored outside Private mode.
(function () {
  "use strict";

  const HOST = (window.location.hostname || "").toLowerCase();
  const RESULT_SELECTORS = [
    { match: /(^|\.)google\./, item: "div.g, div.MjjYud > div, div[data-sokoban-container]", link: "a[href^='http']" },
    { match: /(^|\.)duckduckgo\.com$/, item: "article[data-testid='result'], div.result", link: "a[data-testid='result-title-a'], a.result__a, a[href^='http']" },
    { match: /(^|\.)search\.brave\.com$/, item: "div.snippet, div[data-type='web']", link: "a[href^='http']" },
    { match: /(^|\.)bing\.com$/, item: "li.b_algo", link: "h2 a[href^='http'], a[href^='http']" }
  ];

  const engine = RESULT_SELECTORS.find((e) => e.match.test(HOST));
  if (!engine) return;

  const HIDDEN_ATTR = "data-dextop-ubl-hidden";
  const BTN_ATTR = "data-dextop-ubl-btn";
  const STYLE_ID = "dextop-ublacklist-style";
  const BANNER_ID = "dextop-ublacklist-banner";

  let rulesText = "";
  let compiledRules = [];
  let hiddenCount = 0;
  let showHidden = false;

  function ensureStyle() {
    if (document.getElementById(STYLE_ID)) return;
    const style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent = [
      `[${HIDDEN_ATTR}="1"] { display: none !important; }`,
      `[${HIDDEN_ATTR}="reveal"] { opacity: 0.45 !important; outline: 1px dashed #ef4444 !important; }`,
      `.dextop-ubl-hide-btn { font-size: 11px; margin-left: 8px; padding: 1px 6px; border-radius: 4px; border: 1px solid rgba(128,128,128,0.35); background: transparent; color: inherit; opacity: 0.65; cursor: pointer; }`,
      `.dextop-ubl-hide-btn:hover { opacity: 1; }`,
      `#${BANNER_ID} { position: fixed; bottom: 12px; right: 12px; z-index: 2147483640; font: 12px/1.3 system-ui, sans-serif; background: rgba(24,24,27,0.92); color: #f4f4f5; padding: 6px 10px; border-radius: 999px; border: 1px solid rgba(255,255,255,0.16); cursor: pointer; }`
    ].join("\n");
    (document.head || document.documentElement).appendChild(style);
  }

  function escapeRegex(s) {
    return s.replace(/[.+?^${}()|[\]\\]/g, "\\$&");
  }

  function parseRuleLine(line) {
    const t = String(line || "").trim();
    if (!t || t.startsWith("#")) return null;
    const allow = t.startsWith("@");
    const body = allow ? t.slice(1).trim() : t;
    if (!body) return null;
    if (body.startsWith("/") && body.endsWith("/") && body.length > 2) {
      try {
        const re = new RegExp(body.slice(1, -1));
        return { allow, test: (u) => re.test(u) };
      } catch (e) {
        return null;
      }
    }
    if (body.includes("://")) {
      const idx = body.indexOf("://");
      const scheme = body.slice(0, idx).toLowerCase();
      const rest = body.slice(idx + 3);
      const slash = rest.indexOf("/");
      const hostPat = slash >= 0 ? rest.slice(0, slash) : rest;
      const pathPat = slash >= 0 ? rest.slice(slash) : "/*";
      const schemeRe = scheme === "*" ? "https?" : escapeRegex(scheme);
      const hostRe =
        hostPat === "*"
          ? "[^/]+"
          : hostPat.startsWith("*.")
            ? `(?:[^/]+\\.)?${escapeRegex(hostPat.slice(2))}`
            : escapeRegex(hostPat);
      const pathRe = escapeRegex(pathPat).replace(/\*/g, ".*");
      try {
        const re = new RegExp(`^${schemeRe}://${hostRe}(?::\\d+)?${pathRe}$`, "i");
        return { allow, test: (u) => re.test(u) };
      } catch (e) {
        return null;
      }
    }
    const domain = body.replace(/^\*\./, "").replace(/\/+$/, "").toLowerCase();
    if (!domain || !domain.includes(".")) return null;
    return {
      allow,
      test: (_u, h) => h === domain || h.endsWith("." + domain)
    };
  }

  function compileRules(text) {
    return String(text || "")
      .split(/\r?\n/)
      .map(parseRuleLine)
      .filter(Boolean);
  }

  function isBlockedUrl(rawUrl) {
    if (!rawUrl || !compiledRules.length) return false;
    let host = "";
    try {
      host = new URL(rawUrl).hostname.toLowerCase();
    } catch (e) {
      return false;
    }
    let blocked = false;
    for (const r of compiledRules) {
      if (r.test(rawUrl, host)) {
        if (r.allow) return false;
        blocked = true;
      }
    }
    return blocked;
  }

  function updateBanner() {
    let banner = document.getElementById(BANNER_ID);
    if (hiddenCount <= 0) {
      if (banner) banner.remove();
      return;
    }
    if (!banner) {
      banner = document.createElement("button");
      banner.id = BANNER_ID;
      banner.type = "button";
      banner.addEventListener("click", () => {
        showHidden = !showHidden;
        applyFilter();
      });
      (document.body || document.documentElement).appendChild(banner);
    }
    banner.textContent = showHidden
      ? `Hide ${hiddenCount} blocked result${hiddenCount === 1 ? "" : "s"}`
      : `Show ${hiddenCount} blocked result${hiddenCount === 1 ? "" : "s"}`;
  }

  function applyFilter() {
    ensureStyle();
    const items = document.querySelectorAll(engine.item);
    let count = 0;
    items.forEach((el) => {
      const a = el.querySelector(engine.link);
      if (!a || !a.href) return;
      let resultHost = "";
      try {
        resultHost = new URL(a.href).hostname.toLowerCase();
      } catch (e) {
        return;
      }
      if (!resultHost || resultHost === HOST) return;

      if (isBlockedUrl(a.href)) {
        count += 1;
        el.setAttribute(HIDDEN_ATTR, showHidden ? "reveal" : "1");
      } else {
        el.removeAttribute(HIDDEN_ATTR);
      }

      if (!a.getAttribute(BTN_ATTR) && compiledRules.length >= 0 && el.dataset.dextopUblInit !== "1") {
        el.dataset.dextopUblInit = "1";
        a.setAttribute(BTN_ATTR, "1");
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "dextop-ubl-hide-btn";
        btn.textContent = "Hide";
        btn.title = `Block ${resultHost} from search results`;
        btn.addEventListener("click", (ev) => {
          ev.preventDefault();
          ev.stopPropagation();
          const newRule = `*://*.${resultHost}/*`;
          rulesText = (rulesText ? rulesText.trimEnd() + "\n" : "") + newRule;
          compiledRules = compileRules(rulesText);
          applyFilter();
          try {
            browser.runtime.sendMessage({ type: "addSearchFilterRule", rule: newRule }).catch(() => {});
          } catch (e) {}
        });
        if (a.parentElement) a.parentElement.appendChild(btn);
      }
    });
    hiddenCount = count;
    updateBanner();
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
    browser.runtime
      .sendMessage({ type: "getSearchFilterRules" })
      .then((res) => {
        if (!res || res.enabled === false) return;
        rulesText = String(res.rules || "");
        compiledRules = compileRules(rulesText);
        if (compiledRules.length > 0) {
          applyFilter();
        }
      })
      .catch(() => {});
  }
})();
