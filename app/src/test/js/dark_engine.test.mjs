import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const engine = require(path.resolve(__dirname, "../../main/assets/extensions/dextop_adblock/dark_engine.js"));

test("parseColor handles hex, rgb/rgba, hsl/hsla, named colors, and rejects keywords", () => {
  assert.deepEqual(engine.parseColor("#fff"), { r: 255, g: 255, b: 255, a: 1 });
  assert.deepEqual(engine.parseColor("#000000"), { r: 0, g: 0, b: 0, a: 1 });
  const rgbaHex = engine.parseColor("#11223380");
  assert.equal(rgbaHex.r, 0x11);
  assert.equal(rgbaHex.g, 0x22);
  assert.equal(rgbaHex.b, 0x33);
  assert.ok(Math.abs(rgbaHex.a - 0x80 / 255) < 0.01);

  assert.deepEqual(engine.parseColor("rgb(10, 20, 30)"), { r: 10, g: 20, b: 30, a: 1 });
  const modernRgb = engine.parseColor("rgb(255 0 128 / 50%)");
  assert.equal(modernRgb.r, 255);
  assert.equal(modernRgb.b, 128);
  assert.ok(Math.abs(modernRgb.a - 0.5) < 0.01);

  const hsl = engine.parseColor("hsl(0, 100%, 50%)");
  assert.ok(hsl.r >= 254 && hsl.g <= 1 && hsl.b <= 1);
  const turn = engine.parseColor("hsl(0.5turn 100% 50% / 0.5)");
  assert.ok(turn.r <= 1 && turn.g >= 254 && turn.b >= 254);
  assert.ok(Math.abs(turn.a - 0.5) < 0.01);

  assert.deepEqual(engine.parseColor("white"), { r: 255, g: 255, b: 255, a: 1 });
  assert.deepEqual(engine.parseColor("black"), { r: 0, g: 0, b: 0, a: 1 });
  assert.equal(engine.parseColor("transparent"), null);
  assert.equal(engine.parseColor("currentcolor"), null);
  assert.equal(engine.parseColor("inherit"), null);
  assert.equal(engine.parseColor("none"), null);
  assert.equal(engine.parseColor(""), null);
});

test("rgbToOklab and oklabToRgb round-trip accurately", () => {
  const samples = [
    { r: 0, g: 0, b: 0 },
    { r: 255, g: 255, b: 255 },
    { r: 255, g: 0, b: 0 },
    { r: 0, g: 180, b: 90 },
    { r: 37, g: 99, b: 235 },
    { r: 243, g: 245, b: 248 }
  ];
  for (const s of samples) {
    const lab = engine.rgbToOklab(s);
    const back = engine.oklabToRgb(lab.L, lab.a, lab.b);
    assert.ok(Math.abs(back.r - s.r) <= 1, `r mismatch for ${JSON.stringify(s)}: ${back.r}`);
    assert.ok(Math.abs(back.g - s.g) <= 1, `g mismatch for ${JSON.stringify(s)}: ${back.g}`);
    assert.ok(Math.abs(back.b - s.b) <= 1, `b mismatch for ${JSON.stringify(s)}: ${back.b}`);
  }
});

test("ensureContrast guarantees WCAG 2.1 >= 4.5:1 across foreground/background pairs", () => {
  const darkBg = { r: 20, g: 23, b: 29, a: 1 };
  const fgs = [
    { r: 0, g: 0, b: 0, a: 1 },
    { r: 51, g: 51, b: 51, a: 1 },
    { r: 80, g: 80, b: 80, a: 1 },
    { r: 30, g: 64, b: 175, a: 1 },
    { r: 120, g: 30, b: 30, a: 1 },
    { r: 10, g: 90, b: 60, a: 1 },
    { r: 200, g: 205, b: 215, a: 1 }
  ];
  for (const fg of fgs) {
    const fixed = engine.ensureContrast(fg, darkBg, 4.5);
    const ratio = engine.contrastRatio(fixed, darkBg);
    assert.ok(ratio >= 4.5, `ratio ${ratio.toFixed(2)} < 4.5 for ${JSON.stringify(fg)}`);
  }
});

