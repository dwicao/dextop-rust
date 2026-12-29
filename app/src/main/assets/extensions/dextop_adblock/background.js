/* global DextopPrivacyBuilder, DextopAbpEngine */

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
  engineFirefoxVersion: "161.0",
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
    "music_offtopic"
  ],
  allowlistedHosts: new Set(),
  customBlockedDomains: new Set(),
  siteDesktopMobileHosts: new Set()
};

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
      // Every native config push (any shield toggle) lands here; skip the async
      // unregister/register churn when the effective privacy code is unchanged.
      if (code === lastSyncedDynamicPrivacyCode) return;
      if (dynamicPrivacyScriptHandle) {
        await dynamicPrivacyScriptHandle.unregister();
        dynamicPrivacyScriptHandle = null;
      }
      if (code) {
        dynamicPrivacyScriptHandle = await browser.contentScripts.register({
          matches: ["<all_urls>"],
          js: [{ code }],
          runAt: "document_start",
          world: "MAIN",
          allFrames: true,
          matchAboutBlank: true
        });
      }
      lastSyncedDynamicPrivacyCode = code;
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

const sponsorBlockCache = new Map();
const MAX_SB_CACHE = 100;

function buildDesktopUaHeader(rawUaValue) {
  if (state.desktopUserAgent) {
    return state.desktopUserAgent;
  }
  const m = String(rawUaValue || "").match(/Firefox\/(\d+(?:\.\d+)?)/i);
  const detected = m ? m[1] : "";
  const ver =
    detected && parseFloat(detected) >= 161
      ? detected
      : (state.engineFirefoxVersion || "161.0");
  return `Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:${ver}) Gecko/20100101 Firefox/${ver}`;
}

const tabOriginHosts = new Map();
let nativePort = null;

const abpMatcher =
  typeof DextopAbpEngine !== "undefined" ? new DextopAbpEngine.AbpMatcher() : null;
let filterRevision = "empty";
let validGenericSelectors = [];
let cachedGenericCss = "";
let excludedGenericDomains = [];
let sharedGenericCssHandle = null;
let sharedGenericCssSignature = "";
let sharedGenericCssActive = false;
const siteCosmeticCache = new Map();
const MAX_SITE_COSMETIC_CACHE = 150;
const pendingSiteCosmeticRequests = new Map();
let siteCosmeticReqCounter = 1;
let activePullState = null;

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

