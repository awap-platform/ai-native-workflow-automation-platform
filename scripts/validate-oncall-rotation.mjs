#!/usr/bin/env node
// Validates the versioned on-call rotation, alert routing, paging provider and runbook parity
// (issue #662). Use --write to regenerate the Markdown table inside docs/incident-response-runbook.md.
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import {
  replaceRotationSection,
  validateRotation,
} from "./lib/oncall-rotation.mjs";

const ROOT = resolve(import.meta.dirname, "..");
const CONFIG = resolve(ROOT, "infra/oncall/rotation.json");
const ALERT_RULES = resolve(ROOT, "infra/prometheus/alert-rules.yml");
const ALERTMANAGER = resolve(ROOT, "infra/prometheus/alertmanager.yml");
const RUNBOOK = resolve(ROOT, "docs/incident-response-runbook.md");

function parseArgs(argv) {
  const args = { write: false, config: CONFIG };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--write") args.write = true;
    else if (arg === "--config") args.config = resolve(argv[++index] ?? "");
    else {
      console.error(`oncall-rotation: unknown option ${arg}`);
      process.exit(2);
    }
  }
  return args;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  let config;
  try {
    config = JSON.parse(readFileSync(args.config, "utf8"));
  } catch (error) {
    console.error(`oncall-rotation: cannot read rotation config ${args.config}: ${error.message}`);
    process.exit(1);
  }
  let runbook = readFileSync(RUNBOOK, "utf8");
  if (args.write) {
    runbook = replaceRotationSection(runbook, config);
    writeFileSync(RUNBOOK, runbook);
  }
  const violations = validateRotation(config, {
    alertRulesText: readFileSync(ALERT_RULES, "utf8"),
    alertmanagerText: readFileSync(ALERTMANAGER, "utf8"),
    runbookText: runbook,
  });
  if (violations.length > 0) {
    console.error(`oncall-rotation: ${violations.length} violation(s)`);
    for (const violation of violations) {
      console.error(`  - ${violation}`);
    }
    process.exit(1);
  }
  console.log(
    `oncall-rotation: ${config.schedule.length} week(s), ${config.alert_routes.length} alert route(s), ${Object.keys(config.contacts).length} contact(s) and paging provider ${config.paging_provider.name} validated`,
  );
}

main();
