import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const extDir = path.resolve(__dirname, "../../main/assets/extensions/dextop_adblock");
const readExt = (name) => fs.readFileSync(path.join(extDir, name), "utf8");

test("manifest.json is valid MV2 and references existing scripts with live_chat exclusions", () => {
  const manifest = JSON.parse(readExt("manifest.json"));
  assert.equal(manifest.manifest_version, 2);
  assert.deepEqual(manifest.background.scripts, ["noise_builder.js", "dark_engine.js", "background.js"]);
  for (const s of manifest.background.scripts) {
    assert.ok(fs.existsSync(path.join(extDir, s)), `missing bg script ${s}`);
  }
  for (const cs of manifest.content_scripts) {
    for (const s of cs.js) {
      assert.ok(fs.existsSync(path.join(extDir, s)), `missing content script ${s}`);
    }
    if (cs.js.includes("yt_scriptlets.js") || cs.js.includes("bg_play_fix.js")) {
      assert.ok((cs.exclude_matches || []).some((m) => m.includes("live_chat")), "must exclude live_chat");
    }
  }
});

test("yt_scriptlets.js anchors SponsorBlock markers on .ytp-progress-bar (never .ytp-progress-list) and counts playbackTracking", () => {
  const src = readExt("yt_scriptlets.js");
  const fnMatch = src.match(/function getProgressBarElement\(\)[\s\S]*?\n\s*\}/);
  assert.ok(fnMatch, "getProgressBarElement not found");
  const progressBarEl = { id: "bar" };
  const progressListEl = { id: "list" };
  const getProgressBarElement = vm.runInNewContext(`(${fnMatch[0]})`, {
    document: {
      querySelector: (sel) => {
        if (sel.includes(".ytp-progress-bar") && !sel.includes("container")) return progressBarEl;
        if (sel.includes(".ytp-progress-list")) return progressListEl;
        return null;
      }
    }
  });
  assert.equal(getProgressBarElement(), progressBarEl);

  const pruneSrc = src.match(/function pruneAds\([\s\S]*?\n\s{2}\}/);
  assert.ok(pruneSrc, "pruneAds not found");
  assert.ok(src.includes('if (Object.prototype.hasOwnProperty.call(node[key], "ptrackingUrl"))'));
  assert.ok(src.includes('if (Object.prototype.hasOwnProperty.call(node[key], "atrUrl"))'));
  const codeOnly = fnMatch[0].replace(/\/\/.*$/gm, "");
  assert.ok(!codeOnly.includes(".ytp-progress-list"), "must never query .ytp-progress-list");
});

test("bg_play_fix.js skips live_chat and enforces visibility getters + PiP pause gate", () => {
  const src = readExt("bg_play_fix.js");
  const runBg = (pathname) => {
    const docProto = {};
    const mediaProto = { pauseCalls: 0, pause() { this.pauseCalls++; } };
    const winListeners = new Map();
    const docListeners = new Map();
    const doc = Object.create(docProto);
    doc.addEventListener = (k, fn) => docListeners.set(k, fn);
    doc.querySelectorAll = () => [];
    const win = {
      location: { pathname, href: `https://www.youtube.com${pathname}` },
      addEventListener: (k, fn) => winListeners.set(k, fn),
      removeEventListener() {},
      dispatchEvent() {},
      CustomEvent: class { constructor(type, init) { this.type = type; this.detail = init?.detail; } },
      Document: { prototype: docProto },
      HTMLMediaElement: { prototype: mediaProto },
      document: doc
    };
    win.window = win;
    vm.runInContext(src, vm.createContext({ ...win, window: win, document: doc, Document: win.Document, HTMLMediaElement: win.HTMLMediaElement, CustomEvent: win.CustomEvent, Date, JSON }));
    return { docProto, mediaProto, winListeners, docListeners };
  };

  const live = runBg("/live_chat");
  assert.equal(Object.getOwnPropertyDescriptor(live.docProto, "hidden"), undefined, "must skip /live_chat");

  const watch = runBg("/watch");
  assert.equal(Object.getOwnPropertyDescriptor(watch.docProto, "hidden").get(), false);
  assert.equal(Object.getOwnPropertyDescriptor(watch.docProto, "visibilityState").get(), "visible");

  let stopped = false;
  watch.docListeners.get("visibilitychange")({ stopImmediatePropagation() { stopped = true; } });
  assert.equal(stopped, true);
});

