#!/usr/bin/env node
// ISO 27001 control checklist gate (issue 649).
//
// Validates docs/compliance/iso27001-controls.yaml and proves that the family summary in
// docs/iso-27001-isms.md still matches it. With --render the summary block is regenerated in
// place instead of being compared.
//
// Usage: node scripts/check-iso-controls.mjs [--root <dir>] [--checklist <path>] [--isms <path>]
//                                            [--now <YYYY-MM-DD>] [--render]

import { readFileSync, writeFileSync } from "node:fs";
import process from "node:process";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

import {
  checkIsoControls,
  DEFAULT_CHECKLIST,
  DEFAULT_ISMS,
  loadChecklist,
  validateChecklist,
  withSummary,
} from "./lib/iso-controls.mjs";
import { GateInputError, reportUndecidable } from "./lib/gate-exit.mjs";

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

export function parseArgs(argv) {
  const args = {
    root: ".",
    checklist: DEFAULT_CHECKLIST,
    isms: DEFAULT_ISMS,
    now: new Date().toISOString().slice(0, 10),
    render: false,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (flag === "--render") {
      args.render = true;
      continue;
    }
    if (!["--root", "--checklist", "--isms", "--now"].includes(flag)) {
      throw new GateInputError(`iso-controls: unknown option ${flag}`);
    }
    const value = argv[index + 1];
    if (value === undefined) {
      throw new GateInputError(`iso-controls: missing value for ${flag}`);
    }
    if (flag === "--now" && !ISO_DATE.test(value)) {
      throw new GateInputError(`iso-controls: --now must be an ISO date (YYYY-MM-DD)`);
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
    if (args.render) {
      // Rendering rewrites the summary in place; a checklist finding still blocks the write.
      const checklist = loadChecklist(resolve(root, args.checklist));
      const violations = validateChecklist(checklist, { root, now: args.now });
      if (violations.length > 0) {
        console.error(`iso-controls: ${violations.length} violation(s)`);
        for (const violation of violations) {
          console.error(`  - ${violation}`);
        }
        return 1;
      }
      const ismsFile = resolve(root, args.isms);
      const text = readFileSync(ismsFile, "utf8");
      writeFileSync(ismsFile, withSummary(text, checklist), "utf8");
      console.log(
        `iso-controls: rendered the summary of ${checklist.controls.length} control(s) into ${args.isms}`,
      );
      return 0;
    }
    const { controls, violations } = checkIsoControls({
      root,
      checklistPath: args.checklist,
      ismsPath: args.isms,
      now: args.now,
    });
    if (violations.length > 0) {
      console.error(`iso-controls: ${violations.length} violation(s)`);
      for (const violation of violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(`iso-controls: ${controls} control(s) validated and the ISMS summary matches`);
    return 0;
  } catch (error) {
    return reportUndecidable("iso-controls", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
