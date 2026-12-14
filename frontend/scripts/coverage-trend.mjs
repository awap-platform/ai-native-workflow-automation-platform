#!/usr/bin/env node
// Frontend coverage ratchet (issue #416, branch enforcement issue #546).
//
// Reads the Istanbul `coverage-summary.json`, compares it with the committed baseline and fails when
// any metric regresses. Branch coverage is strict: a branch value even 0.01% below the baseline
// fails, and `--write-baseline` refuses to lower any metric, so the ratchet only moves upward.
// Files below the per-file branch floor are reported as warnings so the lowest-branch modules stay
// visible; they are not hard failures because the baseline captures existing debt.

import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const METRICS = ["statements", "branches", "functions", "lines"];
export const STRICT_METRICS = ["branches"];
export const DEFAULT_TOLERANCE = 0.2;
export const LOW_BRANCH_FLOOR = 60;
const EPSILON = 1e-9;

const IGNORED_PATTERNS = [
  /\/node_modules\//,
  /\/\.next\//,
  /\/coverage\//,
  /\/generated\//,
  /\/__tests__\//,
  /\.test\./,
  /\.spec\./,
  /\.d\.ts$/,
];

export function isIgnoredCoverageFile(file) {
  const normalised = `/${String(file).replaceAll("\\", "/")}/`;
  return IGNORED_PATTERNS.some((pattern) => pattern.test(normalised));
}

export function summarise(summary) {
  const total = summary?.total;
  if (!total) {
    throw new Error("coverage summary has no total entry");
  }
  return Object.fromEntries(
    METRICS.map((metric) => [metric, Number(total[metric]?.pct ?? 0)]),
  );
}

export function compare(current, baseline, tolerance = DEFAULT_TOLERANCE) {
  const violations = [];
  for (const metric of METRICS) {
    const floor = Number(baseline?.[metric] ?? 0);
    const value = Number(current?.[metric] ?? 0);
    const allowed = STRICT_METRICS.includes(metric) ? 0 : tolerance;
    if (value + allowed + EPSILON < floor) {
      violations.push(
        `${metric} ${value.toFixed(2)}% regressed below baseline ${floor.toFixed(2)}%`,
      );
    }
  }
  return violations;
}

/** The write-baseline guard: a committed metric may only increase (issue #546). */
export function ratchetViolations(current, existing) {
  const violations = [];
  for (const metric of METRICS) {
    const previous = Number(existing?.[metric]);
    const value = Number(current?.[metric] ?? 0);
    if (Number.isFinite(previous) && value + EPSILON < previous) {
      violations.push(
        `${metric} ${value.toFixed(2)}% is below the committed baseline ${previous.toFixed(2)}%; the ratchet only moves upward`,
      );
    }
  }
  return violations;
}

/** Per-file branch report: a file with high statements and low branches is still a risk. */
export function lowBranchFiles(summary, floor = LOW_BRANCH_FLOOR) {
  const findings = [];
  for (const [file, metrics] of Object.entries(summary ?? {})) {
    if (file === "total" || isIgnoredCoverageFile(file)) {
      continue;
    }
    const branches = Number(metrics?.branches?.pct ?? 100);
    if (branches < floor) {
      const statements = Number(metrics?.statements?.pct ?? 0).toFixed(2);
      findings.push(
        `low-branch ${file}: branches ${branches.toFixed(2)}% < ${floor}% (statements ${statements}%)`,
      );
    }
  }
  return findings.sort();
}

function readJson(path, label) {
  try {
    return JSON.parse(readFileSync(path, "utf8"));
  } catch (error) {
    const detail = error?.code === "ENOENT" ? "file not found" : error.message;
    throw new Error(`${label} at ${path}: ${detail}`);
  }
}

export function main(argv = process.argv.slice(2)) {
  const args = new Map();
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index];
    if (token.startsWith("--")) {
      const [key, inline] = token.slice(2).split("=");
      args.set(key, inline ?? argv[index + 1] ?? "");
      if (inline === undefined) {
        index += 1;
      }
    }
  }
  const summaryPath = resolve(args.get("summary") || "coverage/coverage-summary.json");
  const baselinePath = resolve(args.get("baseline") || "scripts/coverage-baseline.json");
  const tolerance = Number(args.get("tolerance") || DEFAULT_TOLERANCE);
  const floor = Number(args.get("branch-floor") || LOW_BRANCH_FLOOR);

  let summary;
  let current;
  try {
    summary = readJson(summaryPath, "Coverage summary");
    current = summarise(summary);
  } catch (error) {
    console.error(`FAIL: ${error.message}`);
    return 1;
  }

  if (args.has("write-baseline")) {
    let existing = null;
    try {
      existing = readJson(baselinePath, "Coverage baseline");
    } catch {
      existing = null;
    }
    if (existing) {
      const violations = ratchetViolations(current, existing);
      if (violations.length > 0) {
        violations.forEach((violation) => console.error(`FAIL: ${violation}`));
        return 1;
      }
    }
    writeFileSync(baselinePath, `${JSON.stringify(current, null, 2)}\n`, "utf8");
    console.log(`Coverage baseline written to ${baselinePath}`);
    return 0;
  }

  let baseline;
  try {
    baseline = readJson(baselinePath, "Coverage baseline");
  } catch (error) {
    console.error(`FAIL: ${error.message}; run --write-baseline once.`);
    return 1;
  }

  for (const finding of lowBranchFiles(summary, floor)) {
    console.warn(`WARN: ${finding}`);
  }

  const violations = compare(current, baseline, tolerance);
  if (violations.length > 0) {
    violations.forEach((violation) => console.error(`FAIL: ${violation}`));
    return 1;
  }
  console.log(
    `Coverage ratchet passed: ${METRICS.map((metric) => `${metric}=${current[metric].toFixed(2)}%`).join(" ")} (branch tolerance 0)`,
  );
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
