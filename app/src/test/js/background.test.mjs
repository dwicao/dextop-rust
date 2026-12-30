import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const extDir = path.resolve(__dirname, "../../main/assets/extensions/dextop_adblock");
const bgSrc = fs.readFileSync(path.join(extDir, "background.js"), "utf8");
const require = createRequire(import.meta.url);
const darkEngine = require(path.join(extDir, "dark_engine.js"));
const noiseBuilder = require(path.join(extDir, "noise_builder.js"));

function loadBackgroundHarness({ fetchImpl, tabsQueryImpl } = {}) {
  const registeredPrepaint = [];
  const sentNativeMessages = [];
  let nativeReplyImpl = () => Promise.resolve("{}");
  let activeTimers = 0;

  const fakeEvent = () => {
    const listeners = [];
    return {
      listeners,
      addListener(fn) { listeners.push(fn); },
      removeListener(fn) {
        const idx = listeners.indexOf(fn);
        if (idx >= 0) listeners.splice(idx, 1);
      },
      hasListener: (fn) => listeners.includes(fn)
    };
  };
  const nativeOnMessage = fakeEvent();
  const runtimeOnMessage = fakeEvent();
  const onBeforeRequest = fakeEvent();
  const browser = {
    runtime: {
      onMessage: runtimeOnMessage,
      onInstalled: fakeEvent(),
      onStartup: fakeEvent(),
      connectNative: () => ({
        onMessage: nativeOnMessage,
        onDisconnect: fakeEvent(),
        postMessage(m) { sentNativeMessages.push(m); }
      }),
      sendNativeMessage: (app, payload) => nativeReplyImpl(app, payload)
    },
    webRequest: {
      onBeforeRequest,
      onBeforeSendHeaders: fakeEvent(),
      onCompleted: fakeEvent(),
      onErrorOccurred: fakeEvent(),
      onHeadersReceived: fakeEvent(),
      filterResponseData: null
    },
    contentScripts: {
      register: async (opts) => {
        const entry = { opts, unregistered: false };
        registeredPrepaint.push(entry);
        return { unregister: async () => { entry.unregistered = true; } };
      }
    },
    tabs: {
      query: tabsQueryImpl || (async () => []),
      sendMessage: async () => {},
      executeScript: async (_tabId, opts) => [`{"ran":true,"code":${JSON.stringify(opts.code)}}`],
      onCreated: fakeEvent(),
      onUpdated: fakeEvent(),
      onRemoved: fakeEvent()
    },
    cookies: { getAll: async () => [], set: async () => {} },
    storage: { local: { get: async () => ({}), set: async () => {}, remove: async () => {} } }
  };

  const ctx = vm.createContext({
    browser,
    console: { log() {}, warn() {}, error() {} },
    URL,
    URLSearchParams,
    AbortController,
    TextEncoder,
    TextDecoder,
    Uint8Array,
    Map,
    Set,
    WeakSet,
    Promise,
    DextopDarkEngine: darkEngine,
    DextopPrivacyBuilder: noiseBuilder,
    fetch: fetchImpl || (async () => ({ ok: false, headers: { get: () => "" }, text: async () => "" })),
    setTimeout: (fn, ms) => {
      activeTimers++;
      const id = setTimeout(() => {
        activeTimers = Math.max(0, activeTimers - 1);
        fn();
      }, ms);
      return id;
    },
    clearTimeout: (id) => {
      activeTimers = Math.max(0, activeTimers - 1);
      clearTimeout(id);
    }
  });

  vm.runInContext(bgSrc, ctx);
  return {
    ctx,
    registeredPrepaint,
    sentNativeMessages,
    nativeOnMessage,
    runtimeOnMessage,
    onBeforeRequest,
    setNativeReplyImpl: (fn) => { nativeReplyImpl = fn; },
    getActiveTimers: () => activeTimers
  };
}

