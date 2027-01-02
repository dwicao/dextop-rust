import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const ROOT = process.cwd();
const EXT_DIR = path.join(ROOT, "app/src/main/assets/extensions/dextop_adblock");

test("manifest registers autoconsent.js at version >= 1.0.108", () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(EXT_DIR, "manifest.json"), "utf8"));
  assert.match(manifest.version, /^1\.0\.\d+$/);
  assert.ok(Number(manifest.version.split(".")[2]) >= 108);
  const scripts = manifest.content_scripts.flatMap((cs) => cs.js || []);
  assert.ok(scripts.includes("autoconsent.js"), "autoconsent.js must be registered");
});

test("autoconsent reject regex matches rejects and never matches accepts", () => {
  const src = fs.readFileSync(path.join(EXT_DIR, "autoconsent.js"), "utf8");
  const m = src.match(/const REJECT_TEXT_RE = (\/.*\/i);/);
  assert.ok(m, "REJECT_TEXT_RE must exist");
  const re = eval(m[1]);
  assert.ok(re.test("Reject all"));
  assert.ok(re.test("Decline"));
  assert.ok(re.test("Only necessary"));
  assert.ok(re.test("Tolak semua"));
  assert.ok(!re.test("Accept all"));
  assert.ok(!re.test("Allow cookies"));
  assert.ok(!re.test("Got it"));
});

test("official mozilla Readability.js asset is bundled", () => {
  const p = path.join(ROOT, "app/src/main/assets/reader/Readability.js");
  assert.ok(fs.existsSync(p), "Readability.js must be bundled");
  const content = fs.readFileSync(p, "utf8");
  assert.ok(content.includes("function Readability("), "must contain Readability constructor");
  assert.ok(content.length > 30_000);
});

test("background.js exposes ecosystem bridge message handlers", () => {
  const bg = fs.readFileSync(path.join(EXT_DIR, "background.js"), "utf8");
  for (const name of ["getAutoconsentState", "getDarkSiteFix", "fetchRydVotes", "fetchDeArrow"]) {
    assert.ok(bg.includes(`"${name}"`), `missing handler ${name}`);
  }
});
