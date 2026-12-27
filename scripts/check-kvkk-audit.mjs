#!/usr/bin/env node
// KVKK/GDPR compliance audit gate (issue 650).
//
// Validates the processing inventory rows and the audit record, proves that every configured
// external provider appears in the sub-processor list, and fails when the review left its cycle.
//
// Usage: node scripts/check-kvkk-audit.mjs [--root <dir>] [--inventory <path>] [--audit <path>]
//                                          [--now <YYYY-MM-DD>]

import process from "node:process";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

import {
  AUDIT_DOC,
  checkKvkkAudit,
  INVENTORY_DOC,
} from "./lib/kvkk-audit.mjs";
import { GateInputError, reportUndecidable } from "./lib/gate-exit.mjs";

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

export function parseArgs(argv) {
  const args = {
    root: ".",
    inventory: INVENTORY_DOC,
    audit: AUDIT_DOC,
    now: new Date().toISOString().slice(0, 10),
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (!["--root", "--inventory", "--audit", "--now"].includes(flag)) {
      throw new GateInputError(`kvkk-audit: unknown option ${flag}`);
    }
    const value = argv[index + 1];
    if (value === undefined) {
      throw new GateInputError(`kvkk-audit: missing value for ${flag}`);
    }
    if (flag === "--now" && !ISO_DATE.test(value)) {
      throw new GateInputError(`kvkk-audit: --now must be an ISO date (YYYY-MM-DD)`);
    }
    args[flag.slice(2)] = value;
    index += 1;
  }
  return args;
}

export function main(argv = process.argv.slice(2)) {
  try {
    const args = parseArgs(argv);
    const { categories, violations } = checkKvkkAudit({
      root: resolve(args.root),
      inventoryPath: args.inventory,
      auditPath: args.audit,
      now: args.now,
    });
    if (violations.length > 0) {
      console.error(`kvkk-audit: ${violations.length} violation(s)`);
      for (const violation of violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(
      `kvkk-audit: ${categories} inventory categor(ies) verified and the audit record is current on ${args.now}`,
    );
    return 0;
  } catch (error) {
    return reportUndecidable("kvkk-audit", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
