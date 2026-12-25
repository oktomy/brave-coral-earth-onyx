import assert from "node:assert/strict";
import { test } from "node:test";
import { toCsv, toKml } from "./google-export.ts";
import type { Camera } from "../data/camera-labels.ts";

function sampleCamera(patch: Partial<Camera> = {}): Camera {
  return {
    id: "fixed-test",
    name: "測試點 <A & B>",
    prefecture: "kagawa",
    city: "高松市",
    road: "高松自動車道",
    direction: "上行",
    kind: "fixed",
    system: "LH",
    limitKph: 100,
    lat: 34.246561,
    lon: 133.794722,
    accuracy: "survey",
    status: "active",
    note: "一般備註",
    source: "OSM",
    updated: "2026-10",
    ...patch,
  };
}

test("toKml escapes XML name and CDATA terminator", () => {
  const kml = toKml([sampleCamera({ note: "evil ]]> injection" })]);
  assert.match(kml, /<name>測試點 &lt;A &amp; B&gt;<\/name>/);
  assert.doesNotMatch(kml, /evil \]\]> injection/);
  assert.match(kml, /evil \]\]\]\]><!\[CDATA\[> injection/);
});

test("toCsv guards formula injection in text fields while keeping coordinates numeric", () => {
  const csv = toCsv([
    sampleCamera({
      name: "=HYPERLINK(\"http://evil\")",
      note: "line1\r\nline2",
      lat: 34.246561,
      lon: 133.794722,
    }),
  ]);
  assert.ok(csv.startsWith("\uFEFFName,Description,Latitude,Longitude\n"));
  assert.match(csv, /"'=HYPERLINK\(""http:\/\/evil""\)"/);
  assert.match(csv, /line1 \/ line2/);
  assert.match(csv, /,34\.246561,133\.794722\n$/);
});
