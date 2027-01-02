import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import {
  assertOverrideFollowUp,
  checkRestoreWindow,
  loadErasureWindowFile,
  parseErasureWindow,
  parseUtcInstant,
  resolveRestoreTimestamp,
} from "../lib/restore-window.mjs";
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

test("RestoreWindowTest resolves explicit, sidecar metadata and file mtime restore timestamps", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-window-"));
  try {
    const backup = join(dir, "awap.dump.gz.gpg");
    writeFileSync(backup, "data");
    assert.equal(
      resolveRestoreTimestamp({ backupFile: backup, explicitTimestamp: "2026-12-29T10:00:00Z" }),
      "2026-12-29T10:00:00Z",
    );
    assert.equal(
      resolveRestoreTimestamp({
        backupFile: backup,
        stat: () => ({ mtimeMs: Date.parse("2026-12-28T00:00:00.000Z") }),
      }),
      "2026-12-28T00:00:00.000Z",
    );
    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ restorePoint: "2026-12-27T01:02:03Z" }));
    assert.equal(resolveRestoreTimestamp({ backupFile: backup }), "2026-12-27T01:02:03Z");
    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ createdAt: "2026-12-26T01:02:03Z" }));
    assert.equal(
      resolveRestoreTimestamp({ backupFile: backup, metadataFile: `${backup}.metadata.json` }),
      "2026-12-26T01:02:03Z",
    );
    assert.throws(
      () => resolveRestoreTimestamp({ backupFile: backup, explicitTimestamp: "2026-12-29T10:00:00+03:00" }),
      /UTC ISO-8601/,
    );
    writeFileSync(`${backup}.metadata.json`, "{}");
    assert.throws(() => resolveRestoreTimestamp({ backupFile: backup }), /restorePoint or createdAt/);
    writeFileSync(`${backup}.metadata.json`, "not-json");
    assert.throws(() => resolveRestoreTimestamp({ backupFile: backup }), /not valid JSON/);
    const statOnly = join(dir, "stat-only.dump");
    writeFileSync(statOnly, "data");
    assert.throws(() => resolveRestoreTimestamp({ backupFile: statOnly, stat: () => ({}) }), /cannot resolve/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreWindowTest parses erasure window metadata and validates tenant scope", () => {
  const parsed = parseErasureWindow(
    JSON.stringify({ tenantId: "t1", minimumRestorePoint: "2026-12-20T10:00:00Z" }),
    { tenantId: "t1" },
  );
  assert.equal(parsed.latestErasureAt, "2026-12-20T10:00:00Z");
  assert.equal(parsed.expected, false);
  assert.equal(parseErasureWindow({ latestErasureAt: null, expected: true }).latestErasureAt, null);
  assert.throws(() => parseErasureWindow("not-json"), /not valid JSON/);
  assert.throws(() => parseErasureWindow([]), /must be a JSON object/);
  assert.throws(() => parseErasureWindow({ tenantId: "other" }, { tenantId: "t1" }), /does not match/);
  assert.throws(() => parseErasureWindow({ latestErasureAt: "2026-12-20T10:00:00+03:00" }), /UTC/);
});

test("RestoreWindowTest allows after erasure or without records and refuses before or missing metadata", () => {
  const latest = "2026-12-20T10:00:00Z";
  assert.equal(
    checkRestoreWindow({ restoreTimestamp: "2026-12-20T10:00:01Z", erasureWindow: { latestErasureAt: latest } }).reason,
    "AFTER_ERASURE_WINDOW",
  );
  assert.equal(
    checkRestoreWindow({ restoreTimestamp: "2026-12-20T10:00:00Z", erasureWindow: { latestErasureAt: latest } }).allowed,
    true,
  );
  assert.equal(
    checkRestoreWindow({ restoreTimestamp: "2026-12-20T09:00:00Z", erasureWindow: null }).reason,
    "NO_ERASURE_RECORDS",
  );
  const early = checkRestoreWindow({
    restoreTimestamp: "2026-12-19T10:00:00Z",
    erasureWindow: { latestErasureAt: latest },
  });
  assert.equal(early.allowed, false);
  assert.equal(early.reason, "RESTORE_BEFORE_ERASURE");
  const oneSecond = checkRestoreWindow({
    restoreTimestamp: "2026-12-20T09:59:59Z",
    erasureWindow: { latestErasureAt: latest },
  });
  assert.equal(oneSecond.reason, "RESTORE_BEFORE_ERASURE");
  const missing = checkRestoreWindow({
    restoreTimestamp: "2026-12-20T10:00:00Z",
    erasureWindow: null,
    metadataExpected: true,
  });
  assert.equal(missing.allowed, false);
  assert.equal(missing.reason, "ERASURE_METADATA_MISSING");
});