test("parseNativeJsonReply handles JSON strings, objects, and invalid inputs", () => {
  const { ctx } = loadBackgroundHarness();
  assert.deepEqual(Array.from(Object.entries(ctx.parseNativeJsonReply('{"code":2}'))), [["code", 2]]);
  const obj = { ok: true };
  assert.equal(ctx.parseNativeJsonReply(obj), obj);
  assert.equal(ctx.parseNativeJsonReply("{broken"), null);
  assert.equal(ctx.parseNativeJsonReply(null), null);
  assert.equal(ctx.parseNativeJsonReply(42), null);
});

test("sendNativeJsonWithTimeout resolves parsed JSON, times out, and cleans up on sync throw", async () => {
  const h = loadBackgroundHarness();

  h.setNativeReplyImpl(() => Promise.resolve('{"css":".x{display:none}"}'));
  const ok = await h.ctx.sendNativeJsonWithTimeout({ type: "getGenericCss" }, 200);
  assert.equal(ok.css, ".x{display:none}");
  assert.equal(h.getActiveTimers(), 0);

  h.setNativeReplyImpl(() => new Promise(() => {}));
  await assert.rejects(() => h.ctx.sendNativeJsonWithTimeout({ type: "x" }, 25), /native message timeout/);
  assert.equal(h.getActiveTimers(), 0);

  h.setNativeReplyImpl(() => { throw new Error("sync boom"); });
  await assert.rejects(() => h.ctx.sendNativeJsonWithTimeout({ type: "x" }, 500), /sync boom/);
  assert.equal(h.getActiveTimers(), 0);
});

test("toDarkHostMatchPatterns normalizes hosts and rejects invalid inputs", () => {
  const { ctx } = loadBackgroundHarness();
  assert.deepEqual(Array.from(ctx.toDarkHostMatchPatterns("GitHub.com.")), ["*://*.github.com/*", "*://github.com/*"]);
  assert.deepEqual(Array.from(ctx.toDarkHostMatchPatterns("localhost")), ["*://localhost/*"]);
  assert.deepEqual(Array.from(ctx.toDarkHostMatchPatterns("bad*host/path")), []);
  assert.deepEqual(Array.from(ctx.toDarkHostMatchPatterns("[::1]")), []);
  assert.deepEqual(Array.from(ctx.toDarkHostMatchPatterns("")), []);
});

test("shouldRewriteDarkStylesheet honors explicit ON over nativeDarkHosts cache and OFF over everything", () => {
  const { ctx } = loadBackgroundHarness();
  vm.runInContext(`
    state.globalDarkMode = "AUTO";
    state.systemIsDark = true;
    state.darkModeOverrides.clear();
    nativeDarkHosts.clear();
    updateNativeDarkCache("github.com", true, false);
  `, ctx);
  assert.equal(ctx.shouldRewriteDarkStylesheet("github.com"), false);

  vm.runInContext(`state.darkModeOverrides.set("github.com", "ON");`, ctx);
  assert.equal(ctx.shouldRewriteDarkStylesheet("github.com"), true, "explicit ON must beat cached nativeDarkHosts");

  vm.runInContext(`state.darkModeOverrides.set("sub.github.com", "OFF");`, ctx);
  assert.equal(ctx.shouldRewriteDarkStylesheet("sub.github.com"), false);
});

test("updateNativeDarkCache skips private tabs and syncDarkModePrepaintScript handles OFF & subdomain ON", async () => {
  const h = loadBackgroundHarness();
  vm.runInContext(`
    state.globalDarkMode = "OFF";
    state.systemIsDark = false;
    state.darkModeOverrides.clear();
    nativeDarkHosts.clear();
    updateNativeDarkCache("private.example", true, true);
  `, h.ctx);
  assert.equal(h.ctx.isNativeDarkCached("private.example"), false);

  vm.runInContext(`
    state.darkModeOverrides.set("foo.com", "ON");
    state.darkModeOverrides.set("off.foo.com", "OFF");
    updateNativeDarkCache("bar.com", true, false);
    state.darkModeOverrides.set("sub.bar.com", "ON");
    syncDarkModePrepaintScript();
  `, h.ctx);
  await vm.runInContext("darkPrepaintSyncQueue", h.ctx);
  assert.equal(h.registeredPrepaint.length, 1);
  const opts = h.registeredPrepaint[0].opts;
  assert.ok(opts.matches.includes("*://*.foo.com/*"));
  assert.ok(opts.matches.includes("*://*.sub.bar.com/*"));
  assert.ok(opts.excludeMatches.includes("*://*.off.foo.com/*"), "offHosts must be excluded even when !globallyEligible");
  assert.ok(!opts.excludeMatches.includes("*://*.bar.com/*"), "root nativeDarkHosts must not shadow subdomain ON");
});

