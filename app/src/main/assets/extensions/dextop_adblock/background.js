/* global DextopPrivacyBuilder, DextopDarkEngine */

const state = {
  enabled: true,
  cosmeticEnabled: true,
  indonesianEnabled: true,
  sponsorBlockEnabled: true,
  blockYoutubeShorts: false,
  stealthMode: true,
  fingerprintingMode: "STANDARD",
  identityPreset: "NATIVE_STEALTH_LINUX",
  deterministicNoiseEnabled: false,
  profileSeed: "",
  desktopUserAgent: "",
  screenPreset: "DEVICE_DEX",
  screenWidth: 0,
  screenHeight: 0,
  screenDpr: 0,
  hardwareConcurrency: 8,
  maxTouchPoints: 0,
  preventLanguageFingerprinting: true,
  localeOverride: "",
  effectiveLocaleTag: "en-US",
  reducedAcceptLanguage: "en-US,en;q=0.9",
  timezoneOverride: "",
  engineFirefoxVersion: "162.0",
  debugLoggingEnabled: false,
  ohttpDnsActive: false,
  perfConfig: {
    heavyGenericSkipHosts: [
      "gemini.google.com",
      "aistudio.google.com",
      "chatgpt.com",
      "chat.openai.com",
      "claude.ai",
      "perplexity.ai",
      "chat.deepseek.com",
      "copilot.microsoft.com"
    ],
    geminiCss: "",
    aiChatCss: "",
    ytLiveChatCss: ""
  },
  sponsorBlockCategories: [
    "sponsor",
    "selfpromo",
    "interaction",
    "intro",
    "outro",
    "music_offtopic",
    "preview",
    "filler",
    "poi_highlight"
  ],
  allowlistedHosts: new Set(),
  customBlockedDomains: new Set(),
  siteDesktopMobileHosts: new Set(),
  globalDarkMode: "AUTO",
  systemIsDark: false,
  darkModeOverrides: new Map()
};

const MAX_NATIVE_DARK_CACHE = 200;
const NATIVE_DARK_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_DARK_CSS_BYTES = 2 * 1024 * 1024;
const nativeDarkHosts = new Map(); // host -> expiresAtMs (non-private tabs only)

function getSiteDarkOverride(rawHost) {
  let candidate = String(rawHost || "").trim().toLowerCase();
  while (candidate) {
    if (state.darkModeOverrides.has(candidate)) {
      return state.darkModeOverrides.get(candidate);
    }
    const dot = candidate.indexOf(".");
    if (dot < 0) break;
    candidate = candidate.slice(dot + 1);
  }
  return "AUTO";
}

function isNativeDarkCached(rawHost) {
  const h = String(rawHost || "").trim().toLowerCase();
  if (!h) return false;
  const exp = nativeDarkHosts.get(h);
  if (exp === undefined) return false;
  if (Date.now() < exp) return true;
  nativeDarkHosts.delete(h);
  return false;
}

function updateNativeDarkCache(rawHost, isDark, isPrivate) {
  if (isPrivate) return;
  const h = String(rawHost || "").trim().toLowerCase();
  if (!h) return;
  if (isDark) {
    const alreadyCached = isNativeDarkCached(h);
    if (nativeDarkHosts.size >= MAX_NATIVE_DARK_CACHE && !nativeDarkHosts.has(h)) {
      const oldest = nativeDarkHosts.keys().next().value;
      if (oldest !== undefined) nativeDarkHosts.delete(oldest);
    }
    nativeDarkHosts.set(h, Date.now() + NATIVE_DARK_TTL_MS);
    if (!alreadyCached) {
      syncDarkModePrepaintScript();
    }
  } else {
    if (nativeDarkHosts.delete(h)) {
      syncDarkModePrepaintScript();
    }
  }
}

const DARK_PREPAINT_CSS =
  ":where(html:not(.dextop-dm-off)),:where(html:not(.dextop-dm-off) body){background-color:#14171d;color:#e6e8ec;}";
let darkPrepaintHandle = null;
let darkPrepaintSyncQueue = Promise.resolve();
let lastDarkPrepaintSignature = "";

function toDarkHostMatchPatterns(rawHost) {
  if (!rawHost || typeof rawHost !== "string") return [];
  const h = rawHost.trim().toLowerCase().replace(/^\.+|\.+$/g, "");
  if (!h || h.includes("*") || h.includes(":") || h.includes("/") || h.includes(" ")) return [];
  if (!/^[a-z0-9.-]+$/.test(h)) return [];
  if (h.includes(".")) {
    return [`*://*.${h}/*`, `*://${h}/*`];
  }
  return [`*://${h}/*`];
}

function syncDarkModePrepaintScript() {
  darkPrepaintSyncQueue = darkPrepaintSyncQueue.then(async () => {
    try {
      if (
        typeof browser === "undefined" ||
        !browser.contentScripts ||
        typeof browser.contentScripts.register !== "function"
      ) {
        return;
      }

      const globallyEligible =
        state.globalDarkMode === "ALWAYS_ON" ||
        (state.globalDarkMode === "AUTO" && Boolean(state.systemIsDark));

      const onHosts = [];
      const offHosts = [];
      if (state.darkModeOverrides) {
        for (const [host, mode] of state.darkModeOverrides.entries()) {
          if (mode === "ON") onHosts.push(host);
          else if (mode === "OFF") offHosts.push(host);
        }
      }

      const now = Date.now();
      const activeNativeDark = [];
      for (const [host, exp] of nativeDarkHosts.entries()) {
        if (now >= exp) {
          nativeDarkHosts.delete(host);
          continue;
        }
        // Only drop a native-dark host when this exact host (or an ancestor) is forced ON.
        if (getSiteDarkOverride(host) !== "ON") {
          activeNativeDark.push(host);
        }
      }

      const matchesSet = new Set();
      const excludeSet = new Set();

      if (globallyEligible) {
        matchesSet.add("http://*/*");
        matchesSet.add("https://*/*");
        for (const h of offHosts) {
          const hasChildOn = onHosts.some((on) => on !== h && on.endsWith("." + h));
          if (hasChildOn) {
            excludeSet.add(`*://${h}/*`);
          } else {
            for (const pat of toDarkHostMatchPatterns(h)) excludeSet.add(pat);
          }
        }
        for (const h of activeNativeDark) {
          const hasChildOn = onHosts.some((on) => on !== h && on.endsWith("." + h));
          if (hasChildOn) {
            excludeSet.add(`*://${h}/*`);
          } else {
            for (const pat of toDarkHostMatchPatterns(h)) excludeSet.add(pat);
          }
        }
      } else {
        for (const h of onHosts) {
          for (const pat of toDarkHostMatchPatterns(h)) matchesSet.add(pat);
        }
        for (const h of offHosts) {
          const hasChildOn = onHosts.some((on) => on !== h && on.endsWith("." + h));
          if (hasChildOn) {
            excludeSet.add(`*://${h}/*`);
          } else {
            for (const pat of toDarkHostMatchPatterns(h)) excludeSet.add(pat);
          }
        }
        for (const h of activeNativeDark) {
          const hasChildOn = onHosts.some((on) => on !== h && on.endsWith("." + h));
          if (hasChildOn) {
            excludeSet.add(`*://${h}/*`);
          } else {
            for (const pat of toDarkHostMatchPatterns(h)) excludeSet.add(pat);
          }
        }
      }

      const matches = [...matchesSet].sort();
      const excludeMatches = matches.length > 0 ? [...excludeSet].sort() : [];
      const sig =
        matches.length === 0
          ? "off"
          : `on|${matches.join(",")}|ex|${excludeMatches.join(",")}`;

      if (sig === lastDarkPrepaintSignature) return;
      lastDarkPrepaintSignature = sig;

      if (darkPrepaintHandle) {
        try {
          await darkPrepaintHandle.unregister();
          darkPrepaintHandle = null;
        } catch (e) {
          lastDarkPrepaintSignature = "";
          return;
        }
      }

      if (matches.length === 0) return;

      const opts = {
        matches,
        css: [{ code: DARK_PREPAINT_CSS }],
        cssOrigin: "user",
        runAt: "document_start",
        allFrames: false
      };
      if (excludeMatches.length > 0) {
        opts.excludeMatches = excludeMatches;
      }
      darkPrepaintHandle = await browser.contentScripts.register(opts);
    } catch (e) {
      darkPrepaintHandle = null;
      lastDarkPrepaintSignature = "";
    }
  });
}

function shouldRewriteDarkStylesheet(pageHost) {
  if (!pageHost || typeof DextopDarkEngine === "undefined") return false;
  const ov = getSiteDarkOverride(pageHost);
  if (ov === "OFF") return false;
  if (ov === "ON") return true;
  if (isNativeDarkCached(pageHost)) return false;
  if (state.globalDarkMode === "ALWAYS_ON") return true;
  if (state.globalDarkMode === "OFF") return false;
  return Boolean(state.systemIsDark);
}

function buildDarkModeTabConfig(host) {
  const h = String(host || "").trim().toLowerCase();
  return {
    globalPolicy: state.globalDarkMode,
    systemIsDark: Boolean(state.systemIsDark),
    siteOverride: getSiteDarkOverride(h),
    cachedNativeDark: isNativeDarkCached(h)
  };
}

function broadcastDarkModeToOpenTabs(forceFallbackFetch = true) {
  if (typeof browser === "undefined" || !browser.tabs || typeof browser.tabs.query !== "function") return;
  browser.tabs.query({}).then((tabs) => {
    if (!Array.isArray(tabs)) return;
    for (const t of tabs) {
      if (!t || typeof t.id !== "number" || !t.url) continue;
      if (!/^https?:\/\//i.test(t.url)) continue;
      const host = extractHost(t.url);
      if (!host) continue;
      const cfg = buildDarkModeTabConfig(host);
      browser.tabs.sendMessage(t.id, {
        type: "dextopDarkModeConfig",
        ...cfg,
        forceFallbackFetch: Boolean(forceFallbackFetch)
      }).catch(() => {});
    }
  }).catch(() => {});
}

// UltimaDark-style stream rewriting for external CSS: appends compact
// html.dextop-dm-scoped OKLab overrides BEFORE Gecko parses the stylesheet
// (zero CORS errors, zero white flash, zero extra requests).
function attachDarkModeCssFilter(details, pageHost) {
  if (details.type !== "stylesheet") return;
  if (typeof browser.webRequest.filterResponseData !== "function") return;
  if (!shouldRewriteDarkStylesheet(pageHost)) return;
  try {
    const filter = browser.webRequest.filterResponseData(details.requestId);
    const chunks = [];
    let bufferedBytes = 0;
    let bypassed = false;

    filter.ondata = (event) => {
      if (bypassed) return;
      bufferedBytes += event.data.byteLength;
      if (bufferedBytes > MAX_DARK_CSS_BYTES) {
        bypassed = true;
        for (let i = 0; i < chunks.length; i++) {
          try { filter.write(chunks[i]); } catch (e) {}
        }
        chunks.length = 0;
        try { filter.write(event.data); } catch (e) {}
        try { filter.disconnect(); } catch (e) {}
        return;
      }
      chunks.push(event.data);
    };

    filter.onstop = () => {
      try {
        if (bypassed) return;
        let totalLen = 0;
        for (let i = 0; i < chunks.length; i++) totalLen += chunks[i].byteLength;
        const merged = new Uint8Array(totalLen);
        let offset = 0;
        for (let i = 0; i < chunks.length; i++) {
          merged.set(new Uint8Array(chunks[i]), offset);
          offset += chunks[i].byteLength;
        }
        chunks.length = 0;
        // Write original stylesheet intact exactly once so toggling OFF or
        // detecting native dark works in 0ms and transform errors never duplicate CSS.
        filter.write(merged);
        if (totalLen > 0) {
          try {
            const text = new TextDecoder("utf-8").decode(merged);
            // Skip HTML error pages returned with wrong request type
            if (!/^\s*<(!doctype|html)/i.test(text)) {
              const scoped = DextopDarkEngine.transformStylesheet(text);
              if (scoped) {
                filter.write(new TextEncoder().encode(`\n${scoped}\n`));
              }
            }
          } catch (transformErr) {}
        }
      } catch (e) {
      } finally {
        try { filter.close(); } catch (e) {}
      }
    };

    filter.onerror = () => {
      try { filter.disconnect(); } catch (e) {}
    };
  } catch (e) {}
}

async function readResponseTextWithCap(resp, maxBytes) {
  if (resp.headers && typeof resp.headers.get === "function") {
    const contentLength = Number(resp.headers.get("content-length"));
    if (Number.isFinite(contentLength) && contentLength > maxBytes) {
      try { if (resp.body && typeof resp.body.cancel === "function") await resp.body.cancel(); } catch (e) {}
      return null;
    }
  }
  if (resp.body && typeof resp.body.getReader === "function") {
    const reader = resp.body.getReader();
    const decoder = new TextDecoder("utf-8");
    let received = 0;
    let out = "";
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (value) {
          received += value.byteLength;
          if (received > maxBytes) {
            try { await reader.cancel(); } catch (e) {}
            return null;
          }
          out += decoder.decode(value, { stream: true });
        }
      }
      out += decoder.decode();
      return out;
    } catch (e) {
      try { await reader.cancel(); } catch (_) {}
      throw e;
    }
  }
  const text = await resp.text();
  if (!text || text.length > maxBytes) return null;
  return text;
}

const EXTERNAL_CSS_FETCH_TIMEOUT_MS = 8000;

