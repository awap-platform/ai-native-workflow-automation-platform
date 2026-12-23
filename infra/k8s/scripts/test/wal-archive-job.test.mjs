import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, chmodSync, rmSync, readFileSync, mkdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";

function storeCli({ failUpload = false } = {}) {
  const dir = mkdtempSync(join(tmpdir(), "wal-job-"));
  const store = join(dir, "store");
  mkdirSync(store);
  const mc = join(dir, "fake-mc");
  writeFileSync(
    mc,
    `#!/bin/sh
set -eu
cmd="$1"
case "$cmd" in
  cp)
    [ "${failUpload ? "1" : "0"}" = "1" ] && exit 1
    dest="${store}/$(basename "$3")"
    cp "$2" "$dest"
    ;;
  cat)
    cat "${store}/$(basename "$2")"
    ;;
  *) exit 2 ;;
esac
`,
  );
  chmodSync(mc, 0o755);
  const wal = join(dir, "000000010000000000000001");
  writeFileSync(wal, "wal-segment-bytes");
  return { dir, mc, wal, store };
}

test("WAL archive job test writes a test WAL segment to the object store prefix and reads it back", () => {
  const { dir, mc, wal } = storeCli();
  try {
    const result = spawnSync("sh", ["scripts/wal-archive-job.sh", wal], {
      encoding: "utf8",
      env: { ...process.env, MC_CMD: mc, WAL_ARCHIVE_BUCKET: "awap-postgres-backups/wal" },
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /uploaded and verified awap-postgres-backups\/wal\//);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("WAL archive job test reports a failure and alertable exit when object storage rejects the upload", () => {
  const { dir, mc, wal } = storeCli({ failUpload: true });
  try {
    const result = spawnSync("sh", ["scripts/wal-archive-job.sh", wal], {
      encoding: "utf8",
      env: { ...process.env, MC_CMD: mc },
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /object storage rejected the upload/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("WAL archive job test rejects missing arguments and missing segment files", () => {
  const missing = spawnSync("sh", ["scripts/wal-archive-job.sh"], { encoding: "utf8" });
  assert.equal(missing.status, 2);
  assert.match(missing.stderr, /usage:/);
  const absent = spawnSync("sh", ["scripts/wal-archive-job.sh", "/no/such/wal"], {
    encoding: "utf8",
  });
  assert.equal(absent.status, 1);
  assert.match(absent.stderr, /does not exist/);
});