test("extractHost, isGoogleSignInHost, reduceAcceptLanguageValue, and pruneYoutubeAdsInObject work", () => {
  const { ctx } = loadBackgroundHarness();
  assert.equal(ctx.extractHost("https://Sub.Example.COM:8443/path?a=1"), "sub.example.com");
  assert.equal(ctx.isGoogleSignInHost("accounts.google.com"), true);
  assert.equal(ctx.isGoogleSignInHost("evil.com"), false);
  assert.equal(ctx.reduceAcceptLanguageValue("id-ID,id;q=0.9,en-US;q=0.8"), "en-US,en;q=0.9");

  assert.equal(ctx.isLiveChatPayload({ continuationContents: { liveChatContinuation: {} } }), true);
  const payload = {
    adPlacements: [{ a: 1 }],
    playbackTracking: { ptrackingUrl: "https://ad.example/p", atrUrl: "https://ad.example/a", videostatsPlaybackUrl: "keep" },
    videoDetails: { title: "ok" }
  };
  const removed = ctx.pruneYoutubeAdsInObject(payload, 0);
  assert.equal(removed, 3, "must count both adPlacements and playbackTracking deletions");
  assert.equal(payload.adPlacements.length, 0);
  assert.equal(payload.playbackTracking.ptrackingUrl, undefined);
  assert.equal(payload.playbackTracking.atrUrl, undefined);
  assert.equal(payload.playbackTracking.videostatsPlaybackUrl, "keep");
});

test("sendAbpMatchWithTimeout fails open (code 4) on hang and sync throw", async () => {
  const h = loadBackgroundHarness();
  h.setNativeReplyImpl(() => new Promise(() => {}));
  const timedOut = await h.ctx.sendAbpMatchWithTimeout({ type: "abpMatch", u: "https://example.com" }, 25);
  assert.equal(timedOut, 4);
  assert.equal(h.getActiveTimers(), 0);

  h.setNativeReplyImpl(() => { throw new Error("boom"); });
  const thrown = await h.ctx.sendAbpMatchWithTimeout({ type: "abpMatch", u: "https://example.com" }, 200);
  assert.equal(thrown, 4);
  assert.equal(h.getActiveTimers(), 0);
});

test("attachDarkModeCssFilter writes merged stylesheet once even when transform throws", () => {
  const h = loadBackgroundHarness();
  const writes = [];
  let closed = false;
  const filterObj = {
    ondata: null,
    onstop: null,
    onerror: null,
    write(buf) { writes.push(buf); },
    close() { closed = true; },
    disconnect() {}
  };
  vm.runInContext(`
    state.globalDarkMode = "ALWAYS_ON";
    state.darkModeOverrides.clear();
    nativeDarkHosts.clear();
    browser.webRequest.filterResponseData = () => __testFilter;
    DextopDarkEngine = { transformStylesheet: () => { throw new Error("bad css"); } };
  `, Object.assign(h.ctx, { __testFilter: filterObj }));
  h.ctx.attachDarkModeCssFilter({ requestId: "1", type: "stylesheet" }, "example.com");
  filterObj.ondata({ data: new Uint8Array([97, 98, 99]).buffer });
  filterObj.onstop();
  assert.equal(writes.length, 1, "merged stylesheet must never be written twice on transform error");
  assert.equal(closed, true);
});

