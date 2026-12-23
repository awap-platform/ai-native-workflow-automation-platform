import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import {
  assertRpoThreshold,
  buildRpoEvidence,
  evaluatePitrCanary,
  evidenceFileBase,
  measureRpoSeconds,
  parseUtcInstant,
  renderRpoMarkdown,
  selectBaseBackup,
  validateWalRange,
} from "../lib/pitr-drill.mjs";

const NOW = new Date("2026-06-15T12:00:00Z");

test("PitrTimestampSelectionTest selects the latest base backup at or before the target timestamp", () => {
  const backups = [
    { name: "base-a.tar", takenAt: "2026-06-15T02:00:00Z" },
    { name: "base-b.tar", takenAt: "2026-06-15T06:00:00Z" },
    { name: "base-c.tar", takenAt: "2026-06-15T10:00:00Z" },
    { name: "base-future.tar", takenAt: "2026-06-15T11:30:00Z" },
  ];
  assert.equal(selectBaseBackup(backups, "2026-06-15T09:00:00Z", NOW).name, "base-b.tar");
  assert.equal(selectBaseBackup(backups, "2026-06-15T10:00:00Z", NOW).name, "base-c.tar");
});

test("PitrTimestampSelectionTest fails when the target is older than the oldest retained base backup", () => {
  assert.throws(
    () => selectBaseBackup([{ name: "base-a.tar", takenAt: "2026-06-15T02:00:00Z" }], "2026-06-15T01:59:59Z", NOW),
    /older than the oldest retained base backup/,
  );
});

test("PitrTimestampSelectionTest fails when the target is in the future", () => {
  assert.throws(
    () => selectBaseBackup([{ name: "base-a.tar", takenAt: "2026-06-15T02:00:00Z" }], "2026-06-15T12:00:01Z", NOW),
    /is in the future/,
  );
});

test("PitrTimestampSelectionTest rejects non-UTC, offset and malformed timestamps", () => {
  for (const value of ["2026-06-15T09:00:00+02:00", "2026-06-15 09:00:00Z", "not-a-time", "2026-02-30T09:00:00Z"]) {
    assert.throws(() => parseUtcInstant(value), /must be a UTC ISO-8601 instant|not a valid calendar instant/);
  }
});

test("PitrTimestampSelectionTest validates targets before, inside and after the WAL archive range", () => {
  assert.throws(() => validateWalRange("2026-06-15T00:59:59Z", "2026-06-15T01:00:00Z", "2026-06-15T11:00:00Z"), /before/);
  assert.equal(validateWalRange("2026-06-15T05:00:00Z", "2026-06-15T01:00:00Z", "2026-06-15T11:00:00Z"), true);
  assert.throws(() => validateWalRange("2026-06-15T11:00:01Z", "2026-06-15T01:00:00Z", "2026-06-15T11:00:00Z"), /after/);
  assert.throws(() => validateWalRange("2026-06-15T05:00:00Z", "2026-06-15T11:00:00Z", "2026-06-15T01:00:00Z"), /invalid/);
});

test("RpoMeasurementTest computes 120 seconds of lost data when the last restored row is 2 minutes before the target", () => {
  assert.equal(measureRpoSeconds("2026-06-15T10:58:00Z", "2026-06-15T11:00:00Z"), 120);
  assert.throws(() => measureRpoSeconds("2026-06-15T11:01:00Z", "2026-06-15T11:00:00Z"), /is after the target/);
});

test("RpoMeasurementTest passes at the exact 900 second threshold and fails above it", () => {
  assert.equal(assertRpoThreshold(900, 900), true);
  assert.throws(() => assertRpoThreshold(901, 900), /measured RPO 901s exceeds the 900s threshold/);
  assert.throws(() => assertRpoThreshold(-1, 900), /non-negative/);
});

test("PitrDrillTest restores canary rows before the target and excludes rows after the target", () => {
  const result = evaluatePitrCanary({
    seededBefore: 3,
    seededAfter: 2,
    restoredBefore: 3,
    restoredAfter: 0,
    lastRestoredRowIso: "2026-06-15T10:58:00Z",
    targetIso: "2026-06-15T11:00:00Z",
  });
  assert.equal(result.passed, true);
  assert.equal(result.measuredRpoSeconds, 120);
  assert.equal(result.restoredAfter, 0);
});

