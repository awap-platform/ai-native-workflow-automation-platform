#!/usr/bin/env node
// Evaluates the PITR canary result and emits JSON + Markdown RPO evidence (issue 637).
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import {
  buildRpoEvidence,
  evaluatePitrCanary,
  renderRpoMarkdown,
} from "./lib/pitr-drill.mjs";

function usage(message) {
  if (message) console.error(`pitr-drill: ${message}`);
  console.error(
    "usage: scripts/pitr-drill.mjs --target-time ISO --seeded-before N --seeded-after N " +
      "--restored-before N --restored-after N --last-restored ISO --base-backup NAME " +
      "--wal-segments N --evidence-dir DIR --commit SHA --run-id ID [--max-rpo-seconds N]",
  );
  process.exit(2);
}

function parseArgs(argv) {
  const known = new Map([
    ["--target-time", "targetTime"],
    ["--seeded-before", "seededBefore"],
    ["--seeded-after", "seededAfter"],
    ["--restored-before", "restoredBefore"],
    ["--restored-after", "restoredAfter"],
    ["--last-restored", "lastRestored"],
    ["--base-backup", "baseBackup"],
    ["--wal-segments", "walSegments"],
    ["--evidence-dir", "evidenceDir"],
    ["--commit", "commit"],
    ["--run-id", "runId"],
    ["--max-rpo-seconds", "maxRpoSeconds"],
    ["--generated-at", "generatedAt"],
  ]);
  const args = {};
  for (let index = 0; index < argv.length; index += 1) {
    const key = known.get(argv[index]);
    if (!key) usage(`unknown option: ${argv[index]}`);
    const value = argv[index + 1];
    if (value === undefined || value.startsWith("--")) usage(`missing value for ${argv[index]}`);
    args[key] = value;
    index += 1;
  }
  for (const required of [
    "targetTime",
    "seededBefore",
    "seededAfter",
    "restoredBefore",
    "restoredAfter",
    "lastRestored",
    "baseBackup",
    "walSegments",
    "evidenceDir",
    "commit",
    "runId",
  ]) {
    if (args[required] === undefined) usage(`missing required option for ${required}`);
  }
  return args;
}

function integer(value, name) {
  if (!/^\d+$/.test(value)) usage(`${name} must be an integer`);
  return Number(value);
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const maxRpoSeconds =
    args.maxRpoSeconds === undefined ? 900 : integer(args.maxRpoSeconds, "--max-rpo-seconds");
  const generatedAtUtc = args.generatedAt ?? new Date().toISOString().replace(/\.\d{3}Z$/, "Z");
  try {
    const result = evaluatePitrCanary({
      seededBefore: integer(args.seededBefore, "--seeded-before"),
      seededAfter: integer(args.seededAfter, "--seeded-after"),
      restoredBefore: integer(args.restoredBefore, "--restored-before"),
      restoredAfter: integer(args.restoredAfter, "--restored-after"),
      lastRestoredRowIso: args.lastRestored,
      targetIso: args.targetTime,
      maxRpoSeconds,
    });
    const evidence = buildRpoEvidence({
      targetUtc: result.targetUtc,
      measuredRpoSeconds: result.measuredRpoSeconds,
      thresholdSeconds: maxRpoSeconds,
      lastRestoredRowUtc: result.lastRestoredRowUtc,
      commit: args.commit,
      runId: args.runId,
      generatedAtUtc,
      baseBackup: args.baseBackup,
      walSegmentCount: integer(args.walSegments, "--wal-segments"),
      seededBefore: integer(args.seededBefore, "--seeded-before"),
      seededAfter: integer(args.seededAfter, "--seeded-after"),
      restoredBefore: result.restoredBefore,
      restoredAfter: result.restoredAfter,
    });
    mkdirSync(args.evidenceDir, { recursive: true });
    const jsonPath = join(args.evidenceDir, `${evidence.fileBase}.json`);
    const markdownPath = join(args.evidenceDir, `${evidence.fileBase}.md`);
    writeFileSync(jsonPath, `${JSON.stringify(evidence, null, 2)}\n`);
    writeFileSync(markdownPath, renderRpoMarkdown(evidence));
    console.log(
      `pitr-drill: PASSED measured RPO ${evidence.measuredRpoSeconds}s <= ${maxRpoSeconds}s; evidence ${jsonPath} ${markdownPath}`,
    );
  } catch (error) {
    console.error(`pitr-drill: ALERT ${error.message}`);
    process.exit(1);
  }
}

main();
