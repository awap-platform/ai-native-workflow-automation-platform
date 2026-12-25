#!/usr/bin/env node
// Verifies restored data against a consistency manifest before Flyway validation (issue 646).
import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { compareRestoredData, validateConsistencyManifest } from "./lib/restore-consistency.mjs";

function usage(message) {
  if (message) console.error(`restore-consistency: ${message}`);
  console.error(
    "usage: scripts/restore-consistency.mjs --manifest FILE (--actual-json FILE | --container NAME --db DB --user USER)",
  );
  process.exit(2);
}

function parseArgs(argv) {
  const args = {};
  for (let index = 0; index < argv.length; index += 1) {
    const key = argv[index];
    if (!["--manifest", "--actual-json", "--container", "--db", "--user"].includes(key)) {
      usage(`unknown option: ${key}`);
    }
    const value = argv[index + 1];
    if (value === undefined || value.startsWith("--")) usage(`missing value for ${key}`);
    args[key.slice(2)] = value;
    index += 1;
  }
  if (!args.manifest) usage("--manifest is required");
  if (!args["actual-json"] && !(args.container && args.db && args.user)) {
    usage("provide --actual-json or --container, --db and --user");
  }
  return args;
}

function psql(container, db, user, query) {
  const result = spawnSync(
    "docker",
    ["exec", container, "psql", "-U", user, "-d", db, "-Atc", query],
    { encoding: "utf8" },
  );
  if (result.status !== 0) {
    return null;
  }
  return result.stdout.trim();
}

function collectActual(args, manifest) {
  const schemaVersion =
    psql(
      args.container,
      args.db,
      args.user,
      "SELECT COALESCE(MAX(version), 'none') FROM public.flyway_schema_history WHERE success = true;",
    ) ?? "none";
  const tables = {};
  for (const table of Object.keys(manifest.tables)) {
    const rows = psql(
      args.container,
      args.db,
      args.user,
      `SELECT count(*) FROM public."${table}";`,
    );
    const checksum = psql(
      args.container,
      args.db,
      args.user,
      `SELECT COALESCE(md5(string_agg(row_to_json(t)::text, E'\\n' ORDER BY row_to_json(t)::text)), '') FROM public."${table}" t;`,
    );
    if (rows === null || checksum === null) {
      continue;
    }
    tables[table] = { rows: Number(rows), checksum };
  }
  return { schemaVersion, tables };
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  try {
    const manifest = JSON.parse(readFileSync(args.manifest, "utf8"));
    const manifestErrors = validateConsistencyManifest(manifest);
    if (manifestErrors.length > 0) {
      throw new Error(manifestErrors.join("; "));
    }
    const actual = args["actual-json"]
      ? JSON.parse(readFileSync(args["actual-json"], "utf8"))
      : collectActual(args, manifest);
    const result = compareRestoredData(manifest, actual);
    if (!result.ok) {
      for (const error of result.errors) {
        console.error(`restore-consistency: ALERT ${error}`);
      }
      process.exit(1);
    }
    console.log(
      `restore-consistency: OK schema ${manifest.schemaVersion} and ${Object.keys(manifest.tables).length} table(s) match`,
    );
  } catch (error) {
    console.error(`restore-consistency: ALERT ${error.message}`);
    process.exit(1);
  }
}

main();
