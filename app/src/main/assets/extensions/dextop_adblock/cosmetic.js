(function () {
  const ABP_GENERIC_STYLE_ID = "dextop-adshield-abp-generic";
  const ABP_SITE_STYLE_ID = "dextop-adshield-abp-site";
  const BRAVE_DYNAMIC_STYLE_ID = "dextop-brave-cosmetic-dynamic";
  const ANTI_FOUC_STYLE_ID = "dextop-anti-fouc";
  const SELECTION_STYLE_ID = "dextop-selection-highlight";
  const PERF_CONTAINMENT_STYLE_ID = "dextop-perf-containment";

  const isTopFrame = (() => {
    try {
      return window === window.top;
    } catch (e) {
      return false;
    }
  })();

  // Signal Private Browsing synchronously at document_start before any async IPC
  // so MAIN-world noise hooks never emit persistent per-profile noise in PBM.
  if (typeof browser !== "undefined" && browser.extension && browser.extension.inIncognitoContext) {
    try {
      window.dispatchEvent(new CustomEvent("dextop-pbm-disable-noise"));
    } catch (e) {}
  }

  function isLiveChatPath() {
    const p = (window.location.pathname || "").toLowerCase();
    return (
      p === "/live_chat" ||
      p.indexOf("/live_chat/") === 0 ||
      p === "/live_chat_replay" ||
      p.indexOf("/live_chat_replay/") === 0
    );
  }

  // Synchronous baseline containment CSS for heavy chat DOMs (updated/replaced
  // by Rust's perf.extensionConfig once the background answers). Zero JS
  // observers, keeps 100% of chat history intact and searchable while letting
  // Gecko skip layout/paint for thousands of offscreen messages.
  function detectImmediateContainmentCss() {
    const host = (window.location.hostname || "").toLowerCase();
    if (/(^|\.)(gemini\.google\.com|aistudio\.google\.com)$/.test(host)) {
      return (
        "conversation-container,model-response,user-query,.conversation-container," +
        "message-content,[data-test-id=\"conversation-turn\"]{" +
        "content-visibility:auto;contain-intrinsic-size:auto 220px;contain:layout style}" +
        "infinite-scroller,.chat-history{overflow-anchor:auto}"
      );
    }
    if (/(^|\.)(youtube\.com|youtube-nocookie\.com)$/.test(host) && (isLiveChatPath() || isWatchOrLivePage())) {
      return (
        "yt-live-chat-text-message-renderer,yt-live-chat-paid-message-renderer," +
        "yt-live-chat-paid-sticker-renderer,yt-live-chat-membership-item-renderer," +
        "yt-live-chat-legacy-paid-message-renderer,yt-live-chat-mode-change-message-renderer," +
        "yt-live-chat-viewer-engagement-message-renderer{" +
        "content-visibility:auto;contain-intrinsic-size:auto 48px;contain:layout style paint}" +
        "yt-live-chat-item-list-renderer #items{contain:layout style}"
      );
    }
    if (/(^|\.)(chatgpt\.com|chat\.openai\.com|claude\.ai|perplexity\.ai|chat\.deepseek\.com|copilot\.microsoft\.com)$/.test(host)) {
      return (
        "article,[data-testid^=\"conversation-turn-\"],[data-message-id],[data-test-render-count]{" +
        "content-visibility:auto;contain-intrinsic-size:auto 180px;contain:layout style}"
      );
    }
    return "";
  }

  // Anti-FOUC: hide the document synchronously at document_start until the
  // cosmetic state (generic + site CSS) has been injected, so the first paint
  // never flashes unstyled HTML / skeleton placeholders / unhidden ad slots
  // for a split second (the classic uBlock Origin "hnf" technique). The
  // failsafe timer guarantees the page is revealed even if the background
  // never answers.
  let antiFoucRevealed = false;
  let antiFoucTimer = null;

  function revealPage() {
    if (antiFoucRevealed) return;
    antiFoucRevealed = true;
    if (antiFoucTimer !== null) {
      clearTimeout(antiFoucTimer);
      antiFoucTimer = null;
    }
    try {
      const el = document.getElementById(ANTI_FOUC_STYLE_ID);
      if (el) el.remove();
    } catch (e) {}
  }

  function appendEarlyStyle(id, css) {
    const root = document.documentElement;
    if (!root || document.getElementById(id)) return false;
    const style = document.createElement("style");
    style.id = id;
    style.textContent = css;
    root.appendChild(style);
    return true;
  }

  // Only fresh-entry loads get the anti-FOUC hide. For in-site navigations
  // (same-origin referrer: link clicks, Turbo-style full loads within a site)
  // the previous page should stay put until the new one paints — hiding every
  // document caused a visible blank beat on each click-through (1.0.73
  // regression), which is worse than the brief styled-skeleton first paint
  // those navigations produce in ordinary browsers.
  function isFreshEntryNavigation() {
    try {
      if (document.referrer) {
        const refOrigin = new URL(document.referrer).origin;
        if (refOrigin && refOrigin === window.location.origin) return false;
      }
    } catch (e) {}
    return true;
  }

  // Heavy AI chat SPAs must paint immediately: hiding them behind the
  // cosmetic-state round-trip (up to the 2s failsafe) reads as a hang on
  // every fresh load. Same host set as Rust HEAVY_GENERIC_SKIP_HOSTS.
  function isHeavyAiChatHost() {
    const host = (window.location.hostname || "").toLowerCase();
    return /(^|\.)(gemini\.google\.com|aistudio\.google\.com|chatgpt\.com|chat\.openai\.com|claude\.ai|perplexity\.ai|chat\.deepseek\.com|copilot\.microsoft\.com)$/.test(host);
  }

  function installEarlyStyles() {
    try {
      // Strong, theme-independent text-selection highlight: Gecko's default
      // selection wash is nearly invisible on dark/deep-colored pages.
      appendEarlyStyle(
        SELECTION_STYLE_ID,
        "::selection{background:#0067d6!important;color:#ffffff!important;text-shadow:none!important}" +
          "::-moz-selection{background:#0067d6!important;color:#ffffff!important;text-shadow:none!important}"
      );
      const earlyPerfCss = detectImmediateContainmentCss();
      if (earlyPerfCss) {
        appendEarlyStyle(PERF_CONTAINMENT_STYLE_ID, earlyPerfCss);
      }
      // Never hide subframes (e.g. YouTube live-chat iframe, embeds) with anti-FOUC.
      // Heavy AI chat hosts skip the hide entirely (see isHeavyAiChatHost).
      if (!isHeavyAiChatHost() &&
          isTopFrame &&
          isFreshEntryNavigation() &&
          appendEarlyStyle(ANTI_FOUC_STYLE_ID, "html{visibility:hidden!important}")) {
        antiFoucTimer = setTimeout(revealPage, 2000);
      }
    } catch (e) {}
  }

  installEarlyStyles();
  if (!document.documentElement) {
    document.addEventListener("DOMContentLoaded", installEarlyStyles, { once: true });
  }

  let shortsBlockerActive = false;
  let shortsScanTimer = null;
  let shortsObserver = null;

  function syncShortsObserver() {
    if (!shortsBlockerActive || !isTopFrame || !isYoutubePageHost() || isLiveChatPath()) {
      if (shortsObserver) {
        try { shortsObserver.disconnect(); } catch (e) {}
        shortsObserver = null;
      }
      return;
    }
    if (isWatchOrLivePage()) {
      // Never churn a full-document MutationObserver on watch/live pages where
      // live chat mutates constantly.
      if (shortsObserver) {
        try { shortsObserver.disconnect(); } catch (e) {}
        shortsObserver = null;
      }
      return;
    }
    if (!shortsObserver && document.documentElement) {
      try {
        shortsObserver = new MutationObserver(scheduleYoutubeShortsScan);
        shortsObserver.observe(document.documentElement, { childList: true, subtree: true });
      } catch (e) {}
    }
  }

  function isYoutubePageHost() {
    return /(^|\.)(youtube\.com|youtube-nocookie\.com)$/i.test(window.location.hostname || "");
  }

  function isWatchOrLivePage() {
    const p = window.location.pathname || "";
    return p === "/watch" || p === "/live" || p.indexOf("/live/") === 0;
  }

  function hasLiveChatDom() {
    return !!document.querySelector("yt-live-chat-renderer");
  }

  function applyYoutubeShortsProceduralFilters() {
    if (!shortsBlockerActive || !isYoutubePageHost()) return;
    // A livestream watch page mutates constantly (live chat); scanning the
    // whole document for Shorts shelves there burns main-thread time the
    // video player needs. Shorts shelves are not the priority on live pages.
    if (isWatchOrLivePage() && hasLiveChatDom()) return;
    try {
      const shelfCandidates = document.querySelectorAll(
        ".ytGridShelfViewModelHost, .ytd-rich-shelf-renderer, ytd-rich-section-renderer, ytm-rich-section-renderer, .rich-section-content"
      );
      for (const el of shelfCandidates) {
        if (!el || el.dataset.dextopShortsHidden === "1") continue;
        if (el.querySelector('a[href^="/shorts/"]')) {
          el.style.setProperty("display", "none", "important");
          el.dataset.dextopShortsHidden = "1";
          continue;
        }
        const headerEl = el.querySelector("#title-text, #title, .shelf-title, h2");
        if (headerEl && /^\s*Shorts\s*$/i.test(headerEl.textContent || "")) {
          el.style.setProperty("display", "none", "important");
          el.dataset.dextopShortsHidden = "1";
        }
      }

      const tabLabels = document.querySelectorAll(
        "yt-tab-shape.ytTabShapeHostClickable.ytTabShapeHost > .ytTabShapeTab"
      );
      for (const label of tabLabels) {
        if (!label) continue;
        const tabHost = label.closest("yt-tab-shape") || label;
        if (tabHost.dataset.dextopShortsHidden === "1") continue;
        if (!/\bShorts\b/i.test((label.textContent || "").trim())) continue;
        tabHost.style.setProperty("display", "none", "important");
        tabHost.dataset.dextopShortsHidden = "1";
      }
    } catch (e) {}
  }

  function scheduleYoutubeShortsScan() {
    if (!shortsBlockerActive || !isYoutubePageHost()) return;
    clearTimeout(shortsScanTimer);
    // On watch/live pages the DOM churns continuously; coalesce scans to a
    // much slower cadence there instead of re-scanning after every burst.
    const delay = isWatchOrLivePage() ? 1000 : 80;
    shortsScanTimer = setTimeout(applyYoutubeShortsProceduralFilters, delay);
  }

  function parseEventDetail(ev) {
    const raw = ev && ev.detail;
    if (!raw) return null;
    if (typeof raw === "string") {
      try {
        return JSON.parse(raw);
      } catch (e) {
        return null;
      }
    }
    if (typeof raw === "object") return raw;
    return null;
  }

  function dispatchBridgeEvent(name, payload) {
    try {
      // Pass serialized JSON string so Gecko Xray wrappers never block MAIN-world property reads.
      window.dispatchEvent(
        new CustomEvent(name, {
          detail: JSON.stringify(payload)
        })
      );
    } catch (e) {}
  }

  function extractYoutubeVideoId(rawUrl) {
    try {
      const u = new URL(rawUrl || window.location.href);
      if (!/(^|\.)(youtube\.com|youtube-nocookie\.com)$/i.test(u.hostname)) return "";
      const v = u.searchParams.get("v");
      if (v && /^[a-zA-Z0-9_-]{11}$/.test(v)) return v;
      const m = u.pathname.match(/^\/(shorts|embed|live|v)\/([a-zA-Z0-9_-]{11})/);
      if (m) return m[2];
    } catch (e) {}
    return "";
  }

  function injectScriptText(js) {
    try {
      const el = document.createElement("script");
      el.textContent = js;
      const target = document.head || document.documentElement;
      if (!target) return;
      target.appendChild(el);
      el.remove();
    } catch (e) {}
  }

  const seenBraveDynamicSelectors = new Set();
  const MAX_BRAVE_DYNAMIC_SEEN = 8000;

  function appendBraveDynamicCss(css) {
    if (!css) return;
    const deduped = [];
    for (const rawLine of String(css).split("\n")) {
      const line = rawLine.trim();
      if (!line) continue;
      if (seenBraveDynamicSelectors.has(line)) continue;
      if (seenBraveDynamicSelectors.size < MAX_BRAVE_DYNAMIC_SEEN) {
        seenBraveDynamicSelectors.add(line);
      }
      deduped.push(line);
    }
    if (!deduped.length) return;
    const chunk = deduped.join("\n") + "\n";
    const attach = () => {
      let el = document.getElementById(BRAVE_DYNAMIC_STYLE_ID);
      if (!el) {
        const target = document.head || document.documentElement;
        if (!target) return false;
        el = document.createElement("style");
        el.id = BRAVE_DYNAMIC_STYLE_ID;
        target.appendChild(el);
      }
      if (el.textContent.length < 1048576) el.textContent += chunk;
      return true;
    };
    if (!attach()) {
      document.addEventListener("DOMContentLoaded", attach, { once: true });
    }
  }

  let braveObserver = null;

  // Brave dynamic cosmetic contract: feed class/id tokens found on the
  // page (initial scan + mutations) to the engine, inject returned
  // stylesheets. Skipped entirely under generichide (info.generichide).
  function startBraveCosmeticObserver(info) {
    if (braveObserver || !info) return;
    const braveProcedural = Array.isArray(info.proceduralActions) ? info.proceduralActions : [];
    if (braveProcedural.length) applyBraveProcedural(braveProcedural, document);
    if (info.generichide) return;
    const exceptions = Array.isArray(info.exceptions) ? info.exceptions : [];
    const sentClasses = new Set();
    const sentIds = new Set();
    let pendingClasses = new Set();
    let pendingIds = new Set();
    let timer = null;
    let totalSent = 0;
    const MAX_TOTAL = 30000;
    const schedule = () => {
      if (!timer) timer = setTimeout(flush, 200);
    };
    const flush = () => {
      timer = null;
      if (!pendingClasses.size && !pendingIds.size) return;
      const classes = [...pendingClasses].slice(0, 1000);
      const ids = [...pendingIds].slice(0, 1000);
      pendingClasses = new Set([...pendingClasses].slice(classes.length));
      pendingIds = new Set([...pendingIds].slice(ids.length));
      totalSent += classes.length + ids.length;
      for (const c of classes) sentClasses.add(c);
      for (const id of ids) sentIds.add(id);
      try {
        browser.runtime
          .sendMessage({ type: "braveHiddenSelectors", classes, ids, exceptions })
          .then((res) => {
            if (res && res.css) appendBraveDynamicCss(res.css);
          }, () => {});
      } catch (e) {}
      if (pendingClasses.size || pendingIds.size) schedule();
    };
    const collect = (root) => {
      if (totalSent >= MAX_TOTAL || !root || !root.querySelectorAll) return;
      let nodes;
      try {
        nodes = root.querySelectorAll("[class],[id]");
      } catch (e) {
        return;
      }
      const cap = Math.min(nodes.length, 3000);
      for (let i = 0; i < cap; i++) {
        const el = nodes[i];
        if (el.classList) {
          for (const c of el.classList) {
            if (!sentClasses.has(c)) pendingClasses.add(c);
          }
        }
        if (el.id && !sentIds.has(el.id)) pendingIds.add(el.id);
        if (pendingClasses.size + pendingIds.size >= 2000) break;
      }
      if (pendingClasses.size || pendingIds.size) schedule();
    };
    collect(document);
    // Chatty app pages churn classes constantly; one-shot scan only.
    if (isHeavyAiChatHost()) return;
    try {
      braveObserver = new MutationObserver((mutations) => {
        for (const m of mutations) {
          if (m.type === "attributes") {
            const el = m.target;
            if (m.attributeName === "class" && el.classList) {
              for (const c of el.classList) {
                if (!sentClasses.has(c)) pendingClasses.add(c);
              }
            } else if (m.attributeName === "id" && el.id && !sentIds.has(el.id)) {
              pendingIds.add(el.id);
            }
          } else {
            for (const node of m.addedNodes) {
              if (node.nodeType === 1) {
                collect(node);
                if (braveProcedural.length) applyBraveProcedural(braveProcedural, node);
              }
            }
          }
          if (pendingClasses.size + pendingIds.size >= 2000) break;
        }
        if (pendingClasses.size || pendingIds.size) schedule();
      });
      braveObserver.observe(document.documentElement, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ["class", "id"]
      });
    } catch (e) {}
  }

  function parseProceduralRegex(s) {
    if (typeof s !== "string" || s.length < 2 || s[0] !== "/") return null;
    const last = s.lastIndexOf("/");
    if (last <= 0) return null;
    try {
      return new RegExp(s.slice(1, last), s.slice(last + 1).replace(/[^gimsuy]/g, ""));
    } catch (e) {
      return null;
    }
  }

  function applyStyleDeclarations(el, styleText) {
    for (const decl of String(styleText).split(";")) {
      const colon = decl.indexOf(":");
      if (colon < 0) continue;
      const prop = decl.slice(0, colon).trim();
      let val = decl.slice(colon + 1).trim();
      if (!prop || !val) continue;
      let important = false;
      if (val.endsWith("!important")) {
        important = true;
        val = val.slice(0, -10).trim();
      }
      try {
        el.style.setProperty(prop, val, important ? "important" : "");
      } catch (e) {}
    }
  }

  // Minimal Brave procedural-cosmetic executor. Operators arrive as
  // JSON {type, arg} (adjacently tagged, kebab-case) from the engine;
  // unsupported operators (xpath, matches-path) abort that filter.
  function applyProceduralFilter(spec, root) {
    const ops = Array.isArray(spec.selector) ? spec.selector : [];
    let elements = null;
    for (const op of ops) {
      const type = op && op.type;
      const arg = op && "arg" in op ? String(op.arg) : "";
      if (type === "css-selector") {
        elements = [];
        try {
          elements = [...root.querySelectorAll(arg)];
        } catch (e) {
          return;
        }
        try {
          if (root !== document && root.matches && root.matches(arg)) elements.unshift(root);
        } catch (e) {}
      } else if (!elements) {
        return;
      } else if (type === "has-text") {
        const re = parseProceduralRegex(arg);
        elements = elements.filter((el) => {
          const t = el.textContent || "";
          return re ? re.test(t) : t.toLowerCase().includes(arg.toLowerCase());
        });
      } else if (type === "min-text-length") {
        const n = parseInt(arg, 10) || 0;
        elements = elements.filter((el) => (el.textContent || "").trim().length >= n);
      } else if (type === "matches-attr") {
        const eq = arg.indexOf("=");
        if (eq < 0) return;
        const name = arg.slice(0, eq).trim();
        const val = arg.slice(eq + 1).trim();
        const re = parseProceduralRegex(val);
        elements = elements.filter((el) => {
          const v = el.getAttribute(name);
          return v !== null && (re ? re.test(v) : v === val);
        });
      } else if (
        type === "matches-css" ||
        type === "matches-css-before" ||
        type === "matches-css-after"
      ) {
        const colon = arg.indexOf(":");
        if (colon < 0) return;
        const prop = arg.slice(0, colon).trim();
        const val = arg.slice(colon + 1).trim();
        const pseudo =
          type === "matches-css-before" ? "::before" : type === "matches-css-after" ? "::after" : null;
        const re = parseProceduralRegex(val);
        elements = elements.filter((el) => {
          try {
            const v = getComputedStyle(el, pseudo).getPropertyValue(prop);
            return re ? re.test(v) : v === val;
          } catch (e) {
            return false;
          }
        });
      } else if (type === "matches-path") {
        const curPath = (window.location.pathname || "") + (window.location.search || "");
        const re = parseProceduralRegex(arg);
        const ok = re ? re.test(curPath) : curPath.includes(arg);
        if (!ok) return;
      } else if (type === "xpath") {
        if (!elements) return;
        const matched = [];
        const MAX_XPATH_NODES = 200;
        for (const el of elements) {
          try {
            const snap = document.evaluate(
              arg,
              el,
              null,
              typeof XPathResult !== "undefined" ? XPathResult.ORDERED_NODE_SNAPSHOT_TYPE : 7,
              null
            );
            const lim = Math.min(snap.snapshotLength, MAX_XPATH_NODES - matched.length);
            for (let k = 0; k < lim; k++) {
              const node = snap.snapshotItem(k);
              if (node && node.nodeType === 1) matched.push(node);
            }
          } catch (e) {
            return;
          }
          if (matched.length >= MAX_XPATH_NODES) break;
        }
        elements = matched;
      } else if (type === "upward") {
        const isInt = /^\d+$/.test(arg.trim());
        const seen = new Set();
        const up = [];
        if (isInt) {
          const depth = Math.max(1, parseInt(arg, 10) || 1);
          for (const el of elements) {
            let cur = el;
            for (let i = 0; i < depth && cur; i++) cur = cur.parentElement;
            if (cur && !seen.has(cur)) {
              seen.add(cur);
              up.push(cur);
            }
          }
        } else if (arg.trim()) {
          for (const el of elements) {
            try {
              const anc = el.parentElement && el.parentElement.closest
                ? el.parentElement.closest(arg)
                : null;
              if (anc && !seen.has(anc)) {
                seen.add(anc);
                up.push(anc);
              }
            } catch (e) {
              return;
            }
          }
        }
        elements = up;
      } else {
        return;
      }
    }
    if (!elements || !elements.length) return;
    const action = spec.action;
    for (const el of elements) {
      try {
        if (!action) {
          el.style.setProperty("display", "none", "important");
        } else if (action.type === "remove") {
          el.remove();
        } else if (action.type === "style") {
          applyStyleDeclarations(el, String(action.arg || ""));
        } else if (action.type === "remove-attr") {
          el.removeAttribute(String(action.arg || ""));
        } else if (action.type === "remove-class") {
          el.classList.remove(String(action.arg || ""));
        }
      } catch (e) {}
    }
  }

  function applyBraveProcedural(actions, root) {
    if (!Array.isArray(actions) || !actions.length) return;
    for (const raw of actions) {
      let spec;
      try {
        spec = JSON.parse(raw);
      } catch (e) {
        continue;
      }
      try {
        applyProceduralFilter(spec, root);
      } catch (e) {}
    }
  }

  function injectStyle(id, css) {
    const attach = () => {
      if (document.getElementById(id)) return;
      const target = document.head || document.documentElement;
      if (!target) return false;
      const style = document.createElement("style");
      style.id = id;
      style.textContent = css;
      target.appendChild(style);
      return true;
    };
    if (!attach()) {
      document.addEventListener("DOMContentLoaded", attach, { once: true });
    }
  }

  function fetchAndDispatchSponsorBlock(videoId) {
    if (!videoId) return;
    const dispatchFailure = () => {
      dispatchBridgeEvent("dextop-sb-segments", {
        ok: false,
        enabled: true,
        videoId,
        segments: []
      });
    };
    try {
      browser.runtime
        .sendMessage({
          type: "fetchSponsorBlock",
          videoId,
          host: window.location.hostname || ""
        })
        .then((res) => {
          if (res && typeof res === "object") {
            dispatchBridgeEvent("dextop-sb-segments", res);
          } else {
            dispatchFailure();
          }
        })
        .catch(dispatchFailure);
    } catch (e) {
      dispatchFailure();
    }
  }

  window.addEventListener("dextop-yt-ad-blocked", (ev) => {
    const detail = parseEventDetail(ev);
    try {
      browser.runtime
        .sendMessage({
          type: "scriptletBlocked",
          pageHost: window.location.hostname || "",
          blockedHost: (detail && detail.host) || "youtube-ad-scriptlet"
        })
        .catch(() => {});
    } catch (e) {}
  });

  window.addEventListener("dextop-sb-fetch", (ev) => {
    const detail = parseEventDetail(ev);
    const videoId = detail && detail.videoId;
    if (!videoId) return;
    fetchAndDispatchSponsorBlock(videoId);
  });

  window.addEventListener("dextop-ryd-fetch", (ev) => {
    const detail = parseEventDetail(ev);
    const videoId = detail && detail.videoId;
    if (!videoId) return;
    try {
      browser.runtime
        .sendMessage({ type: "fetchRydVotes", videoId })
        .then((res) => {
          if (res && typeof res === "object") {
            dispatchBridgeEvent("dextop-ryd-result", Object.assign({ videoId }, res));
          }
        })
        .catch(() => {});
    } catch (e) {}
  });

  window.addEventListener("dextop-dearrow-fetch", (ev) => {
    const detail = parseEventDetail(ev);
    const videoId = detail && detail.videoId;
    if (!videoId) return;
    try {
      browser.runtime
        .sendMessage({ type: "fetchDeArrow", videoId })
        .then((res) => {
          if (res && typeof res === "object") {
            dispatchBridgeEvent("dextop-dearrow-result", Object.assign({ videoId }, res));
          }
        })
        .catch(() => {});
    } catch (e) {}
  });

  window.addEventListener("dextop-fp-blocked", (ev) => {
    const detail = parseEventDetail(ev);
    try {
      browser.runtime
        .sendMessage({
          type: "fingerprintingBlocked",
          pageHost: window.location.hostname || "",
          vector: (detail && detail.vector) || "fp-shield"
        })
        .catch(() => {});
    } catch (e) {}
  });

  let debugLoggingEnabled = null;
  const pendingDebugEvents = [];
  const debugHost = window.location.hostname || "";

  function sendIsolatedWebDebug(category, message) {
    try {
      browser.runtime
        .sendMessage({
          type: "webDebugEvent",
          category: String(category || "JS"),
          message: String(message || "").slice(0, 1200)
        })
        .catch(() => {});
    } catch (e) {}
  }

  function emitIsolatedWebDebug(category, message) {
    if (debugLoggingEnabled === false) return;
    const formatted = `[${debugHost}${isTopFrame ? "" : ":frame"}] ${String(message || "").slice(0, 1000)}`;
    if (debugLoggingEnabled === null) {
      if (pendingDebugEvents.length < 30) {
        pendingDebugEvents.push({ category, message: formatted });
      }
      return;
    }
    sendIsolatedWebDebug(category, formatted);
  }

  document.addEventListener("securitypolicyviolation", (ev) => {
    emitIsolatedWebDebug(
      "CSP",
      `directive=${ev.violatedDirective} blocked=${ev.blockedURI} src=${ev.sourceFile}:${ev.lineNumber}`
    );
  });

  window.addEventListener("error", (ev) => {
    emitIsolatedWebDebug("JS_ERR", `${ev.message || "error"} @ ${ev.filename || ""}:${ev.lineno || 0}`);
  });

  window.addEventListener("unhandledrejection", (ev) => {
    if (debugLoggingEnabled === false) return;
    let reasonText = "unknown";
    try {
      const r = ev && ev.reason;
      if (r instanceof Error) reasonText = `${r.name}: ${r.message}`;
      else if (typeof r === "string") reasonText = r;
      else reasonText = JSON.stringify(r);
    } catch (e) {
      reasonText = String(ev && ev.reason);
    }
    emitIsolatedWebDebug("PROMISE_REJ", String(reasonText || "").slice(0, 500));
  });

  window.addEventListener("dextop-web-debug", (ev) => {
    const detail = parseEventDetail(ev);
    if (!detail || !detail.message) return;
    try {
      browser.runtime
        .sendMessage({
          type: "webDebugEvent",
          category: String(detail.category || "JS"),
          message: String(detail.message || "")
        })
        .catch(() => {});
    } catch (e) {}
  });

  try {
    browser.runtime
      .sendMessage({
        type: "getCosmeticState",
        host: window.location.hostname || "",
        pathname: window.location.pathname || "",
        isTopFrame
      })
      .then((res) => {
        debugLoggingEnabled = Boolean(res && res.debugLoggingEnabled);
        if (debugLoggingEnabled) {
          for (const item of pendingDebugEvents) {
            sendIsolatedWebDebug(item.category, item.message);
          }
        }
        pendingDebugEvents.length = 0;
        if (res && res.containmentCss) {
          const existingPerf = document.getElementById(PERF_CONTAINMENT_STYLE_ID);
          if (existingPerf) {
            if (existingPerf.textContent !== res.containmentCss) {
              existingPerf.textContent = res.containmentCss;
            }
          } else {
            injectStyle(PERF_CONTAINMENT_STYLE_ID, res.containmentCss);
          }
        }
        if (res && res.active) {
          const brave = res.braveCosmetic;
          if (brave && brave.enabled) {
            if (brave.hideCss) {
              injectStyle(ABP_SITE_STYLE_ID, brave.hideCss);
            }
            if (brave.injectedScript) {
              // Register CSP-bypassing MAIN-world scriptlet for subsequent document_start loads
              // on this host, plus attempt immediate injection for the current document.
              try {
                browser.runtime
                  .sendMessage({
                    type: "registerBraveScriptlet",
                    host: window.location.hostname || "",
                    code: brave.injectedScript
                  })
                  .catch(() => {});
              } catch (e) {}
              injectScriptText(brave.injectedScript);
            }
            startBraveCosmeticObserver(brave);
          } else {
            if (res.genericCss) {
              injectStyle(ABP_GENERIC_STYLE_ID, res.genericCss);
            }
            if (res.siteCss) {
              injectStyle(ABP_SITE_STYLE_ID, res.siteCss);
            }
          }
        }
        // Cosmetic CSS is now in place (or none was needed): reveal in the
        // same task so the first visible paint is already filtered/styled.
        revealPage();
        if (res && res.blockYoutubeShorts && isTopFrame && isYoutubePageHost() && !isLiveChatPath()) {
          shortsBlockerActive = true;
          applyYoutubeShortsProceduralFilters();
          const onYtNavigate = () => {
            syncShortsObserver();
            scheduleYoutubeShortsScan();
          };
          window.addEventListener("yt-navigate-finish", onYtNavigate);
          document.addEventListener("DOMContentLoaded", onYtNavigate, { once: true });
          syncShortsObserver();
        }
        if (typeof browser !== "undefined" && browser.extension && browser.extension.inIncognitoContext) {
          try {
            window.dispatchEvent(new CustomEvent("dextop-pbm-disable-noise"));
          } catch (e) {}
        }
        const enabled = Boolean(res && res.enabled !== false);
        const sponsorBlockEnabled = enabled && !(res && res.sponsorBlockEnabled === false);
        dispatchBridgeEvent("dextop-adshield-state", {
          enabled,
          sponsorBlockEnabled,
          sponsorBlockCategories: (res && res.sponsorBlockCategories) || []
        });
        dispatchBridgeEvent("dextop-privacy-state", {
          stealthMode: !(res && res.stealthMode === false),
          fingerprintingMode: enabled ? ((res && res.fingerprintingMode) || "STANDARD") : "OFF",
          preventLanguageFingerprinting: enabled && !(res && res.preventLanguageFingerprinting === false),
          reducedLanguageTag: (res && res.reducedLanguageTag) || ""
        });
        if (!enabled) return;
        if (enabled && sponsorBlockEnabled) {
          const initialVid = extractYoutubeVideoId(window.location.href);
          if (initialVid) {
            fetchAndDispatchSponsorBlock(initialVid);
          }
        }
      })
      .catch(() => {
        revealPage();
      });
  } catch (e) {
    // Extension context unavailable: never leave the page hidden.
    revealPage();
  }

  let lastReportedFavicon = "";
  let faviconTimer = null;

  function extractBestFaviconUrl() {
    if (!window.location || !/^https?:$/i.test(window.location.protocol)) return "";
    const links = Array.from(
      document.querySelectorAll(
        'link[rel~="icon"], link[rel="shortcut icon"], link[rel="apple-touch-icon"]'
      )
    );
    let bestHref = "";
    let bestScore = -1;
    for (const link of links) {
      const href = link && link.href;
      if (!href) continue;
      const cleanPath = href.split("?")[0].toLowerCase();
      if (cleanPath.endsWith(".svg") || href.startsWith("data:image/svg")) continue;
      if (href.startsWith("data:") && href.length > 16384) continue;
      let score = 10;
      const rel = (link.getAttribute("rel") || "").toLowerCase();
      if (rel.includes("icon") && !rel.includes("apple")) score += 20;
      if (cleanPath.endsWith(".png") || href.startsWith("data:image/png")) score += 15;
      const sizes = link.getAttribute("sizes") || "";
      const sizeMatches = sizes.matchAll(/(\d+)\s*x\s*(\d+)/gi);
      let bestPxBonus = 0;
      for (const m of sizeMatches) {
        const px = Number(m[1]) || 0;
        const bonus = px >= 32 && px <= 128 ? 25 : 5;
        if (bonus > bestPxBonus) bestPxBonus = bonus;
      }
      score += bestPxBonus;
      if (score > bestScore) {
        bestScore = score;
        bestHref = href;
      }
    }
    return bestHref || `${window.location.origin}/favicon.ico`;
  }

  function scheduleFaviconReport() {
    if (window !== window.top) return;
    clearTimeout(faviconTimer);
    faviconTimer = setTimeout(() => {
      try {
        const iconUrl = extractBestFaviconUrl();
        const pageUrl = window.location.href || "";
        const sig = `${pageUrl}|${iconUrl}`;
        if (!iconUrl || sig === lastReportedFavicon) return;
        lastReportedFavicon = sig;
        browser.runtime
          .sendMessage({ type: "reportFavicon", pageUrl, iconUrl })
          .catch(() => {});
      } catch (e) {}
    }, 180);
  }

  if (window === window.top) {
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", scheduleFaviconReport, { once: true });
    } else {
      scheduleFaviconReport();
    }
    window.addEventListener("load", scheduleFaviconReport, { once: true });
    window.addEventListener("yt-navigate-finish", scheduleFaviconReport);
    try {
      const attachHeadObserver = () => {
        if (!document.head) return false;
        const iconObserver = new MutationObserver(() => {
          scheduleFaviconReport();
        });
        iconObserver.observe(document.head, { childList: true });
        window.addEventListener("pagehide", (ev) => {
          if (!ev || !ev.persisted) {
            try {
              iconObserver.disconnect();
            } catch (e) {}
          }
        });
        return true;
      };
      if (!attachHeadObserver() && document.documentElement) {
        const waitHead = new MutationObserver(() => {
          if (attachHeadObserver()) {
            waitHead.disconnect();
          }
        });
        waitHead.observe(document.documentElement, { childList: true });
      }
    } catch (e) {}
  }

  // --- Universal Video-Only PiP Isolator + Live Video Dimensions -----------
  // Reports real <video> dimensions to native (even before fullscreen) so
  // auto-PiP gets the exact aspect ratio for inline YouTube/web videos, and
  // isolates the active <video> edge-to-edge on #000 while Android PiP is active.
  const PIP_STYLE_ID = "dextop-pip-video-style";
  let lastReportedVideoDims = "";
  let pipModeActive = false;

  function pickBestPipVideo() {
    const videos = Array.from(document.querySelectorAll("video"));
    if (videos.length === 0) return null;
    let best = null;
    let bestScore = -1;
    for (const v of videos) {
      const vw = Number(v.videoWidth) || 0;
      const vh = Number(v.videoHeight) || 0;
      if (vw <= 0 || vh <= 0) continue;
      const rect = v.getBoundingClientRect();
      const area = Math.max(rect.width * rect.height, 1);
      const playingBonus = !v.paused && !v.ended ? 1e9 : 0;
      const readyBonus = v.readyState >= 2 ? 1e6 : 0;
      const score = playingBonus + readyBonus + area;
      if (score > bestScore) {
        bestScore = score;
        best = v;
      }
    }
    return best;
  }

  function clearPipIsolation() {
    try {
      const style = document.getElementById(PIP_STYLE_ID);
      if (style) style.remove();
      document.querySelectorAll("[data-dextop-pip-video]").forEach((el) => {
        el.removeAttribute("data-dextop-pip-video");
      });
      document.querySelectorAll("[data-dextop-pip-ancestor]").forEach((el) => {
        el.removeAttribute("data-dextop-pip-ancestor");
      });
    } catch (e) {}
  }

  function applyPipIsolationToElement(targetEl) {
    if (!targetEl) return;
    clearPipIsolation();
    try {
      targetEl.setAttribute("data-dextop-pip-video", "1");
      let p = targetEl.parentElement;
      while (p && p !== document.documentElement) {
        p.setAttribute("data-dextop-pip-ancestor", "1");
        p = p.parentElement;
      }
      const style = document.createElement("style");
      style.id = PIP_STYLE_ID;
      style.textContent = [
        "html, body {",
        "  background: #000 !important;",
        "  overflow: hidden !important;",
        "  margin: 0 !important;",
        "  padding: 0 !important;",
        "  width: 100vw !important;",
        "  height: 100vh !important;",
        "}",
        "body * { visibility: hidden !important; }",
        "[data-dextop-pip-ancestor=\"1\"] {",
        "  visibility: visible !important;",
        "  background: transparent !important;",
        "  transform: none !important;",
        "  filter: none !important;",
        "  perspective: none !important;",
        "  contain: none !important;",
        "  overflow: visible !important;",
        "  clip-path: none !important;",
        "  mask: none !important;",
        "  content-visibility: visible !important;",
        "  z-index: 2147483646 !important;",
        "}",
        "[data-dextop-pip-video=\"1\"] {",
        "  visibility: visible !important;",
        "  position: fixed !important;",
        "  inset: 0 !important;",
        "  top: 0 !important;",
        "  left: 0 !important;",
        "  right: 0 !important;",
        "  bottom: 0 !important;",
        "  width: 100vw !important;",
        "  height: 100vh !important;",
        "  max-width: none !important;",
        "  max-height: none !important;",
        "  min-width: 0 !important;",
        "  min-height: 0 !important;",
        "  margin: 0 !important;",
        "  padding: 0 !important;",
        "  border: 0 !important;",
        "  border-radius: 0 !important;",
        "  outline: 0 !important;",
        "  object-fit: contain !important;",
        "  background: #000 !important;",
        "  opacity: 1 !important;",
        "  transform: none !important;",
        "  z-index: 2147483647 !important;",
        "}"
      ].join("\n");
      (document.head || document.documentElement).appendChild(style);
    } catch (e) {}
  }

  function applyPipState(active) {
    pipModeActive = Boolean(active);
    try {
      window.dispatchEvent(
        new CustomEvent("dextop-pip-state", {
          detail: JSON.stringify({ active: pipModeActive, debug: Boolean(debugLoggingEnabled) })
        })
      );
    } catch (e) {}
    if (!pipModeActive) {
      clearPipIsolation();
      return;
    }
    if (isLiveChatPath()) return;
    const video = pickBestPipVideo();
    if (!video) return;
    applyPipIsolationToElement(video);
    if (!isTopFrame) {
      try {
        window.parent.postMessage({ __dextopPipFrame: true }, "*");
      } catch (e) {}
    }
  }

  function reportVideoDims(v) {
    if (!v || v.tagName !== "VIDEO") return;
    const w = Number(v.videoWidth) || 0;
    const h = Number(v.videoHeight) || 0;
    if (w <= 0 || h <= 0) return;
    const sig = `${w}x${h}`;
    if (sig === lastReportedVideoDims) return;
    lastReportedVideoDims = sig;
    try {
      browser.runtime
        .sendMessage({ type: "videoDimensions", width: w, height: h })
        .catch(() => {});
    } catch (e) {}
  }

  if (!isLiveChatPath()) {
    const onVideoEvent = (ev) => {
      const target = ev && ev.target;
      if (!target || target.tagName !== "VIDEO") return;
      if (ev.type === "playing" || !target.paused) {
        reportVideoDims(target);
        if (pipModeActive) {
          applyPipState(true);
        }
      }
    };
    document.addEventListener("playing", onVideoEvent, true);
    document.addEventListener("loadedmetadata", onVideoEvent, true);
    document.addEventListener("resize", onVideoEvent, true);

    window.addEventListener("pagehide", (ev) => {
      if (!ev || !ev.persisted) {
        clearPipIsolation();
      }
    });

    window.addEventListener("message", (ev) => {
      if (!pipModeActive || !ev || !ev.data || ev.data.__dextopPipFrame !== true) return;
      if (!ev.source || ev.source === window) return;
      const iframes = document.querySelectorAll("iframe");
      for (const frame of iframes) {
        if (frame.contentWindow !== ev.source) continue;
        // Guard against arbitrary 0x0 ad/tracker iframes hijacking PiP isolation.
        let allowed = false;
        try {
          if (ev.origin && ev.origin === window.location.origin) {
            allowed = true;
          } else if (frame.src && ev.origin && ev.origin !== "null") {
            const frameOrigin = new URL(frame.src, window.location.href).origin;
            if (frameOrigin === ev.origin) {
              const hasAllow = frame.hasAttribute("allowfullscreen") ||
                /fullscreen|picture-in-picture|autoplay/i.test(frame.getAttribute("allow") || "");
              const isVideoHost = /(youtube|youtube-nocookie|vimeo|dailymotion|player|embed)/i.test(frame.src);
              allowed = hasAllow || isVideoHost;
            }
          }
        } catch (e) {
          allowed = false;
        }
        if (!allowed) break;
        applyPipIsolationToElement(frame);
        if (!isTopFrame) {
          try {
            window.parent.postMessage({ __dextopPipFrame: true }, "*");
          } catch (e) {}
        }
        break;
      }
    });

    window.addEventListener("dextop-pip-debug", (ev) => {
      try {
        const raw = ev && ev.detail;
        const text = typeof raw === "string" ? raw : JSON.stringify(raw);
        browser.runtime
          .sendMessage({
            type: "webDebugEvent",
            category: "PIP_PAUSE_BLOCKED",
            message: String(text || "").slice(0, 600)
          })
          .catch(() => {});
      } catch (e) {}
    });

    try {
      if (browser.runtime && browser.runtime.onMessage) {
        browser.runtime.onMessage.addListener((msg) => {
          if (!msg) return;
          if (msg.type === "dextopPipState") {
            applyPipState(Boolean(msg.active));
          } else if (msg.type === "dextopPipCommand") {
            const cmd = String(msg.command || "");
            try {
              window.dispatchEvent(
                new CustomEvent("dextop-pip-command", {
                  detail: JSON.stringify({ command: cmd })
                })
              );
            } catch (e) {}
          }
        });
      }
    } catch (e) {}
  }
})();
