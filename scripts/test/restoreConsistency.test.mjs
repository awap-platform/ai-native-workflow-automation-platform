import assert from "node:assert/strict";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import {
  assertRestoredConsistency,
  compareRestoredData,
  validateConsistencyManifest,
} from "../lib/restore-consistency.mjs";

const CHECKSUM = "a".repeat(32);
const MANIFEST = {
  schemaVersion: "69",
  tables: {
    tenants: { rows: 3, checksum: CHECKSUM },
    workflow_instances: { rows: 5, checksum: "b".repeat(32) },
  },
};
const ACTUAL = {
  schemaVersion: "69",
  tables: {
    tenants: { rows: 3, checksum: CHECKSUM },
    workflow_instances: { rows: 5, checksum: "b".repeat(32) },
  },
};

test("RestoreConsistencyTest passes on a consistent restored schema and data", () => {
  assert.equal(assertRestoredConsistency(MANIFEST, ACTUAL), true);
  assert.deepEqual(compareRestoredData(MANIFEST, ACTUAL), { ok: true, errors: [] });
});

test("RestoreConsistencyTest fails on a missing table, a checksum mismatch and a schema version mismatch", () => {
  const missingTable = structuredClone(ACTUAL);
  delete missingTable.tables.workflow_instances;
  assert.match(
    compareRestoredData(MANIFEST, missingTable).errors.join("\n"),
    /missing table: workflow_instances/,
  );

  const checksumMismatch = structuredClone(ACTUAL);
  checksumMismatch.tables.tenants.checksum = "c".repeat(32);
  assert.match(
    compareRestoredData(MANIFEST, checksumMismatch).errors.join("\n"),
    /checksum mismatch for tenants/,
  );

  const schemaMismatch = structuredClone(ACTUAL);
  schemaMismatch.schemaVersion = "68";
  assert.match(
    compareRestoredData(MANIFEST, schemaMismatch).errors.join("\n"),
    /schema version mismatch: expected 69, found 68/,
  );

  const rowMismatch = structuredClone(ACTUAL);
  rowMismatch.tables.tenants.rows = 2;
  assert.match(
    compareRestoredData(MANIFEST, rowMismatch).errors.join("\n"),
    /row count mismatch for tenants: expected 3, found 2/,
  );

  const unexpected = structuredClone(ACTUAL);
  unexpected.tables.extra_table = { rows: 1, checksum: CHECKSUM };
  assert.match(
    compareRestoredData(MANIFEST, unexpected).errors.join("\n"),
    /unexpected table in restored data: extra_table/,
  );
});

test("RestoreConsistencyTest validates manifest shape and rejects unsafe identifiers", () => {
  assert.deepEqual(validateConsistencyManifest(MANIFEST), []);
  assert.match(
    validateConsistencyManifest({ schemaVersion: "", tables: {} }).join("\n"),
    /schemaVersion|non-empty tables/,
  );
  assert.match(
    validateConsistencyManifest({
      schemaVersion: "1",
      tables: { "tenants; DROP TABLE users": { rows: 1, checksum: CHECKSUM } },
    }).join("\n"),
    /invalid table name/,
  );
  assert.match(
    validateConsistencyManifest({
      schemaVersion: "1",
      tables: { tenants: { rows: -1, checksum: "not-md5" } },
    }).join("\n"),
    /non-negative integer|32 character md5/,
  );
  assert.throws(() => compareRestoredData({ schemaVersion: "1", tables: {} }, ACTUAL), /non-empty tables/);
  assert.throws(() => compareRestoredData(MANIFEST, null), /must be an object/);
});

test("RestoreConsistencyTest CLI accepts matching snapshots and reports corrupted fixtures with non-zero exit", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-consistency-"));
  try {
    const manifestPath = join(dir, "manifest.json");
    const actualPath = join(dir, "actual.json");
    writeFileSync(manifestPath, JSON.stringify(MANIFEST));
    writeFileSync(actualPath, JSON.stringify(ACTUAL));
    const ok = spawnSync(
      process.execPath,
      ["scripts/restore-consistency.mjs", "--manifest", manifestPath, "--actual-json", actualPath],
      { encoding: "utf8" },
    );
    assert.equal(ok.status, 0, ok.stderr);
    assert.match(ok.stdout, /restore-consistency: OK schema 69 and 2 table\(s\) match/);

    const corrupt = structuredClone(ACTUAL);
    corrupt.schemaVersion = "68";
    delete corrupt.tables.tenants;
    writeFileSync(actualPath, JSON.stringify(corrupt));
    const failed = spawnSync(
      process.execPath,
      ["scripts/restore-consistency.mjs", "--manifest", manifestPath, "--actual-json", actualPath],
      { encoding: "utf8" },
    );
    assert.equal(failed.status, 1);
    assert.match(failed.stderr, /ALERT schema version mismatch/);
    assert.match(failed.stderr, /ALERT missing table: tenants/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("RestoreConsistencyTest CLI collects actual data through docker psql and fails on a corrupt table", () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-consistency-docker-"));
  try {
    const manifestPath = join(dir, "manifest.json");
    writeFileSync(manifestPath, JSON.stringify({ schemaVersion: "69", tables: { tenants: { rows: 2, checksum: CHECKSUM } } }));
    const docker = join(dir, "docker");
    writeFileSync(
      docker,
      `#!/bin/sh
for arg in "$@"; do query="$arg"; done
case "$query" in
  *flyway_schema_history*) echo "69" ;;
  *"SELECT count(*)"*) echo "$FAKE_ROWS" ;;
  *string_agg*) echo "$FAKE_CHECKSUM" ;;
  *) echo "unexpected query: $query" >&2; exit 2 ;;
esac
`,
    );
    chmodSync(docker, 0o755);
    const env = {
      ...process.env,
      PATH: `${dir}:${process.env.PATH}`,
      FAKE_ROWS: "2",
      FAKE_CHECKSUM: CHECKSUM,
    };
    const ok = spawnSync(
      process.execPath,
      ["scripts/restore-consistency.mjs", "--manifest", manifestPath, "--container", "c", "--db", "d", "--user", "u"],
      { encoding: "utf8", env },
    );
    assert.equal(ok.status, 0, ok.stderr);
    const failed = spawnSync(
      process.execPath,
      ["scripts/restore-consistency.mjs", "--manifest", manifestPath, "--container", "c", "--db", "d", "--user", "u"],
      { encoding: "utf8", env: { ...env, FAKE_ROWS: "1" } },
    );
    assert.equal(failed.status, 1);
    assert.match(failed.stderr, /row count mismatch for tenants/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
