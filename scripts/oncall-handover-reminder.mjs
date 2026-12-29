#!/usr/bin/env node
// Generates and optionally posts the Monday on-call handover reminder (issue #662).
// Recipients: outgoing primary and secondary, incoming primary and secondary and the channel.
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import {
  buildHandoverReminder,
  sendHandoverReminder,
} from "./lib/oncall-rotation.mjs";

const ROOT = resolve(import.meta.dirname, "..");
const CONFIG = resolve(ROOT, "infra/oncall/rotation.json");

function parseArgs(argv) {
  const args = { date: new Date().toISOString().slice(0, 10), format: "markdown", output: "" };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--date") args.date = argv[++index];
    else if (arg === "--week-start") args.date = argv[++index];
    else if (arg === "--format") args.format = argv[++index];
    else if (arg === "--output") args.output = argv[++index];
    else {
      console.error(`oncall-handover: unknown option ${arg}`);
      process.exit(2);
    }
  }
  if (!["markdown", "json"].includes(args.format)) {
    console.error("oncall-handover: --format must be markdown or json");
    process.exit(2);
  }
  return args;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const config = JSON.parse(readFileSync(CONFIG, "utf8"));
  const reminder = buildHandoverReminder(config, args.date);
  const rendered =
    args.format === "json"
      ? `${JSON.stringify(reminder, null, 2)}\n`
      : `# ${reminder.subject}\n\n${reminder.body}\n\nRecipients: ${reminder.recipients.join(", ")}\n`;
  if (args.output) {
    writeFileSync(args.output, rendered);
  } else {
    process.stdout.write(rendered);
  }
  if (args.format === "json") {
    const url = process.env.ONCALL_REMINDER_WEBHOOK_URL;
    if (url) {
      await sendHandoverReminder(reminder, { webhookUrl: url });
      console.log(`oncall-handover: reminder posted to the configured channel webhook for ${reminder.week_start}`);
    } else {
      console.log(
        `oncall-handover: generated reminder for ${reminder.week_start}; ONCALL_REMINDER_WEBHOOK_URL is not set, using the documented channel fallback`,
      );
    }
  }
}

main().catch((error) => {
  console.error(`oncall-handover: ${error.message}`);
  process.exitCode = 1;
});
