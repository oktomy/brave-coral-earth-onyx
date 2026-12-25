#!/usr/bin/env node
/**
 * Syncs `src/data/cameras.json` (source of truth) to the slim offline copy
 * at `android/app/src/main/assets/cameras.json` and validates dataset integrity.
 *
 * Usage:
 *   node scripts/sync-android-cameras.mjs          # regenerate android copy
 *   node scripts/sync-android-cameras.mjs --check  # verify in sync (for CI)
 */
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";

const ROOT = resolve(import.meta.dirname, "..");
const WEB_PATH = resolve(ROOT, "src/data/cameras.json");
const ANDROID_PATH = resolve(ROOT, "android/app/src/main/assets/cameras.json");

const VALID_PREFS = new Set([
  "hokkaido", "aomori", "iwate", "miyagi", "akita", "yamagata", "fukushima",
  "ibaraki", "tochigi", "gunma", "saitama", "chiba", "tokyo", "kanagawa",
  "niigata", "toyama", "ishikawa", "fukui", "yamanashi", "nagano", "gifu",
  "shizuoka", "aichi", "mie", "shiga", "kyoto", "osaka", "hyogo", "nara",
  "wakayama", "tottori", "shimane", "okayama", "hiroshima", "yamaguchi",
  "tokushima", "kagawa", "ehime", "kochi", "fukuoka", "saga", "nagasaki",
  "kumamoto", "oita", "miyazaki", "kagoshima", "okinawa",
]);
const VALID_KINDS = new Set(["fixed", "semi", "mobile", "osm", "guide"]);
const VALID_STATUS = new Set(["active", "maybe-removed"]);

function round6(value) {
  return Math.round(value * 1_000_000) / 1_000_000;
}

function toAndroidCamera(camera) {
  const out = {
    id: camera.id,
    name: camera.name,
    prefecture: camera.prefecture,
    city: camera.city,
    road: camera.road,
    kind: camera.kind,
    limitKph: camera.limitKph ?? null,
    lat: round6(camera.lat),
    lon: round6(camera.lon),
    status: camera.status,
  };
  const dir = typeof camera.direction === "string" ? camera.direction.trim() : "";
  if (dir && dir !== "未標示") {
    out.direction = dir;
  }
  return out;
}

const web = JSON.parse(readFileSync(WEB_PATH, "utf8"));
if (!Array.isArray(web) || web.length === 0) {
  throw new Error("src/data/cameras.json must be a non-empty array");
}

const seen = new Set();
const errors = [];
for (let i = 0; i < web.length; i++) {
  const c = web[i];
  if (!c || typeof c.id !== "string" || !c.id) errors.push(`row ${i}: missing id`);
  else if (seen.has(c.id)) errors.push(`row ${i}: duplicate id ${c.id}`);
  else seen.add(c.id);

  if (!VALID_PREFS.has(c.prefecture)) errors.push(`${c.id}: invalid prefecture ${c.prefecture}`);
  if (!VALID_KINDS.has(c.kind)) errors.push(`${c.id}: invalid kind ${c.kind}`);
  if (!VALID_STATUS.has(c.status)) errors.push(`${c.id}: invalid status ${c.status}`);
  if (typeof c.lat !== "number" || !Number.isFinite(c.lat) || c.lat < 20 || c.lat > 46) {
    errors.push(`${c.id}: lat out of Japan bounds (${c.lat})`);
  }
  if (typeof c.lon !== "number" || !Number.isFinite(c.lon) || c.lon < 122 || c.lon > 154) {
    errors.push(`${c.id}: lon out of Japan bounds (${c.lon})`);
  }
}

if (errors.length > 0) {
  console.error("Camera dataset validation failed:\n" + errors.slice(0, 20).join("\n"));
  process.exit(1);
}

const expected = JSON.stringify(web.map(toAndroidCamera)) + "\n";
const checkOnly = process.argv.includes("--check");

if (checkOnly) {
  const current = readFileSync(ANDROID_PATH, "utf8");
  if (current !== expected) {
    console.error(
      "android/app/src/main/assets/cameras.json is out of sync with src/data/cameras.json.\n" +
        "Run: node scripts/sync-android-cameras.mjs",
    );
    process.exit(1);
  }
  console.log(`OK: ${web.length} cameras validated and in sync.`);
} else {
  writeFileSync(ANDROID_PATH, expected, "utf8");
  console.log(`Synced ${web.length} cameras to android/app/src/main/assets/cameras.json.`);
}