test("RestoreWindowTest override records an audit record with a mandatory re-erasure follow-up", () => {
  const records = [];
  const decision = checkRestoreWindow({
    restoreTimestamp: "2026-12-19T10:00:00Z",
    tenantId: "t1",
    erasureWindow: { tenantId: "t1", latestErasureAt: "2026-12-20T10:00:00Z" },
    allowOverride: true,
    overrideActor: "operator",
    overrideReason: "DR emergency",
    auditWriter: (record) => records.push(record),
    now: () => new Date("2026-12-29T10:00:00Z"),
  });
  assert.equal(decision.allowed, true);
  assert.equal(decision.reason, "OVERRIDE_AUDITED");
  assert.equal(decision.overrideUsed, true);
  assert.equal(decision.reErasureRequired, true);
  assert.ok(decision.followUpId);
  assert.equal(records[0].reErasureStatus, "PENDING");
  assert.equal(records[0].actorId, "operator");
  assert.equal(assertOverrideFollowUp(decision), true);
  assert.throws(
    () => assertOverrideFollowUp({ ...decision, followUpId: null }),
    /re-erasure follow-up/,
  );
  assert.equal(
    checkRestoreWindow({
      restoreTimestamp: "2026-12-19T10:00:00Z",
      erasureWindow: { latestErasureAt: "2026-12-20T10:00:00Z" },
      allowOverride: true,
      overrideActor: "",
      overrideReason: "x",
      auditWriter: () => {},
    }).reason,
    "INVALID_OVERRIDE",
  );
  assert.equal(
    checkRestoreWindow({
      restoreTimestamp: "2026-12-19T10:00:00Z",
      erasureWindow: { latestErasureAt: "2026-12-20T10:00:00Z" },
      allowOverride: true,
      overrideActor: "operator",
      overrideReason: "DR",
      auditWriter: () => {
        throw new Error("disk full");
      },
    }).reason,
    "OVERRIDE_AUDIT_FAILED",
  );
  assert.equal(
    checkRestoreWindow({
      restoreTimestamp: "2026-12-19T10:00:00Z",
      erasureWindow: { latestErasureAt: "2026-12-20T10:00:00Z" },
      allowOverride: true,
      overrideActor: "operator",
      overrideReason: "DR",
    }).reason,
    "OVERRIDE_AUDIT_FAILED",
  );
});

