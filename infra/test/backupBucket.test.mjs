import assert from "node:assert/strict";
import { chmodSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { parse } from "yaml";

function manifest() {
  return parse(readFileSync("infra/k8s/base/pg-backup-cronjob.yaml", "utf8"));
}

function podSpec(job = manifest()) {
  return job.spec.jobTemplate.spec.template.spec;
}

function provisionContainer(job = manifest()) {
  return podSpec(job).initContainers.find((container) => container.name === "provision-bucket");
}

function provisionScript(job = manifest()) {
  const container = provisionContainer(job);
  return container.command[container.command.length - 1];
}

const FAKE_MC = `#!/bin/sh
echo "mc $*" >> "$FAKE_MC_LOG"
cmd="$1"
shift
case "$cmd" in
  alias) exit 0 ;;
  stat)
    if [ "$FAKE_BUCKET_EXISTS" = "1" ]; then exit 0; fi
    exit 1
    ;;
  mb)
    echo "mb $*" >> "$FAKE_MC_LOG"
    exit 0
    ;;
  version)
    if [ "$1" = "enable" ]; then exit 0; fi
    if [ "$FAKE_VERSION_SUSPENDED" = "1" ]; then
      echo "Object versioning is suspended"
    else
      echo "Object versioning is enabled"
    fi
    exit 0
    ;;
  retention)
    if [ "$1" = "set" ]; then
      if [ "$FAKE_RETENTION_SET_FAIL" = "1" ]; then
        echo "mc: <ERROR> failed to set retention" >&2
        exit 1
      fi
      touch "$FAKE_MC_STATE/retention-set"
      exit 0
    fi
    if [ "$FAKE_LOCK_MISSING" = "1" ]; then
      echo "Object locking is not enabled on this bucket"
      exit 0
    fi
    if [ "$FAKE_RETENTION_NO_90" = "1" ]; then
      printf 'Object Lock Configuration:\\n  Mode: GOVERNANCE\\n'
      exit 0
    fi
    if [ -f "$FAKE_MC_STATE/retention-set" ] || [ "$FAKE_EXISTING_LOCKED" = "1" ]; then
      printf 'Object Lock Configuration:\\n  Mode: GOVERNANCE\\n  Duration: 90 days\\n'
    else
      printf 'Object Lock Configuration:\\n  Mode: GOVERNANCE\\n'
    fi
    exit 0
    ;;
  encrypt)
    exit 0
    ;;
  *)
    echo "unexpected mc command: $cmd $*" >&2
    exit 2
    ;;
esac
`;

function setup() {
  const dir = mkdtempSync(join(tmpdir(), "backup-bucket-"));
  const state = join(dir, "state");
  spawnSync("mkdir", ["-p", state]);
  const mc = join(dir, "mc");
  writeFileSync(mc, FAKE_MC);
  chmodSync(mc, 0o755);
  return { dir, state, mc, log: join(dir, "mc.log") };
}

function run(ctx, extra = {}) {
  return spawnSync("sh", ["-ec", provisionScript()], {
    encoding: "utf8",
    env: {
      ...process.env,
      PATH: `${ctx.dir}:${process.env.PATH}`,
      FAKE_MC_LOG: ctx.log,
      FAKE_MC_STATE: ctx.state,
      STATUS_DIR: join(ctx.dir, "status"),
      MINIO_ENDPOINT: "http://minio:9000",
      MINIO_ACCESS_KEY: "access",
      MINIO_SECRET_KEY: "secret",
      ...extra,
    },
  });
}

function logText(ctx) {
  return existsSync(ctx.log) ? readFileSync(ctx.log, "utf8") : "";
}

test("backupBucket.test.mjs asserts provisioning enables versioning and object lock at creation without swallowed retention", () => {
  const job = manifest();
  assert.ok(provisionContainer(job), "provision-bucket init container is required");
  const script = provisionScript(job);
  assert.ok(script.indexOf("mc mb --with-lock") >= 0, "bucket must be created with object lock");
  assert.match(script, /mc version enable/);
  assert.match(script, /mc version info .*grep -qi "enabled"/);
  assert.match(script, /mc retention info/);
  assert.match(script, /grep -qi "governance"/);
  assert.match(script, /mc retention set --default governance 90d/);
  assert.doesNotMatch(script, /\|\|\s*true/);
  const pod = podSpec(job);
  assert.ok(pod.initContainers.indexOf(provisionContainer(job)) < pod.initContainers.findIndex((c) => c.name === "pgdump"));
  const upload = pod.containers.find((container) => container.name === "upload");
  const uploadScript = upload.command[upload.command.length - 1];
  assert.doesNotMatch(uploadScript, /mc mb/);
  assert.doesNotMatch(uploadScript, /\|\|\s*true/);
});

test("backupBucket.test.mjs provisions a new bucket with lock, versioning, retention and SSE", () => {
  const ctx = setup();
  try {
    const result = run(ctx, { FAKE_BUCKET_EXISTS: "0" });
    assert.equal(result.status, 0, result.stderr);
    const log = logText(ctx);
    assert.match(log, /mc mb --with-lock backup\/awap-postgres-backups/);
    assert.match(log, /mc version enable backup\/awap-postgres-backups/);
    assert.match(log, /mc retention set --default governance 90d backup\/awap-postgres-backups/);
    assert.match(log, /mc encrypt set SSE-S3 backup\/awap-postgres-backups/);
    assert.doesNotMatch(result.stdout, /already exists/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("backupBucket.test.mjs is idempotent on an existing locked bucket and fails visibly when object lock is missing", () => {
  const ctx = setup();
  try {
    const existing = run(ctx, {
      FAKE_BUCKET_EXISTS: "1",
      FAKE_EXISTING_LOCKED: "1",
    });
    assert.equal(existing.status, 0, existing.stderr);
    const log = logText(ctx);
    assert.doesNotMatch(log, /mc mb --with-lock/);
    assert.match(existing.stdout, /already exists; verifying settings/);
    assert.match(log, /mc retention set --default governance 90d backup\/awap-postgres-backups/);
    assert.match(log, /mc encrypt set SSE-S3 backup\/awap-postgres-backups/);

    const ctx2 = setup();
    try {
      const missing = run(ctx2, { FAKE_BUCKET_EXISTS: "1", FAKE_LOCK_MISSING: "1" });
      assert.equal(missing.status, 1);
      assert.match(missing.stderr, /ALERT bucket awap-postgres-backups does not have object lock \(GOVERNANCE\) enabled/);
      assert.doesNotMatch(logText(ctx2), /mc version enable/);
      assert.doesNotMatch(logText(ctx2), /mc mb/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("backupBucket.test.mjs fails when versioning is suspended or the retention command fails", () => {
  const ctx = setup();
  try {
    const suspended = run(ctx, { FAKE_BUCKET_EXISTS: "1", FAKE_VERSION_SUSPENDED: "1" });
    assert.equal(suspended.status, 1);
    assert.match(suspended.stderr, /ALERT versioning is not enabled on awap-postgres-backups/);
    assert.doesNotMatch(logText(ctx), /mc retention set/);

    const ctx2 = setup();
    try {
      const retentionFail = run(ctx2, { FAKE_BUCKET_EXISTS: "0", FAKE_RETENTION_SET_FAIL: "1" });
      assert.notEqual(retentionFail.status, 0);
      assert.match(retentionFail.stderr, /failed to set retention/);
      assert.doesNotMatch(logText(ctx2), /mc encrypt set SSE-S3/);
    } finally {
      rmSync(ctx2.dir, { recursive: true, force: true });
    }
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("backupBucket.test.mjs fails when 90 day retention is not reflected by verification", () => {
  const ctx = setup();
  try {
    const result = run(ctx, {
      FAKE_BUCKET_EXISTS: "1",
      FAKE_EXISTING_LOCKED: "1",
      FAKE_RETENTION_NO_90: "1",
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /ALERT 90 day default retention was not applied/);
    assert.doesNotMatch(logText(ctx), /mc encrypt set SSE-S3/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("backupBucket.test.mjs documents bucket settings and verifies WAL prefix versioning in the runbook and shipper", () => {
  const runbook = readFileSync("docs/dr-runbook.md", "utf8");
  assert.match(runbook, /mc mb --with-lock/);
  assert.match(runbook, /mc retention set --default governance 90d/);
  assert.match(runbook, /GOVERNANCE/);
  assert.match(runbook, /awap-postgres-backups\/wal\//);
  const postgres = readFileSync("infra/k8s/platform/dev/postgres.yaml", "utf8");
  assert.match(postgres, /mc version enable backup\/awap-postgres-backups/);
  assert.match(postgres, /mc version info backup\/awap-postgres-backups \| grep -qi "enabled"/);
  assert.doesNotMatch(postgres, /mc encrypt set SSE-S3 backup\/awap-postgres-backups \|\| true/);
});
