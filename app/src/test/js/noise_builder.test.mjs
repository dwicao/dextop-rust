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
  const winListeners = new Map();
  const offscreenGetCtxCalls = [];
  const offscreenCreated = [];

  class FakeOffscreenCanvas {
    constructor(w, h) {
      this.width = w;
      this.height = h;
      this._ctx = {
        drawImage() {},
        putImageData() {},
        getImageData: () => ({ width: w, height: h, data: new Uint8ClampedArray([120, 130, 140, 255, 50, 60, 70, 255, 10, 20, 30, 255, 200, 210, 220, 255]) })
      };
      offscreenCreated.push(this);
    }
  }
  FakeOffscreenCanvas.prototype.getContext = function (type) {
    offscreenGetCtxCalls.push({ canvas: this, type });
    return this._ctx;
  };
  FakeOffscreenCanvas.prototype.convertToBlob = async function () {
    return { size: this.width * this.height };
  };

  class FakeOffscreen2D {}
  FakeOffscreen2D.prototype.getImageData = function () {
    return { width: 2, height: 2, data: new Uint8ClampedArray([100, 100, 100, 255, 120, 120, 120, 255, 140, 140, 140, 255, 160, 160, 160, 255]) };
  };

  class FakeWebGL1 {}
  FakeWebGL1.prototype.readPixels = function () {};
  class FakeWebGL2 {}
  FakeWebGL2.prototype.readPixels = function () {};

  class FakeDOMRect {
    constructor(x, y, w, h) { this.x = x; this.y = y; this.width = w; this.height = h; }
  }

  const win = {
    location: { origin, hostname: new URL(origin).hostname },
    matchMedia: (q) => ({ matches: q.includes("coarse"), media: q, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
    navigator: { maxTouchPoints: 5, hardwareConcurrency: 4, language: "id-ID", languages: ["id-ID", "id"] },
    screen: { width: 412, height: 915, availWidth: 412, availHeight: 915 },
    devicePixelRatio: 2.625,
    CanvasRenderingContext2D: function () {},
    OffscreenCanvas: FakeOffscreenCanvas,
    OffscreenCanvasRenderingContext2D: FakeOffscreen2D,
    WebGLRenderingContext: FakeWebGL1,
    WebGL2RenderingContext: FakeWebGL2,
    HTMLCanvasElement: function () {},
    Element: function () {},
    Range: function () {},
    DOMRect: FakeDOMRect,
    AudioBuffer: function () {},
    AnalyserNode: function () {},
    ArrayBuffer,
    Function,
    Object,
    Symbol,
    Math,
    Number,
    String,
    Array,
    Float32Array,
    Uint8ClampedArray,
    Uint8Array,
    Set,
    WeakMap,
    Map,
    addEventListener(k, fn) {
      if (!winListeners.has(k)) winListeners.set(k, []);
      winListeners.get(k).push(fn);
    }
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
  win.CanvasRenderingContext2D.prototype.getImageData = function () { return { width: 2, height: 1, data: new Uint8ClampedArray([100, 100, 100, 255, 0, 0, 0, 0]) }; };
  win.CanvasRenderingContext2D.prototype.measureText = function () { return { width: 42 }; };
  win.HTMLCanvasElement.prototype.toDataURL = function () { return "data:image/png;base64,AA=="; };
  win.HTMLCanvasElement.prototype.toBlob = function (cb) { cb(null); };
  win.Element.prototype.getBoundingClientRect = function () { return { x: 1, y: 2, width: 100, height: 50, top: 2, left: 1, right: 101, bottom: 52 }; };
  win.Element.prototype.getClientRects = function () { return [{ x: 1, y: 2, width: 100, height: 50 }]; };
  win.Range.prototype.getBoundingClientRect = win.Element.prototype.getBoundingClientRect;
  win.Range.prototype.getClientRects = win.Element.prototype.getClientRects;
  win.AudioBuffer.prototype.getChannelData = function (ch) {
    return ch === 1 ? new Float32Array([0.4, -0.5, 0.6]) : new Float32Array([0.1, -0.2, 0.3]);
  };
  win.AudioBuffer.prototype.copyFromChannel = function (dest) {
    dest.set([0.2, 0.3, 0.4]);
  };
  win.AnalyserNode.prototype.getFloatFrequencyData = function (arr) {
    arr.set([-40, -50, -60, -70]);
  };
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
  return { win, ctx, winListeners, offscreenGetCtxCalls, offscreenCreated };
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

test("all noise vectors respect noiseDisabledForPbm", async () => {
  const r = execGeneratedShield({
    enabled: true,
    stealthMode: true,
    deterministicNoiseEnabled: true,
    profileSeed: "pbm-seed",
    fingerprintingMode: "STANDARD"
  });
  for (const fn of r.winListeners.get("dextop-pbm-disable-noise") || []) fn();

  const img2d = r.win.CanvasRenderingContext2D.prototype.getImageData.call({});
  assert.deepEqual(Array.from(img2d.data), [100, 100, 100, 255, 0, 0, 0, 0]);

  const imgOff = r.win.OffscreenCanvasRenderingContext2D.prototype.getImageData.call({});
  assert.deepEqual(Array.from(imgOff.data), [100, 100, 100, 255, 120, 120, 120, 255, 140, 140, 140, 255, 160, 160, 160, 255]);

  const oc = new r.win.OffscreenCanvas(2, 2);
  oc.getContext("2d");
  const beforeCreated = r.offscreenCreated.length;
  await oc.convertToBlob();
  assert.equal(r.offscreenCreated.length, beforeCreated, "convertToBlob must not clone in PBM");

  const glBuf = new Float32Array(16).fill(0.5);
  r.win.WebGLRenderingContext.prototype.readPixels.call({}, 0, 0, 2, 2, 6408, 5126, glBuf);
  assert.ok(glBuf.every((v) => v === 0.5), "WebGL1 readPixels must not perturb in PBM");
  r.win.WebGL2RenderingContext.prototype.readPixels.call({}, 0, 0, 2, 2, 6408, 5126, glBuf);
  assert.ok(glBuf.every((v) => v === 0.5), "WebGL2 readPixels must not perturb in PBM");

  const ab = { length: 3, sampleRate: 48000 };
  assert.deepEqual(Array.from(r.win.AudioBuffer.prototype.getChannelData.call(ab, 0)), Array.from(new Float32Array([0.1, -0.2, 0.3])));
  const dest = new Float32Array(3);
  r.win.AudioBuffer.prototype.copyFromChannel.call(ab, dest, 0, 0);
  assert.deepEqual(Array.from(dest), Array.from(new Float32Array([0.2, 0.3, 0.4])));

  const freq = new Float32Array(4);
  r.win.AnalyserNode.prototype.getFloatFrequencyData.call({ fftSize: 2048 }, freq);
  assert.deepEqual(Array.from(freq), [-40, -50, -60, -70]);

  assert.equal(r.win.CanvasRenderingContext2D.prototype.measureText.call({}, "abc").width, 42);
  assert.equal(r.win.Element.prototype.getBoundingClientRect.call({}).x, 1);
  assert.equal(r.win.Element.prototype.getClientRects.call({})[0].x, 1);
  assert.equal(r.win.Range.prototype.getBoundingClientRect.call({}).x, 1);
  assert.equal(r.win.Range.prototype.getClientRects.call({})[0].x, 1);
});

test("stereo AudioBuffer channel 1+ is perturbed and copyFromChannel ignores negative bufferOffset", () => {
  const r = execGeneratedShield({
    enabled: true,
    stealthMode: true,
    deterministicNoiseEnabled: true,
    profileSeed: "stereo-seed",
    fingerprintingMode: "STANDARD"
  });
  const ab = { length: 3, sampleRate: 48000 };
  const ch0 = r.win.AudioBuffer.prototype.getChannelData.call(ab, 0);
  const ch1 = r.win.AudioBuffer.prototype.getChannelData.call(ab, 1);
  assert.notDeepEqual(Array.from(ch0), Array.from(new Float32Array([0.1, -0.2, 0.3])));
  assert.notDeepEqual(Array.from(ch1), Array.from(new Float32Array([0.4, -0.5, 0.6])), "stereo channel 1 must be perturbed too");

  const ab2 = { length: 3, sampleRate: 48000 };
  const destNeg = new Float32Array(3);
  r.win.AudioBuffer.prototype.copyFromChannel.call(ab2, destNeg, 0, -1);
  assert.deepEqual(Array.from(destNeg), Array.from(new Float32Array([0.2, 0.3, 0.4])), "negative bufferOffset must not perturb");
  const destCh1 = new Float32Array(3);
  r.win.AudioBuffer.prototype.copyFromChannel.call(ab2, destCh1, 1, 0);
  assert.notDeepEqual(Array.from(destCh1), Array.from(new Float32Array([0.2, 0.3, 0.4])));
});

test("OffscreenCanvas does not lock uninitialized canvas, skips WebGL, and wrapper hygiene holds", async () => {
  const r = execGeneratedShield({
    enabled: true,
    stealthMode: false,
    deterministicNoiseEnabled: true,
    profileSeed: "hygiene-seed",
    fingerprintingMode: "STANDARD",
    screenWidth: 1280,
    screenHeight: 20,
    maxTouchPoints: 0,
    hardwareConcurrency: 8
  });

  const uninit = new r.win.OffscreenCanvas(4, 4);
  await uninit.convertToBlob();
  assert.equal(r.offscreenGetCtxCalls.length, 0, "convertToBlob must NOT call getContext('2d') on uninitialized canvas");

  const glOc = new r.win.OffscreenCanvas(4, 4);
  glOc.getContext("webgl2");
  const beforeGl = r.offscreenCreated.length;
  await glOc.convertToBlob();
  assert.equal(r.offscreenCreated.length, beforeGl, "WebGL OffscreenCanvas must be skipped");

  // Cross-realm Float32Array in WebGL readPixels
  const crossRealmFloat = vm.runInNewContext("new Float32Array(16).fill(0.5)");
  r.win.WebGLRenderingContext.prototype.readPixels.call({}, 0, 0, 2, 2, 6408, 5126, crossRealmFloat);
  assert.ok(Array.from(crossRealmFloat).some((v) => v !== 0.5), "cross-realm Float32Array must be perturbed");

  // OffscreenCanvasRenderingContext2D.getImageData must perturb
  const offImg = r.win.OffscreenCanvasRenderingContext2D.prototype.getImageData.call({});
  assert.notDeepEqual(Array.from(offImg.data), [100, 100, 100, 255, 120, 120, 120, 255, 140, 140, 140, 255, 160, 160, 160, 255]);

  // Wrapper .prototype, .length, brand checks, availHeight clamp
  assert.equal(Object.prototype.hasOwnProperty.call(r.win.Function.prototype.toString, "prototype"), false);
  assert.equal(Object.prototype.hasOwnProperty.call(r.win.CanvasRenderingContext2D.prototype.getImageData, "prototype"), false);
  assert.equal(r.win.CanvasRenderingContext2D.prototype.getImageData.length, 4);
  assert.equal(r.win.AudioBuffer.prototype.copyFromChannel.length, 2);
  const mtpGetter = Object.getOwnPropertyDescriptor(r.win.Navigator.prototype, "maxTouchPoints").get;
  assert.throws(() => mtpGetter.call({}), { name: "TypeError", message: /Illegal invocation/ });
  assert.equal(r.win.screen.availHeight, 0, "availHeight must clamp >= 0");
});
