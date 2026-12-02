#!/usr/bin/env node
// Frontend coverage ratchet (issue #416).
//
// Reads the Istanbul `coverage-summary.json`, compares it with the committed baseline and fails when
// any metric regresses beyond the tolerance. Run with `--write-baseline` after an intentional
// improvement; never lower the committed baseline to make CI green.

import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const METRICS = ["statements", "branches", "functions", "lines"];
export const DEFAULT_TOLERANCE = 0.2;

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
    if (value + tolerance < floor) {
      violations.push(
        `${metric} ${value.toFixed(2)}% regressed below baseline ${floor.toFixed(2)}%`,
      );
    }
  }
  return violations;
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
  const summary = JSON.parse(readFileSync(summaryPath, "utf8"));
  const current = summarise(summary);

  if (args.has("write-baseline")) {
    writeFileSync(baselinePath, `${JSON.stringify(current, null, 2)}\n`, "utf8");
    console.log(`Coverage baseline written to ${baselinePath}`);
    return 0;
  }

  let baseline = { statements: 0, branches: 0, functions: 0, lines: 0 };
  try {
    baseline = JSON.parse(readFileSync(baselinePath, "utf8"));
  } catch {
    console.error(`No coverage baseline at ${baselinePath}; run --write-baseline once.`);
    return 1;
  }

  const violations = compare(current, baseline, tolerance);
  if (violations.length > 0) {
    violations.forEach((violation) => console.error(`FAIL: ${violation}`));
    return 1;
  }
  console.log(
    `Coverage ratchet passed: ${METRICS.map((metric) => `${metric}=${current[metric].toFixed(2)}%`).join(" ")}`,
  );
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
