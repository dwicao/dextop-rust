import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const extDir = path.resolve(__dirname, "../../main/assets/extensions/dextop_adblock");
const darkModeSrc = fs.readFileSync(path.join(extDir, "dark_mode.js"), "utf8");
const require = createRequire(import.meta.url);
const realEngine = require(path.join(extDir, "dark_engine.js"));

function createDarkModeHarness({
  initialHint = null,
  host = "example.com",
  readyState = "loading",
  body = null,
  cfg = null,
  computedBg = "rgb(255, 255, 255)",
  computedFg = "rgb(17, 17, 17)",
  metaColorScheme = null,
  rootAttrs = {},
  throwOnQuery = false,
  prefersDark = null,
  inlineNodes = null,
  bodyStyle = null,
  sendMessage = null
} = {}) {
  const classes = new Set();
  const styles = new Map();
  const storage = new Map();
  if (initialHint !== null) storage.set("__dextop_dm_hint", initialHint);
  const sentMessages = [];
  const observers = [];
  const winListeners = new Map();
  const docListeners = new Map();
  let sendMessageCalled = false;

  const makeEl = (tag, attrs = {}) => {
    const a = new Map(Object.entries(attrs));
    const elClasses = new Set();
    return {
      nodeType: 1,
      tagName: tag,
      parentElement: null,
      classList: {
        add: (c) => elClasses.add(c),
        remove: (c) => elClasses.delete(c),
        contains: (c) => elClasses.has(c),
        get length() { return elClasses.size; }
      },
      getAttribute: (k) => (a.has(k) ? a.get(k) : null),
      setAttribute: (k, v) => a.set(k, String(v)),
      removeAttribute: (k) => a.delete(k),
      hasAttribute: (k) => a.has(k),
      getBoundingClientRect: () => ({ width: 200, height: 100, top: 0, bottom: 100 })
    };
  };

  const root = {
    nodeType: 1,
    tagName: "HTML",
    classList: {
      add: (c) => classes.add(c),
      remove: (c) => classes.delete(c),
      contains: (c) => classes.has(c),
      get length() { return classes.size; }
    },
    getAttribute: (k) => (k in rootAttrs ? rootAttrs[k] : null),
    hasAttribute: (k) => k in rootAttrs,
    appendChild: (el) => { if (el && el.id) styles.set(el.id, el); },
    querySelectorAll: () => []
  };

  const bodyEl = body === "create" ? makeEl("BODY", bodyStyle ? { style: bodyStyle } : {}) : body;
  if (bodyEl) bodyEl.querySelectorAll = () => [];

  const getAllInlineNodes = () => inlineNodes || (bodyEl ? [bodyEl] : []);
  const doc = {
    documentElement: root,
    head: root,
    body: bodyEl,
    readyState,
    styleSheets: [],
    getElementById: (id) => styles.get(id) || null,
    createElement: (tag) => ({
      tagName: tag.toUpperCase(),
      id: "",
      textContent: "",
      disabled: false,
      remove() { styles.delete(this.id); }
    }),
    querySelector: (sel) => {
      if (throwOnQuery) throw new Error("boom");
      if (sel === 'meta[name="color-scheme"]' && metaColorScheme) {
        return makeEl("META", { content: metaColorScheme });
      }
      return null;
    },
    querySelectorAll: (sel) => {
      if (sel === "[data-dextop-orig-style]") {
        return getAllInlineNodes().filter((n) => n.hasAttribute && n.hasAttribute("data-dextop-orig-style"));
      }
      if (sel.includes('[style*="color"]')) {
        return getAllInlineNodes().filter((n) => n.getAttribute && n.getAttribute("style"));
      }
      return [];
    },
    addEventListener: (ev, fn) => {
      if (!docListeners.has(ev)) docListeners.set(ev, []);
      docListeners.get(ev).push(fn);
    }
  };

  const win = {
    location: { hostname: host, origin: `https://${host}` },
    innerWidth: 1280,
    innerHeight: 800,
    sessionStorage: {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v)),
      removeItem: (k) => storage.delete(k)
    },
    addEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) winListeners.set(ev, []);
      winListeners.get(ev).push(fn);
    },
    matchMedia: () => ({ matches: prefersDark, addEventListener: () => {} })
  };
  win.top = win;

  class FakeMutationObserver {
    constructor(cb) {
      this.cb = cb;
      this.observed = [];
      observers.push(this);
    }
    observe(target, opts) { this.observed.push({ target, opts }); }
    takeRecords() { this.tookRecords = (this.tookRecords || 0) + 1; return []; }
    disconnect() { this.disconnected = true; }
  }

  let runtimeOnMessage = null;
  const ctx = vm.createContext({
    window: win,
    document: doc,
    URL,
    MutationObserver: FakeMutationObserver,
    getComputedStyle: (el) => {
      if (typeof computedBg === "function") return { backgroundColor: computedBg(el), color: computedFg };
      return { backgroundColor: computedBg, color: computedFg };
    },
    requestAnimationFrame: (fn) => { fn(); return 1; },
    setTimeout: () => 1,
    clearTimeout: () => {},
    DextopDarkEngine: realEngine,
    browser: {
      runtime: {
        onMessage: { addListener: (fn) => { runtimeOnMessage = fn; } },
        sendMessage: (msg) => {
          sendMessageCalled = true;
          sentMessages.push(msg);
          if (typeof sendMessage === "function") return sendMessage(msg);
          if (msg.type === "getDarkModeConfig" && cfg) {
            return Promise.resolve(cfg);
          }
          return new Promise(() => {});
        }
      }
    }
  });

  vm.runInContext(darkModeSrc, ctx);
  return {
    classes,
    styles,
    storage,
    sentMessages,
    observers,
    winListeners,
    docListeners,
    doc,
    bodyEl,
    makeEl,
    get sendMessageCalled() { return sendMessageCalled; },
    get runtimeOnMessage() { return runtimeOnMessage; }
  };
}

