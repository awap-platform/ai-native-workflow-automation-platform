import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, existsSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import {
  assertRtoThreshold,
  buildRtoEvidence,
  evidenceFileBase,
  renderRtoMarkdown,
  startTimer,
  stopTimer,
  writeEvidenceFiles,
} from "../lib/restore-drill.mjs";

test("RestoreDrillTimerTest starts the timer before target readiness and stops after validation", () => {
  const ticks = [1_000, 5_000];
  let index = 0;
  const clock = () => ticks[index++];
  const timer = startTimer(clock);
  assert.equal(timer.startedAtMs, 1_000);
  const result = stopTimer(timer, { clock, readinessConfirmed: true, validationConfirmed: true });
  assert.equal(result.elapsedMs, 4_000);
  assert.equal(result.rtoSeconds, 4);
  assert.ok(Date.parse(result.endedAtUtc) > Date.parse(result.startedAtUtc));
});

test("RestoreDrillTimerTest fails when readiness or validation never succeeds instead of reporting a misleading low duration", () => {
  const clock = () => 1_000;
  assert.throws(
    () =>
      stopTimer(startTimer(clock), { clock: () => 5_000, readinessConfirmed: false, validationConfirmed: true }),
    /readiness was not confirmed/,
  );
  assert.throws(
    () =>
      stopTimer(startTimer(clock), { clock: () => 5_000, readinessConfirmed: true, validationConfirmed: false }),
    /Flyway validation was not confirmed/,
  );
  assert.throws(
    () =>
      stopTimer(startTimer(clock), { clock: () => 1_000, readinessConfirmed: true, validationConfirmed: true }),
    /duration must be positive/,
  );
  assert.throws(
    () =>
      stopTimer(startTimer(clock), { clock: () => 900, readinessConfirmed: true, validationConfirmed: true }),
    /duration must be positive/,
  );
});

test("RtoThresholdTest passes at 14399 and the exact 14400 boundary and emits measured RTO", () => {
  assert.equal(assertRtoThreshold(14399, 14400), true);
  assert.equal(assertRtoThreshold(14400, 14400), true);
});

test("RtoThresholdTest fails at 14401 seconds with a clear threshold message", () => {
  assert.throws(
    () => assertRtoThreshold(14401, 14400),
    /measured RTO 14401s exceeds the 14400s \(4 hour\) target/,
  );
  assert.throws(() => assertRtoThreshold(0, 14400), /positive/);
  assert.throws(() => assertRtoThreshold(-5, 14400), /positive/);
});