async function syncSharedGenericCssRegistration() {
  const want =
    Boolean(state.enabled) &&
    Boolean(state.cosmeticEnabled) &&
    Boolean(cachedGenericCss) &&
    typeof browser !== "undefined" &&
    browser.contentScripts &&
    typeof browser.contentScripts.register === "function";
  const excludes = want ? buildGenericExcludeMatches() : [];
  const sig = want ? `${filterRevision}|${excludes.length}|${excludes.join(",")}` : "off";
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
    const opts = {
      matches: ["<all_urls>"],
      css: [{ code: cachedGenericCss }],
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
}

function applyCompiledFilters(revision, netTsv, cssRawText, prevalidatedSelectors) {
  filterRevision = revision || "empty";
  if (abpMatcher) {
    abpMatcher.compileFromTsv(netTsv || "", filterRevision);
  }
  if (typeof DextopAbpEngine !== "undefined" && cssRawText) {
    if (Array.isArray(prevalidatedSelectors)) {
      validGenericSelectors = prevalidatedSelectors;
    } else {
      validGenericSelectors = DextopAbpEngine.filterValidSelectors(cssRawText);
      try {
        if (browser.storage && browser.storage.local && filterRevision !== "empty") {
          browser.storage.local
            .set({
              dextop_abp_valid_css: {
                revision: filterRevision,
                selectors: validGenericSelectors
              }
            })
            .catch(() => {});
        }
      } catch (e) {}
    }
    cachedGenericCss = DextopAbpEngine.formatSelectorBatches(validGenericSelectors);
  } else {
    validGenericSelectors = [];
    cachedGenericCss = "";
  }
  excludedGenericCacheKey = null;
  excludedGenericCacheCss = "";
  siteCosmeticCache.clear();
  syncSharedGenericCssRegistration();
}

(function hydrateCachedFilterLists() {
  try {
    if (browser.storage && browser.storage.local) {
      browser.storage.local
        .get(["dextop_abp_cache", "dextop_abp_valid_css"])
        .then((res) => {
          const cached = res && res.dextop_abp_cache;
          if (!cached || typeof cached !== "object") return;
          if (filterRevision !== "empty") return;
          const validCache = res && res.dextop_abp_valid_css;
          const prevalidated =
            validCache &&
            validCache.revision === cached.revision &&
            Array.isArray(validCache.selectors)
              ? validCache.selectors
              : null;
          applyCompiledFilters(cached.revision, cached.netTsv, cached.cssRaw, prevalidated);
        })
        .catch(() => {});
    }
  } catch (e) {}
})();

function persistCachedFilterLists(revision, netTsv, cssRaw) {
  try {
    if (browser.storage && browser.storage.local) {
      browser.storage.local
        .set({
          dextop_abp_cache: {
            revision,
            netTsv,
            cssRaw
          }
        })
        .catch(() => {});
    }
  } catch (e) {}
}

function requestNextFilterChunk() {
  if (!nativePort || !activePullState) return;
  try {
    nativePort.postMessage({
      type: "pullFilterChunk",
      kind: activePullState.kind,
      revision: activePullState.revision,
      offset: activePullState.offset,
      maxChars: 120000
    });
  } catch (e) {
    activePullState = null;
  }
}

function fetchSiteCosmeticFromNative(host) {
  if (!host || filterRevision === "empty") {
    return Promise.resolve({ siteCss: "", excludedSelectors: [] });
  }
  const cacheKey = `${filterRevision}|${host}`;
  if (siteCosmeticCache.has(cacheKey)) {
    return Promise.resolve(siteCosmeticCache.get(cacheKey));
  }
  if (!nativePort) {
    return Promise.resolve({ siteCss: "", excludedSelectors: [] });
  }
  const reqId = `sc_${siteCosmeticReqCounter++}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingSiteCosmeticRequests.delete(reqId);
      resolve({ siteCss: "", excludedSelectors: [] });
    }, 350);
    pendingSiteCosmeticRequests.set(reqId, { resolve, timer, cacheKey });
    try {
      nativePort.postMessage({
        type: "getSiteCosmetic",
        requestId: reqId,
        host
      });
    } catch (e) {
      clearTimeout(timer);
      pendingSiteCosmeticRequests.delete(reqId);
      resolve({ siteCss: "", excludedSelectors: [] });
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
  if (!host) return false;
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

function pruneYoutubeAdsInObject(node, depth = 0) {
  if (!node || typeof node !== "object" || depth > 24) return 0;
  if (depth === 0 && isLiveChatPayload(node)) return 0;
  let removed = 0;

  if (Array.isArray(node)) {
    for (let i = node.length - 1; i >= 0; i--) {
      const item = node[i];
      if (item && typeof item === "object") {
        let isAdItem = false;
        for (const key of YT_AD_KEYS) {
          if (Object.prototype.hasOwnProperty.call(item, key)) {
            isAdItem = true;
            break;
          }
        }
        if (isAdItem) {
          node.splice(i, 1);
          removed++;
          continue;
        }
        removed += pruneYoutubeAdsInObject(item, depth + 1);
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
      delete node[key].ptrackingUrl;
      delete node[key].atrUrl;
    } else {
      removed += pruneYoutubeAdsInObject(node[key], depth + 1);
    }
  }
  return removed;
}

const MAX_YT_JSON_FILTER_BYTES = 4 * 1024 * 1024;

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
        filter.write(event.data);
        return;
      }
      bufferedBytes += event.data.byteLength;
      if (bufferedBytes > MAX_YT_JSON_FILTER_BYTES) {
        bypassed = true;
        for (const c of chunks) filter.write(c);
        chunks.length = 0;
        filter.write(event.data);
        return;
      }
      chunks.push(event.data);
    };

    filter.onstop = () => {
      try {
        if (bypassed) return;
        let totalLen = 0;
        for (const c of chunks) totalLen += c.byteLength;
        const merged = new Uint8Array(totalLen);
        let offset = 0;
        for (const c of chunks) {
          merged.set(new Uint8Array(c), offset);
          offset += c.byteLength;
        }
        chunks.length = 0;
        const text = decoder.decode(merged);
        const parsed = JSON.parse(text);
        const removed = pruneYoutubeAdsInObject(parsed);
        if (removed > 0) {
          notifyBlockedHost(
            tabOriginHosts.get(details.tabId) || extractHost(details.url),
            "youtube-ad-payload",
            "json-prune",
            isDetailsPrivate(details, null)
          );
          filter.write(encoder.encode(JSON.stringify(parsed)));
        } else {
          filter.write(merged);
        }
      } catch (e) {
        for (const c of chunks) {
          filter.write(c);
        }
      } finally {
        chunks.length = 0;
        filter.close();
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

function shouldBlockRequest(details, knownReqHost) {
  const url = details.url || "";
  if (!url.startsWith("http://") && !url.startsWith("https://")) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      tabOriginHosts.delete(details.tabId);
    }
    return false;
  }

  if (!state.enabled) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      const host = extractHost(url);
      if (host) tabOriginHosts.set(details.tabId, host);
    }
    return false;
  }

  const reqHost = knownReqHost !== undefined ? knownReqHost : extractHost(url);
  if (!reqHost) return false;

  if (isGoogleSignInHost(reqHost)) {
    if (details.type === "main_frame" && details.tabId >= 0) {
      tabOriginHosts.set(details.tabId, reqHost);
    }
    return false;
  }

  if (details.type === "main_frame") {
    const originHost = extractHost(details.originUrl || details.documentUrl || "");
    if (!isPageAllowlisted(reqHost) && abpMatcher && abpMatcher.ruleCount > 0) {
      const abpRes = abpMatcher.match(url, reqHost, originHost, "main_frame");
      if (abpRes.action === "block") return true;
    }
    if (details.tabId >= 0) {
      tabOriginHosts.set(details.tabId, reqHost);
    }
    return false;
  }

  const originHost =
    (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
    extractHost(details.originUrl || details.documentUrl || "");

  if (originHost && isPageAllowlisted(originHost)) {
    return false;
  }

  if (matchesDomainSet(reqHost, state.customBlockedDomains)) {
    return true;
  }

  // First-party RPC namespace of the heavy Google AI apps (batchexecute /
  // stream endpoints live under /_/). A filter rule matching the app's
  // own chat transport leaves the page spinning forever, so this
  // namespace on these exact hosts is never cancelled. Explicit user
  // domain blocks above still win.
  if (reqHost === "gemini.google.com" || reqHost === "aistudio.google.com") {
    const schemeEnd = url.indexOf("://");
    const pathStart = schemeEnd >= 0 ? url.indexOf("/", schemeEnd + 3) : -1;
    if (pathStart >= 0 && url.startsWith("/_/", pathStart)) {
      return false;
    }
  }

  if (abpMatcher && abpMatcher.ruleCount > 0) {
    const abpRes = abpMatcher.match(url, reqHost, originHost, details.type || "other");
    if (abpRes.action === "allow") {
      return false;
    }
    if (abpRes.action === "block") {
      return true;
    }
  }

  return false;
}

function connectNativeBridge() {
  try {
    nativePort = browser.runtime.connectNative("dextopAdblock");
    nativePort.onMessage.addListener((msg) => {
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
        }
        if (typeof msg.ohttpDnsActive === "boolean") {
          if (!msg.ohttpDnsActive && state.ohttpDnsActive) {
            notifiedOhttpBypassHosts.clear();
          }
          state.ohttpDnsActive = msg.ohttpDnsActive;
        }
        if (msg.perfConfig && typeof msg.perfConfig === "object") {
          state.perfConfig = msg.perfConfig;
        }
        receivedNativeConfig = true;
        persistCachedPrivacyState();
        syncDynamicPrivacyScript();
        if (Array.isArray(msg.sponsorBlockCategories) && msg.sponsorBlockCategories.length > 0) {
          state.sponsorBlockCategories = msg.sponsorBlockCategories.map((c) => String(c));
          sponsorBlockCache.clear();
        }
        if (Array.isArray(msg.allowlistedHosts)) {
          state.allowlistedHosts = new Set(
            msg.allowlistedHosts.map((h) => String(h).toLowerCase())
          );
        }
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
      } else if (msg.type === "filterSyncMeta") {
        if (Array.isArray(msg.excludedGenericDomains)) {
          excludedGenericDomains = msg.excludedGenericDomains.map((h) => String(h).toLowerCase());
        }
        const rev = String(msg.revision || "empty");
        if (rev === "empty") {
          activePullState = null;
          applyCompiledFilters("empty", "", "");
          persistCachedFilterLists("empty", "", "");
        } else if (rev !== filterRevision) {
          activePullState = {
            revision: rev,
            kind: "net",
            offset: 0,
            netChunks: [],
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
        if (kind !== activePullState.kind) return;
        const data = typeof msg.data === "string" ? msg.data : "";
        if (kind === "net") {
          activePullState.netChunks.push(data);
        } else {
          activePullState.cssChunks.push(data);
        }
        if (!msg.done) {
          activePullState.offset += data.length;
          requestNextFilterChunk();
        } else if (kind === "net") {
          activePullState.kind = "css";
          activePullState.offset = 0;
          requestNextFilterChunk();
        } else {
          const finalNet = activePullState.netChunks.join("");
          const finalCss = activePullState.cssChunks.join("");
          const finalRev = activePullState.revision;
          activePullState = null;
          applyCompiledFilters(finalRev, finalNet, finalCss);
          persistCachedFilterLists(finalRev, finalNet, finalCss);
        }
      } else if (msg.type === "siteCosmeticResponse" && msg.requestId) {
        const entry = pendingSiteCosmeticRequests.get(String(msg.requestId));
        if (entry) {
          clearTimeout(entry.timer);
          pendingSiteCosmeticRequests.delete(String(msg.requestId));
          const siteCss = typeof msg.siteCss === "string" ? msg.siteCss : "";
          const excludedSelectors = Array.isArray(msg.excludedSelectors)
            ? msg.excludedSelectors.map((s) => String(s))
            : [];
          const value = { siteCss, excludedSelectors };
          if (siteCosmeticCache.size >= MAX_SITE_COSMETIC_CACHE) {
            const firstKey = siteCosmeticCache.keys().next().value;
            if (firstKey) siteCosmeticCache.delete(firstKey);
          }
          siteCosmeticCache.set(entry.cacheKey, value);
          entry.resolve(value);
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
      } else if (msg.type === "mcpExec" && msg.requestId) {
        const requestId = String(msg.requestId);
        const targetUrl = String(msg.targetUrl || "");
        const code = String(msg.code || "null");
        runMcpExec(targetUrl, code).then((res) => {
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
      for (const [id, entry] of pendingSiteCosmeticRequests) {
        clearTimeout(entry.timer);
        entry.resolve({ siteCss: "", excludedSelectors: [] });
        pendingSiteCosmeticRequests.delete(id);
      }
      setTimeout(connectNativeBridge, 1500);
    });
  } catch (e) {
    nativePort = null;
  }
}

async function resolveActiveCookieStoreId() {
  try {
    const activeTabs = await browser.tabs.query({ active: true });
    if (Array.isArray(activeTabs) && activeTabs.length > 0 && activeTabs[0].cookieStoreId) {
      return activeTabs[0].cookieStoreId;
    }
    const allTabs = await browser.tabs.query({});
    if (Array.isArray(allTabs) && allTabs.length > 0 && allTabs[0].cookieStoreId) {
      return allTabs[0].cookieStoreId;
    }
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
        sameSite: c.sameSite || "no_restriction"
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
        const secure = Boolean(item.secure);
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
        if (!item.hostOnly && rawDomain.startsWith(".")) {
          details.domain = rawDomain;
        } else if (!item.hostOnly && rawDomain) {
          details.domain = rawDomain;
        }
        const ss = String(item.sameSite || "").toLowerCase();
        if (ss === "strict" || ss === "lax" || ss === "no_restriction") {
          details.sameSite = ss;
        } else if (ss === "none") {
          details.sameSite = "no_restriction";
          details.secure = true;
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

async function runMcpExec(targetUrl, code) {
  try {
    const tabs = await browser.tabs.query({});
    const nonPrivateTabs = tabs.filter((t) => !t.incognito);
    let target = null;
    if (targetUrl) {
      target =
        nonPrivateTabs.find((t) => t.url === targetUrl && t.active) ||
        nonPrivateTabs.find((t) => t.url === targetUrl) ||
        null;
      if (!target) {
        return { ok: false, error: "Matching non-private target tab not found" };
      }
    } else {
      target = nonPrivateTabs.find((t) => t.active) || nonPrivateTabs[0] || null;
    }
    if (!target || typeof target.id !== "number") {
      return { ok: false, error: "No active non-private browser tab available" };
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
      if (
        details.type === "main_frame" &&
        (pathname === "/shorts" || pathname.startsWith("/shorts/"))
      ) {
        const shortsMatch = pathname.match(/^\/shorts\/([a-zA-Z0-9_-]{11})(?:\/|$)/);
        const redirectUrl = shortsMatch
          ? `https://${reqHost}/watch?v=${shortsMatch[1]}`
          : `https://${reqHost}/`;
        notifyBlockedHost(reqHost, "youtube-shorts", "shorts-redirect");
        return { redirectUrl };
      }
      if (/^\/youtubei\/v1\/reel(\/|$)/i.test(pathname)) {
        notifyBlockedHost(reqHost, "youtube-shorts-api", "xmlhttprequest");
        return { cancel: true };
      }
    }

    if (shouldBlockRequest(details, reqHost)) {
      notifyBlocked(details, reqHost);
      sendWebDebugLog(
        "ADBLOCK",
        `CANCEL ${details.type} ${details.url} (origin=${details.originUrl || details.documentUrl || ""})`,
        isDetailsPrivate(details, null)
      );
      return { cancel: true };
    }

    if (
      state.enabled &&
      (details.type === "xmlhttprequest" || details.type === "other") &&
      isYoutubeApiJsonUrl(details.url || "")
    ) {
      const originHost =
        (details.tabId >= 0 ? tabOriginHosts.get(details.tabId) : "") ||
        extractHost(details.originUrl || details.documentUrl || details.url);
      if (!isPageAllowlisted(originHost)) {
        attachYoutubeJsonFilter(details);
      }
    }

    if (
      state.debugLoggingEnabled &&
      /(content-firebaseappcheck\.googleapis\.com|identitytoolkit\.googleapis\.com)/i.test(
        details.url || ""
      )
    ) {
      attachDebugErrorBodyCapture(details);
    }

    return {};
  },
  { urls: ["<all_urls>"] },
  ["blocking"]
);