async function transformExternalCssUrls(urls, options = {}) {
  if (options && (options.isPrivate || options.allowlisted)) {
    return "";
  }
  if (!Array.isArray(urls) || urls.length === 0 || typeof DextopDarkEngine === "undefined") {
    return "";
  }
  const out = [];
  let totalBytes = 0;
  const maxTotal = 2 * 1024 * 1024;
  for (let i = 0; i < Math.min(urls.length, 10); i++) {
    const raw = String(urls[i] || "");
    if (!/^https?:\/\//i.test(raw)) continue;
    const remaining = maxTotal - totalBytes;
    if (remaining <= 0) break;
    let controller = null;
    let timer = null;
    try {
      const fetchOpts = {
        method: "GET",
        cache: "force-cache",
        credentials: "omit"
      };
      if (typeof AbortController === "function") {
        controller = new AbortController();
        fetchOpts.signal = controller.signal;
        timer = setTimeout(() => {
          try { controller.abort(); } catch (e) {}
        }, EXTERNAL_CSS_FETCH_TIMEOUT_MS);
      }
      const resp = await fetch(raw, fetchOpts);
      if (!resp.ok) continue;
      const contentType =
        resp.headers && typeof resp.headers.get === "function"
          ? String(resp.headers.get("content-type") || "").toLowerCase()
          : "";
      if (!contentType.includes("text/css")) {
        try { if (resp.body && typeof resp.body.cancel === "function") await resp.body.cancel(); } catch (e) {}
        continue;
      }
      const text = await readResponseTextWithCap(resp, remaining);
      if (!text) continue;
      totalBytes += text.length;
      const scoped = DextopDarkEngine.transformStylesheet(text);
      if (scoped) out.push(scoped);
    } catch (e) {
    } finally {
      if (timer !== null) clearTimeout(timer);
    }
  }
  return out.join("\n");
}

let dynamicPrivacyScriptHandle = null;
let dynamicPrivacySyncQueue = Promise.resolve();

function buildDynamicShieldSnapshot() {
  return {
    enabled: state.enabled,
    stealthMode: state.stealthMode,
    fingerprintingMode: state.fingerprintingMode,
    deterministicNoiseEnabled: state.deterministicNoiseEnabled,
    profileSeed: state.profileSeed,
    screenWidth: state.screenWidth,
    screenHeight: state.screenHeight,
    maxTouchPoints: state.maxTouchPoints,
    hardwareConcurrency: state.hardwareConcurrency,
    preventLanguageFingerprinting: state.preventLanguageFingerprinting,
    effectiveLocaleTag: state.effectiveLocaleTag,
    debugLoggingEnabled: state.debugLoggingEnabled
  };
}

let lastPersistedPrivacySnapshotJson = null;
let lastSyncedDynamicPrivacyCode = undefined;

function syncDynamicPrivacyScript() {
  dynamicPrivacySyncQueue = dynamicPrivacySyncQueue.then(async () => {
    try {
      if (
        typeof browser === "undefined" ||
        !browser.contentScripts ||
        typeof browser.contentScripts.register !== "function" ||
        typeof DextopPrivacyBuilder === "undefined"
      ) {
        return;
      }
      const code = DextopPrivacyBuilder.buildDynamicPrivacyCode(buildDynamicShieldSnapshot());
      const excludeMatches = [];
      if (state.allowlistedHosts) {
        const excludeSet = new Set();
        for (const h of state.allowlistedHosts) {
          for (const pat of toDarkHostMatchPatterns(h)) {
            excludeSet.add(pat);
          }
        }
        excludeMatches.push(...excludeSet);
      }
      excludeMatches.sort();
      const syncKey = `${code}\n__ex__:${excludeMatches.join(",")}`;
      // Every native config push (any shield toggle) lands here; skip the async
      // unregister/register churn when the effective privacy code is unchanged.
      if (syncKey === lastSyncedDynamicPrivacyCode) return;
      if (dynamicPrivacyScriptHandle) {
        await dynamicPrivacyScriptHandle.unregister();
        dynamicPrivacyScriptHandle = null;
      }
      if (code) {
        const regOpts = {
          matches: ["<all_urls>"],
          js: [{ code }],
          runAt: "document_start",
          world: "MAIN",
          allFrames: true,
          matchAboutBlank: true
        };
        if (excludeMatches.length > 0) {
          regOpts.excludeMatches = excludeMatches;
        }
        dynamicPrivacyScriptHandle = await browser.contentScripts.register(regOpts);
      }
      lastSyncedDynamicPrivacyCode = syncKey;
    } catch (e) {
      // Non-fatal fallback if dynamic registration is unavailable
    }
  });
}

function persistCachedPrivacyState() {
  try {
    const snapshot = buildDynamicShieldSnapshot();
    const snapshotJson = JSON.stringify(snapshot);
    if (snapshotJson === lastPersistedPrivacySnapshotJson) return;
    lastPersistedPrivacySnapshotJson = snapshotJson;
    if (browser.storage && browser.storage.local) {
      browser.storage.local.set({ dextop_privacy_cfg: snapshot }).catch(() => {});
    }
  } catch (e) {}
}

let receivedNativeConfig = false;

(function hydrateCachedPrivacyState() {
  try {
    if (browser.storage && browser.storage.local) {
      browser.storage.local
        .get("dextop_privacy_cfg")
        .then((res) => {
          if (receivedNativeConfig) return;
          const cached = res && res.dextop_privacy_cfg;
          if (!cached || typeof cached !== "object") return;
          Object.assign(state, cached);
          syncDynamicPrivacyScript();
        })
        .catch(() => {});
    }
  } catch (e) {}
})();

function buildDesktopUaHeader(rawUaValue) {
  if (state.desktopUserAgent) {
    return state.desktopUserAgent;
  }
  const m = String(rawUaValue || "").match(/Firefox\/(\d+(?:\.\d+)?)/i);
  const detected = m ? m[1] : "";
  const ver =
    detected && parseFloat(detected) >= 162
      ? detected
      : (state.engineFirefoxVersion || "162.0");
  return `Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${ver}) Gecko/20100101 Firefox/${ver}`;
}

const tabOriginHosts = new Map();
let nativePort = null;

const MAX_DECISION_CACHE = 1024;
const MAX_CACHE_URL_LEN = 1024;
const decisionCache = new Map();
const inFlightAbpMatch = new Map();
let filterRevision = "empty";
let genericCssValidatedRev = "";
let excludedGenericDomains = [];
let excludedGenericDomainSet = new Set();
let sharedGenericCssHandle = null;
let sharedGenericCssSignature = "";
let sharedGenericCssActive = false;
let sharedGenericCssSyncQueue = Promise.resolve();

function hashCacheUrl(url) {
  let h1 = 0x811c9dc5;
  let h2 = 0x01000193;
  for (let i = 0; i < url.length; i++) {
    const c = url.charCodeAt(i);
    h1 = Math.imul(h1 ^ c, 0x01000193);
    h2 = Math.imul(h2 ^ (c + i), 0x85ebca6b);
  }
  return `h:${url.length}:${(h1 >>> 0).toString(36)}:${(h2 >>> 0).toString(36)}`;
}
const siteCosmeticCache = new Map();
const MAX_SITE_COSMETIC_CACHE = 150;
const pendingSiteCosmeticRequests = new Map();
let siteCosmeticReqCounter = 1;
const pendingBraveCosmeticRequests = new Map();
const pendingBraveHiddenRequests = new Map();
let braveCosmeticReqCounter = 1;
let braveHiddenReqCounter = 1;
let activePullState = null;

// One-time cleanup of legacy v1.16.0 storage.local filter caches.
try {
  if (typeof browser !== "undefined" && browser.storage && browser.storage.local) {
    browser.storage.local.remove(["dextop_abp_cache", "dextop_abp_valid_css"]).catch(() => {});
  }
} catch (e) {}

function cacheDecision(key, code) {
  if (decisionCache.size >= MAX_DECISION_CACHE) {
    let drop = MAX_DECISION_CACHE >> 2;
    for (const k of decisionCache.keys()) {
      decisionCache.delete(k);
      if (--drop <= 0) break;
    }
  }
  decisionCache.set(key, code);
}

function toExcludeMatchPattern(rawHost) {
  if (!rawHost || typeof rawHost !== "string") return null;
  const h = rawHost.trim().toLowerCase().replace(/^\.+|\.+$/g, "");
  if (!h || h.includes("*") || h.includes(":") || h.includes("/") || h.includes(" ")) return null;
  if (!/^[a-z0-9.-]+$/.test(h) || !h.includes(".")) return null;
  return `*://*.${h}/*`;
}

function buildGenericExcludeMatches() {
  const seen = new Set();
  const out = [];
  const add = (host) => {
    const pat = toExcludeMatchPattern(host);
    if (pat && !seen.has(pat)) {
      seen.add(pat);
      out.push(pat);
    }
  };
  const perf = state.perfConfig;
  if (perf && Array.isArray(perf.heavyGenericSkipHosts)) {
    for (const h of perf.heavyGenericSkipHosts) add(h);
  }
  if (state.allowlistedHosts) {
    for (const h of state.allowlistedHosts) add(h);
  }
  if (Array.isArray(excludedGenericDomains)) {
    for (const h of excludedGenericDomains) add(h);
  }
  return out;
}

const ABP_MATCH_TIMEOUT_MS = 1500;

function sendAbpMatchWithTimeout(payload, timeoutMs = ABP_MATCH_TIMEOUT_MS) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (code) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(Number(code) || 0);
    };
    const timer = setTimeout(() => finish(4), timeoutMs);
    try {
      browser.runtime.sendNativeMessage("dextopAdblock", payload).then(
        (code) => finish(code),
        () => finish(4)
      );
    } catch (e) {
      finish(4);
    }
  });
}

function sendAbpMatchDetailWithTimeout(payload, timeoutMs = ABP_MATCH_TIMEOUT_MS) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (detail) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(detail || { code: 4 });
    };
    const timer = setTimeout(() => finish({ code: 4 }), timeoutMs);
    try {
      browser.runtime.sendNativeMessage("dextopAdblock", payload).then(
        (res) => finish(parseNativeJsonReply(res)),
        () => finish({ code: 4 })
      );
    } catch (e) {
      finish({ code: 4 });
    }
  });
}

function sendAbpCspWithTimeout(url, sourceUrl = "", reqType = "document", method = "GET", timeoutMs = 500) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (csp) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(typeof csp === "string" && csp ? csp : null);
    };
    const timer = setTimeout(() => finish(null), timeoutMs);
    try {
      browser.runtime.sendNativeMessage("dextopAdblock", {
        type: "abpCsp",
        u: url,
        s: sourceUrl || "",
        t: reqType || "document",
        m: method || "GET"
      }).then(
        (res) => {
          const parsed = parseNativeJsonReply(res);
          finish(parsed && parsed.csp);
        },
        () => finish(null)
      );
    } catch (e) {
      finish(null);
    }
  });
}

function buildRedirectDataUrl(detail) {
  const body = detail && typeof detail.redirectBody === "string" ? detail.redirectBody : null;
  if (body === null || body.length > 524288) return null;
  const mime =
    typeof detail.redirectMime === "string" && detail.redirectMime
      ? detail.redirectMime
      : "text/plain";
  if (mime === "image/gif") return `data:image/gif;base64,${body}`;
  return `data:${mime},${encodeURIComponent(body)}`;
}

function parseNativeJsonReply(res) {
  if (typeof res === "string") {
    try {
      return JSON.parse(res);
    } catch (e) {
      return null;
    }
  }
  return res && typeof res === "object" ? res : null;
}

function sendNativeJsonWithTimeout(payload, timeoutMs) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      reject(new Error("native message timeout"));
    }, timeoutMs);
    try {
      browser.runtime.sendNativeMessage("dextopAdblock", payload).then(
        (res) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          resolve(parseNativeJsonReply(res));
        },
        (err) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          reject(err);
        }
      );
    } catch (err) {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(err);
    }
  });
}

function syncSharedGenericCssRegistration() {
  sharedGenericCssSyncQueue = sharedGenericCssSyncQueue.then(async () => {
    const want =
      Boolean(state.enabled) &&
      Boolean(state.cosmeticEnabled) &&
      filterRevision !== "empty" &&
      typeof browser !== "undefined" &&
      browser.contentScripts &&
      typeof browser.contentScripts.register === "function";
    const excludes = want ? buildGenericExcludeMatches() : [];
    const sig = want
      ? `${filterRevision}|${genericCssValidatedRev}|${excludes.length}|${excludes.join(",")}`
      : "off";
    if (sig === sharedGenericCssSignature) return;
    sharedGenericCssSignature = sig;
    const prev = sharedGenericCssHandle;
    sharedGenericCssHandle = null;
    sharedGenericCssActive = false;
    if (prev) {
      try {
        await prev.unregister();
      } catch (e) {}
    }
    if (!want) return;
    try {
      const res = await sendNativeJsonWithTimeout({ type: "getGenericCss" }, 10000);
      const cssCode = res && typeof res.css === "string" ? res.css : "";
      if (!cssCode) {
        sharedGenericCssSignature = "";
        return;
      }
      // Check if revision changed while awaiting native response.
      if (res && res.revision && String(res.revision) !== filterRevision) {
        sharedGenericCssSignature = "";
        return;
      }
      const opts = {
        matches: ["<all_urls>"],
        css: [{ code: cssCode }],
        cssOrigin: "user",
        runAt: "document_start",
        allFrames: true
      };
      if (excludes.length > 0) opts.excludeMatches = excludes;
      sharedGenericCssHandle = await browser.contentScripts.register(opts);
      sharedGenericCssActive = true;
    } catch (e) {
      sharedGenericCssHandle = null;
      sharedGenericCssActive = false;
      sharedGenericCssSignature = "";
    }
  });
  return sharedGenericCssSyncQueue;
}

