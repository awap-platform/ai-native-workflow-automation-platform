// Incident automation tests (issue #663): opening, dedupe, timeline, postmortem, closure, overdue
// detection, template links, credential patterns and CLI behaviour.
import assert from "node:assert/strict";
import {
  cpSync,
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";

import {
  addBusinessDays,
  appendTimelineEvent,
  checkIncidents,
  closeIncident,
  deadlinesFor,
  generatePostmortem,
  openIncident,
  parseFrontMatter,
  serializeRecord,
  validateIncidentRecord,
  validatePostmortem,
} from "../lib/incident-automation.mjs";

const ROOT = resolve(import.meta.dirname, "../..");
const NOW = "2026-12-29T10:00:00Z";
const ALERT = {
  alertname: "AwapSloAvailabilityBurnRateFast",
  severity: "critical",
  status: "firing",
  fingerprint: "abc123",
  generatorURL: "https://prometheus.example.com/graph?g0.expr=up",
  labels: { service: "backend", severity: "critical" },
};

function workspace() {
  const dir = mkdtempSync(join(tmpdir(), "incidents-"));
  cpSync(resolve(ROOT, "docs/incidents"), join(dir, "docs/incidents"), { recursive: true });
  return dir;
}

function open(alert = ALERT, overrides = {}) {
  const root = workspace();
  const result = openIncident({ root, alert, now: NOW, owner: "primary-a", ...overrides });
  return { root, ...result };
}

test("incidentAutomation.test.mjs opens one record from a critical alert with alert and runbook links", () => {
  const { root, created, deduplicated, id, incidentPath, record } = open();
  try {
    assert.equal(created, true);
    assert.equal(deduplicated, false);
    assert.equal(id, "INC-2026-001");
    assert.equal(incidentPath, join(root, "docs/incidents/INC-2026-001.md"));
    assert.match(record, /alert_link: https:\/\/prometheus\.example\.com\/graph\?g0\.expr=up/);
    assert.match(record, /runbook_link: .*operations-runbook\.md#o15--on-call-incident-response-and-dr/);
    assert.match(record, /alert_fingerprint: sha256:abc123/);
    assert.match(record, /## Timeline/);
    assert.match(record, /OPENED \| Critical alert AwapSloAvailabilityBurnRateFast opened this incident/);
    assert.deepEqual(validateIncidentRecord(record, { now: NOW, incidentsDir: join(root, "docs/incidents") }), []);
    assert.deepEqual(checkIncidents({ root, now: NOW }).violations, []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs deduplicates identical alerts within the window and opens a new record for a new fingerprint", () => {
  const root = workspace();
  try {
    const first = openIncident({ root, alert: ALERT, now: NOW, owner: "primary-a" });
    const repeated = openIncident({ root, alert: ALERT, now: "2026-12-29T11:00:00Z", owner: "primary-a" });
    assert.equal(first.created, true);
    assert.equal(repeated.created, false);
    assert.equal(repeated.deduplicated, true);
    assert.equal(repeated.incidentPath, first.incidentPath);
    const other = openIncident({
      root,
      alert: { ...ALERT, fingerprint: "different" },
      now: NOW,
      owner: "primary-a",
    });
    assert.equal(other.created, true);
    assert.equal(other.id, "INC-2026-002");
    const afterWindow = openIncident({
      root,
      alert: ALERT,
      now: "2026-12-30T12:00:00Z",
      owner: "primary-a",
    });
    assert.equal(afterWindow.created, true);
    assert.equal(afterWindow.id, "INC-2026-003");
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs handles a missing or invalid alert payload with a clear error", () => {
  const root = workspace();
  try {
    assert.throws(() => openIncident({ root, alert: undefined, now: NOW }), /alert payload is required/);
    assert.throws(() => openIncident({ root, alert: {}, now: NOW }), /alert payload is required/);
    assert.throws(() => openIncident({ root, alert: {}, now: NOW, owner: "primary-a" }), /alert payload is required/);
    assert.throws(
      () => openIncident({ root, alert: { severity: "critical", fingerprint: "x" }, now: NOW }),
      /missing alertname/,
    );
    assert.throws(
      () => openIncident({ root, alert: { ...ALERT, severity: "warning" }, now: NOW }),
      /only critical alerts open incidents/,
    );
    assert.throws(() => openIncident({ root, now: NOW }), /alert payload is required/);
    assert.throws(
      () => openIncident({ root, alert: ALERT, now: NOW, owner: " " }),
      /owner is required/,
    );
    assert.throws(
      () => openIncident({ root, alert: ALERT, now: NOW, classification: "NOPE" }),
      /invalid classification/,
    );
    assert.throws(
      () => openIncident({ root, alert: { ...ALERT, operationalSeverity: "SEV9" }, now: NOW }),
      /invalid operational severity/,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs appends timeline events and rejects credential-like event text", () => {
  const { root, record } = open();
  try {
    const updated = appendTimelineEvent(record, {
      at: "2026-12-29T10:05:00Z",
      type: "UPDATE",
      message: "Rolled back the canary and confirmed error ratio recovered.",
    });
    assert.match(updated, /2026-12-29T10:05:00Z \| UPDATE \| Rolled back/);
    assert.deepEqual(validateIncidentRecord(updated, { now: NOW, incidentsDir: join(root, "docs/incidents") }), []);
    assert.throws(
      () => appendTimelineEvent(updated, { at: NOW, type: "UPDATE", message: "password=supersecret123" }),
      /credential pattern/,
    );
    assert.throws(() => appendTimelineEvent(updated, { at: "2026-12-29", type: "UPDATE", message: "x" }), /timestamp/);
    assert.throws(() => appendTimelineEvent(updated, { at: NOW, type: "lower", message: "x" }), /uppercase/);
    assert.throws(() => appendTimelineEvent(updated, { at: NOW, type: "UPDATE", message: " " }), /message is required/);
    assert.throws(() => appendTimelineEvent("---\nid: INC-2026-001\n---\n# no timeline\n", { at: NOW, type: "UPDATE", message: "x" }), /missing the Timeline/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs generates a postmortem with timeline, root cause and corrective actions", () => {
  const { root, record } = open();
  try {
    const withEvent = appendTimelineEvent(record, {
      at: "2026-12-29T10:20:00Z",
      type: "MITIGATED",
      message: "Canary rolled back.",
    });
    const actions = [
      { action: "Add a burn-rate guard to the canary gate", owner: "engineering-lead", due: "2027-01-15", status: "OPEN" },
      { action: "Retest the paging path", owner: "primary-a", due: "2027-01-05", status: "DONE" },
    ];
    const postmortem = generatePostmortem({
      incidentText: withEvent,
      rootCause: "A canary deploy regressed backend HTTP availability.",
      contributingFactors: "The canary gate did not evaluate the multi-window burn rate.",
      actions,
      generatedAt: "2026-12-30T09:00:00Z",
    });
    assert.match(postmortem, /## Timeline/);
    assert.match(postmortem, /Canary rolled back/);
    assert.match(postmortem, /## Root Cause\n\nA canary deploy regressed/);
    assert.match(postmortem, /## Contributing Factors/);
    assert.match(postmortem, /\| Add a burn-rate guard to the canary gate \| engineering-lead \| 2027-01-15 \| OPEN \|/);
    assert.deepEqual(validatePostmortem(postmortem), []);
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "x",
          contributingFactors: "y",
          actions: [],
        }),
      /at least one corrective action/,
    );
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "x",
          contributingFactors: "y",
          actions: [{ action: "Do it", owner: "", due: "2027-01-01" }],
        }),
      /requires an action and an owner/,
    );
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "x",
          contributingFactors: "y",
          actions: [{ action: "Do it", owner: "primary-a", due: "soon" }],
        }),
      /due date/,
    );
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "x",
          contributingFactors: "y",
          actions: [{ action: "Do it", owner: "primary-a", due: "2027-01-01", status: "NOPE" }],
        }),
      /invalid status/,
    );
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "TBD",
          contributingFactors: "y",
          actions,
        }),
      /root cause/,
    );
    assert.throws(
      () =>
        generatePostmortem({
          incidentText: withEvent,
          rootCause: "x",
          contributingFactors: " ",
          actions,
        }),
      /contributing factors/,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs rejects postmortems without corrective actions, owners or required sections", () => {
  const base = `# Incident postmortem\n\n## Impact\n\nTenant workflow outage.\n\n## Timeline\n\n- 2026-12-29T10:00:00Z | OPENED | Critical alert opened this incident.\n\n## Root Cause\n\nCanary regression.\n\n## Contributing Factors\n\nNo burn-rate guard.\n\n## Corrective Actions\n\n| Action | Owner | Due | Status |\n|---|---|---|---|\n| Add guard | engineering-lead | 2027-01-15 | OPEN |\n`;
  assert.deepEqual(validatePostmortem(base), []);
  assert.match(validatePostmortem(base.replace(/\| Action[\s\S]*/, "")).join("\n"), /corrective actions table/);
  assert.match(validatePostmortem(base.replace("engineering-lead", "TBD")).join("\n"), /no owner/);
  assert.match(validatePostmortem(base.replace("Add guard", "TBD")).join("\n"), /has no action/);
  assert.match(validatePostmortem(base.replace("2027-01-15", "soon")).join("\n"), /due date/);
  assert.match(validatePostmortem(base.replace("| OPEN |", "| BOGUS |")).join("\n"), /invalid status/);
  assert.match(validatePostmortem(base.replace("## Root Cause\n\nCanary regression.", "## Root Cause\n\nTBD")).join("\n"), /root cause/);
  assert.match(validatePostmortem(base.replace("## Contributing Factors\n\nNo burn-rate guard.", "## Contributing Factors\n\nTBD")).join("\n"), /contributing factors/);
  assert.match(validatePostmortem(base.replace("Canary regression.", "password=supersecret123")).join("\n"), /credential pattern/);
  assert.match(validatePostmortem(base.replace(/## Timeline[\s\S]*?## Root Cause/, "## Root Cause")).join("\n"), /Timeline|timeline/);
  assert.match(validatePostmortem(base.replace("## Impact", "## Missing")).join("\n"), /missing section Impact/);
});

test("incidentAutomation.test.mjs closes Sev1 only with a valid postmortem and allows Sev3 lightweight closure", () => {
  const sev1 = open();
  try {
    assert.throws(
      () => closeIncident({ root: sev1.root, incidentPath: sev1.incidentPath, now: "2026-12-30T12:00:00Z" }),
      /postmortem is required before closure/,
    );
    const postmortem = generatePostmortem({
      incidentText: sev1.record,
      rootCause: "Canary regression",
      contributingFactors: "Missing burn-rate gate",
      actions: [{ action: "Add guard", owner: "engineering-lead", due: "2027-01-15" }],
      generatedAt: "2026-12-30T09:00:00Z",
    });
    const postmortemPath = join(sev1.root, "docs/incidents/INC-2026-001-postmortem.md");
    writeFileSync(postmortemPath, postmortem);
    const closed = closeIncident({
      root: sev1.root,
      incidentPath: sev1.incidentPath,
      postmortemPath,
      now: "2026-12-30T12:00:00Z",
    });
    assert.equal(closed.meta.status, "CLOSED");
    assert.equal(closed.meta.postmortem, "INC-2026-001-postmortem.md");
    assert.equal(closed.meta.closed_at, "2026-12-30T12:00:00Z");
    assert.deepEqual(checkIncidents({ root: sev1.root, now: "2026-12-30T12:00:00Z" }).violations, []);
    const again = closeIncident({
      root: sev1.root,
      incidentPath: sev1.incidentPath,
      postmortemPath,
      now: "2026-12-31T12:00:00Z",
    });
    assert.equal(again.alreadyClosed, true);
  } finally {
    rmSync(sev1.root, { recursive: true, force: true });
  }

  const sev3 = open({ ...ALERT, fingerprint: "sev3", operationalSeverity: "SEV3" }, {
    classification: "SINGLE_TENANT_INCONVENIENCE",
  });
  try {
    assert.equal(sev3.severity, "SEV3");
    assert.doesNotMatch(sev3.record, /postmortem_due:/);
    const closed = closeIncident({
      root: sev3.root,
      incidentPath: sev3.incidentPath,
      now: "2026-12-29T12:00:00Z",
    });
    assert.equal(closed.meta.status, "CLOSED");
    assert.deepEqual(checkIncidents({ root: sev3.root, now: "2026-12-29T12:00:00Z" }).violations, []);
  } finally {
    rmSync(sev3.root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs validates owners, due dates, severity and template links", () => {
  const { root, record } = open();
  try {
    const missingOwner = record.replace(/owner: primary-a\n/, "owner:\n");
    assert.match(validateIncidentRecord(missingOwner, { now: NOW }).join("\n"), /missing required field owner|has no owner/);
    const badSeverity = record.replace("severity: SEV1\n", "severity: SEV9\n");
    assert.match(validateIncidentRecord(badSeverity, { now: NOW }).join("\n"), /invalid severity/);
    const badStatus = record.replace("status: OPEN\n", "status: BOGUS\n");
    assert.match(validateIncidentRecord(badStatus, { now: NOW }).join("\n"), /invalid status/);
    const noDue = record.replace(/response_due: .*\n/, "");
    assert.match(validateIncidentRecord(noDue, { now: NOW }).join("\n"), /missing required field response_due|missing response_due/);
    const badDue = record.replace(/resolution_due: .*\n/, `resolution_due: ${NOW}\n`);
    assert.match(validateIncidentRecord(badDue, { now: NOW }).join("\n"), /resolution due date must be after/);
    const badTimeline = record.replace(/- 2026-12-29T10:00:00Z \| OPENED \| .*/, "- not-a-timestamp | OPENED | x");
    assert.match(validateIncidentRecord(badTimeline, { now: NOW }).join("\n"), /invalid timestamp/);
    const credential = record.replace(/## Impact\n\n/, "## Impact\n\npassword=supersecret123\n\n");
    assert.match(validateIncidentRecord(credential, { now: NOW }).join("\n"), /credential pattern/);
    const personalOwner = record.replace("owner: primary-a", "owner: oncall@example.com");
    assert.match(validateIncidentRecord(personalOwner, { now: NOW }).join("\n"), /role alias/);
    const brokenFrontMatter = validateIncidentRecord("no front matter", { now: NOW });
    assert.match(brokenFrontMatter.join("\n"), /missing YAML front matter/);
    const deadTemplate = checkIncidents({ root, now: NOW, templatePath: join(root, "missing-template.md") });
    assert.match(deadTemplate.violations.join("\n"), /incident template link is dead/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs flags an overdue Sev1 postmortem after 5 business days", () => {
  assert.equal(addBusinessDays("2026-12-28T10:00:00Z", 5), "2027-01-04T10:00:00Z");
  assert.equal(deadlinesFor("SEV1", "2026-12-28T10:00:00Z").postmortem_due, "2027-01-04T10:00:00Z");
  assert.equal(deadlinesFor("SEV2", "2026-12-28T10:00:00Z").response_due, "2026-12-28T11:00:00Z");
  assert.equal(deadlinesFor("SEV3", "2026-12-28T10:00:00Z").postmortem_due, null);
  assert.throws(() => deadlinesFor("SEV9", NOW), /invalid severity/);
  const { root } = open(ALERT, {});
  try {
    const onTime = checkIncidents({ root, now: "2027-01-04T10:00:00Z" });
    assert.deepEqual(onTime.violations, []);
    const overdue = checkIncidents({ root, now: "2027-01-06T00:00:00Z" });
    assert.match(overdue.violations.join("\n"), /overdue postmortem for INC-2026-001/);
    const recordPath = join(root, "docs/incidents/INC-2026-001.md");
    const postmortem = generatePostmortem({
      incidentText: readFileSync(recordPath, "utf8"),
      rootCause: "Canary regression",
      contributingFactors: "Missing gate",
      actions: [{ action: "Add guard", owner: "engineering-lead", due: "2027-01-15" }],
      generatedAt: "2027-01-05T09:00:00Z",
    });
    writeFileSync(join(root, "docs/incidents/INC-2026-001-postmortem.md"), postmortem);
    const { meta, body } = parseFrontMatter(readFileSync(recordPath, "utf8"));
    writeFileSync(
      recordPath,
      serializeRecord({ ...meta, postmortem: "INC-2026-001-postmortem.md" }, body),
    );
    assert.deepEqual(checkIncidents({ root, now: "2027-01-05T09:00:00Z" }).violations, []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs checks README template links, cross-link #630 and the committed state", () => {
  const current = checkIncidents({ root: ROOT, now: NOW });
  assert.deepEqual(current.violations, []);
  assert.ok(current.records >= 0);
  const root = workspace();
  try {
    const readmePath = join(root, "docs/incidents/README.md");
    writeFileSync(readmePath, readFileSync(readmePath, "utf8").replace("](TEMPLATE.md)", "(TEMPLATE.md)"));
    assert.match(checkIncidents({ root, now: NOW }).violations.join("\n"), /missing the TEMPLATE.md link/);
    writeFileSync(readmePath, readFileSync(resolve(ROOT, "docs/incidents/README.md"), "utf8").replace("#630", "#000"));
    assert.match(checkIncidents({ root, now: NOW }).violations.join("\n"), /cross-link the product incident model issue #630/);
    const templatePath = join(root, "docs/incidents/TEMPLATE.md");
    writeFileSync(templatePath, `${readFileSync(templatePath, "utf8")}\npassword=supersecret123\n`);
    assert.match(checkIncidents({ root, now: NOW }).violations.join("\n"), /incident template contains a credential pattern/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
  assert.match(readFileSync(resolve(ROOT, "docs/incidents/README.md"), "utf8"), /#630/);
});

test("incidentAutomation.test.mjs CLI opens, updates, generates a postmortem, closes and checks records", () => {
  const root = workspace();
  try {
    const alertFile = join(root, "alert.json");
    writeFileSync(alertFile, JSON.stringify(ALERT));
    const opened = spawnSync(
      process.execPath,
      ["scripts/incident-open.mjs", "--alert-file", alertFile, "--root", root, "--now", NOW, "--owner", "primary-a"],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(opened.status, 0, opened.stderr);
    assert.match(opened.stdout, /incident-open: opened INC-2026-001/);
    const incidentPath = join(root, "docs/incidents/INC-2026-001.md");
    const deduped = spawnSync(
      process.execPath,
      ["scripts/incident-open.mjs", "--alert-file", alertFile, "--root", root, "--now", "2026-12-29T11:00:00Z"],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(deduped.status, 0, deduped.stderr);
    assert.match(deduped.stdout, /deduplicated alert .* to existing INC-2026-001/);
    const event = spawnSync(
      process.execPath,
      [
        "scripts/incident-event.mjs",
        "--incident",
        incidentPath,
        "--type",
        "UPDATE",
        "--message",
        "Rollback complete",
        "--at",
        "2026-12-29T10:30:00Z",
      ],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(event.status, 0, event.stderr);
    const actionsFile = join(root, "actions.json");
    writeFileSync(
      actionsFile,
      JSON.stringify([{ action: "Add canary guard", owner: "engineering-lead", due: "2027-01-15", status: "OPEN" }]),
    );
    const postmortem = spawnSync(
      process.execPath,
      [
        "scripts/incident-postmortem.mjs",
        "--incident",
        incidentPath,
        "--root-cause",
        "Canary regression",
        "--contributing",
        "Missing burn-rate guard",
        "--actions",
        actionsFile,
        "--close",
        "--now",
        "2026-12-30T12:00:00Z",
      ],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(postmortem.status, 0, postmortem.stderr);
    assert.match(postmortem.stdout, /wrote .*INC-2026-001-postmortem\.md and closed INC-2026-001/);
    assert.match(readFileSync(incidentPath, "utf8"), /status: CLOSED/);
    const checked = spawnSync(
      process.execPath,
      ["scripts/check-incidents.mjs", "--root", root, "--now", "2026-12-30T12:00:00Z"],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(checked.status, 0, checked.stderr);
    assert.match(checked.stdout, /1 record\(s\) validated/);
    const failure = spawnSync(
      process.execPath,
      ["scripts/check-incidents.mjs", "--root", root, "--now", "2026-12-30T12:00:00Z", "--template", join(root, "gone.md")],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(failure.status, 1);
    const badAlert = spawnSync(
      process.execPath,
      ["scripts/incident-open.mjs", "--alert-file", join(root, "missing.json"), "--root", root],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(badAlert.status, 1);
    const missingOption = spawnSync(process.execPath, ["scripts/incident-open.mjs"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(missingOption.status, 2);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("incidentAutomation.test.mjs tabletop drill runs SEV1, SEV2 and SEV3 lifecycles in temporary fixtures", () => {
  for (const severity of ["SEV1", "SEV2"]) {
    const opened = open({ ...ALERT, fingerprint: `drill-${severity}`, operationalSeverity: severity });
    try {
      const updated = appendTimelineEvent(opened.record, {
        at: "2026-12-29T10:05:00Z",
        type: "UPDATE",
        message: "Mitigation applied and error budget recovering.",
      });
      writeFileSync(opened.incidentPath, updated);
      assert.throws(
        () =>
          closeIncident({
            root: opened.root,
            incidentPath: opened.incidentPath,
            now: "2026-12-30T12:00:00Z",
          }),
        /postmortem is required before closure/,
      );
      const badPostmortemPath = join(
        opened.root,
        `docs/incidents/${opened.id}-postmortem.md`,
      );
      writeFileSync(badPostmortemPath, "---\nid: X\n---\n## Impact\n\nIncomplete\n");
      assert.throws(
        () =>
          closeIncident({
            root: opened.root,
            incidentPath: opened.incidentPath,
            postmortemPath: badPostmortemPath,
            now: "2026-12-30T12:00:00Z",
          }),
        /postmortem is invalid/,
      );
      const overdue = checkIncidents({ root: opened.root, now: "2027-01-20T00:00:00Z" });
      assert.match(overdue.violations.join("\n"), /overdue postmortem/);

      const valid = generatePostmortem({
        incidentText: readFileSync(opened.incidentPath, "utf8"),
        rootCause: "Canary regression",
        contributingFactors: "Missing guard",
        actions: [{ action: "Add guard", owner: "engineering-lead", due: "2027-01-15" }],
        generatedAt: "2026-12-30T09:00:00Z",
      });
      const postmortemPath = join(opened.root, `docs/incidents/${opened.id}-postmortem.md`);
      writeFileSync(postmortemPath, valid);
      const closed = closeIncident({
        root: opened.root,
        incidentPath: opened.incidentPath,
        postmortemPath,
        now: "2026-12-30T12:00:00Z",
      });
      assert.equal(closed.meta.status, "CLOSED");
      assert.deepEqual(checkIncidents({ root: opened.root, now: "2026-12-30T12:00:00Z" }).violations, []);
    } finally {
      rmSync(opened.root, { recursive: true, force: true });
    }
  }

  const sev3 = open(
    { ...ALERT, fingerprint: "drill-sev3", operationalSeverity: "SEV3" },
    { classification: "SINGLE_TENANT_INCONVENIENCE" },
  );
  try {
    const updated = appendTimelineEvent(sev3.record, {
      at: "2026-12-29T10:05:00Z",
      type: "UPDATE",
      message: "Single tenant recovered after retry.",
    });
    writeFileSync(sev3.incidentPath, updated);
    const closed = closeIncident({
      root: sev3.root,
      incidentPath: sev3.incidentPath,
      now: "2026-12-29T12:00:00Z",
    });
    assert.equal(closed.meta.status, "CLOSED");
    assert.deepEqual(checkIncidents({ root: sev3.root, now: "2026-12-29T12:00:00Z" }).violations, []);
  } finally {
    rmSync(sev3.root, { recursive: true, force: true });
  }

  const committed = readdirSync(resolve(ROOT, "docs/incidents")).filter((name) => /^INC-/.test(name));
  assert.deepEqual(committed, []);
});

test("incidentAutomation.test.mjs rejects personal contact data and malformed CLI input", () => {
  const { root, record } = open();
  try {
    assert.throws(
      () => appendTimelineEvent(record, { at: NOW, type: "UPDATE", message: "contact oncall@example.com" }),
      /personal contact data/,
    );
    assert.throws(
      () => appendTimelineEvent(record, { at: NOW, type: "UPDATE", message: "phone: +90 555 111 22 33" }),
      /personal contact data/,
    );
    assert.throws(
      () => openIncident({ root, alert: ALERT, now: NOW, owner: "oncall@example.com" }),
      /personal contact data/,
    );
    const withEmail = record.replace("## Impact\n\n", "## Impact\n\nContact: oncall@example.com\n\n");
    assert.match(validateIncidentRecord(withEmail, { now: NOW }).join("\n"), /contains personal contact data/);
    const withPhone = record.replace("## Impact\n\n", "## Impact\n\nphone: +90 555 111 22 33\n\n");
    assert.match(validateIncidentRecord(withPhone, { now: NOW }).join("\n"), /contains personal contact data/);
    const postmortemWithContact = generatePostmortem({
      incidentText: record,
      rootCause: "Regression",
      contributingFactors: "Missing gate",
      actions: [{ action: "Add guard", owner: "engineering-lead", due: "2027-01-15" }],
      generatedAt: "2026-12-30T09:00:00Z",
    }).replace("## Impact\n\n", "## Impact\n\nReach owner at oncall@example.com\n\n");
    assert.match(validatePostmortem(postmortemWithContact).join("\n"), /personal contact data/);

    const malformed = join(root, "malformed-alert.json");
    writeFileSync(malformed, "{bad");
    const malformedRun = spawnSync(
      process.execPath,
      ["scripts/incident-open.mjs", "--alert-file", malformed, "--root", root],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(malformedRun.status, 1);
    assert.match(malformedRun.stderr, /cannot read alert payload/);
    const badSeverity = join(root, "severity-alert.json");
    writeFileSync(badSeverity, JSON.stringify({ ...ALERT, operationalSeverity: "SEV9" }));
    const severityRun = spawnSync(
      process.execPath,
      ["scripts/incident-open.mjs", "--alert-file", badSeverity, "--root", root, "--now", NOW],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(severityRun.status, 1);
    assert.match(severityRun.stderr, /invalid operational severity/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
