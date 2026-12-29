#!/usr/bin/env node
// Opens a deduplicated operational incident record from a critical alert payload (issue #663).
// Usage: node scripts/incident-open.mjs --alert-file alert.json [--root .] [--now ISO] [--owner role]
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { IncidentError, openIncident } from "./lib/incident-automation.mjs";

function parseArgs(argv) {
  const args = { root: ".", owner: "primary-a", classification: "TENANT_WIDE_OUTAGE", alertFile: "" };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    const value = argv[++index];
    if (value === undefined) {
      console.error(`incident-open: missing value for ${flag}`);
      process.exit(2);
    }
    if (flag === "--alert-file") args.alertFile = value;
    else if (flag === "--root") args.root = value;
    else if (flag === "--now") args.now = value;
    else if (flag === "--owner") args.owner = value;
    else if (flag === "--classification") args.classification = value;
    else {
      console.error(`incident-open: unknown option ${flag}`);
      process.exit(2);
    }
  }
  return args;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (!args.alertFile) {
    console.error("incident-open: --alert-file is required");
    return 2;
  }
  let alert;
  try {
    const raw = readFileSync(args.alertFile, "utf8");
    alert = JSON.parse(raw);
  } catch (error) {
    console.error(`incident-open: cannot read alert payload ${args.alertFile}: ${error.message}`);
    return 1;
  }
  try {
    const result = openIncident({
      root: resolve(args.root),
      alert,
      ...(args.now ? { now: args.now } : {}),
      owner: args.owner,
      classification: args.classification,
    });
    console.log(
      result.created
        ? `incident-open: opened ${result.id} (${result.severity}) at ${result.incidentPath} for alert ${alert.alertname}`
        : `incident-open: deduplicated alert ${alert.alertname} to existing ${result.id} at ${result.incidentPath}`,
    );
    return 0;
  } catch (error) {
    console.error(`incident-open: ${error instanceof IncidentError ? error.message : error.stack}`);
    return 1;
  }
}

process.exitCode = main();