function collectRejectedSelectors(rawSelectorsText) {
  if (!rawSelectorsText) return [];
  const supportsSelector = typeof CSS !== "undefined" && typeof CSS.supports === "function";
  if (!supportsSelector) return [];
  const lines = rawSelectorsText.split("\n");
  const rejected = [];
  for (let i = 0; i < lines.length; i++) {
    const sel = lines[i].trim();
    if (!sel) continue;
    try {
      if (!CSS.supports("selector(" + sel + ")")) {
        rejected.push(sel);
      }
    } catch (e) {
      rejected.push(sel);
    }
  }
  return rejected;
}

function requestNextFilterChunk() {
  if (!nativePort || !activePullState) return;
  try {
    nativePort.postMessage({
      type: "pullFilterChunk",
      kind: "css",
      revision: activePullState.revision,
      offset: activePullState.offset,
      maxChars: 120000
    });
  } catch (e) {
    activePullState = null;
  }
}

function fetchSiteCosmeticFromNative(host, includeFilteredGeneric = false) {
  if (!host || filterRevision === "empty") {
    return Promise.resolve({ siteCss: "", genericCss: "", excludedSelectors: [] });
  }
  const cacheKey = `${filterRevision}|${host}`;
  // Never store the large filtered genericCss string inside siteCosmeticCache.
  if (!includeFilteredGeneric && siteCosmeticCache.has(cacheKey)) {
    const cached = siteCosmeticCache.get(cacheKey);
    return Promise.resolve({
      siteCss: cached.siteCss,
      genericCss: "",
      excludedSelectors: cached.excludedSelectors
    });
  }
  if (!nativePort) {
    return Promise.resolve({ siteCss: "", genericCss: "", excludedSelectors: [] });
  }
  const reqId = `sc_${siteCosmeticReqCounter++}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingSiteCosmeticRequests.delete(reqId);
      resolve({ siteCss: "", genericCss: "", excludedSelectors: [] });
    }, 350);
    pendingSiteCosmeticRequests.set(reqId, {
      resolve,
      timer,
      cacheKey,
      cacheMeta: !includeFilteredGeneric
    });
    try {
      nativePort.postMessage({
        type: "getSiteCosmetic",
        requestId: reqId,
        host,
        includeFilteredGeneric: Boolean(includeFilteredGeneric)
      });
    } catch (e) {
      clearTimeout(timer);
      pendingSiteCosmeticRequests.delete(reqId);
      resolve({ siteCss: "", genericCss: "", excludedSelectors: [] });
    }
  });
}

function fetchBraveCosmeticFromNative(url) {
  if (!url || filterRevision === "empty" || !nativePort) {
    return Promise.resolve({ enabled: false });
  }
  const reqId = `bc_${braveCosmeticReqCounter++}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingBraveCosmeticRequests.delete(reqId);
      resolve({ enabled: false });
    }, 350);
    pendingBraveCosmeticRequests.set(reqId, { resolve, timer });
    try {
      nativePort.postMessage({ type: "getBraveCosmetic", requestId: reqId, url });
    } catch (e) {
      clearTimeout(timer);
      pendingBraveCosmeticRequests.delete(reqId);
      resolve({ enabled: false });
    }
  });
}

