/* global module */
(function (root) {
  function shouldInjectDynamicShield(cfg) {
    if (!cfg || cfg.enabled === false) return false;
    if (String(cfg.fingerprintingMode || "").toUpperCase() === "OFF") return false;
    return Boolean(cfg.deterministicNoiseEnabled) || cfg.stealthMode === false;
  }

  /**
   * Builds a self-contained MAIN-world script executed synchronously at document_start.
   * Zero-Tamper Native Stealth Mode (stealthMode=true, deterministicNoiseEnabled=false)
   * skips injection completely so zero JS prototypes or descriptors are modified.
   */
  function buildDynamicPrivacyCode(cfg) {
    if (!shouldInjectDynamicShield(cfg)) return "";
    const payload = {
      seed: String(cfg.profileSeed || "dextop-default-seed"),
      noise: Boolean(cfg.deterministicNoiseEnabled),
      stealth: cfg.stealthMode !== false,
      fpMode: String(cfg.fingerprintingMode || "STANDARD"),
      screenW: Number(cfg.screenWidth) || 0,
      screenH: Number(cfg.screenHeight) || 0,
      maxTouchPoints: Number.isFinite(cfg.maxTouchPoints) ? Number(cfg.maxTouchPoints) : 0,
      hwConcurrency: Number(cfg.hardwareConcurrency) || 8,
      preventLangFp: Boolean(cfg.preventLanguageFingerprinting),
      effectiveLocale: String(cfg.effectiveLocaleTag || "en-US")
    };

    return `(${dynamicMainWorldShield.toString()})(${JSON.stringify(payload)});`;
  }

  function dynamicMainWorldShield(cfg) {
    try {
      const SHIELD_SYM = Symbol.for("dextop.shield.v1");
      if (window[SHIELD_SYM]) return;
      Object.defineProperty(window, SHIELD_SYM, {
        value: true,
        configurable: false,
        enumerable: false,
        writable: false
      });

      function fnv1a32(str) {
        let h = 0x811c9dc5;
        for (let i = 0; i < str.length; i++) {
          h ^= str.charCodeAt(i);
          h = Math.imul(h, 0x01000193);
        }
        return h >>> 0;
      }

      function mulberry32(seedInt) {
        let a = seedInt >>> 0;
        return function () {
          a = (a + 0x6d2b79f5) | 0;
          let t = Math.imul(a ^ (a >>> 15), 1 | a);
          t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
          return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
        };
      }

      const originScope = (() => {
        try {
          return String((self.location && self.location.origin) || "");
        } catch (e) {
          return "";
        }
      })();
      // In world:"MAIN", `browser` is unavailable so browser.extension.inIncognitoContext
      // would always throw. Instead, disable persistent deterministic noise in Private
      // Browsing when the isolated-world bridge signals PBM (rely on Gecko RFP).
      let noiseDisabledForPbm = false;
      try {
        window.addEventListener("dextop-pbm-disable-noise", () => {
          noiseDisabledForPbm = true;
        }, { once: true });
      } catch (e) {}

      function prngFor(salt) {
        return mulberry32(fnv1a32(cfg.seed + ":" + originScope + ":" + salt));
      }

      // Stealth function masking: preserve native-looking Function.prototype.toString()
      const nativeStringMap = new WeakMap();
      const origFnToString = Function.prototype.toString;
      const wrappedToString = ({
        toString() {
          if (nativeStringMap.has(this)) {
            return nativeStringMap.get(this);
          }
          return origFnToString.call(this);
        }
      }).toString;
      nativeStringMap.set(wrappedToString, "function toString() { [native code] }");
      try {
        Object.defineProperty(Function.prototype, "toString", {
          configurable: true,
          enumerable: false,
          writable: true,
          value: wrappedToString
        });
      } catch (e) {}

      function asNativeMethod(name, impl, length) {
        const fn = ({
          [name]() {
            return impl.apply(this, arguments);
          }
        })[name];
        if (typeof length === "number" && Number.isFinite(length) && length >= 0) {
          try {
            Object.defineProperty(fn, "length", {
              value: length,
              writable: false,
              enumerable: false,
              configurable: true
            });
          } catch (e) {}
        }
        return fn;
      }

      function wrapMethod(proto, methodName, factory, expectedLength) {
        if (!proto || typeof proto[methodName] !== "function") return;
        const orig = proto[methodName];
        const desc = Object.getOwnPropertyDescriptor(proto, methodName);
        if (desc && desc.configurable === false) return;
        const rawWrapped = factory(orig);
        const len = typeof expectedLength === "number" ? expectedLength : orig.length;
        const wrapped = asNativeMethod(methodName, rawWrapped, len);
        nativeStringMap.set(wrapped, "function " + methodName + "() { [native code] }");
        try {
          Object.defineProperty(proto, methodName, {
            configurable: true,
            enumerable: desc ? desc.enumerable : true,
            writable: desc ? desc.writable : true,
            value: wrapped
          });
        } catch (e) {}
      }

      function defineGetter(obj, prop, getterImpl, fnName, brandCtor) {
        if (!obj) return;
        const desc = Object.getOwnPropertyDescriptor(obj, prop);
        if (desc && desc.configurable === false) return;
        const gName = fnName || prop;
        const getter = Object.getOwnPropertyDescriptor({
          get [gName]() {
            if (brandCtor && !(this instanceof brandCtor)) {
              throw new TypeError("Illegal invocation");
            }
            return getterImpl.call(this);
          }
        }, gName).get;
        nativeStringMap.set(getter, "function get " + gName + "() { [native code] }");
        try {
          Object.defineProperty(obj, prop, {
            configurable: true,
            enumerable: desc ? desc.enumerable : true,
            get: getter
          });
        } catch (e) {}
      }

      if (cfg.noise) {
        // --- 04. Canvas Protection (Deterministic Per-Profile Perturbation) ---
        function computeCanvasDigest(data, w, h) {
          const len = data.length;
          if (len < 4) return w + "x" + h + ":0";
          const stride = Math.max(4, Math.floor(len / 256) * 4);
          let acc = (w * 73856093) ^ (h * 19349663);
          let nonZero = 0;
          for (let i = 0; i < len; i += stride) {
            const a = data[i + 3];
            if (a > 0) nonZero++;
            acc = (Math.imul(acc, 31) + ((data[i] << 16) | (data[i + 1] << 8) | data[i + 2] ^ a)) | 0;
          }
          if (nonZero === 0) return "";
          return w + "x" + h + ":" + (acc >>> 0);
        }

        function perturbRgbaBuffer(data, w, h) {
          const digest = computeCanvasDigest(data, w, h);
          if (!digest) return false;
          const rand = prngFor("canvas:" + digest);
          const totalPixels = Math.floor(data.length / 4);
          if (totalPixels <= 0) return false;
          const spots = Math.min(16, Math.max(4, Math.floor(totalPixels / 128)));
          let modified = false;
          for (let s = 0; s < spots; s++) {
            const pxIdx = Math.floor(rand() * totalPixels) * 4;
            if (data[pxIdx + 3] === 0) continue;
            const channel = Math.floor(rand() * 3);
            const cur = data[pxIdx + channel];
            data[pxIdx + channel] = (cur & 1) ? cur - 1 : cur + 1;
            modified = true;
          }
          return modified;
        }

        const origGetImgRaw =
          typeof CanvasRenderingContext2D !== "undefined"
            ? CanvasRenderingContext2D.prototype.getImageData
            : null;

        function clonePerturbedCanvas(sourceCanvas) {
          const w = sourceCanvas.width | 0;
          const h = sourceCanvas.height | 0;
          if (w <= 0 || h <= 0 || noiseDisabledForPbm || !origGetImgRaw) return null;
          try {
            const tmp = document.createElement("canvas");
            tmp.width = w;
            tmp.height = h;
            const ctx = tmp.getContext("2d");
            if (!ctx) return null;
            ctx.drawImage(sourceCanvas, 0, 0);
            const img = origGetImgRaw.call(ctx, 0, 0, w, h);
            if (perturbRgbaBuffer(img.data, w, h)) {
              ctx.putImageData(img, 0, 0);
            }
            return tmp;
          } catch (e) {
            return null;
          }
        }

        if (typeof CanvasRenderingContext2D !== "undefined" && origGetImgRaw) {
          wrapMethod(CanvasRenderingContext2D.prototype, "getImageData", () => {
            return function getImageData(sx, sy, sw, sh, settings) {
              const img = origGetImgRaw.apply(this, arguments);
              try {
                if (!noiseDisabledForPbm && img && img.data) {
                  perturbRgbaBuffer(img.data, img.width | 0, img.height | 0);
                }
              } catch (e) {}
              return img;
            };
          }, 4);
        }

        const origOffscreenGetImgRaw =
          typeof OffscreenCanvasRenderingContext2D !== "undefined"
            ? OffscreenCanvasRenderingContext2D.prototype.getImageData
            : null;
        if (typeof OffscreenCanvasRenderingContext2D !== "undefined" && origOffscreenGetImgRaw) {
          wrapMethod(OffscreenCanvasRenderingContext2D.prototype, "getImageData", () => {
            return function getImageData(sx, sy, sw, sh, settings) {
              const img = origOffscreenGetImgRaw.apply(this, arguments);
              try {
                if (!noiseDisabledForPbm && img && img.data) {
                  perturbRgbaBuffer(img.data, img.width | 0, img.height | 0);
                }
              } catch (e) {}
              return img;
            };
          }, 4);
        }

        if (typeof HTMLCanvasElement !== "undefined") {
          wrapMethod(HTMLCanvasElement.prototype, "toDataURL", (orig) => {
            return function toDataURL() {
              const clone = clonePerturbedCanvas(this);
              if (clone) {
                try {
                  return orig.apply(clone, arguments);
                } catch (e) {
                } finally {
                  clone.width = 0;
                  clone.height = 0;
                }
              }
              return orig.apply(this, arguments);
            };
          });

          wrapMethod(HTMLCanvasElement.prototype, "toBlob", (orig) => {
            return function toBlob(callback) {
              const clone = clonePerturbedCanvas(this);
              if (clone) {
                const args = Array.prototype.slice.call(arguments);
                const origCb = typeof callback === "function" ? callback : null;
                let released = false;
                const releaseClone = () => {
                  if (released) return;
                  released = true;
                  clone.width = 0;
                  clone.height = 0;
                };
                if (origCb) {
                  args[0] = function () {
                    try {
                      return origCb.apply(this, arguments);
                    } finally {
                      releaseClone();
                    }
                  };
                }
                try {
                  const res = orig.apply(clone, args);
                  if (!origCb) releaseClone();
                  return res;
                } catch (e) {
                  releaseClone();
                }
              }
              return orig.apply(this, arguments);
            };
          });
        }

        if (typeof OffscreenCanvas !== "undefined") {
          const offscreenCtxModes = new WeakMap();
          const origOffscreenGetCtx = OffscreenCanvas.prototype.getContext;
          wrapMethod(OffscreenCanvas.prototype, "getContext", (orig) => {
            return function getContext(contextType) {
              const ctx = orig.apply(this, arguments);
              if (ctx && typeof contextType === "string") {
                offscreenCtxModes.set(this, contextType.toLowerCase());
              }
              return ctx;
            };
          }, 1);

          wrapMethod(OffscreenCanvas.prototype, "convertToBlob", (orig) => {
            return function convertToBlob() {
              if (!noiseDisabledForPbm && offscreenCtxModes.get(this) === "2d" && origOffscreenGetImgRaw && origOffscreenGetCtx) {
                const w = this.width | 0;
                const h = this.height | 0;
                if (w > 0 && h > 0 && typeof OffscreenCanvas === "function") {
                  let tmp = null;
                  let deferRelease = false;
                  try {
                    tmp = new OffscreenCanvas(w, h);
                    const tctx = origOffscreenGetCtx.call(tmp, "2d");
                    if (tctx) {
                      tctx.drawImage(this, 0, 0);
                      const img = origOffscreenGetImgRaw.call(tctx, 0, 0, w, h);
                      if (img && img.data && perturbRgbaBuffer(img.data, w, h)) {
                        tctx.putImageData(img, 0, 0);
                        const p = orig.apply(tmp, arguments);
                        if (p && typeof p.finally === "function") {
                          deferRelease = true;
                          return p.finally(() => {
                            if (tmp) {
                              tmp.width = 0;
                              tmp.height = 0;
                            }
                          });
                        }
                        return p;
                      }
                    }
                  } catch (e) {
                  } finally {
                    if (tmp && !deferRelease) {
                      try {
                        tmp.width = 0;
                        tmp.height = 0;
                      } catch (e) {}
                    }
                  }
                }
              }
              return orig.apply(this, arguments);
            };
          }, 0);
        }

        // --- 03. WebGL Readback Deterministic Perturbation ---
        function isFloat32ArrayCrossRealm(buf) {
          return (
            buf instanceof Float32Array ||
            (ArrayBuffer.isView(buf) && Object.prototype.toString.call(buf) === "[object Float32Array]")
          );
        }

        function wrapWebglReadPixels(proto, label) {
          if (!proto) return;
          wrapMethod(proto, "readPixels", (orig) => {
            return function readPixels(x, y, width, height, format, type, pixels) {
              const res = orig.apply(this, arguments);
              try {
                if (!noiseDisabledForPbm && pixels && pixels.length >= 16) {
                  const rand = prngFor("webgl:" + label + ":" + width + "x" + height + ":" + format);
                  const count = Math.min(12, Math.floor(pixels.length / 4));
                  const isFloat = isFloat32ArrayCrossRealm(pixels);
                  for (let i = 0; i < count; i++) {
                    const base = Math.floor(rand() * Math.floor(pixels.length / 4)) * 4;
                    const ch = Math.floor(rand() * 3);
                    const idx = base + ch;
                    if (isFloat) {
                      pixels[idx] += (rand() - 0.5) * 1e-5;
                    } else {
                      const v = pixels[idx];
                      pixels[idx] = (v & 1) ? v - 1 : v + 1;
                    }
                  }
                }
              } catch (e) {}
              return res;
            };
          }, 7);
        }
        if (typeof WebGLRenderingContext !== "undefined") {
          wrapWebglReadPixels(WebGLRenderingContext.prototype, "gl1");
        }
        if (typeof WebGL2RenderingContext !== "undefined") {
          wrapWebglReadPixels(WebGL2RenderingContext.prototype, "gl2");
        }

        // --- 05. Audio Signature Deterministic Noise ---
        const perturbedAudioChannels = new WeakMap();
        function getAudioChannelSet(buf) {
          let s = perturbedAudioChannels.get(buf);
          if (!s) {
            s = new Set();
            perturbedAudioChannels.set(buf, s);
          }
          return s;
        }
        if (typeof AudioBuffer !== "undefined") {
          wrapMethod(AudioBuffer.prototype, "getChannelData", (orig) => {
            return function getChannelData(channel) {
              const arr = orig.apply(this, arguments);
              try {
                const ch = Number(channel) | 0;
                const chSet = getAudioChannelSet(this);
                if (!noiseDisabledForPbm && arr && arr.length > 0 && !chSet.has(ch)) {
                  chSet.add(ch);
                  const rand = prngFor("audio:" + ch + ":" + arr.length + ":" + (this.sampleRate || 48000));
                  const step = Math.max(1, Math.floor(arr.length / 64));
                  for (let i = 0; i < arr.length; i += step) {
                    const d = (rand() - 0.5) * 2e-7;
                    if (arr[i] !== 0) {
                      arr[i] += d;
                    }
                  }
                }
              } catch (e) {}
              return arr;
            };
          }, 1);

          wrapMethod(AudioBuffer.prototype, "copyFromChannel", (orig) => {
            return function copyFromChannel(dest, channelNumber, bufferOffset) {
              orig.apply(this, arguments);
              try {
                const ch = Number(channelNumber) | 0;
                const chSet = getAudioChannelSet(this);
                const start = bufferOffset === undefined ? 0 : Math.floor(Number(bufferOffset));
                if (
                  !noiseDisabledForPbm &&
                  dest &&
                  dest.length > 0 &&
                  !chSet.has(ch) &&
                  Number.isFinite(start) &&
                  start >= 0
                ) {
                  const len = Number(this.length) || 0;
                  if (len > 0) {
                    const rand = prngFor("audio:" + ch + ":" + len + ":" + (this.sampleRate || 48000));
                    const step = Math.max(1, Math.floor(len / 64));
                    for (let i = 0; i < len; i += step) {
                      const d = (rand() - 0.5) * 2e-7;
                      const destIdx = i - start;
                      if (destIdx >= 0 && destIdx < dest.length && dest[destIdx] !== 0) {
                        dest[destIdx] += d;
                      }
                    }
                  }
                }
              } catch (e) {}
            };
          }, 2);
        }

        if (typeof AnalyserNode !== "undefined") {
          wrapMethod(AnalyserNode.prototype, "getFloatFrequencyData", (orig) => {
            return function getFloatFrequencyData(array) {
              const res = orig.apply(this, arguments);
              try {
                if (!noiseDisabledForPbm && array && array.length > 0) {
                  const rand = prngFor("analyser:" + array.length + ":" + this.fftSize);
                  const step = Math.max(1, Math.floor(array.length / 32));
                  for (let i = 0; i < array.length; i += step) {
                    if (Number.isFinite(array[i])) {
                      array[i] += (rand() - 0.5) * 1e-4;
                    }
                  }
                }
              } catch (e) {}
              return res;
            };
          }, 1);
        }

        // --- 10. Text Metrics Deterministic Sub-Pixel Perturbation ---
        if (typeof CanvasRenderingContext2D !== "undefined") {
          wrapMethod(CanvasRenderingContext2D.prototype, "measureText", (orig) => {
            return function measureText(text) {
              const metrics = orig.apply(this, arguments);
              try {
                if (noiseDisabledForPbm || !metrics || typeof metrics !== "object") return metrics;
                const key = (this.font || "") + "|" + String(text || "").slice(0, 64);
                const rand = prngFor("text:" + key);
                const eps = (rand() - 0.5) * 0.0004;
                const adjWidth = metrics.width + eps;
                const adjRight = typeof metrics.actualBoundingBoxRight === "number"
                  ? metrics.actualBoundingBoxRight + eps
                  : undefined;
                return new Proxy(metrics, {
                  get(target, prop) {
                    if (prop === "width") return adjWidth;
                    if (prop === "actualBoundingBoxRight" && adjRight !== undefined) return adjRight;
                    const v = Reflect.get(target, prop, target);
                    return typeof v === "function" ? v.bind(target) : v;
                  }
                });
              } catch (e) {
                return metrics;
              }
            };
          }, 1);
        }

        // --- 11. Client Rects Deterministic Coherent Sub-Pixel Geometry ---
        function jitterDomRect(rect, tag) {
          if (!rect || typeof DOMRect !== "function") return rect;
          const rand = prngFor("rect:" + tag + ":" + Math.round(rect.width) + "x" + Math.round(rect.height));
          const dx = (rand() - 0.5) * 0.0006;
          const dy = (rand() - 0.5) * 0.0006;
          const dw = (rand() - 0.5) * 0.0004;
          const dh = (rand() - 0.5) * 0.0004;
          return new DOMRect(rect.x + dx, rect.y + dy, Math.max(0, rect.width + dw), Math.max(0, rect.height + dh));
        }

        function wrapRectMethods(proto, tagPrefix) {
          if (!proto) return;
          wrapMethod(proto, "getBoundingClientRect", (orig) => {
            return function getBoundingClientRect() {
              const rect = orig.apply(this, arguments);
              try {
                if (noiseDisabledForPbm) return rect;
                const tag = tagPrefix + (this && this.tagName ? this.tagName : "");
                return jitterDomRect(rect, tag);
              } catch (e) {
                return rect;
              }
            };
          }, 0);
          wrapMethod(proto, "getClientRects", (orig) => {
            return function getClientRects() {
              const list = orig.apply(this, arguments);
              try {
                if (noiseDisabledForPbm || !list || list.length === 0) return list;
                const tag = tagPrefix + (this && this.tagName ? this.tagName : "");
                const mapped = [];
                for (let i = 0; i < list.length; i++) {
                  mapped.push(jitterDomRect(list[i], tag + "#" + i));
                }
                return new Proxy(list, {
                  get(target, prop) {
                    if (prop === "item") return (idx) => mapped[idx] || null;
                    if (typeof prop === "string" && /^\d+$/.test(prop)) {
                      return mapped[Number(prop)];
                    }
                    if (prop === Symbol.iterator) {
                      return function* () { yield* mapped; };
                    }
                    const v = Reflect.get(target, prop, target);
                    return typeof v === "function" ? v.bind(target) : v;
                  }
                });
              } catch (e) {
                return list;
              }
            };
          }, 0);
        }
        if (typeof Element !== "undefined") wrapRectMethods(Element.prototype, "el:");
        if (typeof Range !== "undefined") wrapRectMethods(Range.prototype, "rg:");
      }

      // --- 02 / 06 / 08 Compatibility Overrides (only when Stealth Mode is OFF) ---
      if (!cfg.stealth) {
        const rawNavProto = Object.getPrototypeOf(navigator);
        const navProto = rawNavProto && rawNavProto !== Object.prototype ? rawNavProto : navigator;
        const navBrand = typeof Navigator === "function" ? Navigator : null;
        defineGetter(navProto, "maxTouchPoints", () => cfg.maxTouchPoints, "maxTouchPoints", navBrand);
        defineGetter(navProto, "hardwareConcurrency", () => cfg.hwConcurrency, "hardwareConcurrency", navBrand);

        if (cfg.preventLangFp && cfg.effectiveLocale) {
          const lang = cfg.effectiveLocale;
          const frozenLangs = Object.freeze([lang]);
          defineGetter(navProto, "language", () => lang, "language", navBrand);
          defineGetter(navProto, "languages", () => frozenLangs, "languages", navBrand);
        }

        const rawW = Number(window.screen && window.screen.width) || 0;
        const rawH = Number(window.screen && window.screen.height) || 0;
        const targetW = cfg.screenW > 0 ? cfg.screenW : (rawW < 1280 || rawW < rawH ? Math.max(rawW, 1920) : 0);
        const targetH = cfg.screenH > 0 ? cfg.screenH : (rawW < 1280 || rawW < rawH ? Math.max(rawH, 1080) : 0);
        if (targetW > 0 && targetH > 0) {
          const rawScreenProto = Object.getPrototypeOf(window.screen);
          const screenProto = rawScreenProto && rawScreenProto !== Object.prototype ? rawScreenProto : window.screen;
          const screenBrand = typeof Screen === "function" ? Screen : null;
          defineGetter(screenProto, "width", () => targetW, "width", screenBrand);
          defineGetter(screenProto, "availWidth", () => targetW, "availWidth", screenBrand);
          defineGetter(screenProto, "height", () => targetH, "height", screenBrand);
          defineGetter(screenProto, "availHeight", () => Math.max(0, targetH - 40), "availHeight", screenBrand);
        }

        if (typeof window.matchMedia === "function") {
          const origMatchMedia = window.matchMedia.bind(window);
          const exactTrueRe = /^\(\s*(pointer|any-pointer)\s*:\s*fine\s*\)$|^\(\s*(hover|any-hover)\s*:\s*hover\s*\)$/i;
          const exactFalseRe = /^\(\s*(pointer|any-pointer)\s*:\s*coarse\s*\)$|^\(\s*(hover|any-hover)\s*:\s*none\s*\)$/i;
          const exactNegTrueRe = /^not\s+\(\s*(pointer|any-pointer)\s*:\s*coarse\s*\)$|^not\s+\(\s*(hover|any-hover)\s*:\s*none\s*\)$/i;
          const exactNegFalseRe = /^not\s+\(\s*(pointer|any-pointer)\s*:\s*fine\s*\)$|^not\s+\(\s*(hover|any-hover)\s*:\s*hover\s*\)$/i;
          const wrappedMatchMedia = ({
            matchMedia(query) {
              const mql = origMatchMedia(query);
              const q = String(query || "").trim();
              let forcedMatch = null;
              if (exactTrueRe.test(q) || exactNegTrueRe.test(q)) forcedMatch = true;
              else if (exactFalseRe.test(q) || exactNegFalseRe.test(q)) forcedMatch = false;
              if (forcedMatch === null) return mql;
              return new Proxy(mql, {
                get(target, prop) {
                  if (prop === "matches") return forcedMatch;
                  const value = Reflect.get(target, prop, target);
                  return typeof value === "function" ? value.bind(target) : value;
                },
                set(target, prop, value) {
                  return Reflect.set(target, prop, value, target);
                }
              });
            }
          }).matchMedia;
          nativeStringMap.set(wrappedMatchMedia, "function matchMedia() { [native code] }");
          window.matchMedia = wrappedMatchMedia;
        }
      }
    } catch (e) {
      // Non-fatal shield guard
    }
  }

  const exported = {
    shouldInjectDynamicShield,
    buildDynamicPrivacyCode
  };

  if (typeof module !== "undefined" && module.exports) {
    module.exports = exported;
  } else {
    root.DextopPrivacyBuilder = exported;
  }
})(typeof globalThis !== "undefined" ? globalThis : this);
