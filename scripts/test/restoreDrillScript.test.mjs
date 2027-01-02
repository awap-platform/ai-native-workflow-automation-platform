import assert from "node:assert/strict";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawn, spawnSync } from "node:child_process";
import test from "node:test";

const FAKE_DOCKER = String.raw`#!/bin/sh
echo "docker $*" >> "$FAKE_DOCKER_LOG"
case "$1" in
  run)
    case "$*" in
      *"pg_restore --list"*)
        payload=$(cat)
        case "$payload" in
          "PGDMP-valid-"*) exit 0 ;;
          *) echo "pg_restore: error: input is not a valid archive" >&2; exit 1 ;;
        esac
        ;;
      *"--name "*)
        if [ "$FAKE_DOCKER_START_FAIL" = "1" ]; then echo "docker: start failed" >&2; exit 1; fi
        echo "container-id"
        exit 0
        ;;
      *"--entrypoint java"*)
        if [ "$FAKE_FLYWAY_FAIL" = "1" ]; then
          echo "Flyway validation failed: applied migration checksum mismatch" >&2
          exit 1
        fi
        echo "Flyway validated 80 migrations"
        exit 0
        ;;
      *) echo "unexpected docker run: $*" >&2; exit 1 ;;
    esac
    ;;
  exec)
    case "$*" in
      *"pg_isready"*)
        if [ "$FAKE_NEVER_READY" = "1" ]; then exit 1; fi
        exit 0
        ;;
      *"pg_roles"*) exit 0 ;;
      *"pg_stat_user_tables"*)
        echo "$FAKE_ROW_COUNT"
        exit 0
        ;;
      *"pg_restore"*)
        cat >/dev/null
        if [ "$FAKE_PG_RESTORE_FAIL" = "1" ]; then echo "pg_restore: error" >&2; exit 1; fi
        exit 0
        ;;
      *"psql"*) exit 0 ;;
      *) echo "unexpected docker exec: $*" >&2; exit 1 ;;
    esac
    ;;
  rm)
    exit 0
    ;;
  *)
    echo "unexpected docker command: $*" >&2
    exit 1
    ;;
esac
`;

function setupDocker() {
  const dir = mkdtempSync(join(tmpdir(), "restore-script-"));
  const docker = join(dir, "docker");
  writeFileSync(docker, FAKE_DOCKER);
  chmodSync(docker, 0o755);
  return { dir, docker, log: join(dir, "docker.log") };
}

function scriptEnv(ctx, extra = {}) {
  return {
    ...process.env,
    PATH: `${ctx.dir}:${process.env.PATH}`,
    FAKE_DOCKER_LOG: ctx.log,
    BACKEND_IMAGE: "fake-backend:test",
    EVIDENCE_DIR: join(ctx.dir, "evidence"),
    COMMIT: "abcdef1234567890",
    RUN_ID: "test",
    DB_PASSWORD: "super-secret-password-123",
    RESTORE_READY_ATTEMPTS: "1",
    RESTORE_READY_DELAY: "0",
    ...extra,
  };
}

function writeBackup(ctx, name, content = "PGDMP-valid-archive") {
  const path = join(ctx.dir, name);
  mkdirSync(join(path, ".."), { recursive: true });
  writeFileSync(path, content);
  return path;
}

function run(ctx, args, extraEnv = {}) {
  return spawnSync("sh", ["scripts/restore-drill.sh", ...args], {
    encoding: "utf8",
    env: scriptEnv(ctx, extraEnv),
  });
}

function logText(ctx) {
  return existsSync(ctx.log) ? readFileSync(ctx.log, "utf8") : "";
}