test("synchronous sessionStorage hint=1 activates dark on tick 0 before async IPC", () => {
  const h = createDarkModeHarness({ initialHint: "1" });
  assert.equal(h.sendMessageCalled, true);
  assert.equal(h.classes.has("dextop-dm"), true);
  assert.equal(h.classes.has("dextop-dm-off"), false);
  assert.equal(h.styles.has("dextop-smart-dark-base"), true);
});

test("synchronous sessionStorage hint=0 adds dextop-dm-off on tick 0", () => {
  const h = createDarkModeHarness({ initialHint: "0" });
  assert.equal(h.classes.has("dextop-dm-off"), true);
  assert.equal(h.classes.has("dextop-dm"), false);
  assert.equal(h.styles.has("dextop-smart-dark-base"), false);
});

test("missing sessionStorage hint leaves classes untouched before config arrives", () => {
  const h = createDarkModeHarness({ initialHint: null });
  assert.equal(h.classes.has("dextop-dm"), false);
  assert.equal(h.classes.has("dextop-dm-off"), false);
});

test("detectSiteTheme detects native dark via meta color-scheme and restores classes on throw", async () => {
  const darkMeta = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    computedBg: "rgb(20, 20, 20)",
    computedFg: "rgb(240, 240, 240)",
    metaColorScheme: "dark",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(darkMeta.classes.has("dextop-dm"), false);
  assert.equal(darkMeta.classes.has("dextop-dm-off"), true);
  assert.deepEqual(JSON.parse(darkMeta.storage.get("__dextop_dm_hint")), {
    v: "0",
    p: "ALWAYS_ON",
    s: true,
    o: "AUTO"
  });

  // Throwing during querySelector must restore DM_CLASS and not leak DM_OFF_CLASS
  const throwing = createDarkModeHarness({
    initialHint: "1",
    readyState: "complete",
    body: "create",
    throwOnQuery: true,
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(throwing.classes.has("dextop-dm"), true);
  assert.equal(throwing.classes.has("dextop-dm-off"), false);
});

test("detectSiteTheme finally preserves previously disabled dyn/ext style tags", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    computedBg: "rgb(255, 255, 255)",
    computedFg: "rgb(17, 17, 17)",
    cfg: { globalPolicy: "OFF", systemIsDark: false, siteOverride: "AUTO", cachedNativeDark: false }
  });
  const dyn = { id: "dextop-smart-dark-dyn", disabled: true, remove() {} };
  const ext = { id: "dextop-smart-dark-ext", disabled: true, remove() {} };
  h.styles.set(dyn.id, dyn);
  h.styles.set(ext.id, ext);
  await new Promise((r) => setImmediate(r));
  assert.equal(dyn.disabled, true, "dyn style disabled state must be restored in finally");
  assert.equal(ext.disabled, true, "ext style disabled state must be restored in finally");
});

