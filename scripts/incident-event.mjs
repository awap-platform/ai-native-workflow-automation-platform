#!/usr/bin/env node
// Appends a timeline event to an existing operational incident record (issue #663).
// Usage: node scripts/incident-event.mjs --incident path --type UPDATE --message "..."
import { readFileSync, writeFileSync } from "node:fs";
import { appendTimelineEvent } from "./lib/incident-automation.mjs";

function parseArgs(argv) {
  const args = { incident: "", type: "UPDATE", message: "", at: new Date().toISOString().replace(/\.\d{3}Z$/, "Z") };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    const value = argv[++index];
    if (value === undefined) {
      console.error(`incident-event: missing value for ${flag}`);
      process.exit(2);
    }
    if (flag === "--incident") args.incident = value;
    else if (flag === "--type") args.type = value;
    else if (flag === "--message") args.message = value;
    else if (flag === "--at") args.at = value;
    else {
      console.error(`incident-event: unknown option ${flag}`);
      process.exit(2);
    }
  }
  return args;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (!args.incident || !args.message) {
    console.error("incident-event: --incident and --message are required");
    return 2;
  }
  try {
    const updated = appendTimelineEvent(readFileSync(args.incident, "utf8"), {
      at: args.at,
      type: args.type,
      message: args.message,
    });
    writeFileSync(args.incident, updated);
    console.log(`incident-event: appended ${args.type} event to ${args.incident}`);
    return 0;
  } catch (error) {
    console.error(`incident-event: ${error.message}`);
    return 1;
  }
}

process.exitCode = main();