function fetchBraveHiddenFromNative(classes, ids, exceptions) {
  if (!nativePort) return Promise.resolve("");
  const reqId = `bh_${braveHiddenReqCounter++}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingBraveHiddenRequests.delete(reqId);
      resolve("");
    }, 1000);
    pendingBraveHiddenRequests.set(reqId, { resolve, timer });
    try {
      nativePort.postMessage({
        type: "getBraveHiddenSelectors",
        requestId: reqId,
        classes,
        ids,
        exceptions
      });
    } catch (e) {
      clearTimeout(timer);
      pendingBraveHiddenRequests.delete(reqId);
      resolve("");
    }
  });
}

// Keys pruned by Brave / uBlock Origin json-prune rules in YouTube InnerTube payloads
const YT_AD_KEYS = new Set([
  "adPlacements",
  "playerAds",
  "adSlots",
  "adBreakHeartbeatParams",
  "adBreakParams",
  "adInfoRenderer",
  "adSlotRenderer",
  "inFeedAdLayoutRenderer",
  "promotedSparklesWebRenderer",
  "promotedSparklesTextSearchRenderer",
  "promotedVideoRenderer",
  "displayAdRenderer",
  "compactPromotedVideoRenderer",
  "bannerPromoRenderer",
  "statementBannerRenderer",
  "brandVideoSingletonRenderer",
  "companionAdRenderer",
  "actionCompanionAdRenderer",
  "enforcementMessageViewModel",
  "upsellDialogRenderer"
]);

const HOST_CACHE = new Map();
const MAX_HOST_CACHE = 2048;

function extractHost(url) {
  if (!url || typeof url !== "string") return "";
  const cacheable = url.length <= 256;
  if (cacheable) {
    const cached = HOST_CACHE.get(url);
    if (cached !== undefined) return cached;
  }
  let host = "";
  const schemeIdx = url.indexOf("://");
  if (schemeIdx > 0) {
    let start = schemeIdx + 3;
    let end = url.length;
    const slash = url.indexOf("/", start);
    if (slash !== -1 && slash < end) end = slash;
    const q = url.indexOf("?", start);
    if (q !== -1 && q < end) end = q;
    const hash = url.indexOf("#", start);
    if (hash !== -1 && hash < end) end = hash;
    const at = url.lastIndexOf("@", end - 1);
    if (at >= start) start = at + 1;
    // Handle IPv6 literals [::1]:8080 cleanly
    if (url.charCodeAt(start) === 91) {
      const close = url.indexOf("]", start);
      host = (close !== -1 && close < end ? url.slice(start, close + 1) : url.slice(start, end)).toLowerCase();
    } else {
      const colon = url.indexOf(":", start);
      if (colon !== -1 && colon < end) end = colon;
      host = url.slice(start, end).toLowerCase();
    }
  } else {
    try {
      host = new URL(url).hostname.toLowerCase();
    } catch (e) {
      host = "";
    }
  }
  if (cacheable) {
    if (HOST_CACHE.size >= MAX_HOST_CACHE) {
      const first = HOST_CACHE.keys().next().value;
      if (first !== undefined) HOST_CACHE.delete(first);
    }
    HOST_CACHE.set(url, host);
  }
  return host;
}

function hostMatchesDomain(host, domain) {
  if (!host || !domain) return false;
  return host === domain || (host.length > domain.length && host.endsWith("." + domain));
}

function isLiveChatPath(pathname) {
  const p = String(pathname || "").toLowerCase();
  return (
    p === "/live_chat" ||
    p.indexOf("/live_chat/") === 0 ||
    p === "/live_chat_replay" ||
    p.indexOf("/live_chat_replay/") === 0
  );
}

function isWatchOrLivePath(pathname) {
  const p = String(pathname || "").toLowerCase();
  return p === "/watch" || p === "/live" || p.indexOf("/live/") === 0;
}

function resolveHeavyPagePolicy(host, pathname) {
  const h = String(host || "").toLowerCase();
  if (hostMatchesDomain(h, "youtube.com") || hostMatchesDomain(h, "youtube-nocookie.com")) {
    if (isLiveChatPath(pathname)) {
      return { skipGeneric: true, containmentCss: (state.perfConfig && state.perfConfig.ytLiveChatCss) || "" };
    }
    if (isWatchOrLivePath(pathname)) {
      return { skipGeneric: false, containmentCss: (state.perfConfig && state.perfConfig.ytLiveChatCss) || "" };
    }
    return { skipGeneric: false, containmentCss: "" };
  }
  if (hostMatchesDomain(h, "gemini.google.com") || hostMatchesDomain(h, "aistudio.google.com")) {
    return { skipGeneric: true, containmentCss: (state.perfConfig && state.perfConfig.geminiCss) || "" };
  }
  const skipHosts = (state.perfConfig && state.perfConfig.heavyGenericSkipHosts) || [];
  for (let i = 0; i < skipHosts.length; i++) {
    if (hostMatchesDomain(h, String(skipHosts[i]).toLowerCase())) {
      return { skipGeneric: true, containmentCss: (state.perfConfig && state.perfConfig.aiChatCss) || "" };
    }
  }
  return { skipGeneric: false, containmentCss: "" };
}

// Google sign-in endpoints (GIS iframe/client, gapi auth2 loader, OAuth
// redirect target). A filter-list hit here (e.g. a $popup rule matching the
// cross-site OAuth navigation, or a tracker rule matching an auth XHR)
// leaves the user stranded on the Google login page, so these hosts are
// never blocked. Lookalike hosts (accounts.google.com.evil.com) excluded.
function isGoogleSignInHost(host) {
  if (!host || host.indexOf("google") === -1) return false;
  if (host === "apis.google.com") return true;
  const parts = host.split(".");
  if (parts.length < 3 || parts[0] !== "accounts" || parts[1] !== "google") return false;
  return parts.length === 3 || (parts.length === 4 && parts[2].length === 2);
}

function matchesDomainSet(host, domainSet) {
  if (!host || domainSet.size === 0) return false;
  let candidate = host;
  while (candidate) {
    if (domainSet.has(candidate)) {
      return true;
    }
    const dotIndex = candidate.indexOf(".");
    if (dotIndex === -1) break;
    candidate = candidate.slice(dotIndex + 1);
  }
  return false;
}

function isPageAllowlisted(host) {
  return matchesDomainSet(host, state.allowlistedHosts);
}

function isYoutubeApiJsonUrl(url) {
  if (!url || url.indexOf("youtube") === -1) return false;
  return /^https?:\/\/([^/]+\.)?youtube(-nocookie)?\.com\/(youtubei\/v1\/(player|next|browse|search|reel\/reel_watch_sequence)|get_video_info)/i.test(
    url
  );
}

function isLiveChatPayload(node) {
  if (!node || typeof node !== "object") return false;
  if (Object.prototype.hasOwnProperty.call(node, "liveChatContinuation")) return true;
  const cc = node.continuationContents;
  return !!(cc && typeof cc === "object" && Object.prototype.hasOwnProperty.call(cc, "liveChatContinuation"));
}

function pruneYoutubeAdsInObject(node, depth = 0, seen = null) {
  if (!node || typeof node !== "object" || depth > 24) return 0;
  if (depth === 0 && isLiveChatPayload(node)) return 0;
  const visited = seen || (typeof WeakSet === "function" ? new WeakSet() : null);
  if (visited) {
    if (visited.has(node)) return 0;
    visited.add(node);
  }
  let removed = 0;

  if (Array.isArray(node)) {
    for (let i = node.length - 1; i >= 0; i--) {
      const item = node[i];
      if (item && typeof item === "object") {
        let isAdItem = false;
        for (const key of YT_AD_KEYS) {
          if (Object.prototype.hasOwnProperty.call(item, key)) {
            const v = item[key];
            if (Array.isArray(v) ? v.length > 0 : Boolean(v)) {
              isAdItem = true;
              break;
            }
          }
        }
        if (isAdItem) {
          node.splice(i, 1);
          removed++;
          continue;
        }
        removed += pruneYoutubeAdsInObject(item, depth + 1, visited);
      }
    }
    return removed;
  }

  for (const key of Object.keys(node)) {
    if (key === "liveChatContinuation") {
      // Never recurse into enormous live-chat continuation payloads.
      continue;
    } else if (YT_AD_KEYS.has(key)) {
      if (Array.isArray(node[key])) {
        if (node[key].length > 0) removed += node[key].length;
        node[key] = [];
      } else {
        delete node[key];
        removed++;
      }
    } else if (key === "playbackTracking" && node[key] && typeof node[key] === "object") {
      if (Object.prototype.hasOwnProperty.call(node[key], "ptrackingUrl")) {
        delete node[key].ptrackingUrl;
        removed++;
      }
      if (Object.prototype.hasOwnProperty.call(node[key], "atrUrl")) {
        delete node[key].atrUrl;
        removed++;
      }
    } else {
      removed += pruneYoutubeAdsInObject(node[key], depth + 1, visited);
    }
  }
  return removed;
}

const MAX_YT_JSON_FILTER_BYTES = 4 * 1024 * 1024;

const YT_AD_KEY_MARKERS = [
  '"adPlacements"',
  '"playerAds"',
  '"adSlots"',
  '"adBreakHeartbeatParams"',
  '"adBreakParams"',
  '"adInfoRenderer"',
  '"adSlotRenderer"',
  '"inFeedAdLayoutRenderer"',
  '"promotedSparklesWebRenderer"',
  '"promotedSparklesTextSearchRenderer"',
  '"promotedVideoRenderer"',
  '"displayAdRenderer"',
  '"compactPromotedVideoRenderer"',
  '"bannerPromoRenderer"',
  '"statementBannerRenderer"',
  '"brandVideoSingletonRenderer"',
  '"companionAdRenderer"',
  '"actionCompanionAdRenderer"',
  '"enforcementMessageViewModel"',
  '"upsellDialogRenderer"',
  '"playbackTracking"'
];

function hasAnyYtAdKeyMarker(text) {
  for (let i = 0; i < YT_AD_KEY_MARKERS.length; i++) {
    if (text.indexOf(YT_AD_KEY_MARKERS[i]) !== -1) return true;
  }
  return false;
}

function attachYoutubeJsonFilter(details) {
  if (typeof browser.webRequest.filterResponseData !== "function") return;
  try {
    const filter = browser.webRequest.filterResponseData(details.requestId);
    const decoder = new TextDecoder("utf-8");
    const encoder = new TextEncoder();
    const chunks = [];
    let bufferedBytes = 0;
    let bypassed = false;

    filter.ondata = (event) => {
      if (bypassed) {
        try { filter.write(event.data); } catch (e) {}
        return;
      }
      bufferedBytes += event.data.byteLength;
      if (bufferedBytes > MAX_YT_JSON_FILTER_BYTES) {
        bypassed = true;
        for (const c of chunks) {
          try { filter.write(c); } catch (e) {}
        }
        chunks.length = 0;
        try { filter.write(event.data); } catch (e) {}
        try { filter.disconnect(); } catch (e) {}
        return;
      }
      chunks.push(event.data);
    };

    filter.onstop = () => {
      let merged = null;
      try {
        if (bypassed) return;
        let totalLen = 0;
        for (const c of chunks) totalLen += c.byteLength;
        merged = new Uint8Array(totalLen);
        let offset = 0;
        for (const c of chunks) {
          merged.set(new Uint8Array(c), offset);
          offset += c.byteLength;
        }
        chunks.length = 0;
        const text = decoder.decode(merged);
        if (!hasAnyYtAdKeyMarker(text)) {
          try { filter.write(merged); } catch (e) {}
          return;
        }
        const parsed = JSON.parse(text);
        const removed = pruneYoutubeAdsInObject(parsed);
        if (removed > 0) {
          notifyBlockedHost(
            tabOriginHosts.get(details.tabId) || extractHost(details.url),
            "youtube-ad-payload",
            "json-prune",
            isDetailsPrivate(details, null)
          );
          try { filter.write(encoder.encode(JSON.stringify(parsed))); } catch (e) {}
        } else {
          try { filter.write(merged); } catch (e) {}
        }
      } catch (e) {
        if (merged) {
          try { filter.write(merged); } catch (_) {}
        } else {
          for (const c of chunks) {
            try { filter.write(c); } catch (_) {}
          }
        }
      } finally {
        chunks.length = 0;
        try { filter.close(); } catch (e) {}
      }
    };

    filter.onerror = () => {
      try {
        filter.disconnect();
      } catch (e) {}
    };
  } catch (e) {
    // Fallback to MAIN-world scriptlet hooks
  }
}

// Debug-only pass-through capture of Firebase Auth/AppCheck error bodies.
// Status codes alone (403 exchangeRecaptchaEnterpriseToken, 401
// createAuthUri) do not say *why* Google rejected the auth attempt; the
// JSON error message does. Only bodies shaped like {"error": ...} are
// logged (truncated), so success responses carrying AppCheck/id tokens
// are never written to the debug log.
function attachDebugErrorBodyCapture(details) {
  if (typeof browser.webRequest.filterResponseData !== "function") return;
  try {
    const filter = browser.webRequest.filterResponseData(details.requestId);
    const decoder = new TextDecoder("utf-8");
    let captured = "";
    let capturedBytes = 0;
    filter.ondata = (event) => {
      try {
        if (capturedBytes < 16384) {
          captured += decoder.decode(event.data, { stream: true });
          capturedBytes += event.data.byteLength;
        }
      } catch (e) {}
      try {
        filter.write(event.data);
      } catch (e) {}
    };
    filter.onstop = () => {
      try {
        captured += decoder.decode();
        if (/"error"\s*:/.test(captured)) {
          sendWebDebugLog(
            "NET_BODY",
            `${details.method || "POST"} ${details.url} :: ${captured.slice(0, 800)}`,
            isDetailsPrivate(details, null)
          );
        }
      } catch (e) {}
      try {
        filter.close();
      } catch (e) {}
    };
    filter.onerror = () => {
      try {
        filter.disconnect();
      } catch (e) {}
    };
  } catch (e) {}
}

function maybeAttachPostMatchFilters(details, originHost) {
  if (
    state.enabled &&
    (details.type === "xmlhttprequest" || details.type === "other") &&
    isYoutubeApiJsonUrl(details.url || "")
  ) {
    const effOrigin = originHost || extractHost(details.url || "");
    if (!isPageAllowlisted(effOrigin)) {
      attachYoutubeJsonFilter(details);
    }
  }
  if (details.type === "stylesheet" && details.frameId === 0) {
    const tabHost =
      (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
      originHost ||
      extractHost(details.url || "");
    attachDarkModeCssFilter(details, tabHost);
  }
  if (
    state.debugLoggingEnabled &&
    /(content-firebaseappcheck\.googleapis\.com|identitytoolkit\.googleapis\.com)/i.test(
      details.url || ""
    )
  ) {
    attachDebugErrorBodyCapture(details);
  }
}

function evaluateRequestBlocking(details, knownReqHost) {
  const url = details.url || "";
  if (!url.startsWith("http://") && !url.startsWith("https://")) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      tabOriginHosts.delete(details.tabId);
    }
    return {};
  }

  if (!state.enabled) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      const host = extractHost(url);
      if (host) tabOriginHosts.set(details.tabId, host);
    } else if (details.type === "stylesheet" && details.frameId === 0) {
      const tabHost =
        (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
        extractHost(details.documentUrl || details.originUrl || url);
      attachDarkModeCssFilter(details, tabHost);
    }
    return {};
  }

  const reqHost = knownReqHost !== undefined ? knownReqHost : extractHost(url);
  if (!reqHost) return {};

  if (isGoogleSignInHost(reqHost)) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      tabOriginHosts.set(details.tabId, reqHost);
    }
    maybeAttachPostMatchFilters(details, reqHost);
    return {};
  }

  const isMainFrame = details.type === "main_frame";
  const originHost = isMainFrame
    ? extractHost(details.originUrl || details.documentUrl || "")
    : (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
      extractHost(details.originUrl || details.documentUrl || "");

  if (isMainFrame) {
    if (isPageAllowlisted(reqHost) || filterRevision === "empty") {
      if (details.tabId >= 0) tabOriginHosts.set(details.tabId, reqHost);
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    }
  } else {
    if (originHost && isPageAllowlisted(originHost)) {
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    }
    if (matchesDomainSet(reqHost, state.customBlockedDomains)) {
      notifyBlocked(details, reqHost);
      sendWebDebugLog(
        "ADBLOCK",
        `CANCEL ${details.type} ${url} (origin=${details.originUrl || details.documentUrl || ""})`,
        isDetailsPrivate(details, null)
      );
      return { cancel: true };
    }
    // First-party RPC namespace of the heavy Google AI apps (batchexecute /
    // stream endpoints live under /_/). Never cancelled by filter rules.
    if (reqHost === "gemini.google.com" || reqHost === "aistudio.google.com") {
      const schemeEnd = url.indexOf("://");
      const pathStart = schemeEnd >= 0 ? url.indexOf("/", schemeEnd + 3) : -1;
      if (pathStart >= 0 && url.startsWith("/_/", pathStart)) {
        maybeAttachPostMatchFilters(details, originHost);
        return {};
      }
    }
    if (filterRevision === "empty") {
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    }
  }

  const reqType = details.type || "other";
  const reqMethod = String(details.method || "GET").toUpperCase();
  const sourceUrl = details.originUrl || details.documentUrl || "";
  const cacheable = reqMethod === "GET";
  const cacheUrlPart = url.length <= MAX_CACHE_URL_LEN ? url : hashCacheUrl(url);
  const cacheKey = reqType + "\u0001" + (originHost || "") + "\u0001" + reqHost + "\u0001" + cacheUrlPart;

  if (cacheable) {
    const cached = decisionCache.get(cacheKey);
    if (cached !== undefined) {
      // LRU promotion: move hot entry to the most-recent end of the Map.
      decisionCache.delete(cacheKey);
      decisionCache.set(cacheKey, cached);
      if (cached === 2 || cached === 3) {
        notifyBlocked(details, reqHost);
        sendWebDebugLog(
          "ADBLOCK",
          `CANCEL ${reqType} ${url} (origin=${details.originUrl || details.documentUrl || ""})`,
          isDetailsPrivate(details, null)
        );
        return { cancel: true };
      }
      if (isMainFrame && details.tabId >= 0) tabOriginHosts.set(details.tabId, reqHost);
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    }
  }

  const reqRev = filterRevision;
  let matchPromise = cacheable ? inFlightAbpMatch.get(cacheKey) : undefined;
  if (!matchPromise) {
    matchPromise = sendAbpMatchDetailWithTimeout({
      type: "abpMatchDetail",
      u: url,
      s: sourceUrl,
      h: reqHost,
      o: originHost || "",
      t: reqType,
      m: reqMethod
    }).then((detail) => {
      const act = detail && typeof detail.code === "number" ? detail.code : 0;
      // Redirect/rewrite outcomes are per-response; never cache them
      // as plain block/allow decisions.
      if (cacheable && reqRev === filterRevision && act !== 4 &&
          !detail.redirectName && !detail.redirectDataUrl && !detail.rewrittenUrl) {
        cacheDecision(cacheKey, act);
      }
      return detail;
    });
    if (cacheable) {
      inFlightAbpMatch.set(cacheKey, matchPromise);
      matchPromise.finally(() => {
        if (inFlightAbpMatch.get(cacheKey) === matchPromise) {
          inFlightAbpMatch.delete(cacheKey);
        }
      });
    }
  }
  return matchPromise
    .then((detail) => {
      const act = detail && typeof detail.code === "number" ? detail.code : 0;
      if (detail && (detail.redirectDataUrl || detail.redirectName)) {
        const redirectUrl =
          typeof detail.redirectDataUrl === "string" && detail.redirectDataUrl.startsWith("data:")
            ? detail.redirectDataUrl
            : buildRedirectDataUrl(detail);
        if (redirectUrl) {
          notifyBlocked(details, reqHost);
          sendWebDebugLog(
            "ADBLOCK",
            `REDIRECT ${detail.redirectName || "resource"} ${reqType} ${url} (origin=${sourceUrl})`,
            isDetailsPrivate(details, null)
          );
          return { redirectUrl };
        }
      }
      if (act === 2 || act === 3) {
        notifyBlocked(details, reqHost);
        sendWebDebugLog(
          "ADBLOCK",
          `CANCEL ${reqType} ${url} (origin=${sourceUrl})`,
          isDetailsPrivate(details, null)
        );
        return { cancel: true };
      }
      if (detail && typeof detail.rewrittenUrl === "string" && detail.rewrittenUrl && detail.rewrittenUrl !== url) {
        return { redirectUrl: detail.rewrittenUrl };
      }
      if (isMainFrame && details.tabId >= 0) tabOriginHosts.set(details.tabId, reqHost);
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    })
    .catch(() => {
      if (isMainFrame && details.tabId >= 0) tabOriginHosts.set(details.tabId, reqHost);
      maybeAttachPostMatchFilters(details, originHost);
      return {};
    });
}

function connectNativeBridge() {
  try {
    nativePort = browser.runtime.connectNative("dextopAdblock");
    nativePort.onMessage.addListener((msg) => {
      nativeReconnectDelayMs = 1000;
      if (!msg || typeof msg !== "object") return;
      if (msg.type === "config") {
        if (typeof msg.enabled === "boolean") {
          state.enabled = msg.enabled;
        }
        if (typeof msg.cosmeticEnabled === "boolean") {
          state.cosmeticEnabled = msg.cosmeticEnabled;
        }
        if (typeof msg.indonesianEnabled === "boolean") {
          state.indonesianEnabled = msg.indonesianEnabled;
        }
        if (typeof msg.sponsorBlockEnabled === "boolean") {
          state.sponsorBlockEnabled = msg.sponsorBlockEnabled;
        }
        if (typeof msg.blockYoutubeShorts === "boolean") {
          state.blockYoutubeShorts = msg.blockYoutubeShorts;
        }
        if (typeof msg.stealthMode === "boolean") {
          state.stealthMode = msg.stealthMode;
        }
        if (typeof msg.fingerprintingMode === "string") {
          state.fingerprintingMode = msg.fingerprintingMode;
        }
        if (typeof msg.identityPreset === "string") {
          state.identityPreset = msg.identityPreset;
        }
        if (typeof msg.deterministicNoiseEnabled === "boolean") {
          state.deterministicNoiseEnabled = msg.deterministicNoiseEnabled;
        }
        if (typeof msg.profileSeed === "string") {
          state.profileSeed = msg.profileSeed;
        }
        if (typeof msg.desktopUserAgent === "string") {
          state.desktopUserAgent = msg.desktopUserAgent;
        }
        if (typeof msg.screenPreset === "string") {
          state.screenPreset = msg.screenPreset;
        }
        if (typeof msg.screenWidth === "number") {
          state.screenWidth = msg.screenWidth;
        }
        if (typeof msg.screenHeight === "number") {
          state.screenHeight = msg.screenHeight;
        }
        if (typeof msg.screenDpr === "number") {
          state.screenDpr = msg.screenDpr;
        }
        if (typeof msg.hardwareConcurrency === "number") {
          state.hardwareConcurrency = msg.hardwareConcurrency;
        }
        if (typeof msg.maxTouchPoints === "number") {
          state.maxTouchPoints = msg.maxTouchPoints;
        }
        if (typeof msg.preventLanguageFingerprinting === "boolean") {
          state.preventLanguageFingerprinting = msg.preventLanguageFingerprinting;
        }
        if (typeof msg.localeOverride === "string") {
          state.localeOverride = msg.localeOverride;
        }
        if (typeof msg.effectiveLocaleTag === "string" && msg.effectiveLocaleTag) {
          state.effectiveLocaleTag = msg.effectiveLocaleTag;
        }
        if (typeof msg.reducedAcceptLanguage === "string" && msg.reducedAcceptLanguage) {
          state.reducedAcceptLanguage = msg.reducedAcceptLanguage;
        }
        if (typeof msg.timezoneOverride === "string") {
          state.timezoneOverride = msg.timezoneOverride;
        }
        if (typeof msg.engineFirefoxVersion === "string" && msg.engineFirefoxVersion) {
          state.engineFirefoxVersion = msg.engineFirefoxVersion;
        }
        if (typeof msg.debugLoggingEnabled === "boolean") {
          state.debugLoggingEnabled = msg.debugLoggingEnabled;
          syncDebugErrorListener();
          syncCompletedListener();
        }
        if (typeof msg.ohttpDnsActive === "boolean") {
          if (!msg.ohttpDnsActive && state.ohttpDnsActive) {
            notifiedOhttpBypassHosts.clear();
          }
          state.ohttpDnsActive = msg.ohttpDnsActive;
          syncCompletedListener();
        }
        if (msg.perfConfig && typeof msg.perfConfig === "object") {
          state.perfConfig = msg.perfConfig;
        }
        receivedNativeConfig = true;
        if (Array.isArray(msg.sponsorBlockCategories) && msg.sponsorBlockCategories.length > 0) {
          state.sponsorBlockCategories = msg.sponsorBlockCategories.map((c) => String(c));
        }
        if (Array.isArray(msg.allowlistedHosts)) {
          state.allowlistedHosts = new Set(
            msg.allowlistedHosts.map((h) => String(h).toLowerCase())
          );
        }
        persistCachedPrivacyState();
        syncDynamicPrivacyScript();
        syncSharedGenericCssRegistration();
        if (Array.isArray(msg.customBlockedDomains)) {
          state.customBlockedDomains = new Set(
            msg.customBlockedDomains.map((h) => String(h).toLowerCase())
          );
        }
        if (Array.isArray(msg.siteDesktopMobileHosts)) {
          state.siteDesktopMobileHosts = new Set(
            msg.siteDesktopMobileHosts.map((h) => String(h).toLowerCase())
          );
        }
        let darkChanged = false;
        if (typeof msg.globalDarkMode === "string") {
          const nextPolicy = msg.globalDarkMode.toUpperCase();
          if (nextPolicy !== state.globalDarkMode) {
            state.globalDarkMode = nextPolicy;
            darkChanged = true;
          }
        } else if (typeof msg.globalForceDarkMode === "boolean") {
          const nextPolicy = msg.globalForceDarkMode ? "ALWAYS_ON" : "AUTO";
          if (nextPolicy !== state.globalDarkMode) {
            state.globalDarkMode = nextPolicy;
            darkChanged = true;
          }
        }
        if (typeof msg.systemIsDark === "boolean" && msg.systemIsDark !== state.systemIsDark) {
          state.systemIsDark = msg.systemIsDark;
          darkChanged = true;
        }
        if (msg.darkModeOverrides && typeof msg.darkModeOverrides === "object") {
          const nextMap = new Map();
          for (const [k, v] of Object.entries(msg.darkModeOverrides)) {
            const h = String(k || "").trim().toLowerCase();
            const mode = String(v || "").toUpperCase();
            if (h && (mode === "ON" || mode === "OFF")) {
              nextMap.set(h, mode);
            }
          }
          if (
            nextMap.size !== state.darkModeOverrides.size ||
            [...nextMap.entries()].some(([k, v]) => state.darkModeOverrides.get(k) !== v)
          ) {
            state.darkModeOverrides = nextMap;
            darkChanged = true;
          }
        } else if (Array.isArray(msg.darkModeHosts)) {
          const nextMap = new Map();
          for (const h of msg.darkModeHosts) {
            const norm = String(h || "").trim().toLowerCase();
            if (norm) nextMap.set(norm, "ON");
          }
          if (
            nextMap.size !== state.darkModeOverrides.size ||
            [...nextMap.entries()].some(([k, v]) => state.darkModeOverrides.get(k) !== v)
          ) {
            state.darkModeOverrides = nextMap;
            darkChanged = true;
          }
        }
        if (darkChanged) {
          broadcastDarkModeToOpenTabs(true);
        }
        syncDarkModePrepaintScript();
      } else if (msg.type === "filterSyncMeta") {
        if (Array.isArray(msg.excludedGenericDomains)) {
          excludedGenericDomains = msg.excludedGenericDomains.map((h) => String(h).toLowerCase());
          excludedGenericDomainSet = new Set(excludedGenericDomains);
        }
        const rev = String(msg.revision || "empty");
        const cssValidated = Boolean(msg.cssValidated);
        if (rev !== filterRevision) {
          filterRevision = rev;
          decisionCache.clear();
          inFlightAbpMatch.clear();
          siteCosmeticCache.clear();
        }
        if (rev === "empty") {
          activePullState = null;
          genericCssValidatedRev = "";
          syncSharedGenericCssRegistration();
        } else if (cssValidated) {
          activePullState = null;
          genericCssValidatedRev = rev;
          syncSharedGenericCssRegistration();
        } else if (genericCssValidatedRev !== rev) {
          activePullState = {
            revision: rev,
            offset: 0,
            cssChunks: []
          };
          requestNextFilterChunk();
        } else {
          syncSharedGenericCssRegistration();
        }
      } else if (msg.type === "filterChunk" && activePullState) {
        const chunkRev = String(msg.revision || "");
        if (chunkRev !== activePullState.revision) return;
        const kind = String(msg.kind || "");
        if (kind !== "css") return;
        const data = typeof msg.data === "string" ? msg.data : "";
        activePullState.cssChunks.push(data);
        if (!msg.done) {
          activePullState.offset += data.length;
          requestNextFilterChunk();
        } else {
          const finalCss = activePullState.cssChunks.join("");
          const finalRev = activePullState.revision;
          activePullState = null;
          const rejected = collectRejectedSelectors(finalCss);
          browser.runtime
            .sendNativeMessage("dextopAdblock", {
              type: "setRejectedGeneric",
              revision: finalRev,
              rejected
            })
            .catch(() => {})
            .finally(() => {
              if (filterRevision === finalRev) {
                genericCssValidatedRev = finalRev;
                syncSharedGenericCssRegistration();
              }
            });
        }
      } else if (msg.type === "siteCosmeticResponse" && msg.requestId) {
        const entry = pendingSiteCosmeticRequests.get(String(msg.requestId));
        if (entry) {
          clearTimeout(entry.timer);
          pendingSiteCosmeticRequests.delete(String(msg.requestId));
          const siteCss = typeof msg.siteCss === "string" ? msg.siteCss : "";
          const genericCss = typeof msg.genericCss === "string" ? msg.genericCss : "";
          const excludedSelectors = Array.isArray(msg.excludedSelectors)
            ? msg.excludedSelectors.map((s) => String(s))
            : [];
          if (entry.cacheMeta) {
            if (siteCosmeticCache.size >= MAX_SITE_COSMETIC_CACHE) {
              const firstKey = siteCosmeticCache.keys().next().value;
              if (firstKey) siteCosmeticCache.delete(firstKey);
            }
            siteCosmeticCache.set(entry.cacheKey, { siteCss, excludedSelectors });
          }
          entry.resolve({ siteCss, genericCss, excludedSelectors });
        }
      } else if (msg.type === "braveCosmeticResponse" && msg.requestId) {
        const entry = pendingBraveCosmeticRequests.get(String(msg.requestId));
        if (entry) {
          clearTimeout(entry.timer);
          pendingBraveCosmeticRequests.delete(String(msg.requestId));
          entry.resolve({
            enabled: Boolean(msg.enabled),
            hideCss: typeof msg.hideCss === "string" ? msg.hideCss : "",
            exceptions: Array.isArray(msg.exceptions) ? msg.exceptions.map((s) => String(s)) : [],
            injectedScript: typeof msg.injectedScript === "string" ? msg.injectedScript : "",
            generichide: Boolean(msg.generichide),
            proceduralActions: Array.isArray(msg.proceduralActions)
              ? msg.proceduralActions.map((s) => String(s)).slice(0, 512)
              : []
          });
        }
      } else if (msg.type === "braveHiddenSelectorsResponse" && msg.requestId) {
        const entry = pendingBraveHiddenRequests.get(String(msg.requestId));
        if (entry) {
          clearTimeout(entry.timer);
          pendingBraveHiddenRequests.delete(String(msg.requestId));
          entry.resolve(typeof msg.css === "string" ? msg.css : "");
        }
      } else if (msg.type === "exportCookies" && msg.requestId) {
        const requestId = String(msg.requestId);
        handleExportCookies().then((res) => {
          if (nativePort) {
            try {
              nativePort.postMessage(Object.assign({ type: "cookieOpResult", requestId }, res));
            } catch (e) {}
          }
        });
      } else if (msg.type === "importCookies" && msg.requestId) {
        const requestId = String(msg.requestId);
        const cookiesJson = String(msg.cookiesJson || "[]");
        handleImportCookies(cookiesJson).then((res) => {
          if (nativePort) {
            try {
              nativePort.postMessage(Object.assign({ type: "cookieOpResult", requestId }, res));
            } catch (e) {}
          }
        });
      } else if (msg.type === "pipState") {
        const active = Boolean(msg.active);
        try {
          browser.tabs
            .query(active ? { active: true } : {})
            .then((tabs) => {
              if (!Array.isArray(tabs)) return;
              for (const t of tabs) {
                if (t && typeof t.id === "number") {
                  browser.tabs
                    .sendMessage(t.id, { type: "dextopPipState", active })
                    .catch(() => {});
                }
              }
            })
            .catch(() => {});
        } catch (e) {}
      } else if (msg.type === "pipCommand") {
        const command = String(msg.command || "");
        try {
          browser.tabs
            .query({ active: true })
            .then((tabs) => {
              if (!Array.isArray(tabs)) return;
              for (const t of tabs) {
                if (t && typeof t.id === "number") {
                  browser.tabs
                    .sendMessage(t.id, { type: "dextopPipCommand", command })
                    .catch(() => {});
                }
              }
            })
            .catch(() => {});
        } catch (e) {}
      } else if (msg.type === "startZapper" || msg.type === "stopZapper" || msg.type === "toggleLinkHints") {
        const fwdType =
          msg.type === "startZapper"
            ? "dextopStartZapper"
            : msg.type === "stopZapper"
            ? "dextopStopZapper"
            : "dextopToggleLinkHints";
        try {
          browser.tabs
            .query({ active: true })
            .then((tabs) => {
              if (!Array.isArray(tabs)) return;
              for (const t of tabs) {
                if (t && typeof t.id === "number") {
                  browser.tabs.sendMessage(t.id, { type: fwdType }).catch(() => {});
                }
              }
            })
            .catch(() => {});
        } catch (e) {}
      } else if (msg.type === "applySiteBoost") {
        const targetHost = String(msg.host || "");
        const boost = msg.boost || null;
        try {
          browser.tabs
            .query({})
            .then((tabs) => {
              if (!Array.isArray(tabs)) return;
              for (const t of tabs) {
                if (t && typeof t.id === "number") {
                  browser.tabs
                    .sendMessage(t.id, { type: "dextopApplySiteBoost", host: targetHost, boost })
                    .catch(() => {});
                }
              }
            })
            .catch(() => {});
        } catch (e) {}
      } else if (msg.type === "setSearchFilterRules") {
        browser.storage.local
          .set({
            dextop_search_filter_enabled: Boolean(msg.enabled),
            dextop_search_filter_rules: String(msg.rules || "")
          })
          .catch(() => {});
      } else if (msg.type === "siteBoostResponse" && msg.requestId) {
        const pending = pendingSiteBoosts.get(msg.requestId);
        if (pending) {
          pendingSiteBoosts.delete(msg.requestId);
          clearTimeout(pending.timer);
          pending.resolve({ boost: msg.boost || null });
        }
      } else if (msg.type === "mcpExec" && msg.requestId) {
        const requestId = String(msg.requestId);
        const targetUrl = String(msg.targetUrl || "");
        const code = String(msg.code || "null");
        const execOpts = {};
        if (typeof msg.tabId === "number") execOpts.tabId = msg.tabId;
        if (typeof msg.preferActive === "boolean") execOpts.preferActive = msg.preferActive;
        if (typeof msg.targetIncognito === "boolean") execOpts.targetIncognito = msg.targetIncognito;
        runMcpExec(targetUrl, code, Boolean(msg.allowPrivate), execOpts).then((res) => {
          if (nativePort) {
            try {
              nativePort.postMessage(Object.assign({ type: "mcpExecResult", requestId }, res));
            } catch (e) {}
          }
        });
      }    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
      activePullState = null;
      blockedEventQueue.length = 0;
      if (blockedFlushTimer !== null) {
        clearTimeout(blockedFlushTimer);
        blockedFlushTimer = null;
      }
      for (const [id, entry] of pendingSiteCosmeticRequests) {
        clearTimeout(entry.timer);
        entry.resolve({ siteCss: "", excludedSelectors: [] });
        pendingSiteCosmeticRequests.delete(id);
      }
      scheduleNativeReconnect();
    });
  } catch (e) {
    nativePort = null;
    scheduleNativeReconnect();
  }
}

let nativeReconnectTimer = null;
let nativeReconnectDelayMs = 1000;
function scheduleNativeReconnect() {
  if (nativeReconnectTimer !== null) return;
  const delay = nativeReconnectDelayMs;
  nativeReconnectDelayMs = Math.min(nativeReconnectDelayMs * 2, 30000);
  nativeReconnectTimer = setTimeout(() => {
    nativeReconnectTimer = null;
    connectNativeBridge();
  }, delay);
}

async function resolveActiveCookieStoreId() {
  try {
    const activeTabs = await browser.tabs.query({ active: true });
    const nonPrivActive = Array.isArray(activeTabs)
      ? activeTabs.find((t) => t && !t.incognito && t.cookieStoreId)
      : null;
    if (nonPrivActive) return nonPrivActive.cookieStoreId;
    const allTabs = await browser.tabs.query({});
    const nonPrivAny = Array.isArray(allTabs)
      ? allTabs.find((t) => t && !t.incognito && t.cookieStoreId)
      : null;
    if (nonPrivAny) return nonPrivAny.cookieStoreId;
  } catch (e) {}
  return "firefox-default";
}

async function handleExportCookies() {
  try {
    if (!browser.cookies || typeof browser.cookies.getAll !== "function") {
      return { ok: false, error: "Cookies API unavailable" };
    }
    const storeId = await resolveActiveCookieStoreId();
    const cookies = await browser.cookies.getAll({ storeId });
    const exported = (cookies || []).map((c) => {
      const out = {
        domain: c.domain,
        name: c.name,
        value: c.value,
        path: c.path || "/",
        secure: Boolean(c.secure),
        httpOnly: Boolean(c.httpOnly),
        hostOnly: Boolean(c.hostOnly),
        sameSite: c.sameSite || (c.secure ? "no_restriction" : "lax")
      };
      if (typeof c.expirationDate === "number" && Number.isFinite(c.expirationDate)) {
        out.expirationDate = c.expirationDate;
      }
      return out;
    });
    return {
      ok: true,
      count: exported.length,
      storeId,
      cookiesJson: JSON.stringify(exported, null, 2)
    };
  } catch (err) {
    return { ok: false, error: String((err && err.message) || err || "Export failed") };
  }
}

async function handleImportCookies(rawJson) {
  try {
    if (!browser.cookies || typeof browser.cookies.set !== "function") {
      return { ok: false, error: "Cookies API unavailable" };
    }
    const parsed = JSON.parse(String(rawJson || "[]"));
    const list = Array.isArray(parsed)
      ? parsed
      : (parsed && Array.isArray(parsed.cookies) ? parsed.cookies : null);
    if (!list) {
      return { ok: false, error: "Expected a JSON array of cookie objects" };
    }
    const storeId = await resolveActiveCookieStoreId();
    let imported = 0;
    let failed = 0;
    for (const item of list) {
      if (!item || typeof item !== "object" || !item.name || !item.domain) {
        failed++;
        continue;
      }
      try {
        const rawDomain = String(item.domain).trim();
        const hostForUrl = rawDomain.replace(/^\.+/, "");
        const path = item.path ? String(item.path) : "/";
        let secure = Boolean(item.secure);
        const ss = String(item.sameSite || "").toLowerCase();
        let normalizedSameSite = null;
        if (ss === "strict" || ss === "lax") {
          normalizedSameSite = ss;
        } else if (ss === "none" || ss === "no_restriction") {
          normalizedSameSite = "no_restriction";
          secure = true;
        }
        const url = `${secure ? "https" : "http"}://${hostForUrl}${path.startsWith("/") ? path : "/" + path}`;
        const details = {
          url,
          name: String(item.name),
          value: item.value != null ? String(item.value) : "",
          path,
          secure,
          httpOnly: Boolean(item.httpOnly),
          storeId
        };
        if (!item.hostOnly && rawDomain) {
          details.domain = rawDomain;
        }
        if (normalizedSameSite) {
          details.sameSite = normalizedSameSite;
        }
        if (typeof item.expirationDate === "number" && Number.isFinite(item.expirationDate)) {
          details.expirationDate = item.expirationDate;
        }
        await browser.cookies.set(details);
        imported++;
      } catch (e) {
        failed++;
      }
    }
    return { ok: true, imported, failed, storeId };
  } catch (err) {
    return { ok: false, error: String((err && err.message) || err || "Invalid cookies JSON") };
  }
}

