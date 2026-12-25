#!/usr/bin/env node
// Emits restore drill RTO evidence (issue 638).
import { mkdirSync, writeFileSync, rmSync, existsSync } from "node:fs";
import { join } from "node:path";
import {
  buildRtoEvidence,
  renderRtoMarkdown,
  writeEvidenceFiles,
} from "./lib/restore-drill.mjs";

function usage(message) {
  if (message) console.error(`restore-drill-evidence: ${message}`);
  console.error(
    "usage: scripts/restore-drill-evidence.mjs --rto-seconds N --fixture-size-bytes N " +
      "--fixture-row-count N --commit SHA --run-id ID --evidence-dir DIR " +
      "[--threshold-seconds N] [--production-reference-bytes N] [--safety-factor N] " +
      "[--replication-lag-seconds N] [--generated-at ISO]",
  );
  process.exit(2);
}

function parseArgs(argv) {
  const known = new Map([
    ["--rto-seconds", "rtoSeconds"],
    ["--fixture-size-bytes", "fixtureSizeBytes"],
    ["--fixture-row-count", "fixtureRowCount"],
    ["--commit", "commit"],
    ["--run-id", "runId"],
    ["--evidence-dir", "evidenceDir"],
    ["--threshold-seconds", "thresholdSeconds"],
    ["--production-reference-bytes", "productionReferenceBytes"],
    ["--safety-factor", "safetyFactor"],
    ["--replication-lag-seconds", "replicationObservedLagSeconds"],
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
    "rtoSeconds",
    "fixtureSizeBytes",
    "fixtureRowCount",
    "commit",
    "runId",
    "evidenceDir",
  ]) {
    if (args[required] === undefined) usage(`missing required option for ${required}`);
  }
  return args;
}

function integer(value, name) {
  if (!/^\d+$/.test(value)) usage(`${name} must be a non-negative integer`);
  return Number(value);
}

function numeric(value, name) {
  const parsed = Number(value);
  if (!Number.isFinite(parsed) || value.trim() === "") usage(`${name} must be a number`);
  return parsed;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const generatedAtUtc = args.generatedAt ?? new Date().toISOString().replace(/\.\d{3}Z$/, "Z");
  try {
    const evidence = buildRtoEvidence({
      rtoSeconds: integer(args.rtoSeconds, "--rto-seconds"),
      thresholdSeconds:
        args.thresholdSeconds === undefined
          ? 14400
          : integer(args.thresholdSeconds, "--threshold-seconds"),
      fixtureSizeBytes: integer(args.fixtureSizeBytes, "--fixture-size-bytes"),
      fixtureRowCount: integer(args.fixtureRowCount, "--fixture-row-count"),
      commit: args.commit,
      runId: args.runId,
      generatedAtUtc,
      productionReferenceBytes:
        args.productionReferenceBytes === undefined
          ? 100 * 1024 * 1024 * 1024
          : integer(args.productionReferenceBytes, "--production-reference-bytes"),
      safetyFactor:
        args.safetyFactor === undefined
          ? 2
          : numeric(args.safetyFactor, "--safety-factor"),
      replicationObservedLagSeconds:
        args.replicationObservedLagSeconds === undefined
          ? undefined
          : integer(args.replicationObservedLagSeconds, "--replication-lag-seconds"),
    });
    mkdirSync(args.evidenceDir, { recursive: true });
    const fs = { writeFileSync, rmSync, existsSync };
    const base = writeEvidenceFiles(
      args.evidenceDir,
      evidence.fileBase,
      evidence,
      renderRtoMarkdown(evidence),
      fs,
    );
    const jsonPath = join(args.evidenceDir, `${base}.json`);
    const markdownPath = join(args.evidenceDir, `${base}.md`);
    console.log(
      `restore-drill: measured RTO ${evidence.rtoSeconds}s <= ${evidence.thresholdSeconds}s (4 hour target); evidence ${jsonPath} ${markdownPath}`,
    );
  } catch (error) {
    console.error(`restore-drill: ALERT ${error.message}`);
    process.exit(1);
  }
}

main();
