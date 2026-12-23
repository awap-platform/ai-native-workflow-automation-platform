import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, chmodSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";

function fakePsql(dir, { mode = "on", timeout = "300", lag = "12" }) {
  const path = join(dir, "fake-psql");
  writeFileSync(
    path,
    `#!/bin/sh
query="$3"
case "$query" in
  *archive_mode*) echo "${mode}" ;;
  *archive_timeout*) echo "${timeout}" ;;
  *pg_stat_archiver*) echo "${lag}" ;;
  *) echo "unexpected query: $query" >&2; exit 2 ;;
esac
`,
  );
  chmodSync(path, 0o755);
  return path;
}

function verifyCli(options, extraEnv = {}) {
  const dir = mkdtempSync(join(tmpdir(), "dr-verify-"));
  try {
    const psql = fakePsql(dir, options);
    return spawnSync("sh", ["scripts/dr-verify.sh"], {
      encoding: "utf8",
      env: { ...process.env, PSQL_CMD: psql, DR_PG_URL: "postgresql://x", ...extraEnv },
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test("dr-verify.sh reports WAL archiving active when settings and lag are within bounds", () => {
  const result = verifyCli({ mode: "on", timeout: "300", lag: "12" });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /WAL archiving active/);
});

test("dr-verify.sh exits non-zero with a clear message when WAL archiving is disabled", () => {
  const result = verifyCli({ mode: "off" });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /WAL archiving is disabled/);
});

test("dr-verify.sh exits non-zero when archive lag exceeds the configured bound", () => {
  const result = verifyCli({ mode: "on", timeout: "300", lag: "901" }, {
    WAL_ARCHIVE_LAG_MAX_SECONDS: "900",
  });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /archive lag 901s exceeds/);
});

test("dr-verify.sh rejects archive_timeout above 900 seconds and non-numeric values", () => {
  const high = verifyCli({ mode: "on", timeout: "901", lag: "1" });
  assert.equal(high.status, 1);
  assert.match(high.stderr, /exceeds the 900s RPO bound/);
  const bad = verifyCli({ mode: "on", timeout: "abc", lag: "1" });
  assert.equal(bad.status, 1);
  assert.match(bad.stderr, /not numeric/);
  const badLag = verifyCli({ mode: "on", timeout: "300", lag: "abc" });
  assert.equal(badLag.status, 1);
  assert.match(badLag.stderr, /lag is not numeric/);
});

test("dr-verify.sh rejects unknown flags with usage exit code 2", () => {
  const result = spawnSync("sh", ["scripts/dr-verify.sh", "--nope"], { encoding: "utf8" });
  assert.equal(result.status, 2);
  assert.match(result.stderr, /usage:/);
});