test("startRootThemeObserver attaches to document.body once DOMContentLoaded fires", async () => {
  const h = createDarkModeHarness({
    readyState: "loading",
    body: null,
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.observers.length, 1);
  assert.equal(h.observers[0].observed.length, 1, "only root observed before body exists");

  const bodyEl = {
    nodeType: 1,
    tagName: "BODY",
    classList: { add() {}, remove() {}, contains: () => false, length: 0 },
    getAttribute: () => null,
    hasAttribute: () => false,
    querySelectorAll: () => []
  };
  h.doc.body = bodyEl;
  h.doc.readyState = "interactive";
  for (const fn of h.docListeners.get("DOMContentLoaded") || []) fn();
  assert.equal(h.observers[0].observed.length, 2, "must observe document.body once available");
  assert.equal(h.observers[0].observed[1].target, bodyEl);
});

test("pageshow persisted bfcache restore re-queries getDarkModeConfig", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    cfg: { globalPolicy: "AUTO", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  const before = h.sentMessages.filter((m) => m.type === "getDarkModeConfig").length;
  for (const fn of h.winListeners.get("pageshow") || []) fn({ persisted: true });
  const after = h.sentMessages.filter((m) => m.type === "getDarkModeConfig").length;
  assert.equal(after, before + 1);
});

test("detectSiteTheme drains MutationObserver records and avoids self-triggered rAF loop", async () => {
  const h = createDarkModeHarness({
    initialHint: "1",
    readyState: "complete",
    body: "create",
    computedBg: "rgb(255, 255, 255)",
    computedFg: "rgb(17, 17, 17)",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.ok(h.observers.length >= 1);
  assert.ok((h.observers[0].tookRecords || 0) >= 1, "must drain MutationRecords after self class toggle");
});

test("deactivateDark(NATIVE_DARK) stops root theme observer", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    computedBg: "rgb(18, 18, 18)",
    computedFg: "rgb(240, 240, 240)",
    metaColorScheme: "dark",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.classes.has("dextop-dm-off"), true);
  assert.ok(h.observers.length === 0 || h.observers[0].disconnected === true);
});

test("structured sessionStorage hint invalidates when AUTO system theme flips", () => {
  const stale = JSON.stringify({ v: "1", p: "AUTO", s: true, o: "AUTO" });
  const h = createDarkModeHarness({ initialHint: stale, prefersDark: false });
  assert.equal(h.classes.has("dextop-dm"), false, "stale AUTO dark hint must be ignored when prefers-color-scheme is light");
  assert.equal(h.storage.has("__dextop_dm_hint"), false);
});

test("detectSiteTheme temporarily restores inline style so rewritten white body is not misread as NATIVE_DARK", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    bodyStyle: "background:#ffffff;color:#111111;",
    computedBg: (el) => {
      const s = (el && el.getAttribute && el.getAttribute("style")) || "";
      return s.includes("#ffffff") ? "rgb(255, 255, 255)" : "rgb(21, 23, 28)";
    },
    computedFg: "rgb(17, 17, 17)",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.classes.has("dextop-dm"), true, "body must be darkened on pass 1");
  // Trigger a second evaluation (e.g. attribute mutation) while inline style is rewritten dark
  h.observers[0].cb([]);
  assert.equal(h.classes.has("dextop-dm"), true, "must NOT poison itself as NATIVE_DARK from rewritten inline style");
});

