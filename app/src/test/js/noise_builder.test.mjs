import test from "node:test";
import assert from "node:assert/strict";
import vm from "node:vm";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const builder = require(path.resolve(__dirname, "../../main/assets/extensions/dextop_adblock/noise_builder.js"));

test("shouldInjectDynamicShield stays silent in stealth mode without deterministic noise or when disabled", () => {
  assert.equal(builder.shouldInjectDynamicShield({ enabled: false, stealthMode: false, deterministicNoiseEnabled: true }), false);
  assert.equal(builder.shouldInjectDynamicShield({ enabled: true, stealthMode: true, deterministicNoiseEnabled: false }), false);
  assert.equal(builder.shouldInjectDynamicShield({ enabled: true, stealthMode: false, deterministicNoiseEnabled: false }), true);
  assert.equal(builder.shouldInjectDynamicShield({ enabled: true, stealthMode: true, deterministicNoiseEnabled: true }), true);
  assert.equal(builder.buildDynamicPrivacyCode({ enabled: true, stealthMode: true, deterministicNoiseEnabled: false }), "");
});

function execGeneratedShield(cfg, origin = "https://example.com") {
  const code = builder.buildDynamicPrivacyCode(cfg);
  assert.ok(code.length > 100, "expected generated shield code");

  const docListeners = new Map();
  const win = {
    location: { origin, hostname: new URL(origin).hostname },
    matchMedia: (q) => ({ matches: q.includes("coarse"), media: q, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
    navigator: { maxTouchPoints: 5, hardwareConcurrency: 4, language: "id-ID", languages: ["id-ID", "id"] },
    screen: { width: 412, height: 915, availWidth: 412, availHeight: 915 },
    devicePixelRatio: 2.625,
    CanvasRenderingContext2D: function () {},
    HTMLCanvasElement: function () {},
    Element: function () {},
    Range: function () {},
    AudioBuffer: function () {},
    AnalyserNode: function () {},
    Function,
    Object,
    Symbol,
    Math,
    Number,
    String,
    Array,
    Float32Array,
    Uint8ClampedArray,
    Set,
    WeakMap,
    Map,
    addEventListener() {}
  };
  win.Navigator = function () {};
  win.Navigator.prototype.maxTouchPoints = 5;
  win.Navigator.prototype.hardwareConcurrency = 4;
  win.Navigator.prototype.language = "id-ID";
  win.Navigator.prototype.languages = ["id-ID", "id"];
  win.navigator = Object.create(win.Navigator.prototype);
  win.Screen = function () {};
  win.Screen.prototype.width = 412;
  win.Screen.prototype.height = 915;
  win.screen = Object.create(win.Screen.prototype);
  win.CanvasRenderingContext2D.prototype.getImageData = function () { return { data: new Uint8ClampedArray([100, 100, 100, 255, 0, 0, 0, 0]) }; };
  win.CanvasRenderingContext2D.prototype.measureText = function () { return { width: 42 }; };
  win.HTMLCanvasElement.prototype.toDataURL = function () { return "data:image/png;base64,AA=="; };
  win.HTMLCanvasElement.prototype.toBlob = function (cb) { cb(null); };
  win.Element.prototype.getBoundingClientRect = function () { return { x: 1, y: 2, width: 100, height: 50, top: 2, left: 1, right: 101, bottom: 52 }; };
  win.Element.prototype.getClientRects = function () { return []; };
  win.Range.prototype.getBoundingClientRect = win.Element.prototype.getBoundingClientRect;
  win.Range.prototype.getClientRects = win.Element.prototype.getClientRects;
  win.AudioBuffer.prototype.getChannelData = function () { return new Float32Array([0.1, -0.2, 0.3]); };
  win.AudioBuffer.prototype.copyFromChannel = function () {};
  win.AnalyserNode.prototype.getFloatFrequencyData = function () {};
  win.document = {
    addEventListener: (k, fn) => docListeners.set(k, fn),
    createElement: () => ({ getContext: () => null })
  };
  win.window = win;

  const ctx = vm.createContext({
    ...win,
    window: win,
    self: win,
    navigator: win.navigator,
    Navigator: win.Navigator,
    screen: win.screen,
    Screen: win.Screen,
    document: win.document
  });
  vm.runInContext(code, ctx);
  // Second run must be idempotent via Symbol.for("dextop.shield.v1")
  vm.runInContext(code, ctx);
  return { win, ctx };
}

test("generated MAIN-world shield runs cleanly in VM, is idempotent, and produces deterministic audio noise", () => {
  const cfgA = {
    enabled: true,
    stealthMode: true,
    deterministicNoiseEnabled: true,
    profileSeed: "seed-alpha",
    fingerprintingMode: "STANDARD"
  };
  const run1 = execGeneratedShield(cfgA, "https://example.com");
  const run2 = execGeneratedShield(cfgA, "https://example.com");
  const runOther = execGeneratedShield({ ...cfgA, profileSeed: "seed-beta" }, "https://example.com");

  assert.equal(run1.win[Symbol.for("dextop.shield.v1")], true);
  assert.ok(vm.runInContext("Function.prototype.toString.call(CanvasRenderingContext2D.prototype.getImageData)", run1.ctx).includes("[native code]"));

  const d1 = Array.from(run1.win.AudioBuffer.prototype.getChannelData.call({}));
  const d2 = Array.from(run2.win.AudioBuffer.prototype.getChannelData.call({}));
  const dOther = Array.from(runOther.win.AudioBuffer.prototype.getChannelData.call({}));
  assert.deepEqual(d1, d2, "same seed+origin must yield identical deterministic noise");
  assert.notDeepEqual(d1, dOther, "different seed must yield different deterministic noise");
});

test("generated shield spoofs desktop navigator/screen only when stealthMode=false", () => {
  const r = execGeneratedShield({
    enabled: true,
    stealthMode: false,
    deterministicNoiseEnabled: false,
    fingerprintingMode: "STANDARD",
    screenWidth: 1920,
    screenHeight: 1080,
    maxTouchPoints: 0,
    hardwareConcurrency: 8,
    preventLanguageFingerprinting: true,
    effectiveLocaleTag: "en-US"
  });
  assert.equal(r.win.navigator.maxTouchPoints, 0);
  assert.equal(r.win.navigator.hardwareConcurrency, 8);
  assert.equal(r.win.screen.width, 1920);
  assert.equal(r.win.screen.height, 1080);
  assert.equal(r.win.matchMedia("not (pointer: coarse)").matches, true);
  assert.equal(r.win.matchMedia("(min-width: 99999px) and (hover: hover)").matches, false);
  const mql = r.win.matchMedia("(hover: hover)");
  mql.onchange = () => {};
  assert.equal(typeof mql.onchange, "function");
});

test("shouldInjectDynamicShield stays silent when fingerprintingMode is OFF", () => {
  assert.equal(builder.shouldInjectDynamicShield({
    enabled: true,
    fingerprintingMode: "OFF",
    stealthMode: false,
    deterministicNoiseEnabled: true
  }), false);
});