test("transformColor bg mapping is continuous across L=0.50 and preserves hierarchy", () => {
  const white = engine.transformColor({ r: 255, g: 255, b: 255, a: 1 }, "bg");
  const lightGray = engine.transformColor({ r: 229, g: 231, b: 235, a: 1 }, "bg");
  const midLow = engine.transformColor({ r: 104, g: 104, b: 104, a: 1 }, "bg");
  const midHigh = engine.transformColor({ r: 107, g: 107, b: 107, a: 1 }, "bg");
  assert.ok(white && white.changed);
  assert.ok(lightGray && lightGray.changed);
  assert.ok(engine.relativeLuminance(white) < engine.relativeLuminance(lightGray));
  assert.ok(midLow && midHigh);
  const diffL = Math.abs(engine.rgbToOklab(midHigh).L - engine.rgbToOklab(midLow).L);
  assert.ok(diffL < 0.02, `expected smooth bg transition near L=0.50, got delta=${diffL}`);
});

test("transformStylesheet preserves native-dark selectors and at-rules", () => {
  const css = `
    .dark { background: #ffffff; color: #000000; }
    [data-theme="dark"] .card { background: #fafafa; }
    [data-color-mode="dark"] body { background: #fff; }
    [data-bs-theme="dark"] .btn { color: #111; }
    @media (prefers-color-scheme: dark) { body { background: #ffffff; } }
    @keyframes spin { from { background: #fff; } to { background: #000; } }
    @font-face { font-family: X; src: url(x.woff2); }
    :root { --bg: #ffffff; }
    .article { background: #ffffff; color: #222222; }
  `;
  const out = engine.transformStylesheet(css);
  assert.ok(!out.includes(".dark{") && !out.includes(".dark "));
  assert.ok(!out.includes('data-theme="dark"'));
  assert.ok(!out.includes("prefers-color-scheme: dark") && !out.includes("prefers-color-scheme:dark"));
  assert.ok(!out.includes("@keyframes"));
  assert.ok(!out.includes("@font-face"));
  assert.ok(out.includes("html.dextop-dm"), "should scope root/rules under html.dextop-dm");
  assert.ok(out.includes(".article"), "should transform normal light article rule");
});

test("transformStylesheet catches outline/shadow/named-color sheets and paired -webkit-text-fill-color", () => {
  const outlineCss = ".box { outline: 1px solid navy; box-shadow: 0 2px 4px silver; }";
  const out = engine.transformStylesheet(outlineCss);
  assert.ok(out.includes(".box"), "broadened bailout regex must not skip outline/silver sheets");

  const pairCss = ".banner { background: rgba(255,255,255,0.05); -webkit-text-fill-color: #111111; }";
  const pairOut = engine.transformStylesheet(pairCss);
  assert.ok(pairOut.includes("-webkit-text-fill-color"), "must lift -webkit-text-fill-color contrast");
  assert.ok(pairOut.includes("html.dextop-dm .banner"));
});

test("transformInlineStyle rewrites light bg and dark text and leaves empty untouched", () => {
  const unchanged = engine.transformInlineStyle("display: flex; gap: 8px;");
  assert.equal(unchanged.changed, false);

  const changed = engine.transformInlineStyle("background-color: #ffffff; color: #111111;");
  assert.equal(changed.changed, true);
  assert.ok(changed.text.includes("background-color:"));
  assert.ok(changed.text.includes("color:"));
});

test("transformStylesheet handles 200KB synthetic CSS quickly", () => {
  const chunk = ".card-x { background: #ffffff; color: #222222; border-color: #e5e7eb; }\n";
  const big = chunk.repeat(Math.ceil((200 * 1024) / chunk.length));
  const t0 = Date.now();
  const out = engine.transformStylesheet(big);
  const dt = Date.now() - t0;
  assert.ok(out.length > 0);
  assert.ok(dt < 1000, `200KB CSS transform took ${dt}ms (budget 1000ms)`);
});

test("stripComments ignores comment-like sequences inside quoted strings", () => {
  const css = `.icon::before { content: "/* keep"; } .card { background: #ffffff; color: #111111; }`;
  const out = engine.transformStylesheet(css);
  assert.ok(out.includes(".card"), "quoted /* must not truncate subsequent stylesheet rules");
});

test("transformStylesheet handles gradients, var() fallbacks, mistyrose, and .dark-text utility class", () => {
  const css = `
    .hero { background-image: linear-gradient(180deg, #ffffff 0%, #f3f4f6 100%); }
    .panel { background: var(--panel-bg, #ffffff); }
    .blush { background-color: mistyrose; }
    .dark-text { color: #111111; }
  `;
  const out = engine.transformStylesheet(css);
  assert.ok(out.includes(".hero"), "linear-gradient background-image must be rewritten");
  assert.ok(out.includes(".panel"), "var() color fallback must be rewritten");
  assert.ok(out.includes(".mistyrose") || out.includes(".blush"), "mistyrose named color must be rewritten");
  assert.ok(out.includes(".dark-text"), ".dark-text utility class must not be skipped as native dark");
});