test("dex_interactions.js pure link/editable helpers parse http(s) and SVG href.baseVal", () => {
  const src = readExt("dex_interactions.js");
  const extractMatch = src.match(/function extractHttpUrl[\s\S]*?\n\s*\}/);
  const editableMatch = src.match(/function isEditableTarget[\s\S]*?\n\s*\}/);
  assert.ok(extractMatch && editableMatch);
  const extractHttpUrl = vm.runInNewContext(`(${extractMatch[0]})`);
  assert.equal(extractHttpUrl({ href: "javascript:alert(1)" }), "");
  assert.equal(extractHttpUrl({ href: "mailto:a@b.com" }), "");
  assert.equal(extractHttpUrl({ href: "https://other.test/ok" }), "https://other.test/ok");
  assert.equal(extractHttpUrl({ href: { baseVal: "https://svg.test/icon" } }), "https://svg.test/icon");

  const isEditableTarget = vm.runInNewContext(`(${editableMatch[0]})`);
  assert.equal(isEditableTarget({ target: { nodeType: 1, tagName: "INPUT" } }), true);
  assert.equal(isEditableTarget({ target: { nodeType: 1, tagName: "DIV", isContentEditable: true } }), true);
  assert.equal(isEditableTarget({ target: { nodeType: 1, tagName: "A" } }), false);
});

test("desktop_spoof.js skips fallback compat and privacy_shield.js exits early when dextop.shield.v1 is set", () => {
  let privacyTouched = false;
  const pWin = { [Symbol.for("dextop.shield.v1")]: true, addEventListener() { privacyTouched = true; } };
  pWin.window = pWin;
  vm.runInContext(readExt("privacy_shield.js"), vm.createContext({ window: pWin, Symbol }));
  assert.equal(privacyTouched, false, "privacy_shield.js must exit early when dextop.shield.v1 is already active");

  const listeners = new Map();
  let touchedMaxTouchPoints = false;
  const navProto = {};
  const nav = Object.create(navProto);
  nav.userAgent = "Mozilla/5.0 (Windows NT 10.0)";
  const dWin = {
    [Symbol.for("dextop.shield.v1")]: true,
    innerWidth: 500,
    navigator: nav,
    addEventListener: (k, fn) => listeners.set(k, fn)
  };
  dWin.window = dWin;
  dWin.top = dWin;
  const origDef = Object.defineProperty;
  const fakeObject = Object.create(Object);
  fakeObject.defineProperty = (t, p, d) => {
    if (p === "maxTouchPoints") touchedMaxTouchPoints = true;
    return origDef(t, p, d);
  };
  vm.runInContext(readExt("desktop_spoof.js"), vm.createContext({
    window: dWin,
    navigator: nav,
    document: { addEventListener() {}, readyState: "complete", querySelector: () => null },
    Symbol,
    Object: fakeObject
  }));
  listeners.get("dextop-privacy-state")?.({ detail: JSON.stringify({ stealthMode: false }) });
  assert.equal(touchedMaxTouchPoints, false, "desktop_spoof.js must not override maxTouchPoints when dextop.shield.v1 is set");
});

test("cosmetic.js anti-FOUC skips heavy AI hosts and extractBestFaviconUrl prefers PNG", () => {
  const src = readExt("cosmetic.js");
  assert.ok(src.includes("gemini\\.google\\.com") && src.includes("chatgpt\\.com") && src.includes("claude\\.ai"));
  const liveMatch = src.match(/function isLiveChatPath[\s\S]*?\n\s*\}/);
  assert.ok(liveMatch);
  const isLiveChatPath = (p) => vm.runInNewContext(`(${liveMatch[0]})()`, {
    window: { location: { pathname: p, hostname: "www.youtube.com" } }
  });
  assert.equal(isLiveChatPath("/live_chat"), true);
  assert.equal(isLiveChatPath("/live_chat_replay"), true);
  assert.equal(isLiveChatPath("/watch"), false);

  const favMatch = src.match(/function extractBestFaviconUrl\(\)\s*\{[\s\S]*?\n  \}/);
  assert.ok(favMatch, "extractBestFaviconUrl not found");
  const links = [
    { href: "https://example.com/logo.svg", getAttribute: (k) => ({ rel: "icon" }[k] || null) },
    { href: "https://example.com/fav-64.png", getAttribute: (k) => ({ rel: "icon", sizes: "64x64" }[k] || null) },
    { href: "https://example.com/apple-180.png", getAttribute: (k) => ({ rel: "apple-touch-icon", sizes: "180x180" }[k] || null) }
  ];
  const extractBestFaviconUrl = vm.runInNewContext(`(${favMatch[0]})`, {
    URL,
    document: { querySelectorAll: () => links },
    window: { location: { protocol: "https:", href: "https://example.com/page", origin: "https://example.com" } }
  });
  assert.equal(extractBestFaviconUrl(), "https://example.com/fav-64.png");
});
