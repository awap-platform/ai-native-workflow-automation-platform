#!/usr/bin/env node
// ISO 27001 audit record gate (issue 648).
//
// Fails when the ISMS document declares an audit cadence without a current record, when a record
// is missing a required section, owner, due date or tracking issue, or when an evidence path no
// longer resolves.
//
// Usage: node scripts/check-audit-records.mjs [--root <dir>] [--now <YYYY-MM-DD>]

import process from "node:process";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

import { checkAuditRecords } from "./lib/audit-records.mjs";
import { GateInputError, reportUndecidable } from "./lib/gate-exit.mjs";

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

export function parseArgs(argv) {
  const args = { root: ".", now: new Date().toISOString().slice(0, 10) };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (flag !== "--root" && flag !== "--now") {
      throw new GateInputError(`audit-records: unknown option ${flag}`);
    }
    const value = argv[index + 1];
    if (value === undefined) {
      throw new GateInputError(`audit-records: missing value for ${flag}`);
    }
    if (flag === "--now" && !ISO_DATE.test(value)) {
      throw new GateInputError(`audit-records: --now must be an ISO date (YYYY-MM-DD)`);
    }
    args[flag === "--root" ? "root" : "now"] = value;
    index += 1;
  }
  return args;
}

export function main(argv = process.argv.slice(2)) {
  try {
    const args = parseArgs(argv);
    const { records, violations } = checkAuditRecords({
      root: resolve(args.root),
      now: args.now,
    });
    if (violations.length > 0) {
      console.error(`audit-records: ${violations.length} violation(s)`);
      for (const violation of violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(`audit-records: ${records} record(s) validated and current on ${args.now}`);
    return 0;
  } catch (error) {
    return reportUndecidable("audit-records", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
