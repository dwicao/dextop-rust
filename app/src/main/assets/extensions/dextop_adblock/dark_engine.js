/* global globalThis */
// Dextop Smart Dark Engine — perceptual OKLab color transformation + WCAG 2.1
// contrast guarantees + single-pass linear CSS rewriter (zero filter: invert()).
// Shared by background.js (filterResponseData stream rewriting) and dark_mode.js
// (same-origin <style>, inline style, and computed-style safety net).
(function (root) {
  "use strict";

  const SCOPE = "html.dextop-dm";

  const NAMED_COLORS = {
    black: [0, 0, 0],
    white: [255, 255, 255],
    red: [255, 0, 0],
    green: [0, 128, 0],
    blue: [0, 0, 255],
    yellow: [255, 255, 0],
    cyan: [0, 255, 255],
    aqua: [0, 255, 255],
    magenta: [255, 0, 255],
    fuchsia: [255, 0, 255],
    gray: [128, 128, 128],
    grey: [128, 128, 128],
    silver: [192, 192, 192],
    maroon: [128, 0, 0],
    olive: [128, 128, 0],
    lime: [0, 255, 0],
    teal: [0, 128, 128],
    navy: [0, 0, 128],
    purple: [128, 0, 128],
    orange: [255, 165, 0],
    orangered: [255, 69, 0],
    crimson: [220, 20, 60],
    coral: [255, 127, 80],
    tomato: [255, 99, 71],
    gold: [255, 215, 0],
    pink: [255, 192, 203],
    indigo: [75, 0, 130],
    violet: [238, 130, 238],
    brown: [165, 42, 42],
    tan: [210, 180, 140],
    beige: [245, 245, 220],
    ivory: [255, 255, 240],
    linen: [250, 240, 230],
    snow: [255, 250, 250],
    ghostwhite: [248, 248, 255],
    whitesmoke: [245, 245, 245],
    gainsboro: [220, 220, 220],
    lightgray: [211, 211, 211],
    lightgrey: [211, 211, 211],
    darkgray: [169, 169, 169],
    darkgrey: [169, 169, 169],
    dimgray: [105, 105, 105],
    dimgrey: [105, 105, 105],
    slategray: [112, 128, 144],
    slategrey: [112, 128, 144],
    darkslategray: [47, 79, 79],
    darkslategrey: [47, 79, 79],
    lightslategray: [119, 136, 153],
    aliceblue: [240, 248, 255],
    antiquewhite: [250, 235, 215],
    azure: [240, 255, 255],
    floralwhite: [255, 250, 240],
    honeydew: [240, 255, 240],
    lavender: [230, 230, 250],
    mintcream: [245, 255, 250],
    mistyrose: [255, 228, 225],
    oldlace: [253, 245, 230],
    seashell: [255, 245, 238],
    cornsilk: [255, 248, 220],
    lightyellow: [255, 255, 224],
    lightblue: [173, 216, 230],
    lightcyan: [224, 255, 255],
    skyblue: [135, 206, 235],
    royalblue: [65, 105, 225],
    steelblue: [70, 130, 180],
    darkblue: [0, 0, 139],
    darkgreen: [0, 100, 0],
    darkred: [139, 0, 0],
    midnightblue: [25, 25, 112],
    wheat: [245, 222, 179]
  };

  function clamp(v, lo, hi) {
    return v < lo ? lo : v > hi ? hi : v;
  }

  function srgbToLinear(c) {
    const v = c / 255;
    return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
  }

  function linearToSrgb(v) {
    const c = clamp(v, 0, 1);
    const s = c <= 0.0031308 ? 12.92 * c : 1.055 * Math.pow(c, 1 / 2.4) - 0.055;
    return Math.round(clamp(s, 0, 1) * 255);
  }

  function relativeLuminance(rgb) {
    return (
      0.2126 * srgbToLinear(rgb.r) +
      0.7152 * srgbToLinear(rgb.g) +
      0.0722 * srgbToLinear(rgb.b)
    );
  }

  function contrastRatio(rgbA, rgbB) {
    const l1 = relativeLuminance(rgbA);
    const l2 = relativeLuminance(rgbB);
    const hi = l1 > l2 ? l1 : l2;
    const lo = l1 > l2 ? l2 : l1;
    return (hi + 0.05) / (lo + 0.05);
  }

  // Exact OKLab conversions (Bjorn Ottosson / CSS Color 4)
  function rgbToOklab(rgb) {
    const r = srgbToLinear(rgb.r);
    const g = srgbToLinear(rgb.g);
    const b = srgbToLinear(rgb.b);
    const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
    const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
    const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
    return {
      L: 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
      a: 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
      b: 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    };
  }

  function oklabToRgb(L, a, b) {
    const l_ = L + 0.3963377774 * a + 0.2158037573 * b;
    const m_ = L - 0.1055613458 * a - 0.0638541728 * b;
    const s_ = L - 0.0894841775 * a - 1.2914855480 * b;
    const l = l_ * l_ * l_;
    const m = m_ * m_ * m_;
    const s = s_ * s_ * s_;
    const r = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s;
    const g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s;
    const bl = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s;
    return {
      r: linearToSrgb(r),
      g: linearToSrgb(g),
      b: linearToSrgb(bl)
    };
  }

  function hslToRgb(h, s, l) {
    const hue = ((h % 360) + 360) % 360;
    const c = (1 - Math.abs(2 * l - 1)) * s;
    const x = c * (1 - Math.abs(((hue / 60) % 2) - 1));
    const m = l - c / 2;
    let r = 0, g = 0, b = 0;
    if (hue < 60) { r = c; g = x; }
    else if (hue < 120) { r = x; g = c; }
    else if (hue < 180) { g = c; b = x; }
    else if (hue < 240) { g = x; b = c; }
    else if (hue < 300) { r = x; b = c; }
    else { r = c; b = x; }
    return {
      r: Math.round((r + m) * 255),
      g: Math.round((g + m) * 255),
      b: Math.round((b + m) * 255)
    };
  }

  function parseAlpha(token) {
    if (!token) return 1;
    const t = token.trim();
    if (t.endsWith("%")) return clamp(parseFloat(t) / 100, 0, 1);
    const v = parseFloat(t);
    return Number.isFinite(v) ? clamp(v, 0, 1) : 1;
  }

  function parseColor(raw) {
    if (!raw) return null;
    const s = String(raw).trim().toLowerCase();
    if (!s || s === "transparent" || s === "none" || s === "currentcolor" || s === "inherit" || s === "initial" || s === "unset") {
      return null;
    }
    if (s[0] === "#") {
      const hex = s.slice(1);
      if (hex.length === 3 || hex.length === 4) {
        const r = parseInt(hex[0] + hex[0], 16);
        const g = parseInt(hex[1] + hex[1], 16);
        const b = parseInt(hex[2] + hex[2], 16);
        const a = hex.length === 4 ? parseInt(hex[3] + hex[3], 16) / 255 : 1;
        if (!Number.isFinite(r) || !Number.isFinite(g) || !Number.isFinite(b)) return null;
        return { r, g, b, a };
      }
      if (hex.length === 6 || hex.length === 8) {
        const r = parseInt(hex.slice(0, 2), 16);
        const g = parseInt(hex.slice(2, 4), 16);
        const b = parseInt(hex.slice(4, 6), 16);
        const a = hex.length === 8 ? parseInt(hex.slice(6, 8), 16) / 255 : 1;
        if (!Number.isFinite(r) || !Number.isFinite(g) || !Number.isFinite(b)) return null;
        return { r, g, b, a };
      }
      return null;
    }
    if (s.startsWith("rgb")) {
      const open = s.indexOf("(");
      const close = s.indexOf(")");
      if (open < 0 || close < 0) return null;
      const body = s.slice(open + 1, close).replace(/\//g, " ");
      const parts = body.split(/[\s,]+/).filter(Boolean);
      if (parts.length < 3) return null;
      const ch = (t) => {
        if (t.endsWith("%")) return Math.round(clamp(parseFloat(t), 0, 100) * 2.55);
        return Math.round(clamp(parseFloat(t), 0, 255));
      };
      const r = ch(parts[0]);
      const g = ch(parts[1]);
      const b = ch(parts[2]);
      const a = parts.length >= 4 ? parseAlpha(parts[3]) : 1;
      if (!Number.isFinite(r) || !Number.isFinite(g) || !Number.isFinite(b)) return null;
      return { r, g, b, a };
    }
    if (s.startsWith("hsl")) {
      const open = s.indexOf("(");
      const close = s.indexOf(")");
      if (open < 0 || close < 0) return null;
      const body = s.slice(open + 1, close).replace(/\//g, " ");
      const parts = body.split(/[\s,]+/).filter(Boolean);
      if (parts.length < 3) return null;
      let h = parseFloat(parts[0]);
      if (parts[0].endsWith("rad")) h = (h * 180) / Math.PI;
      else if (parts[0].endsWith("turn")) h *= 360;
      else if (parts[0].endsWith("grad")) h *= 0.9;
      const sat = clamp(parseFloat(parts[1]) / 100, 0, 1);
      const lit = clamp(parseFloat(parts[2]) / 100, 0, 1);
      if (!Number.isFinite(h) || !Number.isFinite(sat) || !Number.isFinite(lit)) return null;
      const rgb = hslToRgb(h, sat, lit);
      rgb.a = parts.length >= 4 ? parseAlpha(parts[3]) : 1;
      return rgb;
    }
    const named = NAMED_COLORS[s];
    if (named) {
      return { r: named[0], g: named[1], b: named[2], a: 1 };
    }
    return null;
  }

  function formatColor(rgb, alpha) {
    const a = alpha === undefined ? 1 : alpha;
    if (a < 0.995) {
      return `rgba(${rgb.r},${rgb.g},${rgb.b},${Number(clamp(a, 0, 1).toFixed(3))})`;
    }
    const h = (v) => v.toString(16).padStart(2, "0");
    return `#${h(rgb.r)}${h(rgb.g)}${h(rgb.b)}`;
  }

  function ensureContrast(fgRgb, bgRgb, minRatio) {
    const target = minRatio || 4.5;
    if (contrastRatio(fgRgb, bgRgb) >= target) return fgRgb;
    const bgLum = relativeLuminance(bgRgb);
    const lab = rgbToOklab(fgRgb);
    const goLight = bgLum < 0.45;
    let curL = lab.L;
    let curA = lab.a;
    let curB = lab.b;
    let best = fgRgb;
    for (let i = 0; i < 12; i++) {
      curL = goLight ? clamp(curL + 0.06, 0, 0.96) : clamp(curL - 0.06, 0.08, 1);
      // Gradually reduce chroma near extremes so white/black stays crisp.
      if (curL > 0.88 || curL < 0.16) {
        curA *= 0.65;
        curB *= 0.65;
      }
      best = oklabToRgb(curL, curA, curB);
      if (contrastRatio(best, bgRgb) >= target) return best;
    }
    return goLight ? { r: 232, g: 235, b: 240 } : { r: 20, g: 23, b: 29 };
  }

  // Transforms an RGBA color according to its semantic role ("bg", "fg", "border", "shadow").
  // Returns { r, g, b, a, changed } or null if unchanged/not applicable.
  function transformColor(color, role) {
    if (!color || color.a <= 0.02) return null;
    const lab = rgbToOklab(color);
    let L = lab.L;
    let a = lab.a;
    let b = lab.b;
    let alpha = color.a;
    let changed = false;

    if (role === "bg") {
      if (L >= 0.50) {
        // Monotonic remap [0.50..1.00] -> [0.30..0.195] so #fff -> ~#15171c,
        // #f5f5f5 -> ~#191c22, #e5e7eb -> ~#20242c (keeps hierarchy clear!).
        const t = clamp((L - 0.50) / 0.50, 0, 1);
        L = 0.30 - t * 0.105;
        a *= 0.35;
        b *= 0.35;
        changed = true;
      } else if (L > 0.34) {
        // Continuous ramp [0.34..0.50] -> [0.28..0.30] matching the upper branch at L=0.50.
        L = 0.28 + (L - 0.34) * 0.125;
        a *= 0.72;
        b *= 0.72;
        changed = true;
      }
    } else if (role === "fg") {
      if (L <= 0.64) {
        // Monotonic lift [0.00..0.64] -> [0.925..0.74] so #000 -> ~#e6e8ec,
        // #333 -> ~#c7ccd6, #666 -> ~#aeb5c2 while keeping link/error hues vivid.
        const t = clamp(L / 0.64, 0, 1);
        L = 0.925 - t * 0.185;
        a *= 0.85;
        b *= 0.85;
        changed = true;
      }
    } else if (role === "border") {
      if (L >= 0.62) {
        const t = clamp((L - 0.62) / 0.38, 0, 1);
        L = 0.42 - t * 0.10;
        a *= 0.40;
        b *= 0.40;
        changed = true;
      } else if (L <= 0.22) {
        L = 0.31;
        changed = true;
      }
    } else if (role === "shadow") {
      if (L >= 0.70) {
        L = 0.16;
        a *= 0.2;
        b *= 0.2;
        alpha = Math.min(alpha, 0.55);
        changed = true;
      }
    }

    if (!changed) return null;
    const rgb = oklabToRgb(L, a, b);
    return { r: rgb.r, g: rgb.g, b: rgb.b, a: alpha, changed: true };
  }

  function classifyProperty(propRaw) {
    const p = propRaw.trim().toLowerCase();
    if (p.startsWith("--")) {
      if (/(bg|background|surface|canvas|card|panel|sheet|modal|backdrop|popover)/i.test(p)) return "bg";
      if (/(border|divider|outline|separator|ring)/i.test(p)) return "border";
      if (/(text|fg|foreground|ink|label|title|heading|muted|caption|placeholder)/i.test(p)) return "fg";
      return null;
    }
    if (p === "background-color" || p === "background" || p === "background-image") return "bg";
    if (
      p === "color" ||
      p === "caret-color" ||
      p === "text-decoration-color" ||
      p === "-webkit-text-fill-color" ||
      p === "fill" ||
      p === "stroke"
    ) {
      return "fg";
    }
    if (
      p === "border-color" ||
      p === "border-top-color" ||
      p === "border-right-color" ||
      p === "border-bottom-color" ||
      p === "border-left-color" ||
      p === "border-inline-color" ||
      p === "border-block-color" ||
      p === "border" ||
      p === "border-top" ||
      p === "border-right" ||
      p === "border-bottom" ||
      p === "border-left" ||
      p === "outline-color" ||
      p === "outline" ||
      p === "column-rule-color"
    ) {
      return "border";
    }
    if (p === "box-shadow" || p === "text-shadow") return "shadow";
    return null;
  }

  // Single linear pass replacing color tokens inside a property value without backtracking regexes.
  function transformValueColors(value, role) {
    if (!value) return { text: value, changed: false, sample: null };
    const len = value.length;
    let out = "";
    let i = 0;
    let changed = false;
    let sample = null;

    while (i < len) {
      const ch = value[i];

      // Hex literal: #rgb, #rgba, #rrggbb, #rrggbbaa
      if (ch === "#") {
        let j = i + 1;
        while (j < len && /[0-9a-fA-F]/.test(value[j])) j++;
        const hexLen = j - i - 1;
        if (hexLen === 3 || hexLen === 4 || hexLen === 6 || hexLen === 8) {
          const raw = value.slice(i, j);
          const parsed = parseColor(raw);
          const tr = transformColor(parsed, role);
          if (tr) {
            out += formatColor(tr, tr.a);
            changed = true;
            if (!sample) sample = tr;
            i = j;
            continue;
          }
          if (!sample && parsed) sample = parsed;
        }
        out += value.slice(i, j);
        i = j;
        continue;
      }

      // Function token: rgb(...), rgba(...), hsl(...), hsla(...) or skip url(...) / var(...)
      if ((ch >= "a" && ch <= "z") || (ch >= "A" && ch <= "Z")) {
        let j = i + 1;
        while (j < len && /[a-zA-Z0-9_-]/.test(value[j])) j++;
        const ident = value.slice(i, j);
        const identLow = ident.toLowerCase();
        if (j < len && value[j] === "(") {
          // Find matching ')'
          let depth = 1;
          let k = j + 1;
          while (k < len && depth > 0) {
            if (value[k] === "(") depth++;
            else if (value[k] === ")") depth--;
            k++;
          }
          const callText = value.slice(i, k);
          if (identLow === "rgb" || identLow === "rgba" || identLow === "hsl" || identLow === "hsla") {
            const parsed = parseColor(callText);
            const tr = transformColor(parsed, role);
            if (tr) {
              out += formatColor(tr, tr.a);
              changed = true;
              if (!sample) sample = tr;
              i = k;
              continue;
            }
            if (!sample && parsed) sample = parsed;
          } else if (
            identLow === "linear-gradient" ||
            identLow === "radial-gradient" ||
            identLow === "conic-gradient" ||
            identLow === "repeating-linear-gradient" ||
            identLow === "repeating-radial-gradient" ||
            identLow === "drop-shadow" ||
            identLow === "color-mix" ||
            identLow === "light-dark"
          ) {
            const inner = value.slice(j + 1, k - 1);
            const sub = transformValueColors(inner, role);
            if (sub.changed) {
              out += `${ident}(${sub.text})`;
              changed = true;
              if (!sample) sample = sub.sample;
              i = k;
              continue;
            }
          } else if (identLow === "var") {
            const inner = value.slice(j + 1, k - 1);
            const comma = inner.indexOf(",");
            if (comma !== -1) {
              const fb = inner.slice(comma + 1);
              const sub = transformValueColors(fb, role);
              if (sub.changed) {
                out += `${ident}(${inner.slice(0, comma + 1)}${sub.text})`;
                changed = true;
                if (!sample) sample = sub.sample;
                i = k;
                continue;
              }
            }
          }
          out += callText;
          i = k;
          continue;
        }
        // Standalone named color (not immediately preceded by '-', '.', or part of a URL/ident)
        const prev = i > 0 ? value[i - 1] : " ";
        const next = j < len ? value[j] : " ";
        if (
          !/[a-zA-Z0-9_.-]/.test(prev) &&
          !/[a-zA-Z0-9_.-]/.test(next) &&
          NAMED_COLORS[identLow]
        ) {
          const parsed = parseColor(identLow);
          const tr = transformColor(parsed, role);
          if (tr) {
            out += formatColor(tr, tr.a);
            changed = true;
            if (!sample) sample = tr;
            i = j;
            continue;
          }
          if (!sample && parsed) sample = parsed;
        }
        out += ident;
        i = j;
        continue;
      }

      out += ch;
      i++;
    }

    return { text: changed ? out : value, changed, sample };
  }

  // Transforms a semicolon-separated declaration list (used for both CSS rules and inline styles).
  function transformDeclarations(declText) {
    const decls = [];
    let start = 0;
    let paren = 0;
    let quote = "";
    for (let i = 0; i < declText.length; i++) {
      const ch = declText[i];
      if (quote) {
        if (ch === "\\" && i + 1 < declText.length) i++;
        else if (ch === quote) quote = "";
      } else if (ch === '"' || ch === "'") {
        quote = ch;
      } else if (ch === "(") {
        paren++;
      } else if (ch === ")" && paren > 0) {
        paren--;
      } else if (ch === ";" && paren === 0) {
        decls.push(declText.slice(start, i));
        start = i + 1;
      }
    }
    if (start < declText.length) decls.push(declText.slice(start));

    const out = [];
    let bgSample = null;
    let fgEntry = null;
    let hasChanged = false;

    for (let i = 0; i < decls.length; i++) {
      const raw = decls[i];
      const colon = raw.indexOf(":");
      if (colon <= 0) continue;
      const prop = raw.slice(0, colon).trim();
      const role = classifyProperty(prop);
      if (!role) continue;
      let val = raw.slice(colon + 1).trim();
      const isImp = /!\s*important\s*$/i.test(val);
      if (isImp) val = val.replace(/!\s*important\s*$/i, "").trim();

      const res = transformValueColors(val, role);
      const lowerProp = prop.toLowerCase();
      if (role === "bg" && !lowerProp.startsWith("--") && res.sample) {
        // Composite semi-transparent backgrounds over base dark canvas (#14171d)
        // so paired contrast checks evaluate the actual visible luminance.
        const sa = clamp(res.sample.a, 0, 1);
        bgSample = sa < 0.999
          ? {
              r: Math.round(res.sample.r * sa + 20 * (1 - sa)),
              g: Math.round(res.sample.g * sa + 23 * (1 - sa)),
              b: Math.round(res.sample.b * sa + 29 * (1 - sa)),
              a: 1
            }
          : res.sample;
      }
      const isTextColorProp = lowerProp === "color" || lowerProp === "-webkit-text-fill-color";
      if (role === "fg" && isTextColorProp && res.sample) {
        fgEntry = { index: out.length, prop, sample: res.sample, isImp, text: res.text, changed: res.changed };
      }
      if (res.changed) {
        hasChanged = true;
        out.push(`${prop}:${res.text}${isImp ? "!important" : ""}`);
      } else if (role === "fg" && isTextColorProp && res.sample) {
        // Track unchanged color in case paired background requires contrast lift.
        out.push(null);
      }
    }

    // Paired-declaration WCAG 2.1 contrast lock (>= 4.5:1)
    if (bgSample && fgEntry) {
      if (contrastRatio(fgEntry.sample, bgSample) < 4.5) {
        const fixed = ensureContrast(fgEntry.sample, bgSample, 4.5);
        out[fgEntry.index] = `${fgEntry.prop}:${formatColor(fixed, fgEntry.sample.a)}${fgEntry.isImp ? "!important" : ""}`;
        hasChanged = true;
      }
    }

    const finalDecls = [];
    for (let i = 0; i < out.length; i++) {
      if (out[i] !== null) finalDecls.push(out[i]);
    }
    return hasChanged && finalDecls.length > 0 ? finalDecls.join(";") : "";
  }

  function isNativeDarkSelector(sel) {
    return /(\.dark(?![a-zA-Z0-9_-])|\.dark-mode\b|\.dark-theme\b|\.theme-dark\b|\.night-mode\b|data-theme\s*=\s*["']?dark|data-color-mode\s*=\s*["']?dark|data-bs-theme\s*=\s*["']?dark)/i.test(sel);
  }

  function scopeSelectorList(rawSelector) {
    const parts = [];
    let start = 0;
    let bracket = 0;
    let paren = 0;
    let quote = "";
    for (let i = 0; i < rawSelector.length; i++) {
      const ch = rawSelector[i];
      if (quote) {
        if (ch === "\\" && i + 1 < rawSelector.length) i++;
        else if (ch === quote) quote = "";
      } else if (ch === '"' || ch === "'") {
        quote = ch;
      } else if (ch === "[") bracket++;
      else if (ch === "]" && bracket > 0) bracket--;
      else if (ch === "(") paren++;
      else if (ch === ")" && paren > 0) paren--;
      else if (ch === "," && bracket === 0 && paren === 0) {
        parts.push(rawSelector.slice(start, i));
        start = i + 1;
      }
    }
    if (start < rawSelector.length) parts.push(rawSelector.slice(start));

    const scoped = [];
    for (let i = 0; i < parts.length; i++) {
      const sel = parts[i].trim();
      if (!sel || isNativeDarkSelector(sel)) continue;
      if (sel === ":root" || sel === "html") {
        scoped.push(SCOPE);
      } else if (/^:root(?=[.#:[])/i.test(sel)) {
        scoped.push(SCOPE + sel.slice(5));
      } else if (/^html(?=[.#:[])/i.test(sel)) {
        scoped.push(SCOPE + sel.slice(4));
      } else if (/^html[\s>+~]/i.test(sel)) {
        scoped.push(SCOPE + sel.slice(4));
      } else if (/^:root[\s>+~]/i.test(sel)) {
        scoped.push(SCOPE + sel.slice(5));
      } else {
        scoped.push(`${SCOPE} ${sel}`);
      }
    }
    return scoped.join(",");
  }

  function stripComments(css) {
    let out = "";
    let i = 0;
    let quote = "";
    const n = css.length;
    while (i < n) {
      const ch = css[i];
      if (quote) {
        out += ch;
        if (ch === "\\" && i + 1 < n) {
          out += css[i + 1];
          i += 2;
          continue;
        }
        if (ch === quote) quote = "";
        i++;
      } else if (ch === '"' || ch === "'") {
        quote = ch;
        out += ch;
        i++;
      } else if (ch === "/" && i + 1 < n && css[i + 1] === "*") {
        const end = css.indexOf("*/", i + 2);
        if (end < 0) break;
        i = end + 2;
      } else {
        out += ch;
        i++;
      }
    }
    return out;
  }

  function parseBlock(css, startIdx, endIdx) {
    let out = "";
    let i = startIdx;
    while (i < endIdx) {
      while (i < endIdx && css.charCodeAt(i) <= 32) i++;
      if (i >= endIdx) break;

      // Read prelude up to '{' or ';'
      let preludeEnd = i;
      let quote = "";
      let paren = 0;
      while (preludeEnd < endIdx) {
        const ch = css[preludeEnd];
        if (quote) {
          if (ch === "\\" && preludeEnd + 1 < endIdx) preludeEnd++;
          else if (ch === quote) quote = "";
        } else if (ch === '"' || ch === "'") {
          quote = ch;
        } else if (ch === "(") {
          paren++;
        } else if (ch === ")" && paren > 0) {
          paren--;
        } else if (paren === 0 && (ch === "{" || ch === ";")) {
          break;
        }
        preludeEnd++;
      }
      if (preludeEnd >= endIdx) break;
      const delim = css[preludeEnd];
      if (delim === ";") {
        i = preludeEnd + 1;
        continue;
      }
      const prelude = css.slice(i, preludeEnd).trim();
      // Find matching '}'
      let depth = 1;
      let bodyEnd = preludeEnd + 1;
      quote = "";
      while (bodyEnd < endIdx && depth > 0) {
        const ch = css[bodyEnd];
        if (quote) {
          if (ch === "\\" && bodyEnd + 1 < endIdx) bodyEnd++;
          else if (ch === quote) quote = "";
        } else if (ch === '"' || ch === "'") {
          quote = ch;
        } else if (ch === "{") {
          depth++;
        } else if (ch === "}") {
          depth--;
        }
        bodyEnd++;
      }
      const bodyStart = preludeEnd + 1;
      const innerEnd = depth === 0 ? bodyEnd - 1 : bodyEnd;

      if (prelude.startsWith("@")) {
        const low = prelude.toLowerCase();
        // Leave native dark themes, keyframes, font-face, and @property untouched.
        if (
          low.startsWith("@keyframes") ||
          low.startsWith("@-webkit-keyframes") ||
          low.startsWith("@font-face") ||
          low.startsWith("@property") ||
          low.startsWith("@page") ||
          (low.startsWith("@media") && /prefers-color-scheme\s*:\s*dark/i.test(low))
        ) {
          i = bodyEnd;
          continue;
        }
        if (
          low.startsWith("@media") ||
          low.startsWith("@supports") ||
          low.startsWith("@layer") ||
          low.startsWith("@container") ||
          low.startsWith("@scope")
        ) {
          const inner = parseBlock(css, bodyStart, innerEnd);
          if (inner) {
            out += `${prelude}{${inner}}`;
          }
        }
      } else {
        const scopedSel = scopeSelectorList(prelude);
        if (scopedSel) {
          const body = css.slice(bodyStart, innerEnd);
          const transformed = transformDeclarations(body);
          if (transformed) {
            out += `${scopedSel}{${transformed}}`;
          }
        }
      }
      i = bodyEnd;
    }
    return out;
  }

  function transformStylesheet(cssText) {
    if (!cssText || typeof cssText !== "string") return "";
    // Quick bail-out when a stylesheet cannot possibly contain color declarations.
    if (
      cssText.indexOf("#") === -1 &&
      !/\b(rgb|hsl|color|background|border|outline|shadow|fill|stroke|black|white|gray|grey|ivory|silver|azure|beige|cornsilk|floralwhite|ghostwhite|honeydew|lavender|linen|mintcream|mistyrose|oldlace|seashell|snow|whitesmoke|navy|maroon|olive|teal|indigo|crimson)\b/i.test(cssText)
    ) {
      return "";
    }
    const clean = cssText.indexOf("/*") !== -1 ? stripComments(cssText) : cssText;
    return parseBlock(clean, 0, clean.length);
  }

  function transformInlineStyle(styleText) {
    if (!styleText || typeof styleText !== "string") return { text: styleText, changed: false };
    const decls = [];
    let start = 0;
    let paren = 0;
    let quote = "";
    for (let i = 0; i < styleText.length; i++) {
      const ch = styleText[i];
      if (quote) {
        if (ch === "\\" && i + 1 < styleText.length) i++;
        else if (ch === quote) quote = "";
      } else if (ch === '"' || ch === "'") {
        quote = ch;
      } else if (ch === "(") paren++;
      else if (ch === ")" && paren > 0) paren--;
      else if (ch === ";" && paren === 0) {
        decls.push(styleText.slice(start, i));
        start = i + 1;
      }
    }
    if (start < styleText.length) decls.push(styleText.slice(start));

    const out = [];
    let changed = false;
    let bgSample = null;
    let fgIndex = -1;
    let fgSample = null;
    let fgProp = "";
    let fgImp = false;

    for (let i = 0; i < decls.length; i++) {
      const raw = decls[i].trim();
      if (!raw) continue;
      const colon = raw.indexOf(":");
      if (colon <= 0) {
        out.push(raw);
        continue;
      }
      const prop = raw.slice(0, colon).trim();
      const role = classifyProperty(prop);
      if (!role) {
        out.push(raw);
        continue;
      }
      let val = raw.slice(colon + 1).trim();
      const isImp = /!\s*important\s*$/i.test(val);
      if (isImp) val = val.replace(/!\s*important\s*$/i, "").trim();
      const res = transformValueColors(val, role);
      if (role === "bg" && res.sample) bgSample = res.sample;
      if (role === "fg" && prop.toLowerCase() === "color" && res.sample) {
        fgIndex = out.length;
        fgSample = res.sample;
        fgProp = prop;
        fgImp = isImp;
      }
      if (res.changed) {
        changed = true;
        out.push(`${prop}:${res.text}${isImp ? "!important" : ""}`);
      } else {
        out.push(raw);
      }
    }

    if (bgSample && fgSample && fgIndex >= 0 && contrastRatio(fgSample, bgSample) < 4.5) {
      const fixed = ensureContrast(fgSample, bgSample, 4.5);
      out[fgIndex] = `${fgProp}:${formatColor(fixed, fgSample.a)}${fgImp ? "!important" : ""}`;
      changed = true;
    }

    return { text: changed ? out.join(";") : styleText, changed };
  }

  const BASE_DARK_CSS = `
html.dextop-dm, html.dextop-dm body {
  color-scheme: dark !important;
  background-color: #14171d !important;
  color: #e6e8ec !important;
  min-height: 100vh !important;
}
html.dextop-dm a:not([class*="btn"]):not([role="button"]) {
  color: #7ab3ff;
}
html.dextop-dm a:visited:not([class*="btn"]):not([role="button"]) {
  color: #b49cff;
}
html.dextop-dm input:not([type="checkbox"]):not([type="radio"]):not([type="range"]):not([type="color"]):not([type="submit"]):not([type="button"]),
html.dextop-dm textarea,
html.dextop-dm select {
  background-color: #1d222b !important;
  color: #e6e8ec !important;
  border-color: #363f4e !important;
  color-scheme: dark !important;
}
html.dextop-dm input::placeholder,
html.dextop-dm textarea::placeholder {
  color: #8f99a8 !important;
}
html.dextop-dm ::selection {
  background-color: rgba(96, 165, 250, 0.35) !important;
  color: #f8fafc !important;
}
html.dextop-dm hr {
  border-color: #2f3744 !important;
}
html.dextop-dm img,
html.dextop-dm picture,
html.dextop-dm video,
html.dextop-dm canvas {
  filter: none !important;
}
html.dextop-dm [data-dextop-dm-fg="1"] {
  color: #e6e8ec !important;
}
html.dextop-dm [data-dextop-dm-bg="1"] {
  background-color: #1a1e26 !important;
  color: #e6e8ec !important;
}
`;

  const api = {
    SCOPE,
    BASE_DARK_CSS,
    parseColor,
    formatColor,
    relativeLuminance,
    contrastRatio,
    rgbToOklab,
    oklabToRgb,
    ensureContrast,
    transformColor,
    transformDeclarations,
    transformInlineStyle,
    transformStylesheet
  };

  root.DextopDarkEngine = api;
  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  }
})(typeof globalThis !== "undefined" ? globalThis : this);