async function sha256Prefix4(input) {
  const bytes = new TextEncoder().encode(input);
  const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
  const hashArray = Array.from(new Uint8Array(hashBuffer));
  const hex = hashArray.map((b) => b.toString(16).padStart(2, "0")).join("");
  return hex.slice(0, 4);
}

async function fetchSponsorBlockSegments(videoId, isPrivate = false) {
  if (!videoId || !/^[a-zA-Z0-9_-]{11}$/.test(videoId)) return [];
  if (!isPrivate && sponsorBlockCache.has(videoId)) {
    return sponsorBlockCache.get(videoId);
  }
  const controller = typeof AbortController === "function" ? new AbortController() : null;
  const timeoutId = controller ? setTimeout(() => controller.abort(), 8000) : null;
  try {
    const prefix = await sha256Prefix4(videoId);
    const categories =
      Array.isArray(state.sponsorBlockCategories) && state.sponsorBlockCategories.length > 0
        ? state.sponsorBlockCategories
        : ["sponsor", "selfpromo", "interaction", "intro", "outro", "music_offtopic"];
    const categoriesParam = encodeURIComponent(JSON.stringify(categories));
    const apiUrl = `https://sponsor.ajay.app/api/skipSegments/${prefix}?categories=${categoriesParam}`;
    const res = await fetch(apiUrl, {
      method: "GET",
      credentials: "omit",
      signal: controller ? controller.signal : undefined
    });
    if (!res.ok && res.status !== 404) {
      // Transient HTTP/network error: do not poison cache with empty result
      return [];
    }
    let matched = [];
    if (res.ok) {
      const payload = await res.json();
      if (Array.isArray(payload)) {
        const entry = payload.find((item) => item && item.videoID === videoId);
        if (entry && Array.isArray(entry.segments)) {
          matched = entry.segments.filter(
            (s) => s && Array.isArray(s.segment) && s.segment.length >= 2 && Number(s.segment[1]) > Number(s.segment[0])
          );
        }
      }
    }
    if (!isPrivate) {
      if (sponsorBlockCache.size >= MAX_SB_CACHE) {
        const oldestKey = sponsorBlockCache.keys().next().value;
        if (oldestKey !== undefined) sponsorBlockCache.delete(oldestKey);
      }
      sponsorBlockCache.set(videoId, matched);
    }
    return matched;
  } catch (e) {
    return [];
  } finally {
    if (timeoutId !== null) clearTimeout(timeoutId);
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
      const filtered = [];
      let sawAcceptLanguage = false;

      for (const h of headers) {
        const lower = (h.name || "").toLowerCase();
        if (reduceLang && lower === "accept-language") {
          sawAcceptLanguage = true;
          const nextLang = reduceAcceptLanguageValue(h.value);
          if (nextLang !== h.value) modified = true;
          filtered.push({
            name: h.name,
            value: nextLang
          });
          continue;
        }
        if (!isDesktopRequest) {
          filtered.push(h);
          continue;
        }
        if (lower === "x-requested-with") {
          const val = (h.value || "").trim();
          // Never strip "X-Requested-With: XMLHttpRequest" (required by GitHub include-fragment, Rails, HTMX, etc.).
          if (!val || /^com\.dextop\.browser$/i.test(val)) {
            modified = true;
            continue;
          }
        }
        // Never emit Chromium Sec-CH-UA-* headers from a Firefox browser (triggers anti-detect tampering).
        if (lower.startsWith("sec-ch-ua")) {
          modified = true;
          continue;
        }
        if (lower === "user-agent" && state.desktopUserAgent) {
          const nextUa = buildDesktopUaHeader(h.value);
          if (nextUa !== h.value) modified = true;
          filtered.push({ name: h.name, value: nextUa });
        } else {
          filtered.push(h);
        }
      }

      if (reduceLang && !sawAcceptLanguage) {
        modified = true;
        filtered.push({
          name: "Accept-Language",
          value: reduceAcceptLanguageValue("")
        });
      }

      if (modified) {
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
let excludedGenericCacheKey = null;
let excludedGenericCacheCss = "";

browser.webRequest.onCompleted.addListener(
  (details) => {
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
  },
  { urls: ["<all_urls>"] }
);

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
    const buildPayload = (siteCss, genericCss) => ({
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
      containmentCss: perfPolicy.containmentCss || ""
    });

    if (!active || !targetCosmeticHost || filterRevision === "empty") {
      return Promise.resolve(buildPayload("", ""));
    }

    return fetchSiteCosmeticFromNative(targetCosmeticHost).then((siteRes) => {
      if (perfPolicy.skipGeneric) {
        return buildPayload((siteRes && siteRes.siteCss) || "", "");
      }
      // When the shared user stylesheet is registered with excludeMatches for
      // heavy, allowlisted, and exception domains, avoid shipping 352 KB of
      // generic CSS over IPC or creating per-frame <style> nodes.
      if (sharedGenericCssActive) {
        const hasExclusions =
          siteRes &&
          Array.isArray(siteRes.excludedSelectors) &&
          siteRes.excludedSelectors.length > 0;
        if (!hasExclusions) {
          return buildPayload((siteRes && siteRes.siteCss) || "", "");
        }
      }
      let genericCss = cachedGenericCss;
      if (
        siteRes &&
        Array.isArray(siteRes.excludedSelectors) &&
        siteRes.excludedSelectors.length > 0 &&
        typeof DextopAbpEngine !== "undefined" &&
        validGenericSelectors.length > 0
      ) {
        const excludedCacheKey = filterRevision + "|" + targetCosmeticHost;
        if (excludedCacheKey === excludedGenericCacheKey) {
          genericCss = excludedGenericCacheCss;
        } else {
          genericCss = DextopAbpEngine.formatSelectorBatches(
            validGenericSelectors,
            new Set(siteRes.excludedSelectors)
          );
          excludedGenericCacheKey = excludedCacheKey;
          excludedGenericCacheCss = genericCss;
        }
      }
      return buildPayload((siteRes && siteRes.siteCss) || "", genericCss);
    });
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
      return Promise.resolve({ enabled: false, videoId: message.videoId || "", segments: [] });
    }
    return fetchSponsorBlockSegments(message.videoId, false).then((segments) => ({
      enabled: true,
      videoId: message.videoId || "",
      segments
    }));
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

  return undefined;
});

connectNativeBridge();
