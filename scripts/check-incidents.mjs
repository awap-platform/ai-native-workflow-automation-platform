#!/usr/bin/env node
// CI / scheduled gate for operational incident records (issue #663).
// Usage: node scripts/check-incidents.mjs [--root .] [--now UTC-ISO] [--template path]
import { resolve } from "node:path";
import { checkIncidents } from "./lib/incident-automation.mjs";

function parseArgs(argv) {
  const args = { root: ".", now: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"), template: undefined };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (flag === "--help" || flag === "-h") {
      console.log("usage: node scripts/check-incidents.mjs [--root <dir>] [--now <UTC instant>] [--template <path>]");
      process.exit(0);
    }
    const value = argv[++index];
    if (value === undefined) {
      console.error(`check-incidents: missing value for ${flag}`);
      process.exit(2);
    }
    if (flag === "--root") args.root = value;
    else if (flag === "--now") args.now = value;
    else if (flag === "--template") args.template = value;
    else {
      console.error(`check-incidents: unknown option ${flag}`);
      process.exit(2);
    }
  }
  return args;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  try {
    const result = checkIncidents({
      root: resolve(args.root),
      now: args.now,
      ...(args.template ? { templatePath: resolve(args.template) } : {}),
    });
    if (result.violations.length > 0) {
      console.error(`incidents: ${result.violations.length} violation(s)`);
      for (const violation of result.violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(`incidents: ${result.records} record(s) validated; templates, owners, deadlines and postmortems current on ${args.now}`);
    return 0;
  } catch (error) {
    console.error(`incidents: ${error.message}`);
    return 1;
  }
}

process.exitCode = main();
