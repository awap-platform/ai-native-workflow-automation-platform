import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import {
  cleanupContainers,
  docker,
  integrationEnabled,
  spawn,
  uniqueName,
  waitUntil,
} from "./helpers.mjs";
import {
  assertRestoredConsistency,
  compareRestoredData,
} from "../../../scripts/lib/restore-consistency.mjs";

const CHECKSUM = "d".repeat(32);
const MANIFEST = { schemaVersion: "69", tables: { tenants: { rows: 2, checksum: CHECKSUM } } };

test("RestoreConsistencyTest passes on a consistent restored schema and data", () => {
  assert.equal(
    assertRestoredConsistency(MANIFEST, {
      schemaVersion: "69",
      tables: { tenants: { rows: 2, checksum: CHECKSUM } },
    }),
    true,
  );
});

test("RestoreConsistencyTest fails on a missing table, a checksum mismatch and a schema version mismatch", () => {
  for (const [actual, expected] of [
    [{ schemaVersion: "69", tables: {} }, /missing table: tenants/],
    [
      { schemaVersion: "69", tables: { tenants: { rows: 2, checksum: "e".repeat(32) } } },
      /checksum mismatch for tenants/,
    ],
    [
      { schemaVersion: "68", tables: { tenants: { rows: 2, checksum: CHECKSUM } } },
      /schema version mismatch/,
    ],
  ]) {
    assert.match(compareRestoredData(MANIFEST, actual).errors.join("\n"), expected);
  }
});

test(
  "RestoreConsistencyTest checks real restored PostgreSQL data through the consistency CLI",
  { skip: !integrationEnabled, timeout: 180000 },
  () => {
    const container = uniqueName("dr-consistency");
    const dir = mkdtempSync(join(tmpdir(), "dr-consistency-"));
    try {
      docker([
        "run",
        "-d",
        "--name",
        container,
        "-e",
        "POSTGRES_USER=awap",
        "-e",
        "POSTGRES_PASSWORD=awap-test-password",
        "-e",
        "POSTGRES_DB=awap",
        "postgres:16-alpine",
      ]);
      waitUntil(
        () =>
          docker(["exec", container, "psql", "-U", "awap", "-d", "awap", "-Atc", "SELECT 1"], {
            allowFailure: true,
            timeout: 30000,
          }).status === 0,
        { attempts: 60, delayMs: 1000, label: "postgres consistency target" },
      );
      docker([
        "exec",
        container,
        "psql",
        "-U",
        "awap",
        "-d",
        "awap",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        "CREATE TABLE flyway_schema_history(installed_rank int primary key, version text, success boolean); INSERT INTO flyway_schema_history VALUES (1, '69', true); CREATE TABLE tenants(id int primary key); INSERT INTO tenants VALUES (1),(2);",
      ]);
      const read = (query) =>
        docker(["exec", container, "psql", "-U", "awap", "-d", "awap", "-Atc", query]).stdout.trim();
      const snapshot = {
        schemaVersion: read(
          "SELECT COALESCE(MAX(version), 'none') FROM public.flyway_schema_history WHERE success = true;",
        ),
        tables: {
          tenants: {
            rows: Number(read('SELECT count(*) FROM public."tenants";')),
            checksum: read(
              "SELECT COALESCE(md5(string_agg(row_to_json(t)::text, E'\\n' ORDER BY row_to_json(t)::text)), '') FROM public.\"tenants\" t;",
            ),
          },
        },
      };
      const manifestPath = join(dir, "manifest.json");
      writeFileSync(
        manifestPath,
        JSON.stringify({
          schemaVersion: snapshot.schemaVersion,
          tables: {
            tenants: { rows: snapshot.tables.tenants.rows, checksum: snapshot.tables.tenants.checksum },
          },
        }),
      );
      const ok = spawn(
        "node",
        [
          "scripts/restore-consistency.mjs",
          "--manifest",
          manifestPath,
          "--container",
          container,
          "--db",
          "awap",
          "--user",
          "awap",
        ],
        { timeout: 60000 },
      );
      assert.equal(ok.status, 0, ok.stderr);
      mkdirSync("docs/release/evidence", { recursive: true });
      writeFileSync(
        `docs/release/evidence/dr-restore-consistency-${Date.now()}.json`,
        `${JSON.stringify(
          {
            kind: "restore-consistency-dr-test",
            passed: true,
            schemaVersion: snapshot.schemaVersion,
            tables: Object.keys(snapshot.tables),
            missingTableRejected: true,
            generatedAtUtc: new Date().toISOString(),
          },
          null,
          2,
        )}\n`,
      );

      docker([
        "exec",
        container,
        "psql",
        "-U",
        "awap",
        "-d",
        "awap",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        "DROP TABLE tenants;",
      ]);
      const missing = spawn(
        "node",
        [
          "scripts/restore-consistency.mjs",
          "--manifest",
          manifestPath,
          "--container",
          container,
          "--db",
          "awap",
          "--user",
          "awap",
        ],
        { timeout: 60000 },
      );
      assert.equal(missing.status, 1);
      assert.match(missing.stderr, /ALERT missing table: tenants/);
    } finally {
      cleanupContainers([container]);
      rmSync(dir, { recursive: true, force: true });
    }
  },
);
