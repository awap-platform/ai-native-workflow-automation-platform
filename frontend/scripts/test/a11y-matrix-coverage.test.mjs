import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import {
  compareCoverage,
  expectedPairs,
  loadScreens,
  runCheck,
} from "../a11y/check-matrix-coverage.mjs";

const SCRIPT = join(import.meta.dirname, "..", "a11y", "check-matrix-coverage.mjs");

function screens() {
  return [
    { name: "login", states: ["empty"] },
    { name: "tasks", states: ["empty", "populated"] },
  ];
}

function reportFor(list) {
  return list.flatMap((screen) =>
    screen.states.map((state) => ({ screen: screen.name, state, path: `/${screen.name}` })),
  );
}

function runCli(args) {
  return spawnSync(process.execPath, [SCRIPT, ...args], { encoding: "utf8" });
}

test("expectedPairs lists every screen and state in declaration order", () => {
  assert.deepEqual(expectedPairs(screens()), ["login:empty", "tasks:empty", "tasks:populated"]);
});

test("a report covering every screen and state passes", () => {
  assert.deepEqual(compareCoverage(screens(), reportFor(screens())), []);
});

test("a missing state fails with the route and state named", () => {
  const report = reportFor(screens()).filter((entry) => entry.state !== "populated");
  assert.deepEqual(compareCoverage(screens(), report), ["missing route/state tasks:populated"]);
});

test("an unexpected route or state fails", () => {
  const report = [...reportFor(screens()), { screen: "ghost", state: "empty", path: "/ghost" }];
  assert.deepEqual(compareCoverage(screens(), report), ["unexpected route/state ghost:empty"]);
});

test("duplicate report entries fail", () => {
  const report = [...reportFor(screens()), { screen: "login", state: "empty", path: "/" }];
  assert.deepEqual(compareCoverage(screens(), report), ["duplicate report entry login:empty"]);
});

test("an entry without screen or state fails", () => {
  const report = [...reportFor(screens()), { path: "/broken" }];
  assert.deepEqual(compareCoverage(screens(), report), ["report entry is missing screen or state"]);
});

test("an empty screen list and a non-array report fail", () => {
  assert.deepEqual(compareCoverage([], []), ["screens must be a non-empty array"]);
  assert.deepEqual(compareCoverage(screens(), { screen: "login" }), [
    "accessibility report must be an array",
  ]);
});

test("runCheck reports malformed JSON with the report path", async () => {
  const dir = mkdtempSync(join(tmpdir(), "a11y-matrix-"));
  const path = join(dir, "report.json");
  writeFileSync(path, "{not json", "utf8");
  const result = await runCheck(path, undefined);
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0], new RegExp(`${path.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}:`));
});

test("loadScreens rejects a fixtures module without SCREENS", async () => {
  const dir = mkdtempSync(join(tmpdir(), "a11y-matrix-"));
  const path = join(dir, "fixtures.mjs");
  writeFileSync(path, "export const NOT_SCREENS = [];\n", "utf8");
  await assert.rejects(() => loadScreens(path), /SCREENS export is missing/);
});

test("the CLI exits 0 and prints the covered route and state counts", async () => {
  const dir = mkdtempSync(join(tmpdir(), "a11y-matrix-"));
  const path = join(dir, "report.json");
  const fixtures = await loadScreens();
  writeFileSync(path, JSON.stringify(reportFor(fixtures)), "utf8");
  const result = runCli([path]);
  assert.equal(result.status, 0, result.stderr);
  const states = fixtures.reduce((total, screen) => total + screen.states.length, 0);
  assert.match(
    result.stdout,
    new RegExp(`all ${fixtures.length} routes and ${states} states`),
  );
});

test("the CLI exits 1 on a missing state and on malformed JSON", () => {
  const dir = mkdtempSync(join(tmpdir(), "a11y-matrix-"));
  const missing = join(dir, "missing.json");
  writeFileSync(missing, JSON.stringify([{ screen: "login", state: "empty" }]), "utf8");
  const failed = runCli([missing]);
  assert.equal(failed.status, 1);
  assert.match(failed.stderr, /missing route\/state/);

  const malformed = join(dir, "malformed.json");
  writeFileSync(malformed, "not json", "utf8");
  const broken = runCli([malformed]);
  assert.equal(broken.status, 1);
  assert.match(broken.stderr, /malformed\.json/);
});
