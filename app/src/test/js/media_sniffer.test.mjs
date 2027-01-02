import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const EXT_DIR = path.join(process.cwd(), "app/src/main/assets/extensions/dextop_adblock");

test("manifest bumped to AdShield >= 1.0.109", () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(EXT_DIR, "manifest.json"), "utf8"));
  assert.match(manifest.version, /^1\.0\.\d+$/);
  assert.ok(Number(manifest.version.split(".")[2]) >= 109);
});

test("background.js registers non-blocking all-site media sniffer", () => {
  const bg = fs.readFileSync(path.join(EXT_DIR, "background.js"), "utf8");
  assert.ok(bg.includes("MEDIA_EXT_RE"), "media extension regex missing");
  assert.ok(bg.includes("googlevideo.com/videoplayback"), "YouTube stream detection missing");
  assert.ok(bg.includes("mediaDetected"), "mediaDetected native forward missing");
  assert.ok(bg.includes("cl < 16384"), "tiny SFX filter missing");
});