test("syncDarkModePrepaintScript does not exclude wildcard parent when child subdomain is forced ON", async () => {
  const h = loadBackgroundHarness();
  vm.runInContext(`
    state.globalDarkMode = "ALWAYS_ON";
    state.darkModeOverrides.clear();
    state.darkModeOverrides.set("example.com", "OFF");
    state.darkModeOverrides.set("sub.example.com", "ON");
    nativeDarkHosts.clear();
    syncDarkModePrepaintScript();
  `, h.ctx);
  await h.ctx.darkPrepaintSyncQueue;
  const last = h.registeredPrepaint[h.registeredPrepaint.length - 1];
  assert.ok(last, "expected prepaint registration");
  assert.ok(last.opts.excludeMatches.includes("*://example.com/*"));
  assert.ok(!last.opts.excludeMatches.includes("*://*.example.com/*"), "must not shadow sub.example.com ON override");
});

test("syncDynamicPrivacyScript handles non-empty allowlistedHosts and config updates allowlistedHosts before syncing", async () => {
  const h = loadBackgroundHarness();
  for (const fn of h.nativeOnMessage.listeners) {
    fn({
      type: "config",
      enabled: true,
      stealthMode: false,
      deterministicNoiseEnabled: true,
      fingerprintingMode: "STANDARD",
      allowlistedHosts: ["Example.COM.", "localhost", "bad*host/path"]
    });
  }
  await vm.runInContext("dynamicPrivacySyncQueue", h.ctx);
  const shieldReg = h.registeredPrepaint.find((r) => Array.isArray(r.opts.js));
  assert.ok(shieldReg, "expected dynamic privacy script registration without ReferenceError");
  assert.ok(shieldReg.opts.excludeMatches.includes("*://example.com/*"));
  assert.ok(shieldReg.opts.excludeMatches.includes("*://*.example.com/*"));
  assert.ok(shieldReg.opts.excludeMatches.includes("*://localhost/*"));
  assert.ok(!shieldReg.opts.excludeMatches.some((p) => p.includes("bad*host")));
});

test("runMcpExec honors tabId, preferActive, targetIncognito, and rejects empty targetUrl with no active tab", async () => {
  const tabs = [
    { id: 1, url: "https://dup.test/", active: false, incognito: false },
    { id: 2, url: "https://dup.test/", active: true, incognito: false },
    { id: 3, url: "https://dup.test/", active: true, incognito: true }
  ];
  const h = loadBackgroundHarness({ tabsQueryImpl: async () => tabs });

  const byId = await h.ctx.runMcpExec("", "1+1", true, { tabId: 3 });
  assert.equal(byId.ok, true);
  assert.equal(byId.tabUrl, "https://dup.test/");

  const byIdBlocked = await h.ctx.runMcpExec("", "1+1", false, { tabId: 3 });
  assert.equal(byIdBlocked.ok, false);

  const byTargetIncog = await h.ctx.runMcpExec("https://dup.test/", "1+1", true, { targetIncognito: true });
  assert.equal(byTargetIncog.ok, true);

  const preferInactive = await h.ctx.runMcpExec("https://dup.test/", "1+1", false, { preferActive: false });
  assert.equal(preferInactive.ok, true);

  const noActive = loadBackgroundHarness({
    tabsQueryImpl: async () => [{ id: 10, url: "https://bg.test/", active: false, incognito: false }]
  });
  const emptyRes = await noActive.ctx.runMcpExec("", "1+1", false, {});
  assert.equal(emptyRes.ok, false, "must NOT fall back to candidateTabs[0] when no tab is active");
});