test("transient NATIVE_DARK during readyState=interactive keeps observer active and defers dark cache report until load", async () => {
  const h = createDarkModeHarness({
    readyState: "interactive",
    body: "create",
    computedBg: "rgb(18, 18, 18)",
    computedFg: "rgb(240, 240, 240)",
    metaColorScheme: "dark",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.ok(h.observers.length >= 1 && !h.observers[0].disconnected, "observer must stay active before load settles");
  const reports = h.sentMessages.filter((m) => m.type === "reportDarkModeState");
  assert.ok(reports.every((r) => r.detectedTheme !== "dark"), "must not cache nativeDarkHosts before readyState === complete");
  assert.ok((h.winListeners.get("load") || []).length >= 1, "load listener must be attached when readyState === interactive");

  h.doc.readyState = "complete";
  for (const fn of h.winListeners.get("load") || []) fn();
  const afterLoad = h.sentMessages.filter((m) => m.type === "reportDarkModeState");
  assert.equal(afterLoad[afterLoad.length - 1].detectedTheme, "dark");
  assert.equal(h.observers[0].disconnected, true);
});

test("tightened luminance threshold does not treat #888888 mid-gray as NATIVE_DARK and restoreInlineStyles preserves JS mutations", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    bodyStyle: "background:#ffffff;color:#111111;",
    computedBg: "rgb(136, 136, 136)",
    computedFg: "rgb(17, 17, 17)",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.classes.has("dextop-dm"), true, "#888888 must not be treated as NATIVE_DARK");

  // Simulate unrelated page JS mutation (display:none) before toggling OFF
  h.bodyEl.setAttribute("style", h.bodyEl.getAttribute("style") + ";display:none");
  h.runtimeOnMessage({ type: "dextopDarkModeConfig", globalPolicy: "OFF", systemIsDark: false, siteOverride: "OFF" });
  const restored = h.bodyEl.getAttribute("style");
  assert.ok(restored.includes("display:none"), "restoreInlineStyles must preserve unrelated JS style mutations");
  assert.ok(restored.includes("#ffffff"), "restoreInlineStyles must restore original background");
});

test("restoreInlineStyles reverts JS-normalized rgb() color back to original hex on OFF", async () => {
  const h = createDarkModeHarness({
    readyState: "complete",
    body: "create",
    bodyStyle: "background:#ffffff;color:#111111;",
    computedBg: "rgb(255, 255, 255)",
    computedFg: "rgb(17, 17, 17)",
    cfg: { globalPolicy: "ALWAYS_ON", systemIsDark: true, siteOverride: "AUTO", cachedNativeDark: false }
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.classes.has("dextop-dm"), true);

  // Page JS re-serializes #151515 as rgb(21, 21, 21) and appends display:block.
  h.bodyEl.setAttribute("style", "background: rgb(21, 21, 21); color: rgb(213, 213, 213); display: block");
  h.runtimeOnMessage({ type: "dextopDarkModeConfig", globalPolicy: "OFF", systemIsDark: false, siteOverride: "OFF" });
  const restored = h.bodyEl.getAttribute("style");
  assert.ok(restored.includes("#ffffff"), `expected #ffffff restored, got: ${restored}`);
  assert.ok(restored.includes("display: block") || restored.includes("display:block"), "must preserve unrelated JS edits");
});

test("bootstrap getDarkModeConfig rejection adds dextop-dm-off so prepaint cannot strand page dark", async () => {
  const h = createDarkModeHarness({
    readyState: "loading",
    sendMessage: () => Promise.reject(new Error("bridge unavailable"))
  });
  await new Promise((r) => setImmediate(r));
  assert.equal(h.classes.has("dextop-dm"), false);
  assert.equal(h.classes.has("dextop-dm-off"), true);
});