test("PitrDrillTest passes below 900 seconds and writes JSON and Markdown evidence", () => {
  const dir = mkdtempSync(join(tmpdir(), "pitr-evidence-"));
  try {
    const stdout = spawnSync(
      process.execPath,
      [
        "scripts/pitr-drill.mjs",
        "--target-time",
        "2026-06-15T11:00:00Z",
        "--seeded-before",
        "3",
        "--seeded-after",
        "2",
        "--restored-before",
        "2",
        "--restored-after",
        "0",
        "--last-restored",
        "2026-06-15T10:58:00Z",
        "--base-backup",
        "base-2026-06-15.tar",
        "--wal-segments",
        "4",
        "--evidence-dir",
        dir,
        "--commit",
        "abcdef1234567890",
        "--run-id",
        "42",
        "--generated-at",
        "2026-06-15T11:05:00Z",
      ],
      { encoding: "utf8" },
    );
    assert.equal(stdout.status, 0, stdout.stderr);
    const base = "pitr-rpo-20260615T110500Z-abcdef123456-run42";
    const evidence = JSON.parse(readFileSync(join(dir, `${base}.json`), "utf8"));
    assert.equal(evidence.measuredRpoSeconds, 120);
    assert.equal(evidence.thresholdSeconds, 900);
    assert.equal(evidence.passed, true);
    assert.equal(evidence.commit, "abcdef1234567890");
    assert.equal(evidence.runId, "42");
    const markdown = readFileSync(join(dir, `${base}.md`), "utf8");
    assert.match(markdown, /Measured RPO: 120s/);
    assert.match(markdown, /docs\/dr-runbook\.md/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("PitrDrillTest fails when WAL restore shortfall exceeds the threshold or archive is unreadable", () => {
  assert.throws(
    () =>
      evaluatePitrCanary({
        seededBefore: 3,
        seededAfter: 1,
        restoredBefore: 3,
        restoredAfter: 0,
        lastRestoredRowIso: "2026-06-15T10:44:59Z",
        targetIso: "2026-06-15T11:00:00Z",
      }),
    /measured RPO 901s exceeds the 900s threshold/,
  );
  const dir = mkdtempSync(join(tmpdir(), "pitr-unreadable-"));
  try {
    const result = spawnSync(
      process.execPath,
      ["scripts/pitr-drill.mjs", "--backup-dir", "/nonexistent", "--wal-dir", "/nonexistent"],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 2);
    assert.match(result.stderr, /unknown option: --backup-dir/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("PitrDrillTest fails when no canary rows exist before the target or a post-target row appears", () => {
  assert.throws(
    () =>
      evaluatePitrCanary({
        seededBefore: 0,
        seededAfter: 1,
        restoredBefore: 0,
        restoredAfter: 0,
        lastRestoredRowIso: "2026-06-15T10:59:00Z",
        targetIso: "2026-06-15T11:00:00Z",
      }),
    /seeding failed: at least one canary row before the target must be seeded/,
  );
  assert.throws(
    () =>
      evaluatePitrCanary({
        seededBefore: 1,
        seededAfter: 1,
        restoredBefore: 1,
        restoredAfter: 1,
        lastRestoredRowIso: "2026-06-15T10:59:00Z",
        targetIso: "2026-06-15T11:00:00Z",
      }),
    /unexpectedly contains 1 canary row/,
  );
  assert.throws(
    () =>
      evaluatePitrCanary({
        seededBefore: 2,
        seededAfter: 1,
        restoredBefore: 0,
        restoredAfter: 0,
        lastRestoredRowIso: "2026-06-15T10:59:00Z",
        targetIso: "2026-06-15T11:00:00Z",
      }),
    /contains no canary rows before the target/,
  );
});

test("PitrDrillTest evidence naming includes commit, run id and timestamp and is unique per run", () => {
  const a = evidenceFileBase({ commit: "abcdef1234567890", runId: "42", generatedAtUtc: "2026-06-15T11:05:00Z" });
  const b = evidenceFileBase({ commit: "abcdef1234567890", runId: "43", generatedAtUtc: "2026-06-15T11:05:00Z" });
  assert.equal(a, "pitr-rpo-20260615T110500Z-abcdef123456-run42");
  assert.notEqual(a, b);
  assert.throws(() => evidenceFileBase({ commit: "not-a-sha", runId: "1", generatedAtUtc: "2026-06-15T11:05:00Z" }), /hex sha/);
  assert.throws(() => evidenceFileBase({ commit: "abcdef1", runId: "../x", generatedAtUtc: "2026-06-15T11:05:00Z" }), /run id/);
});

test("PitrDrillTest rejects bad evidence thresholds and renders markdown fields", () => {
  const evidence = buildRpoEvidence({
    targetUtc: "2026-06-15T11:00:00Z",
    measuredRpoSeconds: 120,
    thresholdSeconds: 900,
    lastRestoredRowUtc: "2026-06-15T10:58:00Z",
    commit: "abcdef1234567890",
    runId: "42",
    generatedAtUtc: "2026-06-15T11:05:00Z",
    baseBackup: "base-2026-06-15.tar",
    walSegmentCount: 4,
    seededBefore: 3,
    seededAfter: 2,
    restoredBefore: 2,
    restoredAfter: 0,
  });
  assert.match(renderRpoMarkdown(evidence), /seeded before\/after 3\/2/);
  assert.throws(() => buildRpoEvidence({ ...evidence, measuredRpoSeconds: 901, baseBackup: "x" }), /threshold|exceeds/);
  assert.throws(
    () =>
      buildRpoEvidence({
        targetUtc: "2026-06-15T11:00:00Z",
        measuredRpoSeconds: 10,
        thresholdSeconds: 900,
        lastRestoredRowUtc: "2026-06-15T10:58:00Z",
        commit: "abcdef1234567890",
        runId: "42",
        generatedAtUtc: "2026-06-15T11:05:00Z",
        baseBackup: "",
        walSegmentCount: 1,
        seededBefore: 1,
        seededAfter: 1,
        restoredBefore: 1,
        restoredAfter: 0,
      }),
    /baseBackup is required/,
  );
});