test("transformExternalCssUrls enforces private/allowlist, Content-Type, and streaming byte cap", async () => {
  let cancelled = false;
  const h = loadBackgroundHarness({
    fetchImpl: async (url) => {
      if (url.includes("html")) {
        return {
          ok: true,
          headers: { get: (k) => (k === "content-type" ? "text/html" : "") },
          body: { cancel: async () => { cancelled = true; } }
        };
      }
      if (url.includes("huge")) {
        let pulls = 0;
        return {
          ok: true,
          headers: { get: (k) => (k === "content-type" ? "text/css" : "") },
          body: {
            getReader: () => ({
              read: async () => {
                pulls++;
                return pulls === 1
                  ? { done: false, value: new Uint8Array(2 * 1024 * 1024 + 10) }
                  : { done: true };
              },
              cancel: async () => { cancelled = true; }
            })
          }
        };
      }
      return {
        ok: true,
        headers: { get: (k) => (k === "content-type" ? "text/css; charset=utf-8" : "") },
        body: {
          getReader: () => {
            let sent = false;
            return {
              read: async () => {
                if (sent) return { done: true };
                sent = true;
                return { done: false, value: new TextEncoder().encode(".card{background:#fff;color:#111;}") };
              },
              cancel: async () => {}
            };
          }
        }
      };
    }
  });

  assert.equal(await h.ctx.transformExternalCssUrls(["https://cdn.test/a.css"], { isPrivate: true }), "");
  assert.equal(await h.ctx.transformExternalCssUrls(["https://cdn.test/a.css"], { allowlisted: true }), "");
  assert.equal(await h.ctx.transformExternalCssUrls(["https://cdn.test/page.html"]), "");
  assert.equal(cancelled, true);

  cancelled = false;
  assert.equal(await h.ctx.transformExternalCssUrls(["https://cdn.test/huge.css"]), "");
  assert.equal(cancelled, true, "streaming cap must cancel oversized CSS body");

  const valid = await h.ctx.transformExternalCssUrls(["https://cdn.test/ok.css"]);
  assert.ok(valid.includes("html.dextop-dm .card"));
});

test("syncSharedGenericCssRegistration serializes concurrent calls without leaking handles", async () => {
  const h = loadBackgroundHarness();
  let callCount = 0;
  h.setNativeReplyImpl(async () => {
    callCount++;
    await new Promise((r) => setTimeout(r, callCount === 1 ? 20 : 5));
    return JSON.stringify({ css: `.ad-${callCount}{display:none}`, revision: vm.runInContext("filterRevision", h.ctx) });
  });
  vm.runInContext(`
    state.enabled = true;
    state.cosmeticEnabled = true;
    filterRevision = "rev1";
    syncSharedGenericCssRegistration();
    filterRevision = "rev2";
    syncSharedGenericCssRegistration();
  `, h.ctx);
  await vm.runInContext("sharedGenericCssSyncQueue", h.ctx);
  assert.equal(h.registeredPrepaint.length, 1, "serialized queue deduplicates identical pending signature");
  assert.equal(h.registeredPrepaint[0].unregistered, false);
  vm.runInContext(`filterRevision = "rev3"; syncSharedGenericCssRegistration();`, h.ctx);
  await vm.runInContext("sharedGenericCssSyncQueue", h.ctx);
  assert.equal(h.registeredPrepaint.length, 2);
  assert.equal(h.registeredPrepaint[0].unregistered, true, "superseded registration must be unregistered");
  assert.equal(h.registeredPrepaint[1].unregistered, false);
});

test("pruneYoutubeAdsInObject preserves items with empty ad arrays and handles cycles", () => {
  const { ctx } = loadBackgroundHarness();
  const payload = {
    contents: [
      { keep: true, adSlots: [] },
      { keep: true, adBreakParams: null },
      { drop: true, adSlots: [{ id: 1 }] }
    ]
  };
  payload.self = payload;
  const removed = ctx.pruneYoutubeAdsInObject(payload, 0);
  assert.equal(removed, 2, "deletes adBreakParams key and splices non-empty adSlots item");
  assert.equal(payload.contents.length, 2, "must not splice items with empty/falsy ad keys");
  assert.equal(payload.contents[0].keep, true);
  assert.equal(payload.contents[1].keep, true);
});

test("Shorts redirect skips youtube-nocookie.com and preserves query params on youtube.com", () => {
  const h = loadBackgroundHarness();
  vm.runInContext(`state.enabled = true; state.blockYoutubeShorts = true;`, h.ctx);
  const handler = h.onBeforeRequest.listeners[0];
  const yt = handler({ url: "https://www.youtube.com/shorts/abcdefghijk?t=42&si=xyz", type: "main_frame", tabId: 1 });
  assert.equal(yt.redirectUrl, "https://www.youtube.com/watch?v=abcdefghijk&t=42&si=xyz");
  const nocookie = handler({ url: "https://www.youtube-nocookie.com/shorts/abcdefghijk", type: "main_frame", tabId: 2 });
  assert.equal(nocookie.redirectUrl, undefined, "must not rewrite youtube-nocookie.com/shorts/ to /watch?v=");
});