async function runMcpExec(targetUrl, code, allowPrivate = false, options = {}) {
  try {
    const opts = options && typeof options === "object" ? options : {};
    const tabs = await browser.tabs.query({});
    let candidateTabs = allowPrivate ? tabs : tabs.filter((t) => !t.incognito);
    if (typeof opts.targetIncognito === "boolean") {
      candidateTabs = candidateTabs.filter((t) => Boolean(t.incognito) === opts.targetIncognito);
    }
    let target = null;
    if (typeof opts.tabId === "number") {
      target = candidateTabs.find((t) => t.id === opts.tabId) || null;
      if (!target) {
        return { ok: false, error: allowPrivate ? "Matching target tab not found" : "Matching non-private target tab not found" };
      }
    } else if (targetUrl) {
      if (opts.preferActive === false) {
        target =
          candidateTabs.find((t) => t.url === targetUrl && !t.active) ||
          candidateTabs.find((t) => t.url === targetUrl) ||
          null;
      } else {
        target =
          candidateTabs.find((t) => t.url === targetUrl && t.active) ||
          candidateTabs.find((t) => t.url === targetUrl) ||
          null;
      }
      if (!target) {
        return { ok: false, error: allowPrivate ? "Matching target tab not found" : "Matching non-private target tab not found" };
      }
    } else {
      target = candidateTabs.find((t) => t.active) || null;
    }
    if (!target || typeof target.id !== "number") {
      return { ok: false, error: allowPrivate ? "No active browser tab available" : "No active non-private browser tab available" };
    }
    const results = await browser.tabs.executeScript(target.id, {
      code,
      runAt: "document_idle"
    });
    const raw = Array.isArray(results) && results.length > 0 ? results[0] : null;
    return {
      ok: true,
      tabUrl: target.url || "",
      resultJson: typeof raw === "string" ? raw : JSON.stringify({ ok: true, value: raw })
    };
  } catch (e) {
    return {
      ok: false,
      error: String((e && e.message) || e || "executeScript failed")
    };
  }
}

