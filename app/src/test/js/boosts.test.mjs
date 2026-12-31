import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";

const boostsPath = path.resolve(
  "app/src/main/assets/extensions/dextop_adblock/boosts.js"
);
const code = fs.readFileSync(boostsPath, "utf8");

function loadBoosts() {
  let styleNode = null;
  const document = {
    documentElement: {
      appendChild(el) {
        styleNode = el;
      }
    },
    getElementById(id) {
      return styleNode && styleNode.id === id ? styleNode : null;
    },
    createElement() {
      return {
        id: "",
        textContent: "",
        remove() {
          styleNode = null;
        }
      };
    },
    addEventListener() {}
  };
  const window = { location: { hostname: "example.com" } };
  const browser = {
    runtime: {
      onMessage: { addListener() {} },
      sendMessage: () => Promise.resolve({ boost: null })
    }
  };
  vm.runInNewContext(code, { window, document, browser });
  return {
    helpers: window.__dextopBoostsHelpers,
    getStyle: () => styleNode
  };
}

test("boosts builds clean CSS for zoom, tint, banners, and capped custom CSS", () => {
  const { helpers } = loadBoosts();
  assert.equal(helpers.buildBoostCss(null), "");
  assert.equal(helpers.buildBoostCss({ fontZoomPct: 100, tintPreset: "DEFAULT" }), "");

  const css = helpers.buildBoostCss({
    fontZoomPct: 120,
    tintPreset: "SEPIA",
    hideBanners: true,
    customCss: ".hero{border-radius:12px}"
  });
  assert.ok(css.includes("html{font-size:120%!important}"));
  assert.ok(css.includes("sepia(0.28)"));
  assert.ok(css.includes("cookie-banner"));
  assert.ok(css.includes(".hero{border-radius:12px}"));

  const huge = "a{}".repeat(5000);
  const capped = helpers.buildBoostCss({ customCss: huge });
  assert.equal(capped.length, 8192);
});

test("boosts removes style tag completely when reset to defaults", () => {
  const { helpers, getStyle } = loadBoosts();
  helpers.applyBoost({ tintPreset: "OLED" });
  assert.ok(getStyle());
  assert.equal(getStyle().id, helpers.STYLE_ID);
  assert.ok(getStyle().textContent.includes("#000000"));

  helpers.applyBoost({ tintPreset: "DEFAULT", fontZoomPct: 100, hideBanners: false, customCss: "" });
  assert.equal(getStyle(), null);
});