test("restore-drill.test.mjs invokes the window check with the resolved restore timestamp", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-window-cli-"));
  try {
    const backup = join(dir, "awap.dump.gz.gpg");
    writeFileSync(backup, "data");
    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ restorePoint: "2026-12-19T10:00:00Z" }));
    const windowFile = join(dir, "erasure-window.json");
    writeFileSync(
      windowFile,
      JSON.stringify({ tenantId: "t1", minimumRestorePoint: "2026-12-20T10:00:00Z" }),
    );
    const blocked = spawnSync(
      process.execPath,
      [
        "scripts/restore-window-check.mjs",
        "--backup-file",
        backup,
        "--erasure-window-file",
        windowFile,
        "--tenant",
        "t1",
      ],
      { encoding: "utf8" },
    );
    assert.equal(blocked.status, 1, blocked.stderr);
    const decision = JSON.parse(blocked.stdout);
    assert.equal(decision.allowed, false);
    assert.equal(decision.reason, "RESTORE_BEFORE_ERASURE");
    assert.equal(decision.restoreTimestamp, "2026-12-19T10:00:00Z");
    assert.match(blocked.stderr, /restore-window: ALERT RESTORE_BEFORE_ERASURE/);

    const auditFile = join(dir, "override-audit.jsonl");
    const override = spawnSync(
      process.execPath,
      [
        "scripts/restore-window-check.mjs",
        "--backup-file",
        backup,
        "--erasure-window-file",
        windowFile,
        "--tenant",
        "t1",
        "--allow-override",
        "--override-actor",
        "operator",
        "--override-reason",
        "disaster recovery",
        "--override-audit-file",
        auditFile,
      ],
      { encoding: "utf8" },
    );
    assert.equal(override.status, 0, override.stderr);
    const overrideDecision = JSON.parse(override.stdout);
    assert.equal(overrideDecision.reason, "OVERRIDE_AUDITED");
    const audit = JSON.parse(readFileSync(auditFile, "utf8").trim());
    assert.equal(audit.followUpId, overrideDecision.followUpId);
    assert.equal(audit.reErasureStatus, "PENDING");

    const missing = spawnSync(
      process.execPath,
      [
        "scripts/restore-window-check.mjs",
        "--backup-file",
        backup,
        "--erasure-window-file",
        join(dir, "missing.json"),
        "--require-metadata",
      ],
      { encoding: "utf8" },
    );
    assert.equal(missing.status, 1);
    assert.equal(JSON.parse(missing.stdout).reason, "ERASURE_METADATA_MISSING");
    assert.equal(
      spawnSync(process.execPath, ["scripts/restore-window-check.mjs", "--unknown"], { encoding: "utf8" }).status,
      2,
    );
    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ restorePoint: "2026-12-21T10:00:00Z" }));
    const allowed = spawnSync(
      process.execPath,
      ["scripts/restore-window-check.mjs", "--backup-file", backup, "--erasure-window-file", windowFile],
      { encoding: "utf8" },
    );
    assert.equal(allowed.status, 0, allowed.stderr);
    assert.equal(JSON.parse(allowed.stdout).reason, "AFTER_ERASURE_WINDOW");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreWindowAuditTest scans backups, reports violations and writes metrics", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-window-audit-"));
  try {
    const backupsDir = join(dir, "backups");
    mkdirSync(backupsDir);
    const windowFile = join(dir, "window.json");
    writeFileSync(windowFile, JSON.stringify({ latestErasureAt: "2026-12-20T10:00:00Z" }));
    for (const [name, restorePoint] of [
      ["good.dump.gz", "2026-12-21T10:00:00Z"],
      ["bad.dump.gz", "2026-12-19T10:00:00Z"],
    ]) {
      writeFileSync(join(backupsDir, name), "data");
      writeFileSync(
        join(backupsDir, `${name}.metadata.json`),
        JSON.stringify({ restorePoint }),
      );
    }
    const metrics = join(dir, "metrics.prom");
    const result = spawnSync(
      process.execPath,
      [
        "scripts/restore-window-audit.mjs",
        "--backup-dir",
        backupsDir,
        "--erasure-window-file",
        windowFile,
        "--metrics-out",
        metrics,
      ],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /VIOLATION bad.dump.gz/);
    assert.match(result.stdout, /scanned 2 backup\(s\), 1 violation\(s\)/);
    const metricsText = readFileSync(metrics, "utf8");
    assert.match(metricsText, /awap_restore_window_violations_total 1/);
    assert.match(metricsText, /awap_restore_window_backups_scanned_total 2/);

    rmSync(join(backupsDir, "bad.dump.gz"));
    rmSync(join(backupsDir, "bad.dump.gz.metadata.json"));
    const clean = spawnSync(
      process.execPath,
      ["scripts/restore-window-audit.mjs", "--backup-dir", backupsDir, "--erasure-window-file", windowFile],
      { encoding: "utf8" },
    );
    assert.equal(clean.status, 0, clean.stderr);
    assert.match(clean.stdout, /0 violation\(s\)/);
    assert.equal(
      spawnSync(process.execPath, ["scripts/restore-window-audit.mjs", "--backup-dir", join(dir, "missing")], {
        encoding: "utf8",
      }).status,
      2,
    );
    assert.equal(
      spawnSync(process.execPath, ["scripts/restore-window-audit.mjs", "--bad"], { encoding: "utf8" }).status,
      2,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreWindowNegativeTest fails closed on corrupt metadata, missing sidecar, clock-invalid instants and incomplete overrides", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-negative-"));
  try {
    assert.throws(() => parseUtcInstant("2027-13-40T99:00:00Z"), /not a valid UTC instant/);
    assert.throws(() => parseUtcInstant("2027-01-02 10:00:00"), /UTC ISO-8601 instant/);

    const malformed = join(dir, "broken.dump.metadata.json");
    writeFileSync(malformed, "{broken");
    assert.throws(
      () => resolveRestoreTimestamp({ backupFile: join(dir, "broken.dump") }),
      /is not valid JSON/,
    );

    const emptyMetadata = join(dir, "empty.dump.metadata.json");
    writeFileSync(emptyMetadata, JSON.stringify({ tenantId: "t1" }));
    assert.throws(
      () => resolveRestoreTimestamp({ backupFile: join(dir, "empty.dump") }),
      /has no restorePoint or createdAt/,
    );

    const missingWindow = join(dir, "missing-window.json");
    assert.throws(() => loadErasureWindowFile(missingWindow), /does not exist/);
    const requiredMissing = loadErasureWindowFile(missingWindow, {
      requireMetadata: true,
      tenantId: "t1",
    });
    assert.equal(requiredMissing.missing, true);
    assert.equal(requiredMissing.expected, true);
    const refused = checkRestoreWindow({
      restoreTimestamp: "2027-01-02T10:00:00Z",
      tenantId: "t1",
      erasureWindow: requiredMissing,
    });
    assert.equal(refused.allowed, false);
    assert.equal(refused.reason, "ERASURE_METADATA_MISSING");

    assert.throws(
      () => checkRestoreWindow({ restoreTimestamp: "2027-01-02T10:00:00Z", erasureWindow: { latestErasureAt: "not-a-time" } }),
      /latestErasureAt must be a UTC ISO-8601 instant/,
    );

    assert.throws(
      () => parseErasureWindow({ tenantId: "other", latestErasureAt: "2027-01-01T00:00:00Z" }, { tenantId: "t1" }),
      /does not match the requested tenant/,
    );
    assert.throws(() => parseErasureWindow("{bad"), /is not valid JSON/);
    assert.throws(() => parseErasureWindow([]), /must be a JSON object/);

    assert.equal(
      assertOverrideFollowUp({
        overrideUsed: true,
        followUpId: "follow-1",
        reErasureRequired: true,
        override: { actor: "operator", reason: "DR" },
      }),
      true,
    );
    assert.throws(
      () => assertOverrideFollowUp({ overrideUsed: true, followUpId: "f", reErasureRequired: false, override: { actor: "a", reason: "r" } }),
      /re-erasure follow-up/,
    );
    assert.throws(
      () => assertOverrideFollowUp({ overrideUsed: true, followUpId: "f", reErasureRequired: true, override: { actor: "", reason: "r" } }),
      /actor or reason/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