const privateTabIds = new Set();

function isDetailsPrivate(details, sender) {
  if (sender && sender.tab && sender.tab.incognito) return true;
  if (details && details.incognito) return true;
  const tid = details ? details.tabId : -1;
  return typeof tid === "number" && tid >= 0 && privateTabIds.has(tid);
}

function sendWebDebugLog(category, message, isPrivate = false) {
  if (isPrivate || !state.debugLoggingEnabled || !nativePort) return;
  try {
    nativePort.postMessage({
      type: "webDebugLog",
      isPrivate: false,
      category: String(category || "NET"),
      message: String(message || "").slice(0, 1200)
    });
  } catch (e) {}
}

const blockedEventQueue = [];
let blockedFlushTimer = null;

function flushBlockedEventQueue() {
  blockedFlushTimer = null;
  if (!nativePort || blockedEventQueue.length === 0) {
    blockedEventQueue.length = 0;
    return;
  }
  const batch = blockedEventQueue.splice(0, blockedEventQueue.length);
  try {
    if (batch.length === 1) {
      nativePort.postMessage(batch[0]);
    } else {
      nativePort.postMessage({
        type: "blockedBatch",
        isPrivate: false,
        events: batch
      });
    }
  } catch (e) {}
}

function notifyBlockedHost(pageHost, blockedHost, resourceType, isPrivate = false) {
  if (isPrivate || !nativePort) return;
  if (blockedEventQueue.length < 120) {
    blockedEventQueue.push({
      type: "blocked",
      isPrivate: false,
      pageHost: pageHost || "",
      blockedHost: blockedHost || "tracker",
      resourceType: resourceType || "other"
    });
  }
  if (blockedFlushTimer === null) {
    blockedFlushTimer = setTimeout(flushBlockedEventQueue, 250);
  }
}

function notifyBlocked(details, reqHost) {
  if (isDetailsPrivate(details, null)) return;
  const pageHost =
    (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
    extractHost(details.originUrl || details.documentUrl || "");
  notifyBlockedHost(pageHost, reqHost, details.type, false);
}

function notifyFaviconDiscovered(pageUrl, iconUrl, isPrivate = false) {
  if (isPrivate || !nativePort || !pageUrl || !iconUrl) return;
  try {
    nativePort.postMessage({
      type: "favicon",
      isPrivate: false,
      pageUrl,
      iconUrl
    });
  } catch (e) {}
}

browser.tabs.onCreated.addListener((tab) => {
  if (tab && typeof tab.id === "number" && tab.incognito) {
    privateTabIds.add(tab.id);
  }
});

browser.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
  if (tab && tab.incognito) {
    privateTabIds.add(tabId);
  } else if (tab && tab.incognito === false) {
    privateTabIds.delete(tabId);
  }
  const url = changeInfo.url || (tab && tab.url) || "";
  if (url) {
    const host = extractHost(url);
    if (host) {
      tabOriginHosts.set(tabId, host);
    } else {
      tabOriginHosts.delete(tabId);
    }
  }
  if (tab && tab.incognito) return;
  const fav = changeInfo.favIconUrl || "";
  if (fav && url) {
    notifyFaviconDiscovered(url, fav, false);
  }
});

browser.tabs.onRemoved.addListener((tabId) => {
  tabOriginHosts.delete(tabId);
  privateTabIds.delete(tabId);
});

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    const reqUrl = details.url || "";
    const reqHost =
      reqUrl.startsWith("http://") || reqUrl.startsWith("https://") ? extractHost(reqUrl) : "";
    if (
      state.enabled &&
      state.blockYoutubeShorts &&
      reqHost &&
      /(^|\.)(youtube\.com|youtube-nocookie\.com)$/i.test(reqHost) &&
      !isPageAllowlisted(reqHost)
    ) {
      const schemeEnd = reqUrl.indexOf("://");
      const pathStart = schemeEnd >= 0 ? reqUrl.indexOf("/", schemeEnd + 3) : -1;
      const pathEnd = pathStart >= 0 ? (() => {
        const q = reqUrl.indexOf("?", pathStart);
        const h = reqUrl.indexOf("#", pathStart);
        if (q >= 0 && h >= 0) return q < h ? q : h;
        return q >= 0 ? q : (h >= 0 ? h : reqUrl.length);
      })() : -1;
      const pathname = pathStart >= 0 ? reqUrl.slice(pathStart, pathEnd) : "/";
      const isNocookieHost = /(^|\.)youtube-nocookie\.com$/i.test(reqHost);
      if (
        !isNocookieHost &&
        details.type === "main_frame" &&
        (pathname === "/shorts" || pathname.startsWith("/shorts/"))
      ) {
        const shortsMatch = pathname.match(/^\/shorts\/([a-zA-Z0-9_-]{11})(?:\/|$)/);
        let redirectUrl;
        if (shortsMatch) {
          const qIdx = reqUrl.indexOf("?", pathStart);
          let extraQuery = "";
          if (qIdx >= 0) {
            const hIdx = reqUrl.indexOf("#", qIdx);
            const rawSearch = hIdx >= 0 ? reqUrl.slice(qIdx + 1, hIdx) : reqUrl.slice(qIdx + 1);
            try {
              const params = new URLSearchParams(rawSearch);
              params.delete("v");
              extraQuery = params.toString();
            } catch (e) {
              extraQuery = "";
            }
          }
          redirectUrl = `https://${reqHost}/watch?v=${shortsMatch[1]}${extraQuery ? "&" + extraQuery : ""}`;
        } else {
          redirectUrl = `https://${reqHost}/`;
        }
        notifyBlockedHost(reqHost, "youtube-shorts", "shorts-redirect", isDetailsPrivate(details, null));
        return { redirectUrl };
      }
      if (/^\/youtubei\/v1\/reel(\/|$)/i.test(pathname)) {
        notifyBlockedHost(reqHost, "youtube-shorts-api", "xmlhttprequest", isDetailsPrivate(details, null));
        return { cancel: true };
      }
    }

    return evaluateRequestBlocking(details, reqHost);
  },
  { urls: ["http://*/*", "https://*/*"] },
  ["blocking"]
);

// $csp rules: append Brave-computed directives to document responses.
try {
  browser.webRequest.onHeadersReceived.addListener(
    (details) => {
      if (!state.enabled) return {};
      if (details.type !== "main_frame" && details.type !== "sub_frame") return {};
      const url = details.url || "";
      if (!url.startsWith("http://") && !url.startsWith("https://")) return {};
      return sendAbpCspWithTimeout(
        url,
        details.originUrl || details.documentUrl || "",
        details.type || "main_frame",
        details.method || "GET"
      ).then((directives) => {
        if (!directives) return {};
        const headers = Array.isArray(details.responseHeaders)
          ? details.responseHeaders.slice()
          : [];
        let idx = -1;
        for (let i = 0; i < headers.length; i++) {
          const h = headers[i];
          if (h && typeof h.name === "string" && h.name.toLowerCase() === "content-security-policy") {
            idx = i;
            break;
          }
        }
        if (idx >= 0) {
          const h = Object.assign({}, headers[idx]);
          if (!String(h.value || "").includes(directives)) {
            h.value = `${h.value || ""}; ${directives}`;
          }
          headers[idx] = h;
        } else {
          headers.push({ name: "Content-Security-Policy", value: directives });
        }
        return { responseHeaders: headers };
      });
    },
    { urls: ["http://*/*", "https://*/*"] },
    ["blocking", "responseHeaders"]
  );
} catch (e) {}