test("attachYoutubeJsonFilter calls disconnect when exceeding MAX_YT_JSON_FILTER_BYTES and videoDimensions checks active/top/non-private", () => {
  const h = loadBackgroundHarness();
  let disconnected = false;
  const filterObj = {
    ondata: null, onstop: null, onerror: null,
    write() {}, close() {}, disconnect() { disconnected = true; }
  };
  vm.runInContext(`browser.webRequest.filterResponseData = () => __ytFilter;`, Object.assign(h.ctx, { __ytFilter: filterObj }));
  h.ctx.attachYoutubeJsonFilter({ requestId: "9", tabId: 1, url: "https://www.youtube.com/youtubei/v1/player" });
  filterObj.ondata({ data: new Uint8Array(4 * 1024 * 1024 + 100).buffer });
  assert.equal(disconnected, true);

  const msgHandler = h.runtimeOnMessage.listeners[0];
  msgHandler({ type: "videoDimensions", width: 100, height: 100 }, { tab: { active: false, incognito: false }, frameId: 0 });
  msgHandler({ type: "videoDimensions", width: 100, height: 100 }, { tab: { active: true, incognito: true }, frameId: 0 });
  msgHandler({ type: "videoDimensions", width: 100, height: 100 }, { tab: { active: true, incognito: false }, frameId: 2 });
  assert.equal(h.sentNativeMessages.filter((m) => m.type === "videoDimensions").length, 0);
  msgHandler({ type: "videoDimensions", width: 1920, height: 1080 }, { tab: { active: true, incognito: false }, frameId: 0 });
  assert.equal(h.sentNativeMessages.filter((m) => m.type === "videoDimensions").length, 1);

  assert.equal(h.ctx.buildDesktopUaHeader("Mozilla/5.0 Firefox/160.0"), "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:162.0) Gecko/20100101 Firefox/162.0");
});

test("DARK_PREPAINT_CSS uses zero-specificity :where() and unregister failure retains handle for retry", async () => {
  const h = loadBackgroundHarness();
  const css = vm.runInContext("DARK_PREPAINT_CSS", h.ctx);
  assert.ok(css.includes(":where(html:not(.dextop-dm-off))"), "prepaint CSS must use :where() so site CSS always wins");

  let unregisterAttempts = 0;
  let shouldThrow = true;
  vm.runInContext(`
    browser.contentScripts.register = async (opts) => {
      const rec = {
        opts,
        unregistered: false,
        async unregister() {
          __unregisterAttempts();
          if (__shouldThrow()) throw new Error("transient unregister failure");
          rec.unregistered = true;
        }
      };
      __registered.push(rec);
      return rec;
    };
    state.globalDarkMode = "ALWAYS_ON";
    state.systemIsDark = true;
  `, Object.assign(h.ctx, {
    __unregisterAttempts: () => { unregisterAttempts++; },
    __shouldThrow: () => shouldThrow,
    __registered: h.registeredPrepaint
  }));

  vm.runInContext("syncDarkModePrepaintScript()", h.ctx);
  await vm.runInContext("darkPrepaintSyncQueue", h.ctx);
  assert.equal(h.registeredPrepaint.length, 1);

  // Turning OFF while unregister() throws must retain the handle and retry cleanly.
  vm.runInContext('state.globalDarkMode = "OFF"; state.systemIsDark = false; syncDarkModePrepaintScript();', h.ctx);
  await vm.runInContext("darkPrepaintSyncQueue", h.ctx);
  assert.equal(unregisterAttempts, 1);
  assert.equal(h.registeredPrepaint[0].unregistered, false);
  assert.equal(h.registeredPrepaint.length, 1);

  shouldThrow = false;
  vm.runInContext("syncDarkModePrepaintScript()", h.ctx);
  await vm.runInContext("darkPrepaintSyncQueue", h.ctx);
  assert.equal(unregisterAttempts, 2);
  assert.equal(h.registeredPrepaint[0].unregistered, true, "retry must unregister the retained handle");
});
