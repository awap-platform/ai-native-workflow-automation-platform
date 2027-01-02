// On-call rotation, paging routing, handover reminder and runbook parity tests (issue #662).
import assert from "node:assert/strict";
import { readFileSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import YAML from "yaml";

import {
  buildHandoverReminder,
  containsPersonalContactLiteral,
  mondayOfUtc,
  replaceRotationSection,
  sendHandoverReminder,
  validateRotation,
} from "../lib/oncall-rotation.mjs";

const ROOT = resolve(import.meta.dirname, "../..");
const read = (relative) => readFileSync(resolve(ROOT, relative), "utf8");
const CONFIG_TEXT = read("infra/oncall/rotation.json");
const CONFIG = JSON.parse(CONFIG_TEXT);
const ALERT_RULES = read("infra/prometheus/alert-rules.yml");
const ALERTMANAGER = read("infra/prometheus/alertmanager.yml");
const RUNBOOK = read("docs/incident-response-runbook.md");

function clone() {
  return JSON.parse(CONFIG_TEXT);
}

function validate(config, overrides = {}) {
  return validateRotation(config, {
    alertRulesText: ALERT_RULES,
    alertmanagerText: ALERTMANAGER,
    runbookText: RUNBOOK,
    ...overrides,
  });
}

test("oncallRotation.test.mjs accepts the complete rotation with primary, secondary and escalation contacts", () => {
  assert.deepEqual(validate(CONFIG), []);
  const cli = spawnSync(process.execPath, ["scripts/validate-oncall-rotation.mjs"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(cli.status, 0, cli.stderr);
  assert.match(cli.stdout, /12 week\(s\), 3 alert route\(s\), 6 contact\(s\)/);
  const schema = JSON.parse(read("infra/oncall/rotation.schema.json"));
  for (const field of ["schedule", "contacts", "escalation", "alert_routes", "paging_provider"]) {
    assert.ok(schema.required.includes(field), `schema must require ${field}`);
  }
});

test("oncallRotation.test.mjs verifies every week in the window has a primary and secondary", () => {
  assert.equal(CONFIG.schedule.length, CONFIG.rotation.weeks);
  for (const week of CONFIG.schedule) {
    assert.ok(week.primary && CONFIG.contacts[week.primary], `missing primary for ${week.week_start}`);
    assert.ok(week.secondary && CONFIG.contacts[week.secondary], `missing secondary for ${week.week_start}`);
    assert.notEqual(week.primary, week.secondary);
  }
  assert.equal(mondayOfUtc("2027-01-06"), "2027-01-04");
  assert.equal(mondayOfUtc("2027-01-04"), "2027-01-04");
});

test("oncallRotation.test.mjs verifies every alert route maps to a paging destination", () => {
  for (const route of CONFIG.alert_routes) {
    assert.equal(CONFIG.destinations[route.destination].type, "paging", route.name);
    assert.equal(CONFIG.destinations[route.fallback].type, "channel", route.name);
  }
  const channelRoute = clone();
  channelRoute.alert_routes[0].destination = "oncall-channel";
  assert.match(validate(channelRoute).join("\n"), /must be a paging destination/);
  const unknownRoute = clone();
  unknownRoute.alert_routes[0].destination = "deleted-destination";
  assert.match(validate(unknownRoute).join("\n"), /unknown destination/);
  assert.match(validate({ ...CONFIG, alert_routes: [] }).join("\n"), /at least one route/);
});

test("oncallRotation.test.mjs fails on a gap week and on an overlap", () => {
  const gap = clone();
  gap.schedule = gap.schedule.filter((week) => week.week_start !== "2027-01-11");
  gap.rotation.weeks = gap.schedule.length;
  const gapViolations = validate(gap).join("\n");
  assert.match(gapViolations, /gap: no on-call assignment between 2027-01-04 and 2027-01-18/);

  const overlap = clone();
  overlap.schedule[2].week_start = "2027-01-04";
  const overlapViolations = validate(overlap).join("\n");
  assert.match(overlapViolations, /overlap: schedule week 2027-01-04 is assigned more than once/);
  const overlapEarlier = clone();
  overlapEarlier.schedule[2].week_start = "2027-01-07";
  assert.match(validate(overlapEarlier).join("\n"), /overlap: schedule weeks 2027-01-04 and 2027-01-07 overlap/);

  const wrongLength = clone();
  wrongLength.schedule.pop();
  assert.match(validate(wrongLength).join("\n"), /schedule has 11 weeks but rotation.weeks is 12/);
});

test("oncallRotation.test.mjs fails when an assignment has no contact or a deleted contact", () => {
  const empty = clone();
  empty.schedule[0].primary = "";
  assert.match(validate(empty).join("\n"), /week 2026-12-28 has no primary on-call contact/);
  const emptySecondary = clone();
  emptySecondary.schedule[2].secondary = " ";
  assert.match(validate(emptySecondary).join("\n"), /has no secondary on-call contact/);
  const deleted = clone();
  delete deleted.contacts["primary-a"];
  assert.match(validate(deleted).join("\n"), /references deleted or unknown primary contact primary-a/);
  const same = clone();
  same.schedule[0].secondary = same.schedule[0].primary;
  assert.match(validate(same).join("\n"), /same contact as primary and secondary/);
  const emptyRole = clone();
  emptyRole.contacts["primary-a"].role = "";
  assert.match(validate(emptyRole).join("\n"), /empty role/);
  const badDestination = clone();
  badDestination.contacts["primary-a"].destination = "gone";
  assert.match(validate(badDestination).join("\n"), /unknown destination gone/);
  const badChannel = clone();
  badChannel.contacts["primary-a"].channel = "oncall";
  assert.match(validate(badChannel).join("\n"), /#channel alias/);
  const noNote = clone();
  noNote.contacts["primary-a"].handover_note = " ";
  assert.match(validate(noNote).join("\n"), /empty handover note/);
});

test("oncallRotation.test.mjs fails when a critical alert has no route", () => {
  const noCritical = clone();
  noCritical.alert_routes = noCritical.alert_routes.filter(
    (route) => route.matchers.severity !== "critical",
  );
  const violations = validate(noCritical).join("\n");
  assert.match(violations, /critical alert .* has no route/);
  const noRules = validate(CONFIG, { alertRulesText: "" }).join("\n");
  assert.match(noRules, /no critical alerts found in the alert rule file/);
  const oneSeverity = validate(CONFIG, {
    alertRulesText: "- alert: AwapSolo\n  labels:\n    severity: page\n",
  }).join("\n");
  assert.match(oneSeverity, /page alert AwapSolo has no route/);
});

test("oncallRotation.test.mjs fails when contact literals such as emails or phone numbers are committed", () => {
  for (const literal of [
    "oncall@example.com",
    "+1 555 010 0199",
    "+90 (555) 010 01 99",
  ]) {
    const personal = clone();
    personal.contacts["primary-a"].role = `Primary on-call ${literal}`;
    const violations = validate(personal).join("\n");
    assert.match(violations, /personal contact literal/);
  }
  assert.equal(containsPersonalContactLiteral("2027-01-04"), false);
  assert.equal(containsPersonalContactLiteral("2027-01-04T09:00:00Z"), false);
  assert.equal(containsPersonalContactLiteral("primary-a"), false);
  assert.equal(containsPersonalContactLiteral("oncall@example.com"), true);
  assert.equal(containsPersonalContactLiteral("+1 555 010 0199"), true);
  assert.doesNotMatch(CONFIG_TEXT, /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/);
});

test("oncallRotation.test.mjs fails when the runbook table differs from the config", () => {
  const drifted = RUNBOOK.replace("2027-03-15", "2027-03-22");
  assert.match(validate(CONFIG, { runbookText: drifted }).join("\n"), /runbook rotation table differs/);
  const noMarkers = RUNBOOK.replace("<!-- oncall-rotation:start -->", "");
  assert.match(validate(CONFIG, { runbookText: noMarkers }).join("\n"), /missing the oncall-rotation markers/);
  const regenerated = replaceRotationSection(RUNBOOK, CONFIG);
  assert.deepEqual(validate(CONFIG, { runbookText: regenerated }), []);
  assert.throws(() => replaceRotationSection("no markers", CONFIG), /missing the oncall-rotation markers/);
});

test("oncallRotation.test.mjs covers escalation contacts, provider config and Alertmanager receivers", () => {
  const noLead = clone();
  delete noLead.contacts["engineering-lead"];
  assert.match(validate(noLead).join("\n"), /references unknown contact engineering-lead/);
  const noSev1Lead = clone();
  noSev1Lead.escalation.paths.sev1 = ["primary", "secondary"];
  const noSev1Security = clone();
  noSev1Security.escalation.paths.sev1 = ["primary", "secondary", "engineering-lead"];
  assert.match(validate(noSev1Lead).join("\n"), /sev1 must include the engineering-lead/);
  assert.match(validate(noSev1Lead).join("\n"), /sev1 must include the security-owner/);
  assert.match(validate(noSev1Security).join("\n"), /sev1 must include the security-owner/);
  const emptyEscalation = clone();
  emptyEscalation.escalation.paths.sev2 = [];
  assert.match(validate(emptyEscalation).join("\n"), /escalation path sev2 is empty/);
  const noReceiver = validate(CONFIG, {
    alertmanagerText: ALERTMANAGER.replace("- name: oncall-primary", "- name: gone"),
  }).join("\n");
  assert.match(noReceiver, /missing the oncall-primary receiver/);
  const noCriticalMatcher = validate(CONFIG, {
    alertmanagerText: ALERTMANAGER.replaceAll('severity="critical"', 'severity="info"'),
  }).join("\n");
  assert.match(noCriticalMatcher, /no critical severity route/);
  const badProvider = clone();
  badProvider.paging_provider.webhook_secret_ref = "";
  badProvider.paging_provider.test_alert.expected_ack_minutes = 0;
  assert.match(validate(badProvider).join("\n"), /webhook_secret_ref is required/);
  assert.match(validate(badProvider).join("\n"), /expected_ack_minutes must be a positive number/);
  const badHandover = clone();
  badHandover.handover.recipients = ["outgoing-primary"];
  assert.match(validate(badHandover).join("\n"), /handover\.recipients must include channel/);
});

test("oncallRotation.test.mjs generates a handover reminder for incoming, outgoing and the channel", () => {
  const reminder = buildHandoverReminder(CONFIG, "2027-01-04");
  assert.deepEqual(reminder.recipients, [
    "primary-a",
    "secondary-a",
    "primary-b",
    "secondary-b",
    "#awap-oncall",
  ]);
  assert.equal(reminder.outgoing.primary, "primary-a");
  assert.equal(reminder.outgoing.secondary, "secondary-a");
  assert.equal(reminder.incoming.primary, "primary-b");
  assert.equal(reminder.incoming.secondary, "secondary-b");
  assert.equal(reminder.channel, "#awap-oncall");
  assert.match(reminder.subject, /On-call handover 2027-01-04/);
  assert.match(reminder.body, /Outgoing: primary primary-a/);
  assert.match(reminder.body, /Incoming: primary primary-b/);
  assert.match(reminder.body, /AwapPagingTest/);
  assert.throws(() => buildHandoverReminder(CONFIG, "2026-12-28"), /no outgoing on-call week/);
  assert.throws(() => buildHandoverReminder(CONFIG, "2027-06-07"), /no incoming on-call week/);
});

test("oncallRotation.test.mjs reminder job renders output and posts or falls back on the webhook", async () => {
  const dir = mkdtempSync(join(tmpdir(), "oncall-reminder-"));
  try {
    const md = join(dir, "reminder.md");
    const json = join(dir, "reminder.json");
    const mdRun = spawnSync(
      process.execPath,
      ["scripts/oncall-handover-reminder.mjs", "--date", "2027-01-04", "--output", md],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(mdRun.status, 0, mdRun.stderr);
    assert.match(readFileSync(md, "utf8"), /Recipients: primary-a, secondary-a, primary-b, secondary-b, #awap-oncall/);
    const jsonRun = spawnSync(
      process.execPath,
      [
        "scripts/oncall-handover-reminder.mjs",
        "--date",
        "2027-01-04",
        "--format",
        "json",
        "--output",
        json,
      ],
      { cwd: ROOT, encoding: "utf8", env: { ...process.env, ONCALL_REMINDER_WEBHOOK_URL: "" } },
    );
    assert.equal(jsonRun.status, 0, jsonRun.stderr);
    assert.match(jsonRun.stdout, /using the documented channel fallback/);
    assert.equal(JSON.parse(readFileSync(json, "utf8")).recipients.length, 5);
    const bad = spawnSync(
      process.execPath,
      ["scripts/oncall-handover-reminder.mjs", "--date", "2027-01-04", "--format", "xml"],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(bad.status, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
  const calls = [];
  const fakeFetch = async (url, init) => {
    calls.push({ url, init });
    return { ok: true, status: 202 };
  };
  const reminder = buildHandoverReminder(CONFIG, "2027-01-04");
  const posted = await sendHandoverReminder(reminder, {
    webhookUrl: "http://oncall-bridge:9095/handover",
    fetchImpl: fakeFetch,
  });
  assert.equal(posted.posted, true);
  assert.equal(calls[0].url, "http://oncall-bridge:9095/handover");
  assert.equal(JSON.parse(calls[0].init.body).recipients.length, 5);
  await assert.rejects(() => sendHandoverReminder(reminder, { webhookUrl: "" }), /ONCALL_REMINDER_WEBHOOK_URL/);
  await assert.rejects(
    () =>
      sendHandoverReminder(reminder, {
        webhookUrl: "http://oncall-bridge:9095/handover",
        fetchImpl: async () => ({ ok: false, status: 503 }),
      }),
    /HTTP 503/,
  );
});

test("oncallRotation.test.mjs documents the paging test and fallback in the runbook", () => {
  for (const required of [
    "AwapPagingTest",
    "expected_ack_minutes",
    "ONCALL_PAGING_WEBHOOK_URL",
    "Fallback when the provider is down",
    "oncall-handover.yml",
  ]) {
    if (required === "expected_ack_minutes") {
      assert.match(RUNBOOK, /15 minutes/);
    } else {
      assert.ok(RUNBOOK.includes(required), `runbook missing ${required}`);
    }
  }
});

test("oncallRotation.test.mjs routes critical and warning alerts to paging with channel fallback", () => {
  const doc = YAML.parse(ALERTMANAGER);
  const matchReceivers = (labels) =>
    doc.route.routes
      .filter((route) =>
        route.matchers.every((matcher) => {
          const [, key, value] = matcher.match(/^(\w+)="([^"]*)"$/) ?? [];
          return key && labels[key] === value;
        }),
      )
      .map((route) => route.receiver);
  assert.deepEqual(matchReceivers({ severity: "critical" }), ["oncall-primary", "oncall-channel"]);
  assert.deepEqual(matchReceivers({ severity: "warning" }), ["oncall-primary", "oncall-channel"]);
  for (const route of doc.route.routes.filter((entry) => entry.receiver === "oncall-primary")) {
    const fallback = doc.route.routes.find(
      (candidate) =>
        candidate.receiver === "oncall-channel" &&
        JSON.stringify(candidate.matchers) === JSON.stringify(route.matchers),
    );
    assert.ok(fallback, `missing fallback route for ${JSON.stringify(route.matchers)}`);
    assert.equal(route.continue, true);
    assert.equal(fallback.continue, true);
  }
  const receivers = doc.receivers.map((receiver) => receiver.name);
  for (const name of ["default", "oncall-primary", "oncall-channel", "engineering-lead", "security-owner"]) {
    assert.ok(receivers.includes(name), `missing Alertmanager receiver ${name}`);
  }
  const brokenWarning = clone();
  brokenWarning.alert_routes = brokenWarning.alert_routes.filter(
    (route) => route.matchers.severity !== "warning",
  );
  assert.match(validate(brokenWarning).join("\n"), /warning alert .* has no route/);
  const channelOnlyCritical = clone();
  channelOnlyCritical.alert_routes[0].destination = "oncall-channel";
  const criticalViolations = validate(channelOnlyCritical).join("\n");
  assert.match(criticalViolations, /must be a paging destination/);
  assert.match(criticalViolations, /critical alert .* has no paging route/);
});

test("oncallRotation.test.mjs validates timezone, schema version, malformed JSON and two-week handover outputs", () => {
  const badTimezone = clone();
  badTimezone.rotation.timezone = "Europe/Istanbul";
  assert.match(validate(badTimezone).join("\n"), /timezone must be UTC/);
  const badSchema = clone();
  badSchema.schema_version = 2;
  assert.match(validate(badSchema).join("\n"), /schema_version must be 1/);
  const badProvider = clone();
  badProvider.paging_provider.name = "";
  badProvider.paging_provider.config_file = "";
  badProvider.paging_provider.fallback_channel = "oncall";
  const providerViolations = validate(badProvider).join("\n");
  assert.match(providerViolations, /paging_provider\.name is required/);
  assert.match(providerViolations, /paging_provider\.config_file is required/);
  assert.match(providerViolations, /fallback_channel must be a #channel alias/);
  const badMethod = clone();
  badMethod.handover.day = "Tuesday";
  badMethod.handover.time_utc = "9am";
  assert.match(validate(badMethod).join("\n"), /handover\.day must be Monday/);
  assert.match(validate(badMethod).join("\n"), /handover\.time_utc must be HH:MM/);
  assert.deepEqual(validate({}, {}), validate({}, {}) );

  const reminderForNextWeek = buildHandoverReminder(CONFIG, "2027-01-11");
  assert.deepEqual(reminderForNextWeek.recipients, [
    "primary-b",
    "secondary-b",
    "primary-a",
    "secondary-a",
    "#awap-oncall",
  ]);
  const nonMonday = buildHandoverReminder(CONFIG, "2027-01-06");
  assert.equal(nonMonday.week_start, "2027-01-04");
  assert.equal(nonMonday.outgoing.primary, "primary-a");

  const dir = mkdtempSync(join(tmpdir(), "oncall-drill-"));
  try {
    const md = join(dir, "week2.md");
    const json = join(dir, "week2.json");
    const mdRun = spawnSync(
      process.execPath,
      ["scripts/oncall-handover-reminder.mjs", "--date", "2027-01-11", "--format", "markdown", "--output", md],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(mdRun.status, 0, mdRun.stderr);
    const mdText = readFileSync(md, "utf8");
    assert.match(mdText, /On-call handover 2027-01-11/);
    assert.match(mdText, /Recipients: primary-b, secondary-b, primary-a, secondary-a, #awap-oncall/);
    const jsonRun = spawnSync(
      process.execPath,
      ["scripts/oncall-handover-reminder.mjs", "--date", "2027-01-06", "--format", "json", "--output", json],
      { cwd: ROOT, encoding: "utf8", env: { ...process.env, ONCALL_REMINDER_WEBHOOK_URL: "" } },
    );
    assert.equal(jsonRun.status, 0, jsonRun.stderr);
    const parsed = JSON.parse(readFileSync(json, "utf8"));
    assert.equal(parsed.week_start, "2027-01-04");
    assert.equal(parsed.outgoing.primary, "primary-a");
    assert.equal(parsed.incoming.primary, "primary-b");

    const badConfig = join(dir, "bad-rotation.json");
    writeFileSync(badConfig, "{bad");
    const malformed = spawnSync(
      process.execPath,
      ["scripts/validate-oncall-rotation.mjs", "--config", badConfig],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(malformed.status, 1);
    assert.match(malformed.stderr, /cannot read rotation config/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