// All-site non-blocking media sniffer: captures live video/audio/HLS/DASH/YT streams
// with exact page URL and headers for the Download Media / Video sheet (never persisted).
try {
  const MEDIA_EXT_RE = /\.(mp4|webm|m4a|mp3|ogg|wav|flac|mkv|mov|m3u8|mpd)(\?|$|#)/i;
  const seenMediaByTab = new Map();
  browser.webRequest.onHeadersReceived.addListener(
    (details) => {
      try {
        const url = details.url || "";
        if (!url.startsWith("http://") && !url.startsWith("https://")) return;
        const headers = Array.isArray(details.responseHeaders) ? details.responseHeaders : [];
        let ct = "";
        let cl = -1;
        for (let i = 0; i < headers.length; i++) {
          const n = String((headers[i] && headers[i].name) || "").toLowerCase();
          if (n === "content-type") ct = String(headers[i].value || "").split(";")[0].trim().toLowerCase();
          else if (n === "content-length") cl = parseInt(headers[i].value, 10) || -1;
        }
        const isYtVideo = url.includes("googlevideo.com/videoplayback") && !url.includes("mime=image");
        const isHls = ct.includes("mpegurl") || /\.m3u8(\?|$|#)/i.test(url);
        const isDash = ct.includes("dash+xml") || /\.mpd(\?|$|#)/i.test(url);
        const isDirect = ct.startsWith("video/") || ct.startsWith("audio/") || MEDIA_EXT_RE.test(url);
        if (!isYtVideo && !isHls && !isDash && !isDirect) return;
        // Skip tiny UI click/notification sounds (<16 KiB) unless it's a manifest.
        if (!isHls && !isDash && cl > 0 && cl < 16384) return;
        const tabId = typeof details.tabId === "number" ? details.tabId : -1;
        const key = `${tabId}:${url.slice(0, 180)}`;
        if (seenMediaByTab.has(key)) return;
        if (seenMediaByTab.size > 256) seenMediaByTab.clear();
        seenMediaByTab.set(key, true);
        sendNativeJsonWithTimeout(
          {
            type: "mediaDetected",
            url,
            pageUrl: details.documentUrl || details.originUrl || "",
            mimeType: ct,
            contentLength: cl,
            referer: details.originUrl || details.documentUrl || "",
            userAgent: (typeof navigator !== "undefined" && navigator.userAgent) || ""
          },
          1500
        ).catch(() => {});
      } catch (e) {}
    },
    { urls: ["http://*/*", "https://*/*"] },
    ["responseHeaders"]
  );
} catch (e) {}

const DEFAULT_SB_CATEGORIES = [
  "sponsor",
  "selfpromo",
  "interaction",
  "intro",
  "outro",
  "music_offtopic",
  "preview",
  "filler",
  "poi_highlight"
];
const DEFAULT_SB_ACTION_TYPES = ["skip", "mute", "full", "poi"];

async function fetchSponsorBlockSegments(videoId, isPrivate = false) {
  if (isPrivate || !videoId || !/^[a-zA-Z0-9_-]{11}$/.test(videoId)) {
    return { ok: true, segments: [] };
  }
  const categories =
    Array.isArray(state.sponsorBlockCategories) && state.sponsorBlockCategories.length > 0
      ? state.sponsorBlockCategories
      : DEFAULT_SB_CATEGORIES;
  try {
    const res = await sendNativeJsonWithTimeout(
      {
        type: "fetchSponsorBlock",
        videoId,
        categories,
        actionTypes: DEFAULT_SB_ACTION_TYPES
      },
      12000
    );
    if (!res) return { ok: false, segments: [] };
    const ok = Boolean(res.ok !== false);
    const segments = Array.isArray(res.segments) ? res.segments : [];
    return { ok, segments };
  } catch (e) {
    return { ok: false, segments: [] };
  }
}

function reduceAcceptLanguageValue(rawHeaderValue) {
  if (state.fingerprintingMode === "STRICT") {
    return "en-US,en;q=0.9";
  }
  if (state.reducedAcceptLanguage) {
    return state.reducedAcceptLanguage;
  }
  const source = rawHeaderValue || "en-US";
  const first = String(source).split(",")[0].split(";")[0].trim().replace(/_/g, "-");
  if (!first) return "en-US,en;q=0.9";
  const parts = first.split("-").filter(Boolean);
  if (parts.length === 0) return "en-US,en;q=0.9";
  const base = parts[0].toLowerCase();
  if (parts.length === 1) return base;
  return `${base}-${parts[1].toUpperCase()},${base};q=0.9`;
}

browser.webRequest.onBeforeSendHeaders.addListener(
  (details) => {
    if (!state.enabled && !state.debugLoggingEnabled) return {};
    const headers = details.requestHeaders;
    if (!Array.isArray(headers) || headers.length === 0) return {};

    const reqHost = extractHost(details.url || "");
    const pageHost =
      (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
      extractHost(details.originUrl || details.documentUrl || "") ||
      reqHost;
    const allowlisted = isPageAllowlisted(pageHost) || isPageAllowlisted(reqHost);
    const bypassHeaders = !state.enabled || state.fingerprintingMode === "OFF" || allowlisted;
    const reduceLang =
      !bypassHeaders &&
      (state.preventLanguageFingerprinting ||
        Boolean(state.localeOverride) ||
        state.fingerprintingMode === "STRICT");

    const siteForcedMobile =
      state.siteDesktopMobileHosts &&
      state.siteDesktopMobileHosts.size > 0 &&
      (matchesDomainSet(pageHost, state.siteDesktopMobileHosts) ||
        matchesDomainSet(reqHost, state.siteDesktopMobileHosts));
    const uaHeader = headers.find((h) => h.name && h.name.toLowerCase() === "user-agent");
    const isDesktopRequest =
      !bypassHeaders &&
      !siteForcedMobile &&
      uaHeader &&
      uaHeader.value &&
      !/Android|Mobile|iPhone|iPad|iPod/i.test(uaHeader.value);

    let finalHeaders = headers;
    let modified = false;

    if (isDesktopRequest || reduceLang) {
      let filtered = null;
      const ensureFiltered = (upToIndex) => {
        if (filtered === null) {
          filtered = headers.slice(0, upToIndex);
        }
        return filtered;
      };
      let sawAcceptLanguage = false;

      for (let i = 0; i < headers.length; i++) {
        const h = headers[i];
        const lower = (h.name || "").toLowerCase();
        if (reduceLang && lower === "accept-language") {
          sawAcceptLanguage = true;
          const nextLang = reduceAcceptLanguageValue(h.value);
          if (nextLang !== h.value) {
            modified = true;
            ensureFiltered(i).push({ name: h.name, value: nextLang });
            continue;
          }
          if (filtered !== null) filtered.push(h);
          continue;
        }
        if (!isDesktopRequest) {
          if (filtered !== null) filtered.push(h);
          continue;
        }
        if (lower === "x-requested-with") {
          const val = (h.value || "").trim();
          // Never strip "X-Requested-With: XMLHttpRequest" (required by GitHub include-fragment, Rails, HTMX, etc.).
          if (!val || /^com\.dextop\.(rust|browser)$/i.test(val)) {
            modified = true;
            ensureFiltered(i);
            continue;
          }
        }
        // Never emit Chromium Sec-CH-UA-* headers from a Firefox browser (triggers anti-detect tampering).
        if (lower.startsWith("sec-ch-ua")) {
          modified = true;
          ensureFiltered(i);
          continue;
        }
        if (lower === "user-agent" && state.desktopUserAgent) {
          const nextUa = buildDesktopUaHeader(h.value);
          if (nextUa !== h.value) {
            modified = true;
            ensureFiltered(i).push({ name: h.name, value: nextUa });
            continue;
          }
        }
        if (filtered !== null) filtered.push(h);
      }

      if (reduceLang && !sawAcceptLanguage) {
        modified = true;
        ensureFiltered(headers.length).push({
          name: "Accept-Language",
          value: reduceAcceptLanguageValue("")
        });
      }

      if (modified && filtered !== null) {
        finalHeaders = filtered;
      }
    }

    if (
      state.debugLoggingEnabled &&
      !isDetailsPrivate(details, null) &&
      (details.type === "main_frame" ||
        /(aisandbox|recaptcha|clients6|flow\.google\.com|labs\.google|fingerprint\.com|fpjs\.io|fpcdn\.io)/i.test(details.url || ""))
    ) {
      const hMap = new Map();
      for (const h of finalHeaders) {
        if (h && h.name) hMap.set(h.name.toLowerCase(), String(h.value || ""));
      }
      sendWebDebugLog(
        "HDR",
        `${details.method || "GET"} ${details.url} | ua=${hMap.get("user-agent") || ""} | lang=${hMap.get("accept-language") || ""} | origin=${hMap.get("origin") || ""} | referer=${hMap.get("referer") || ""} | hasCookie=${hMap.has("cookie")} | hasAuth=${hMap.has("authorization")}`,
        false
      );
    }

    return modified ? { requestHeaders: finalHeaders } : {};
  },
  { urls: ["<all_urls>"] },
  ["blocking", "requestHeaders"]
);

const notifiedOhttpBypassHosts = new Set();

function onWebRequestCompleted(details) {
  // Hot-path exit: when neither OHTTP bypass nor debug logging is active,
  // do zero work on completed requests.
  if (!state.ohttpDnsActive && !state.debugLoggingEnabled) return;
  if (isDetailsPrivate(details, null)) return;
  const url = details.url || "";
  const status = details.statusCode || 0;
  // OHTTP 403 bypass runs regardless of debug logging (deduped per host);
  // only the human-readable logging below is gated on the debug flag.
  if (status === 403 && nativePort && state.ohttpDnsActive) {
    try {
      const host = extractHost(url);
      if (host && !notifiedOhttpBypassHosts.has(host) && notifiedOhttpBypassHosts.size < 256) {
        notifiedOhttpBypassHosts.add(host);
        nativePort.postMessage({ type: "ohttpBypass", isPrivate: false, host: host });
      }
    } catch (e) {}
  }
  if (!state.debugLoggingEnabled) return;
  const interesting =
    details.type === "main_frame" ||
    /(aisandbox|recaptcha|clients6|flow\.google\.com|labs\.google|apis\.google|accounts\.google|fingerprint\.com|fpjs\.io|fpcdn\.io)/i.test(url);
  if (status >= 400 || interesting) {
    sendWebDebugLog(
      status >= 400 ? "NET_HTTP_ERR" : "NET",
      `${status} ${details.method || "GET"} ${details.type || ""} ${url} (cached=${Boolean(details.fromCache)})`,
      false
    );
  }
}

let webRequestCompletedListenerRegistered = false;
function syncCompletedListener() {
  const want = Boolean(state.ohttpDnsActive || state.debugLoggingEnabled);
  if (want && !webRequestCompletedListenerRegistered) {
    try {
      browser.webRequest.onCompleted.addListener(onWebRequestCompleted, { urls: ["http://*/*", "https://*/*"] });
      webRequestCompletedListenerRegistered = true;
    } catch (e) {}
  } else if (!want && webRequestCompletedListenerRegistered) {
    try {
      browser.webRequest.onCompleted.removeListener(onWebRequestCompleted);
    } catch (e) {}
    webRequestCompletedListenerRegistered = false;
  }
}
syncCompletedListener();

function onWebRequestErrorOccurred(details) {
  if (!state.debugLoggingEnabled || isDetailsPrivate(details, null)) return;
  sendWebDebugLog(
    "NET_ERR",
    `${details.method || "GET"} ${details.type || ""} ${details.url || ""} -> ${details.error || "unknown"}`,
    false
  );
}

let webRequestErrorListenerRegistered = false;
function syncDebugErrorListener() {
  const want = Boolean(state.debugLoggingEnabled);
  if (want && !webRequestErrorListenerRegistered) {
    try {
      browser.webRequest.onErrorOccurred.addListener(onWebRequestErrorOccurred, { urls: ["<all_urls>"] });
      webRequestErrorListenerRegistered = true;
    } catch (e) {}
  } else if (!want && webRequestErrorListenerRegistered) {
    try {
      browser.webRequest.onErrorOccurred.removeListener(onWebRequestErrorOccurred);
    } catch (e) {}
    webRequestErrorListenerRegistered = false;
  }
}
syncDebugErrorListener();

browser.runtime.onMessage.addListener((message, sender) => {
  if (!message || typeof message !== "object") return undefined;

  if (message.type === "getCosmeticState") {
    const host = (message.host || extractHost(sender.url || "")).toLowerCase();
    const pathname = message.pathname || "";
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const topHost =
      (tabId >= 0 ? tabOriginHosts.get(tabId) : "") ||
      extractHost((sender && sender.tab && sender.tab.url) || "");
    const allowlisted =
      isPageAllowlisted(host) || (Boolean(topHost) && isPageAllowlisted(topHost));
    const siteProtected = state.enabled && !allowlisted;
    const active = siteProtected && state.cosmeticEnabled;
    const targetCosmeticHost = host || topHost;
    const perfPolicy = resolveHeavyPagePolicy(host || topHost, pathname);
    const buildPayload = (siteCss, genericCss, braveCosmetic) => ({
      active,
      enabled: siteProtected,
      indonesianEnabled: siteProtected && state.indonesianEnabled,
      sponsorBlockEnabled: siteProtected && state.sponsorBlockEnabled,
      blockYoutubeShorts: siteProtected && state.blockYoutubeShorts,
      stealthMode: state.stealthMode,
      fingerprintingMode: siteProtected ? state.fingerprintingMode : "OFF",
      preventLanguageFingerprinting:
        siteProtected &&
        state.preventLanguageFingerprinting &&
        (!state.stealthMode || state.fingerprintingMode === "STRICT"),
      reducedLanguageTag: (state.reducedAcceptLanguage || "en-US").split(",")[0].split(";")[0].trim(),
      sponsorBlockCategories: state.sponsorBlockCategories,
      debugLoggingEnabled: state.debugLoggingEnabled && !isDetailsPrivate(null, sender),
      siteCss: active ? siteCss : "",
      genericCss: active && !perfPolicy.skipGeneric ? genericCss : "",
      containmentCss: perfPolicy.containmentCss || "",
      braveCosmetic: braveCosmetic || null
    });

    if (!active || !targetCosmeticHost || filterRevision === "empty") {
      return Promise.resolve(buildPayload("", ""));
    }

    const cosmeticUrl =
      sender && sender.url ? sender.url : `https://${targetCosmeticHost}${pathname || "/"}`;

    // Predict upfront via excludedGenericDomainSet so sites with cosmetic
    // exclusions fetch filtered generic CSS in a single round-trip under anti-FOUC.
    const predictedExcluded =
      sharedGenericCssActive &&
      excludedGenericDomainSet.size > 0 &&
      matchesDomainSet(targetCosmeticHost, excludedGenericDomainSet);
    const wantGenericInline = !perfPolicy.skipGeneric && (!sharedGenericCssActive || predictedExcluded);
    return fetchBraveCosmeticFromNative(cosmeticUrl).then((braveRes) => {
      if (braveRes && braveRes.enabled) {
        return buildPayload("", "", braveRes);
      }
      return fetchSiteCosmeticFromNative(targetCosmeticHost, wantGenericInline).then((siteRes) => {
      if (perfPolicy.skipGeneric) {
        return buildPayload((siteRes && siteRes.siteCss) || "", "");
      }
      if (wantGenericInline) {
        return buildPayload(
          (siteRes && siteRes.siteCss) || "",
          (siteRes && siteRes.genericCss) || ""
        );
      }
      // Shared user stylesheet is active with excludeMatches for known
      // excluded domains; only fetch Rust-filtered generic CSS when this
      // host unexpectedly carries selector exclusions (e.g. wildcard rules).
      const hasExclusions =
        siteRes &&
        Array.isArray(siteRes.excludedSelectors) &&
        siteRes.excludedSelectors.length > 0;
      if (!hasExclusions) {
        return buildPayload((siteRes && siteRes.siteCss) || "", "");
      }
        return fetchSiteCosmeticFromNative(targetCosmeticHost, true).then((fullRes) =>
          buildPayload(
            (fullRes && fullRes.siteCss) || "",
            (fullRes && fullRes.genericCss) || ""
          )
        );
      });
    });
  }

  if (message.type === "registerBraveScriptlet") {
    const host = extractHost(message.host || (sender && sender.url) || "");
    const code = typeof message.code === "string" ? message.code : "";
    const isPriv = isDetailsPrivate(null, sender);
    if (
      !host ||
      !/^[a-z0-9.-]+$/i.test(host) ||
      !code ||
      code.length > 512 * 1024 ||
      isPriv ||
      !state.enabled ||
      !state.cosmeticEnabled ||
      isPageAllowlisted(host) ||
      typeof browser === "undefined" ||
      !browser.contentScripts ||
      typeof browser.contentScripts.register !== "function"
    ) {
      return Promise.resolve({ ok: false });
    }
    const existing = registeredBraveScriptlets.get(host);
    if (existing && existing.code === code) {
      return Promise.resolve({ ok: true, cached: true });
    }
    if (existing && existing.handle && typeof existing.handle.unregister === "function") {
      try { existing.handle.unregister(); } catch (e) {}
    }
    registeredBraveScriptlets.delete(host);
    while (registeredBraveScriptlets.size >= MAX_BRAVE_SCRIPTLET_HOSTS) {
      const oldestKey = registeredBraveScriptlets.keys().next().value;
      if (!oldestKey) break;
      const old = registeredBraveScriptlets.get(oldestKey);
      registeredBraveScriptlets.delete(oldestKey);
      if (old && old.handle && typeof old.handle.unregister === "function") {
        try { old.handle.unregister(); } catch (e) {}
      }
    }
    const safeMatch = `*://*.${host}/*`;
    return browser.contentScripts
      .register({
        matches: [safeMatch],
        js: [{ code }],
        runAt: "document_start",
        world: "MAIN",
        allFrames: false
      })
      .then(
        (handle) => {
          registeredBraveScriptlets.set(host, { code, handle });
          return { ok: true };
        },
        () => ({ ok: false })
      );
  }

  if (message.type === "braveHiddenSelectors") {
    const classes = Array.isArray(message.classes) ? message.classes.slice(0, 1000).map(String) : [];
    const ids = Array.isArray(message.ids) ? message.ids.slice(0, 1000).map(String) : [];
    const exceptions = Array.isArray(message.exceptions)
      ? message.exceptions.slice(0, 2000).map(String)
      : [];
    if (!classes.length && !ids.length) {
      return Promise.resolve({ css: "" });
    }
    return fetchBraveHiddenFromNative(classes, ids, exceptions).then((css) => ({ css: css || "" }));
  }

  if (message.type === "getDarkModeConfig") {
    const host = (message.host || extractHost(sender.url || "")).toLowerCase();
    return Promise.resolve(buildDarkModeTabConfig(host));
  }

  if (message.type === "reportDarkModeState") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    const host = (message.host || extractHost(sender.url || "")).toLowerCase();
    const detectedTheme = String(message.detectedTheme || "unknown");
    const effectiveState = String(message.state || "AUTO_OFF");
    if (host && (detectedTheme === "dark" || detectedTheme === "light")) {
      updateNativeDarkCache(host, detectedTheme === "dark", isPriv);
    }
    if (host && nativePort) {
      try {
        nativePort.postMessage({
          type: "darkModeState",
          isPrivate: isPriv,
          host,
          state: effectiveState,
          detectedTheme
        });
      } catch (e) {}
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "transformExternalCss") {
    const isPriv = isDetailsPrivate(null, sender);
    const host = extractHost((sender && (sender.url || (sender.tab && sender.tab.url))) || "");
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const topHost =
      (tabId >= 0 ? tabOriginHosts.get(tabId) : "") ||
      extractHost((sender && sender.tab && sender.tab.url) || "");
    const allowlisted =
      isPageAllowlisted(host) || (Boolean(topHost) && isPageAllowlisted(topHost));
    return transformExternalCssUrls(message.urls, { isPrivate: isPriv, allowlisted }).then((css) => ({ css }));
  }

  if (message.type === "webDebugEvent") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    if (!isPriv && message.message) {
      sendWebDebugLog(message.category || "JS", message.message, false);
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "fingerprintingBlocked") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    if (isPriv) return Promise.resolve({ ok: true });
    const host = extractHost(sender.url || "") || message.pageHost || "global";
    if (nativePort) {
      try {
        nativePort.postMessage({
          type: "fingerprintingBlocked",
          isPrivate: false,
          pageHost: host,
          vector: message.vector || "fp-shield"
        });
      } catch (e) {}
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "fetchSponsorBlock") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    const host = (message.host || extractHost(sender.url || "")).toLowerCase();
    const allowed = !isPriv && state.enabled && state.sponsorBlockEnabled && !isPageAllowlisted(host);
    if (!allowed) {
      return Promise.resolve({
        ok: true,
        enabled: false,
        videoId: message.videoId || "",
        segments: []
      });
    }
    return fetchSponsorBlockSegments(message.videoId, false).then((result) => ({
      ok: result.ok,
      enabled: true,
      videoId: message.videoId || "",
      segments: result.segments
    }));
  }

  if (message.type === "getAutoconsentState") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    const host = extractHost(message.url || (sender && sender.url) || "").toLowerCase();
    const allowed = !isPriv && state.enabled && state.autoconsentEnabled !== false && !isPageAllowlisted(host);
    return Promise.resolve({ enabled: allowed });
  }

  if (message.type === "getDarkSiteFix") {
    const host = (message.host || extractHost(sender && sender.url || "")).toLowerCase();
    if (!host) return Promise.resolve({ isDarkSite: false });
    return sendNativeJsonWithTimeout({ type: "getDarkSiteFix", host }, 2000)
      .then((res) => res || { isDarkSite: false })
      .catch(() => ({ isDarkSite: false }));
  }

  if (message.type === "fetchRydVotes") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    const host = extractHost((sender && sender.url) || "").toLowerCase();
    if (isPriv || !state.enabled || isPageAllowlisted(host)) {
      return Promise.resolve({ ok: false, votes: null });
    }
    return sendNativeJsonWithTimeout({ type: "fetchRydVotes", videoId: String(message.videoId || "") }, 8000)
      .then((res) => res || { ok: false, votes: null })
      .catch(() => ({ ok: false, votes: null }));
  }

  if (message.type === "fetchDeArrow") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    const host = extractHost((sender && sender.url) || "").toLowerCase();
    if (isPriv || !state.enabled || isPageAllowlisted(host)) {
      return Promise.resolve({ ok: false, branding: null });
    }
    return sendNativeJsonWithTimeout({ type: "fetchDeArrow", videoId: String(message.videoId || "") }, 8000)
      .then((res) => res || { ok: false, branding: null })
      .catch(() => ({ ok: false, branding: null }));
  }

  if (message.type === "scriptletBlocked") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    if (!isPriv) {
      const host = extractHost(sender.url || "") || message.pageHost || "youtube.com";
      notifyBlockedHost(host, message.blockedHost || "youtube-ad-scriptlet", "scriptlet", false);
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "reportFavicon") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    if (isPriv) return Promise.resolve({ ok: true });
    const pageUrl = message.pageUrl || (sender && sender.url) || "";
    const iconUrl = message.iconUrl || "";
    if (pageUrl && iconUrl) {
      notifyFaviconDiscovered(pageUrl, iconUrl, false);
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "videoDimensions") {
    if (
      !sender ||
      !sender.tab ||
      !sender.tab.active ||
      sender.tab.incognito ||
      (sender.frameId !== 0 && sender.frameId != null)
    ) {
      return Promise.resolve({ ok: true });
    }
    const w = Number(message.width) || 0;
    const h = Number(message.height) || 0;
    if (w > 0 && h > 0 && nativePort) {
      try {
        nativePort.postMessage({
          type: "videoDimensions",
          width: Math.round(w),
          height: Math.round(h)
        });
      } catch (e) {}
    }
    return Promise.resolve({ ok: true });
  }

  if (message.type === "openInNewTab") {
    const url = message.url || "";
    if (url && /^https?:\/\//i.test(url) && nativePort) {
      try {
        nativePort.postMessage({
          type: "openInNewTab",
          url,
          active: Boolean(message.active)
        });
      } catch (e) {}
    }
    return Promise.resolve({ ok: true });
  }

  if (
    message.type === "zapperRuleAdd" ||
    message.type === "zapperRuleUndo" ||
    message.type === "zapperRuleReset"
  ) {
    const incognito = Boolean(sender && sender.tab && sender.tab.incognito);
    if (!incognito && message.persist !== false && nativePort) {
      try {
        nativePort.postMessage({
          type: message.type,
          host: String(message.host || ""),
          selector: String(message.selector || "")
        });
      } catch (e) {}
    }
    return Promise.resolve({ ok: true, persisted: !incognito && message.persist !== false });
  }

  if (message.type === "getSearchFilterRules") {
    return browser.storage.local
      .get(["dextop_search_filter_enabled", "dextop_search_filter_rules"])
      .then((res) => ({
        enabled: res.dextop_search_filter_enabled !== false,
        rules: String(res.dextop_search_filter_rules || "")
      }))
      .catch(() => ({ enabled: false, rules: "" }));
  }

  if (message.type === "addSearchFilterRule") {
    const isPriv = Boolean(sender && sender.tab && sender.tab.incognito);
    if (isPriv) return Promise.resolve({ ok: false });
    const rule = String(message.rule || "").trim();
    if (!rule) return Promise.resolve({ ok: false });
    return browser.storage.local
      .get(["dextop_search_filter_rules"])
      .then((res) => {
        const cur = String(res.dextop_search_filter_rules || "").trim();
        const lines = cur ? cur.split(/\r?\n/) : [];
        if (!lines.includes(rule)) lines.push(rule);
        const next = lines.join("\n");
        return browser.storage.local.set({
          dextop_search_filter_enabled: true,
          dextop_search_filter_rules: next
        }).then(() => {
          if (nativePort) {
            try {
              nativePort.postMessage({ type: "searchFilterRuleAdded", rule });
            } catch (e) {}
          }
          return { ok: true, rules: next };
        });
      })
      .catch(() => ({ ok: false }));
  }

  if (message.type === "getSiteBoost") {
    const incognito = Boolean(sender && sender.tab && sender.tab.incognito);
    if (incognito || !nativePort) {
      return Promise.resolve({ boost: null });
    }
    const host = String(message.host || "");
    if (!host) return Promise.resolve({ boost: null });
    const requestId = "bst_" + Date.now() + "_" + Math.random().toString(36).slice(2, 8);
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        pendingSiteBoosts.delete(requestId);
        resolve({ boost: null });
      }, 1200);
      pendingSiteBoosts.set(requestId, { resolve, timer });
      try {
        nativePort.postMessage({ type: "getSiteBoost", requestId, host });
      } catch (e) {
        clearTimeout(timer);
        pendingSiteBoosts.delete(requestId);
        resolve({ boost: null });
      }
    });
  }

  return undefined;
});

const pendingSiteBoosts = new Map();
const registeredBraveScriptlets = new Map();
const MAX_BRAVE_SCRIPTLET_HOSTS = 32;

connectNativeBridge();