test("restoreDrillScript.test.mjs accepts a valid custom-format backup and restores it successfully", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump.gz");
    const result = run(ctx, ["--backup-file", backup]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /restore-drill: restoring/);
    assert.match(result.stdout, /Flyway validate matched; drill PASSED/);
    const log = logText(ctx);
    assert.match(log, /pg_restore --list/);
    assert.match(log, /exec -i awap-restore-drill-\d+ pg_restore/);
    assert.match(log, /rm -f awap-restore-drill-\d+/);
    assert.equal(readdirSync(join(ctx.dir, "evidence")).length >= 2, true);
    assert.doesNotMatch(result.stdout + result.stderr, /super-secret-password-123/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs rejects truncated, garbage and empty backups with a clear error", () => {
  const ctx = setupDocker();
  try {
    const truncated = writeBackup(ctx, "truncated.dump", "PGDMP");
    const truncatedResult = run(ctx, ["--backup-file", truncated]);
    assert.equal(truncatedResult.status, 1);
    assert.match(truncatedResult.stderr, /corrupt backup file .*pg_restore --list failed/);
    assert.doesNotMatch(logText(ctx), /restore-drill-\d+ pg_restore -U/);

    const garbage = writeBackup(ctx, "garbage.dump", "not-a-dump");
    const garbageResult = run(ctx, ["--backup-file", garbage]);
    assert.equal(garbageResult.status, 1);
    assert.match(garbageResult.stderr, /corrupt backup file/);

    const empty = join(ctx.dir, "empty.dump");
    writeFileSync(empty, "");
    const emptyResult = run(ctx, ["--backup-file", empty]);
    assert.equal(emptyResult.status, 1);
    assert.match(emptyResult.stderr, /corrupt backup file .*empty file/);

    const missing = run(ctx, ["--backup-file", join(ctx.dir, "nope.dump")]);
    assert.equal(missing.status, 1);
    assert.match(missing.stderr, /ALERT no backup file found/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs runs Flyway validation with host gateway mapping and passes only when the command exits zero", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const ok = run(ctx, ["--backup-file", backup]);
    assert.equal(ok.status, 0, ok.stderr);
    assert.match(logText(ctx), /--add-host host\.docker\.internal:host-gateway/);
    // Flyway validation must not fail on the application JWT secret bean when no real key exists.
    assert.match(logText(ctx), /JWT_SECRET=flyway-validation-only-placeholder-not-a-secret-0000/);

    const ctx2 = setupDocker();
    try {
      const failBackup = writeBackup(ctx2, "valid.dump");
      const failed = run(ctx2, ["--backup-file", failBackup], { FAKE_FLYWAY_FAIL: "1" });
      assert.equal(failed.status, 1);
      assert.match(failed.stderr, /Flyway validate failed \(exit 1\)/);
      assert.match(failed.stderr, /checksum mismatch/);
      assert.doesNotMatch(failed.stdout + failed.stderr, /drill PASSED|flyway-validate-ok/);
      assert.match(logText(ctx2), /--add-host host\.docker\.internal:host-gateway/);
      assert.match(logText(ctx2), /rm -f awap-restore-drill-\d+/);
      assert.equal(existsSync(join(ctx2.dir, "evidence")), false);
      assert.doesNotMatch(failed.stdout + failed.stderr, /super-secret-password-123/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs fails when pg_restore exits non-zero or the target never becomes ready", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const restoreFail = run(ctx, ["--backup-file", backup], { FAKE_PG_RESTORE_FAIL: "1" });
    assert.equal(restoreFail.status, 1);
    assert.match(restoreFail.stderr, /ALERT pg_restore failed/);
    assert.match(logText(ctx), /rm -f awap-restore-drill-\d+/);

    const ctx2 = setupDocker();
    try {
      const backup2 = writeBackup(ctx2, "valid.dump");
      const neverReady = run(ctx2, ["--backup-file", backup2], {
        FAKE_NEVER_READY: "1",
        RESTORE_READY_ATTEMPTS: "2",
        RESTORE_READY_DELAY: "0",
      });
      assert.equal(neverReady.status, 1);
      assert.match(neverReady.stderr, /ALERT restore target never became ready/);
      assert.match(logText(ctx2), /rm -f awap-restore-drill-\d+/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }

    const ctx3 = setupDocker();
    try {
      const backup3 = writeBackup(ctx3, "valid.dump");
      const startFail = run(ctx3, ["--backup-file", backup3], { FAKE_DOCKER_START_FAIL: "1" });
      assert.equal(startFail.status, 1);
      assert.match(startFail.stderr, /ALERT restore target container failed to start/);
      assert.match(logText(ctx3), /rm -f awap-restore-drill-\d+/);
    } finally {
      rmSync(ctx3.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs rejects unknown flags and missing option values with usage exit code 2", () => {
  const ctx = setupDocker();
  try {
    for (const args of [
      ["--backup-file"],
      ["--db-url"],
      ["--unknown"],
      ["-h"],
    ]) {
      const result = run(ctx, args);
      assert.equal(result.status, 2, `args ${args.join(" ")}`);
      assert.match(result.stderr, /usage: /);
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs parses a custom --db-url into the throwaway database name", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const result = run(ctx, ["--backup-file", backup, "--db-url", "jdbc:postgresql://db.example:6543/custom_restore"]);
    assert.equal(result.status, 0, result.stderr);
    const log = logText(ctx);
    assert.match(log, /POSTGRES_DB=custom_restore/);
    assert.match(log, /jdbc:postgresql:\/\/host\.docker\.internal:55432\/custom_restore/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs resolves the newest local dump when no backup file is supplied", () => {
  const ctx = setupDocker();
  try {
    writeBackup(ctx, "backups/awap-20260101T000000Z.dump.gz");
    const newer = writeBackup(ctx, "backups/awap-20261231T000000Z.dump.gz");
    const result = spawnSync("sh", [resolve("scripts/restore-drill.sh")], {
      cwd: ctx.dir,
      encoding: "utf8",
      env: scriptEnv(ctx, { EVIDENCE_DIR: join(ctx.dir, "evidence") }),
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /\/backups\/awap-20261231T000000Z\.dump\.gz/);
    assert.doesNotMatch(result.stdout, /20260101T000000Z/);
    assert.ok(existsSync(newer));
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs cleans up the throwaway container on successful exit", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const result = run(ctx, ["--backup-file", backup]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(logText(ctx), /docker rm -f awap-restore-drill-\d+/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

async function waitFor(predicate, timeoutMs = 5000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
  throw new Error("timed out waiting for condition");
}

for (const signal of ["SIGTERM", "SIGINT"]) {
  test(`restoreDrillScript.test.mjs cleans up the container when interrupted with ${signal}`, async () => {
    const ctx = setupDocker();
    try {
      const backup = writeBackup(ctx, "valid.dump");
      const child = spawn("sh", ["scripts/restore-drill.sh", "--backup-file", backup], {
        env: scriptEnv(ctx, {
          FAKE_NEVER_READY: "1",
          RESTORE_READY_ATTEMPTS: "3",
          RESTORE_READY_DELAY: "2",
        }),
        stdio: ["ignore", "pipe", "pipe"],
      });
      await waitFor(() => logText(ctx).includes("pg_isready"));
      child.kill(signal);
      const exit = await new Promise((resolve) => child.on("close", (code, sig) => resolve({ code, sig })));
      assert.ok(exit.code !== 0 || exit.sig === signal);
      await waitFor(() => /rm -f awap-restore-drill-\d+/.test(logText(ctx)));
      assert.match(logText(ctx), /rm -f awap-restore-drill-\d+/);
    } finally {
      rmSync(ctx.dir, { recursive: true, force: true });
    }
  });
}

test("restoreDrillScript.test.mjs passes the observed replication lag into drill evidence and fails above the RPO target", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const ok = run(ctx, ["--backup-file", backup], { REPLICATION_OBSERVED_LAG_SECONDS: "120" });
    assert.equal(ok.status, 0, ok.stderr);
    const evidenceDir = join(ctx.dir, "evidence");
    const evidenceFile = readdirSync(evidenceDir).find((name) => name.endsWith(".json"));
    const evidence = JSON.parse(readFileSync(join(evidenceDir, evidenceFile), "utf8"));
    assert.equal(evidence.replicationObservedLagSeconds, 120);
    assert.equal(evidence.replicationRpoTargetSeconds, 900);

    const ctx2 = setupDocker();
    try {
      const breachBackup = writeBackup(ctx2, "valid.dump");
      const breach = run(ctx2, ["--backup-file", breachBackup], { REPLICATION_OBSERVED_LAG_SECONDS: "901" });
      assert.equal(breach.status, 1);
      assert.match(breach.stderr, /ALERT observed replication lag 901s exceeds the 900s RPO target/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs stops before Flyway when the restored consistency manifest does not match", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const manifest = join(ctx.dir, "consistency-manifest.json");
    writeFileSync(
      manifest,
      JSON.stringify({
        schemaVersion: "69",
        tables: { tenants: { rows: 1, checksum: "a".repeat(32) } },
      }),
    );
    const result = run(ctx, ["--backup-file", backup], {
      RESTORE_CONSISTENCY_MANIFEST: manifest,
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /restore-consistency: ALERT/);
    assert.match(result.stderr, /restore-drill: ALERT restored data consistency check failed/);
    assert.doesNotMatch(logText(ctx), /--entrypoint java/);
    assert.match(logText(ctx), /rm -f awap-restore-drill-\d+/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs refuses a restore point before the erasure window and allows it after", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const windowFile = join(ctx.dir, "erasure-window.json");
    writeFileSync(
      windowFile,
      JSON.stringify({ tenantId: "t1", minimumRestorePoint: "2026-12-20T10:00:00Z" }),
    );
    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ restorePoint: "2026-12-19T10:00:00Z" }));
    const blocked = run(ctx, ["--backup-file", backup], {
      ERASURE_WINDOW_FILE: windowFile,
      TENANT_ID: "t1",
    });
    assert.equal(blocked.status, 1);
    assert.match(blocked.stderr, /restore-window: ALERT RESTORE_BEFORE_ERASURE/);
    assert.match(blocked.stderr, /ALERT restore window check failed/);
    assert.doesNotMatch(logText(ctx), /pg_restore --list/);

    writeFileSync(`${backup}.metadata.json`, JSON.stringify({ restorePoint: "2026-12-21T10:00:00Z" }));
    const allowed = run(ctx, ["--backup-file", backup], {
      ERASURE_WINDOW_FILE: windowFile,
      TENANT_ID: "t1",
    });
    assert.equal(allowed.status, 0, allowed.stderr);
    assert.match(allowed.stdout, /restore window check passed/);
    assert.match(logText(ctx), /pg_restore --list/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs invokes the window check with RESTORE_TIMESTAMP and supports the audited override", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump");
    const windowFile = join(ctx.dir, "erasure-window.json");
    writeFileSync(windowFile, JSON.stringify({ latestErasureAt: "2026-12-20T10:00:00Z" }));
    const auditFile = join(ctx.dir, "override-audit.jsonl");
    const overridden = run(ctx, ["--backup-file", backup], {
      RESTORE_TIMESTAMP: "2026-12-19T10:00:00Z",
      ERASURE_WINDOW_FILE: windowFile,
      RESTORE_WINDOW_ALLOW_OVERRIDE: "1",
      RESTORE_WINDOW_OVERRIDE_ACTOR: "operator",
      RESTORE_WINDOW_OVERRIDE_REASON: "DR emergency",
      RESTORE_WINDOW_OVERRIDE_AUDIT_FILE: auditFile,
    });
    assert.equal(overridden.status, 0, overridden.stderr);
    const audit = JSON.parse(readFileSync(auditFile, "utf8").trim());
    assert.equal(audit.reErasureStatus, "PENDING");
    assert.ok(audit.followUpId);

    const ctx2 = setupDocker();
    try {
      const backup2 = writeBackup(ctx2, "valid.dump");
      const failedClosed = run(ctx2, ["--backup-file", backup2], {
        RESTORE_TIMESTAMP: "2026-12-19T10:00:00Z",
        ERASURE_WINDOW_REQUIRED: "1",
      });
      assert.equal(failedClosed.status, 1);
      assert.match(failedClosed.stderr, /ERASURE_METADATA_MISSING/);
      assert.doesNotMatch(logText(ctx2), /pg_restore --list/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});


test("restoreDrillScript.test.mjs publishes restore drill metrics only with a measured RPO", () => {
  const ctx = setupDocker();
  try {
    const backup = writeBackup(ctx, "valid.dump.gz");
    const statusFile = join(ctx.dir, "restore-status.json");
    const missing = run(ctx, ["--backup-file", backup], {
      RESTORE_DRILL_STATUS_FILE: statusFile,
    });
    assert.notEqual(missing.status, 0);
    assert.match(missing.stderr, /measured RPO measurement is required to publish drill metrics/);
    assert.equal(existsSync(statusFile), false);

    const bad = run(ctx, ["--backup-file", backup], {
      RESTORE_DRILL_STATUS_FILE: statusFile,
      RESTORE_DRILL_MEASURED_RPO_SECONDS: "not-a-number",
    });
    assert.notEqual(bad.status, 0);
    assert.match(bad.stderr, /measured RPO must be a non-negative integer/);

    const ok = run(ctx, ["--backup-file", backup], {
      RESTORE_DRILL_STATUS_FILE: statusFile,
      RESTORE_DRILL_MEASURED_RPO_SECONDS: "300",
    });
    assert.equal(ok.status, 0, ok.stderr);
    const status = JSON.parse(readFileSync(statusFile, "utf8"));
    assert.equal(status.failed, 0);
    assert.equal(status.measuredRpoSeconds, 300);
    assert.ok(status.durationSeconds >= 1);
    assert.ok(status.lastSuccessTimestampSeconds > 0);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});