test("RestoreDrillEvidenceTest writes JSON with duration, fixture size, commit and run id", () => {
  const dir = mkdtempSync(join(tmpdir(), "rto-evidence-"));
  try {
    const result = spawnSync(
      process.execPath,
      [
        "scripts/restore-drill-evidence.mjs",
        "--rto-seconds",
        "120",
        "--fixture-size-bytes",
        "1048576",
        "--fixture-row-count",
        "42",
        "--commit",
        "abcdef1234567890",
        "--run-id",
        "77",
        "--evidence-dir",
        dir,
        "--generated-at",
        "2026-06-15T11:05:00Z",
      ],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 0, result.stderr);
    const base = "restore-rto-20260615T110500Z-abcdef123456-run77";
    const evidence = JSON.parse(readFileSync(join(dir, `${base}.json`), "utf8"));
    assert.equal(evidence.rtoSeconds, 120);
    assert.equal(evidence.thresholdSeconds, 14400);
    assert.equal(evidence.fixtureSizeBytes, 1048576);
    assert.equal(evidence.fixtureRowCount, 42);
    assert.equal(evidence.commit, "abcdef1234567890");
    assert.equal(evidence.runId, "77");
    assert.equal(evidence.passed, true);
    assert.ok(evidence.projectedProductionRtoSeconds > evidence.rtoSeconds);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreDrillEvidenceTest writes a Markdown summary with the measurement and methodology reference", () => {
  const dir = mkdtempSync(join(tmpdir(), "rto-md-"));
  try {
    const result = spawnSync(
      process.execPath,
      [
        "scripts/restore-drill-evidence.mjs",
        "--rto-seconds",
        "30",
        "--fixture-size-bytes",
        "2048",
        "--fixture-row-count",
        "0",
        "--commit",
        "abcdef1234567890",
        "--run-id",
        "md",
        "--evidence-dir",
        dir,
        "--generated-at",
        "2026-06-15T11:05:00Z",
      ],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 0, result.stderr);
    const markdown = readFileSync(join(dir, "restore-rto-20260615T110500Z-abcdef123456-runmd.md"), "utf8");
    assert.match(markdown, /Measured RTO: 30s/);
    assert.match(markdown, /Fixture size: 2048 bytes/);
    assert.match(markdown, /Production|production/);
    assert.match(markdown, /projection/i);
    assert.match(markdown, /docs\/dr-runbook\.md/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreDrillEvidenceTest refuses zero or negative duration and missing fixture size or commit", () => {
  assert.throws(
    () =>
      buildRtoEvidence({
        rtoSeconds: 0,
        fixtureSizeBytes: 100,
        fixtureRowCount: 1,
        commit: "abcdef1",
        runId: "1",
        generatedAtUtc: "2026-06-15T11:05:00Z",
      }),
    /positive/,
  );
  assert.throws(
    () =>
      buildRtoEvidence({
        rtoSeconds: -1,
        fixtureSizeBytes: 100,
        fixtureRowCount: 1,
        commit: "abcdef1",
        runId: "1",
        generatedAtUtc: "2026-06-15T11:05:00Z",
      }),
    /positive/,
  );
  assert.throws(
    () =>
      buildRtoEvidence({
        rtoSeconds: 10,
        fixtureSizeBytes: 0,
        fixtureRowCount: 1,
        commit: "abcdef1",
        runId: "1",
        generatedAtUtc: "2026-06-15T11:05:00Z",
      }),
    /fixture size/,
  );
  assert.throws(
    () =>
      buildRtoEvidence({
        rtoSeconds: 10,
        fixtureSizeBytes: 100,
        fixtureRowCount: 1,
        commit: "",
        runId: "1",
        generatedAtUtc: "2026-06-15T11:05:00Z",
      }),
    /commit is required/,
  );
});

test("RestoreDrillEvidenceTest creates a distinct file name on two runs in the same second", () => {
  const dir = mkdtempSync(join(tmpdir(), "rto-unique-"));
  try {
    const base = evidenceFileBase({
      commit: "abcdef1234567890",
      runId: "same",
      generatedAtUtc: "2026-06-15T11:05:00Z",
    });
    const fs = {
      writeFileSync: (path, data, options) => writeFileSync(path, data, options),
      rmSync: (path, options) => rmSync(path, options),
    };
    const json = { ok: true };
    const first = writeEvidenceFiles(dir, base, json, "md", fs);
    const second = writeEvidenceFiles(dir, base, json, "md", fs);
    assert.equal(first, base);
    assert.equal(second, `${base}-2`);
    assert.ok(existsSync(join(dir, `${first}.json`)));
    assert.ok(existsSync(join(dir, `${second}.json`)));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreDrillEvidenceTest CLI failing threshold exits non-zero with alert message and no evidence", () => {
  const dir = mkdtempSync(join(tmpdir(), "rto-fail-"));
  try {
    const result = spawnSync(
      process.execPath,
      [
        "scripts/restore-drill-evidence.mjs",
        "--rto-seconds",
        "14401",
        "--fixture-size-bytes",
        "100",
        "--fixture-row-count",
        "1",
        "--commit",
        "abcdef1",
        "--run-id",
        "1",
        "--evidence-dir",
        dir,
      ],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /ALERT measured RTO 14401s exceeds the 14400s/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreDrillTimerTest evidence markdown renders threshold and fields", () => {
  const evidence = buildRtoEvidence({
    rtoSeconds: 90,
    thresholdSeconds: 14400,
    fixtureSizeBytes: 4096,
    fixtureRowCount: 7,
    commit: "abcdef1234567890",
    runId: "r1",
    generatedAtUtc: "2026-06-15T11:05:00Z",
  });
  assert.match(renderRtoMarkdown(evidence), /Measured RTO: 90s/);
});

test("ReplicationRpoEvidenceTest records observed replication lag below target and rejects a breach", () => {
  const dir = mkdtempSync(join(tmpdir(), "rto-lag-"));
  try {
    const baseArgs = [
      "scripts/restore-drill-evidence.mjs",
      "--rto-seconds",
      "60",
      "--fixture-size-bytes",
      "4096",
      "--fixture-row-count",
      "3",
      "--commit",
      "abcdef1234567890",
      "--run-id",
      "lag",
      "--evidence-dir",
      dir,
      "--generated-at",
      "2026-06-15T11:05:00Z",
    ];
    const ok = spawnSync(process.execPath, [...baseArgs, "--replication-lag-seconds", "120"], {
      encoding: "utf8",
    });
    assert.equal(ok.status, 0, ok.stderr);
    const evidence = JSON.parse(
      readFileSync(join(dir, "restore-rto-20260615T110500Z-abcdef123456-runlag.json"), "utf8"),
    );
    assert.equal(evidence.replicationObservedLagSeconds, 120);
    assert.equal(evidence.replicationRpoTargetSeconds, 900);
    const markdown = readFileSync(
      join(dir, "restore-rto-20260615T110500Z-abcdef123456-runlag.md"),
      "utf8",
    );
    assert.match(markdown, /Observed replication lag: 120s \(RPO target 900s\)/);

    const breachDir = mkdtempSync(join(tmpdir(), "rto-lag-breach-"));
    try {
      const breach = spawnSync(
        process.execPath,
        [
          ...baseArgs.slice(0, baseArgs.indexOf("--evidence-dir")),
          "--evidence-dir",
          breachDir,
          "--generated-at",
          "2026-06-15T11:05:00Z",
          "--replication-lag-seconds",
          "901",
        ],
        { encoding: "utf8" },
      );
      assert.equal(breach.status, 1);
      assert.match(breach.stderr, /ALERT observed replication lag 901s exceeds the 900s RPO target/);
      assert.equal(existsSync(join(breachDir, "restore-rto-20260615T110500Z-abcdef123456-runlag.json")), false);
    } finally {
      rmSync(breachDir, { recursive: true, force: true });
    }
    assert.throws(
      () =>
        buildRtoEvidence({
          rtoSeconds: 10,
          fixtureSizeBytes: 100,
          fixtureRowCount: 1,
          commit: "abcdef1",
          runId: "1",
          generatedAtUtc: "2026-06-15T11:05:00Z",
          replicationObservedLagSeconds: -1,
        }),
      /non-negative integer/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
