import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const bgCode = fs.readFileSync(
  path.resolve("app/src/main/assets/extensions/dextop_adblock/background.js"),
  "utf8"
);
const cosCode = fs.readFileSync(
  path.resolve("app/src/main/assets/extensions/dextop_adblock/cosmetic.js"),
  "utf8"
);
const manifest = JSON.parse(
  fs.readFileSync(
    path.resolve("app/src/main/assets/extensions/dextop_adblock/manifest.json"),
    "utf8"
  )
);

test("manifest includes scripting permission and AdShield >= 1.0.107", () => {
  assert.ok(Array.isArray(manifest.permissions));
  assert.ok(manifest.permissions.includes("scripting"));
  assert.equal(manifest.manifest_version, 2);
  assert.match(manifest.version, /^1\.0\.\d+$/);
  const patch = Number(manifest.version.split(".")[2]);
  assert.ok(patch >= 107, `expected AdShield patch >= 107, got ${manifest.version}`);
});

test("background.js passes redirectDataUrl, sourceUrl, method, and guards removeparam self-loop", () => {
  assert.ok(bgCode.includes("detail.redirectDataUrl"), "must consume exact redirectDataUrl");
  assert.ok(bgCode.includes("detail.rewrittenUrl !== url"), "must guard removeparam self-loop");
  assert.ok(bgCode.includes("const cacheable = reqMethod === \"GET\""), "must skip cache for non-GET");
  assert.ok(bgCode.includes('type: "abpCsp"'));
  assert.ok(bgCode.includes("s: sourceUrl || \"\""));
  assert.ok(bgCode.includes("m: method || \"GET\""));
  assert.ok(bgCode.includes('message.type === "registerBraveScriptlet"'));
  assert.ok(bgCode.includes('world: "MAIN"'));
});

test("cosmetic.js implements matches-path, xpath, selector upward, and dynamic CSS dedup", () => {
  assert.ok(cosCode.includes('type === "matches-path"'));
  assert.ok(cosCode.includes('type === "xpath"'));
  assert.ok(cosCode.includes("document.evaluate("));
  assert.ok(cosCode.includes("el.parentElement.closest(arg)"));
  assert.ok(cosCode.includes("seenBraveDynamicSelectors"));
  assert.ok(cosCode.includes('type: "registerBraveScriptlet"'));
});
