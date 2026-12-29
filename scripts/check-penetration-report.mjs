#!/usr/bin/env node
// Penetration test report gate (issue 656).
//
// Validates the committed redacted report (scope, methodology, findings table, retest references,
// no credentials or exploit payloads) and the ISMS risk register entry that records the test date
// and outcome.
//
// Usage: node scripts/check-penetration-report.mjs [--root <dir>] [--report <path>] [--isms <path>]

import process from "node:process";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

import { GateInputError, readInput, reportUndecidable } from "./lib/gate-exit.mjs";
import {
  ISMS_PATH,
  REPORT_PATH,
  validatePenetrationReport,
} from "./lib/penetration-report.mjs";

export function parseArgs(argv) {
  const args = { root: ".", report: REPORT_PATH, isms: ISMS_PATH };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (!["--root", "--report", "--isms"].includes(flag)) {
      throw new GateInputError(`penetration-report: unknown option ${flag}`);
    }
    const value = argv[index + 1];
    if (value === undefined) {
      throw new GateInputError(`penetration-report: missing value for ${flag}`);
    }
    args[flag.slice(2)] = value;
    index += 1;
  }
  return args;
}

export function main(argv = process.argv.slice(2)) {
  try {
    const args = parseArgs(argv);
    const root = resolve(args.root);
    const reportPath = resolve(root, args.report);
    const markdown = readInput(reportPath, "penetration-report");
    let isms = null;
    if (args.isms !== "none") {
      const ismsPath = resolve(root, args.isms);
      try {
        isms = readFileSync(ismsPath, "utf8");
      } catch (error) {
        throw new GateInputError(
          `penetration-report: cannot read ${ismsPath} (${error.code ?? error.message})`,
        );
      }
      if (isms.trim() === "") {
        throw new GateInputError(`penetration-report: ${ismsPath} is empty`);
      }
    }
    const { meta, violations } = validatePenetrationReport({ markdown, root, isms });
    if (violations.length > 0) {
      console.error(`penetration-report: ${violations.length} violation(s)`);
      for (const violation of violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(`penetration-report: ${meta.id} validated (${meta.outcome})`);
    return 0;
  } catch (error) {
    return reportUndecidable("penetration-report", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
