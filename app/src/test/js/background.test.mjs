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

function loadBackgroundHarness() {
  const registeredPrepaint = [];
  let nativeReplyImpl = () => Promise.resolve("{}");
  let activeTimers = 0;

  const fakeEvent = () => ({ addListener() {}, removeListener() {}, hasListener: () => false });
  const browser = {
    runtime: {
      onMessage: fakeEvent(),
      onInstalled: fakeEvent(),
      onStartup: fakeEvent(),
      connectNative: () => ({
        onMessage: fakeEvent(),
        onDisconnect: fakeEvent(),
        postMessage() {}
      }),
      sendNativeMessage: (app, payload) => nativeReplyImpl(app, payload)
    },
    webRequest: {
      onBeforeRequest: fakeEvent(),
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
      query: async () => [],
      sendMessage: async () => {},
      executeScript: async () => {},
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
    TextEncoder,
    TextDecoder,
    Uint8Array,
    Map,
    Set,
    Promise,
    DextopDarkEngine: darkEngine,
    DextopPrivacyBuilder: noiseBuilder,
    fetch: async () => ({ ok: false, text: async () => "" }),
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
