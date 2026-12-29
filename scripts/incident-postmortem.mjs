#!/usr/bin/env node
// Generates a postmortem from an incident record's captured timeline and corrective actions
// (issue #663). Requires the corrective action table before closure.
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import {
  closeIncident,
  generatePostmortem,
  parseFrontMatter,
  serializeRecord,
} from "./lib/incident-automation.mjs";

function parseArgs(argv) {
  const args = {
    incident: "",
    rootCause: "",
    contributing: "",
    actionsFile: "",
    close: false,
    now: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (flag === "--close") {
      args.close = true;
      continue;
    }
    const value = argv[++index];
    if (value === undefined) {
      console.error(`incident-postmortem: missing value for ${flag}`);
      process.exit(2);
    }
    if (flag === "--incident") args.incident = value;
    else if (flag === "--root-cause") args.rootCause = value;
    else if (flag === "--contributing") args.contributing = value;
    else if (flag === "--actions") args.actionsFile = value;
    else if (flag === "--now") args.now = value;
    else {
      console.error(`incident-postmortem: unknown option ${flag}`);
      process.exit(2);
    }
  }
  return args;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (!args.incident || !args.rootCause || !args.contributing || !args.actionsFile) {
    console.error(
      "incident-postmortem: --incident, --root-cause, --contributing and --actions are required",
    );
    return 2;
  }
  try {
    const incidentText = readFileSync(args.incident, "utf8");
    const actions = JSON.parse(readFileSync(args.actionsFile, "utf8"));
    const { meta, body } = parseFrontMatter(incidentText);
    const templatePath = join(dirname(args.incident), "POSTMORTEM_TEMPLATE.md");
    const templateText = readFileSync(templatePath, "utf8");
    const postmortem = generatePostmortem({
      incidentText,
      rootCause: args.rootCause,
      contributingFactors: args.contributing,
      actions,
      generatedAt: args.now,
      templateText,
    });
    const postmortemPath = join(dirname(args.incident), `${meta.id}-postmortem.md`);
    writeFileSync(postmortemPath, postmortem);
    const updatedMeta = { ...meta, postmortem: `${meta.id}-postmortem.md` };
    writeFileSync(args.incident, serializeRecord(updatedMeta, body));
    if (args.close) {
      closeIncident({
        root: join(dirname(args.incident), "../.."),
        incidentPath: args.incident,
        postmortemPath,
        now: args.now,
      });
    }
    console.log(
      `incident-postmortem: wrote ${postmortemPath}${args.close ? ` and closed ${meta.id}` : ""}`,
    );
    return 0;
  } catch (error) {
    console.error(`incident-postmortem: ${error.message}`);
    return 1;
  }
}

process.exitCode = main();
