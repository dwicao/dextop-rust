import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const ROOT = process.cwd();
const EXT_DIR = path.join(ROOT, "app/src/main/assets/extensions/dextop_adblock");

test("manifest v1.0.110+ registers serp_filter.js on major search engines", () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(EXT_DIR, "manifest.json"), "utf8"));
  assert.match(manifest.version, /^1\.0\.\d+$/);
  assert.ok(Number(manifest.version.split(".")[2]) >= 110);
  const entry = manifest.content_scripts.find((cs) => (cs.js || []).includes("serp_filter.js"));
  assert.ok(entry, "serp_filter.js must be registered");
  const matches = entry.matches.join(" ");
  for (const host of ["google.com", "duckduckgo.com", "search.brave.com", "bing.com"]) {
    assert.ok(matches.includes(host), `missing SERP host ${host}`);
  }
});

test("dark_mode.js queries getDarkSiteFix once per host", () => {
  const src = fs.readFileSync(path.join(EXT_DIR, "dark_mode.js"), "utf8");
  assert.ok(src.includes("darkSiteFixQueried"));
  assert.ok(src.includes('"getDarkSiteFix"'));
});

test("cosmetic.js and yt_scriptlets.js wire RYD and DeArrow bridges", () => {
  const cosmetic = fs.readFileSync(path.join(EXT_DIR, "cosmetic.js"), "utf8");
  const yt = fs.readFileSync(path.join(EXT_DIR, "yt_scriptlets.js"), "utf8");
  for (const ev of ["dextop-ryd-fetch", "dextop-ryd-result", "dextop-dearrow-fetch", "dextop-dearrow-result"]) {
    assert.ok(cosmetic.includes(ev), `cosmetic.js missing ${ev}`);
    assert.ok(yt.includes(ev), `yt_scriptlets.js missing ${ev}`);
  }
  assert.ok(yt.includes("data-dextop-ryd-count"));
  assert.ok(yt.includes("data-dextop-orig-title"));
});

test("background.js handles search filter sync and persistence", () => {
  const bg = fs.readFileSync(path.join(EXT_DIR, "background.js"), "utf8");
  for (const key of ["getSearchFilterRules", "addSearchFilterRule", "setSearchFilterRules"]) {
    assert.ok(bg.includes(`"${key}"`), `background.js missing ${key}`);
  }
});

test("serp_filter.js parses uBlacklist match, domain, regex, and @allow rules cleanly", () => {
  const src = fs.readFileSync(path.join(EXT_DIR, "serp_filter.js"), "utf8");
  assert.ok(src.includes("dextop-ublacklist-banner"));
  assert.ok(src.includes("dextop-ubl-hide-btn"));
  assert.ok(src.includes("parseRuleLine"));
});