test("transformInlineStyle matches transformDeclarations parity (--*, -webkit-text-fill-color, alpha compositing)", () => {
  const res = engine.transformInlineStyle("background:#ffffff;--card-bg:#222222;-webkit-text-fill-color:#111111;");
  assert.equal(res.changed, true);
  assert.ok(res.text.includes("background:"));
  assert.ok(res.text.includes("-webkit-text-fill-color:"));
  const bgMatch = res.text.match(/background:(#[0-9a-f]{6})/i);
  const fgMatch = res.text.match(/-webkit-text-fill-color:(#[0-9a-f]{6})/i);
  assert.ok(bgMatch && fgMatch);
  const ratio = engine.contrastRatio(engine.parseColor(fgMatch[1]), engine.parseColor(bgMatch[1]));
  assert.ok(ratio >= 4.5, `expected contrast >= 4.5, got ${ratio.toFixed(2)}`);

  // Semi-transparent bg must composite over #14171d without throwing
  const alphaRes = engine.transformInlineStyle("background:rgba(255,255,255,0.05);color:rgba(17,17,17,0.9);");
  assert.equal(alphaRes.changed, true);
});

test("bailout regex handles named colors and custom-prop sheets, plus all CSS Color 4 names", () => {
  const customPropOut = engine.transformStylesheet(":root { --surface: wheat; --ink: darkblue; }");
  assert.ok(customPropOut.includes("--surface:"), "custom-prop wheat sheet must not be bailed out");
  assert.ok(customPropOut.includes("--ink:"), "custom-prop darkblue sheet must not be bailed out");
  for (const name of ["dodgerblue", "rebeccapurple", "cornflowerblue", "yellowgreen", "bisque", "khaki", "powderblue"]) {
    assert.ok(engine.parseColor(name) !== null, `missing CSS Color 4 named color: ${name}`);
  }
});

test("parseColor and transformStylesheet support oklch, oklab, and hwb", () => {
  const okWhite = engine.parseColor("oklch(1 0 0)");
  assert.ok(okWhite && okWhite.r >= 253 && okWhite.g >= 253 && okWhite.b >= 253);
  const okBlack = engine.parseColor("oklab(0 0 0)");
  assert.ok(okBlack && okBlack.r <= 2 && okBlack.g <= 2 && okBlack.b <= 2);
  const hwbRed = engine.parseColor("hwb(0 0% 0%)");
  assert.ok(hwbRed && hwbRed.r >= 253 && hwbRed.g <= 2 && hwbRed.b <= 2);

  const tw4 = engine.transformStylesheet(".a { background: oklch(1 0 0); color: oklch(0.15 0 0); }");
  assert.ok(tw4.includes("html.dextop-dm .a"), "Tailwind v4 oklch rule must be transformed");
});

test("transformStylesheet handles :not(.dark), .dark-mode-toggle, @media print, #abcg, unclosed/quoted parens, and double-scoping", () => {
  assert.ok(engine.transformStylesheet("html:not(.dark) body { background:#fff; color:#111; }").includes("body"));
  assert.ok(engine.transformStylesheet(".dark-mode-toggle { background:#fff; color:#111; }").includes(".dark-mode-toggle"));
  assert.equal(engine.transformStylesheet("@media print { body { background:#fff; color:#000; } }"), "");
  assert.ok(engine.transformStylesheet("@media screen, print { .p { background:#fff; } }").includes(".p"));
  assert.equal(engine.transformStylesheet(".bad { color: #abcg; }"), "", "#abcg must not be rewritten as hex");
  assert.equal(engine.transformStylesheet("html.dextop-dm .already { background:#fff; }"), "", "must not double-scope html.dextop-dm");

  const unclosed = engine.transformInlineStyle("background:linear-gradient(#fff,#eee");
  assert.equal(unclosed.changed, true);
  assert.ok(unclosed.text.includes("#1") || unclosed.text.includes("#2"));
  assert.ok(!unclosed.text.endsWith("#e"), "unclosed paren must not truncate last char");

  const quoted = engine.transformStylesheet('.q { background: url("a)b") #fff; }');
  assert.ok(quoted.includes('url("a)b")') && quoted.includes("html.dextop-dm .q"));
});
