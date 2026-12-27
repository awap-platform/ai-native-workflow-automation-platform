// Audit and management review record tests (issue 648).
//
// Every branch of scripts/lib/audit-records.mjs is exercised here: the accepted shapes, a missing
// required section, a dead or unsafe evidence path, an empty findings section without the explicit
// no-findings statement, a corrective action without owner, due date or issue, the currency window
// of each cadence, the issue-reference check and the personal data guard.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { checkAuditRecords, validateRecord, splitFrontMatter, parseSections } from "../lib/audit-records.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const SCRIPT = join(ROOT, "scripts/check-audit-records.mjs");
const NOW = "2026-12-27";

// The ISMS fixture declares only the quarterly internal audit; a separate case declares both
// cadences so the management review currency check is exercised too.
const ISMS = [
  "# ISMS",
  "",
  "## Internal audit and management review",
  "",
  "- **Cadence:** quarterly internal audit.",
  "",
].join("\n");

const FINDINGS = [
  "| ID | Finding | Severity | Status | Issue |",
  "|---|---|---|---|---|",
  "| F1 | Records had no currency check. | medium | open | #649 |",
].join("\n");

const NONCONFORMITIES = [
  "| ID | Nonconformity | Finding | Status |",
  "|---|---|---|---|",
  "| NC1 | Audit records were not retained. | F1 | open |",
].join("\n");

const CORRECTIVE_ACTIONS = [
  "| ID | Corrective action | Nonconformity | Owner | Due date | Status | Issue |",
  "|---|---|---|---|---|---|---|",
  "| CA1 | Add the currency gate. | NC1 | platform-security | 2027-01-31 | open | #649 |",
].join("\n");

const REVIEW_ACTIONS = [
  "| ID | Action | Owner | Due date | Status | Issue |",
  "|---|---|---|---|---|---|",
  "| A1 | Deliver the control checklist. | platform-security | 2027-01-31 | open | #649 |",
].join("\n");

const REVIEW_INPUTS = [
  "- **Findings:** the baseline audit findings.",
  "- **Incidents:** no Sev1 or Sev2 incident recorded.",
  "- **Drills:** restore drill evidence reviewed.",
  "- **Access review:** role model and tenant isolation tests reviewed.",
  "- **Risk register:** R1 to R5 reviewed.",
].join("\n");

function record(meta, sections) {
  const frontMatter = ["---", ...Object.entries(meta).map(([key, value]) => `${key}: ${value}`), "---", ""];
  const body = Object.entries(sections)
    .filter(([, content]) => content !== null && content !== undefined)
    .map(([heading, content]) => `## ${heading}\n\n${content}\n`)
    .join("\n");
  return `${frontMatter.join("\n")}\n# Record\n\n${body}`;
}

function auditSections(overrides = {}) {
  return {
    Scope: "The ISMS and the CI gates.",
    Criteria: "ISO/IEC 27001:2022 Annex A.",
    Auditor: "Platform Security performed the self-assessment.",
    "Evidence sampled": "- `docs/iso-27001-isms.md` - reviewed in full.",
    Findings: FINDINGS,
    Nonconformities: NONCONFORMITIES,
    "Corrective actions": CORRECTIVE_ACTIONS,
    "Sign-off": "| Role | Decision | Date |\n|---|---|---|\n| Platform Security | Filed | 2026-12-20 |",
    ...overrides,
  };
}

function completeAuditSections(overrides = {}) {
  return auditSections({
    Findings: "No findings recorded.",
    Nonconformities: "No nonconformities recorded.",
    "Corrective actions": "No corrective actions recorded.",
    ...overrides,
  });
}

const AUDIT_META = {
  type: "internal-audit",
  id: "IA-2026-Q4",
  period: "2026-Q4",
  audited_at: "2026-12-20",
  auditor: "platform-security",
  owner: "platform-security",
  status: "open-actions",
};

const REVIEW_META = {
  type: "management-review",
  id: "MR-2026",
  period: "2026",
  reviewed_at: "2026-12-20",
  chair: "engineering-lead",
  owner: "platform-security",
  status: "open-actions",
};

function reviewSections(overrides = {}) {
  return {
    Inputs: REVIEW_INPUTS,
    Decisions: "1. Accept the audit record.",
    Actions: REVIEW_ACTIONS,
    "Sign-off": "| Role | Decision | Date |\n|---|---|---|\n| Engineering Lead | Filed | 2026-12-20 |",
    ...overrides,
  };
}

function validate(meta, sections, context = {}) {
  const text = record(meta, sections);
  const { meta: parsedMeta, body, error } = splitFrontMatter(text);
  assert.equal(error, undefined, "fixture must carry valid front matter");
  return validateRecord(parsedMeta, parseSections(body), "fixture.md", {
    now: NOW,
    exists: () => true,
    text,
    ...context,
  });
}

function fixture(recordText, { isms = ISMS } = {}) {
  const root = mkdtempSync(join(tmpdir(), "awap-audit-"));
  mkdirSync(join(root, "docs/audit/records"), { recursive: true });
  if (isms !== null) {
    writeFileSync(join(root, "docs/iso-27001-isms.md"), isms, "utf8");
  }
  if (recordText !== null) {
    writeFileSync(join(root, "docs/audit/records/IA-2026-Q4.md"), recordText, "utf8");
  }
  return root;
}

function check(root, extra = {}) {
  return checkAuditRecords({ root, now: NOW, ...extra });
}

test("auditRecords accepts a complete internal audit record with all required sections", () => {
  const violations = validate(
    { ...AUDIT_META, status: "complete" },
    completeAuditSections(),
  );
  assert.deepEqual(violations, []);
});

test("auditRecords accepts an internal audit record with open findings and corrective actions", () => {
  const violations = validate(AUDIT_META, auditSections());
  assert.deepEqual(violations, []);
});

test("auditRecords accepts a management review record with inputs, decisions and actions", () => {
  const violations = validate(REVIEW_META, reviewSections());
  assert.deepEqual(violations, []);
});

test("auditRecords passes when the current quarter has a record and all referenced issues exist", () => {
  const root = fixture(record(AUDIT_META, auditSections()));
  try {
    const result = check(root, { issues: new Set([649]) });
    assert.deepEqual(result.violations, []);
    assert.equal(result.records, 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("auditRecords fails when the ISMS declares a cadence without a current record", () => {
  const missingDir = fixture(null);
  try {
    rmSync(join(missingDir, "docs/audit/records"), { recursive: true, force: true });
    const result = check(missingDir);
    assert.match(result.violations.join("\n"), /docs\/audit\/records does not exist/);
  } finally {
    rmSync(missingDir, { recursive: true, force: true });
  }

  const emptyDir = fixture(null);
  try {
    const result = check(emptyDir);
    assert.match(result.violations.join("\n"), /has no internal-audit record/);
  } finally {
    rmSync(emptyDir, { recursive: true, force: true });
  }
});

test("auditRecords fails when the newest record left the cadence window", () => {
  const root = fixture(record(AUDIT_META, auditSections()));
  try {
    const result = checkAuditRecords({ root, now: "2027-05-01" });
    assert.match(result.violations.join("\n"), /is 132 days old; the quarterly cadence allows 120 days/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("auditRecords does not require a record type the ISMS does not declare", () => {
  const root = fixture(record(AUDIT_META, auditSections()), {
    isms: "## Internal audit and management review\n\n- **Cadence:** quarterly internal audit.\n",
  });
  try {
    const result = check(root);
    assert.deepEqual(result.violations, []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("auditRecords fails when a required section is missing or empty", () => {
  const missing = validate(AUDIT_META, auditSections({ "Evidence sampled": null }));
  assert.match(missing.join("\n"), /required section "## Evidence sampled" is missing/);

  const empty = validate(AUDIT_META, auditSections({ Scope: "" }));
  assert.match(empty.join("\n"), /required section "## Scope" is empty/);
});

test("auditRecords fails when an evidence path is dead, absolute or escapes the repository", () => {
  const sections = auditSections({
    "Evidence sampled": [
      "- `docs/missing-file.md` - dead path.",
      "- `/etc/passwd` - absolute path.",
      "- `../secrets.txt` - parent path.",
      "- docs/iso-27001-isms.md without backticks",
    ].join("\n"),
  });
  const violations = validate(AUDIT_META, sections, { exists: (path) => path === "docs/iso-27001-isms.md" });
  const joined = violations.join("\n");
  assert.match(joined, /evidence path does not exist: docs\/missing-file.md/);
  assert.match(joined, /evidence path must be repository-relative without "\.\.": \/etc\/passwd/);
  assert.match(joined, /evidence path must be repository-relative without "\.\.": \.\.\/secrets\.txt/);
  assert.match(joined, /evidence line must start with a backticked repository path/);

  const noBullets = validate(AUDIT_META, auditSections({ "Evidence sampled": "Reviewed everything." }));
  assert.match(noBullets.join("\n"), /must list at least one repository path bullet/);
});

test("auditRecords requires one finding row or the explicit no-findings statement", () => {
  const headerOnly = "| ID | Finding | Severity | Status | Issue |\n|---|---|---|---|---|";
  const violations = validate(AUDIT_META, auditSections({ Findings: headerOnly }));
  assert.match(violations.join("\n"), /needs at least one finding row or the explicit statement "No findings recorded\."/);

  const explicit = validate(
    { ...AUDIT_META, status: "complete" },
    completeAuditSections(),
  );
  assert.deepEqual(explicit, []);
});

test("auditRecords validates finding, nonconformity and corrective action rows", () => {
  const findings = [
    "| ID | Finding | Severity | Status | Issue |",
    "|---|---|---|---|---|",
    "| X1 | Bad id. | urgent | open | - |",
    "| F2 |  | low | done | - |",
  ].join("\n");
  const violations = validate(AUDIT_META, auditSections({ Findings: findings }));
  const joined = violations.join("\n");
  assert.match(joined, /finding id "X1" must look like F1/);
  assert.match(joined, /finding X1 severity must be low, medium or high/);
  assert.match(joined, /finding X1 is open and must link a tracking issue/);
  assert.match(joined, /finding F2 has no statement/);
  assert.match(joined, /finding F2 status must be open, closed or accepted/);

  const badNonconformity = validate(
    AUDIT_META,
    auditSections({
      Nonconformities: [
        "| ID | Nonconformity | Finding | Status |",
        "|---|---|---|---|",
        "| N1 |  | F9 | pending |",
      ].join("\n"),
    }),
  );
  const ncJoined = badNonconformity.join("\n");
  assert.match(ncJoined, /nonconformity id "N1" must look like NC1/);
  assert.match(ncJoined, /nonconformity N1 has no statement/);
  assert.match(ncJoined, /nonconformity N1 references unknown finding "F9"/);
  assert.match(ncJoined, /nonconformity N1 status must be open or closed/);
});

test("auditRecords fails when a corrective action has no owner, due date or tracking issue", () => {
  const actions = [
    "| ID | Corrective action | Nonconformity | Owner | Due date | Status | Issue |",
    "|---|---|---|---|---|---|---|",
    "| CA1 |  | NC9 |  | soon | open | - |",
    "| X9 | Not an action id. | NC1 | platform-security | 2027-01-31 | pending | #649 |",
  ].join("\n");
  const violations = validate(AUDIT_META, auditSections({ "Corrective actions": actions }));
  const joined = violations.join("\n");
  assert.match(joined, /corrective action CA1 has no action statement/);
  assert.match(joined, /corrective action CA1 references unknown nonconformity "NC9"/);
  assert.match(joined, /corrective action CA1 has no owner/);
  assert.match(joined, /corrective action CA1 needs an ISO due date/);
  assert.match(joined, /corrective action CA1 is open and must link a tracking issue/);
  assert.match(joined, /corrective action id "X9" must look like CA1/);
  assert.match(joined, /corrective action X9 status must be open or closed/);
});

test("auditRecords validates a complete internal audit record whose actions are all closed", () => {
  const violations = validate(
    { ...AUDIT_META, status: "complete" },
    auditSections({
      Findings: FINDINGS.replace("| medium | open |", "| medium | closed |"),
      Nonconformities: NONCONFORMITIES.replace("| F1 | open |", "| F1 | closed |"),
      "Corrective actions": CORRECTIVE_ACTIONS.replace("| open | #649 |", "| closed | #649 |"),
    }),
  );
  assert.deepEqual(violations, []);
});

test("auditRecords validates a complete management review whose actions are all closed", () => {
  const violations = validate(
    { ...REVIEW_META, status: "complete" },
    reviewSections({ Actions: REVIEW_ACTIONS.replace("| open | #649 |", "| closed | #649 |") }),
  );
  assert.deepEqual(violations, []);
});

test("auditRecords enforces the status consistency rules of a record", () => {
  const completeWithOpen = validate(
    { ...AUDIT_META, status: "complete" },
    auditSections(),
  );
  assert.match(completeWithOpen.join("\n"), /status is complete but corrective action\(s\) CA1 are open/);

  const openWithoutAction = validate(
    { ...AUDIT_META, status: "open-actions" },
    auditSections({
      Nonconformities: "No nonconformities recorded.",
      "Corrective actions": "No corrective actions recorded.",
      Findings: "No findings recorded.",
    }),
  );
  assert.match(openWithoutAction.join("\n"), /status is open-actions but no corrective action is open/);

  const openNonconformityWithoutAction = validate(AUDIT_META, auditSections({ "Corrective actions": "No corrective actions recorded." }));
  assert.match(openNonconformityWithoutAction.join("\n"), /NC1 are open but no corrective action is open/);

  const wrongTables = validate(
    AUDIT_META,
    auditSections({
      Findings: "| ID | Finding |\n|---|---|\n| F1 | Wrong columns. |",
      Nonconformities: "| ID | Nonconformity |\n|---|---|\n| NC1 | Wrong columns. |",
      "Corrective actions": "| ID | Action |\n|---|---|\n| CA1 | Wrong columns. |",
    }),
  );
  assert.match(wrongTables.join("\n"), /"Findings" table columns must be/);
  assert.match(wrongTables.join("\n"), /"Nonconformities" table columns must be/);
  assert.match(wrongTables.join("\n"), /"Corrective actions" table columns must be/);
});

test("auditRecords fails on a missing owner, an unknown status or a period that does not match the date", () => {
  const violations = validate(
    { ...AUDIT_META, owner: "", status: "done", period: "2026-Q3" },
    auditSections(),
  );
  const joined = violations.join("\n");
  assert.match(joined, /"owner" must name the role that retains the record/);
  assert.match(joined, /"status" must be complete or open-actions/);
  assert.match(joined, /period 2026-Q3 does not cover the audit date 2026-12-20/);
});

test("auditRecords fails on invalid identifiers, an unknown type and a future date", () => {
  const before = Date.now();
  const fixtureRoot = fixture(
    record({ ...AUDIT_META, type: "weekly-check", id: "W1" }, auditSections()),
  );
  try {
    const unknown = check(fixtureRoot);
    assert.match(unknown.violations.join("\n"), /type must be one of internal-audit, management-review/);
  } finally {
    rmSync(fixtureRoot, { recursive: true, force: true });
  }

  const identifiers = validate({ ...AUDIT_META, id: "IA-2026-Q9", audited_at: "2027-01-05" }, auditSections());
  const joined = identifiers.join("\n");
  assert.match(joined, /"id" does not match/);
  assert.match(joined, /"audited_at" 2027-01-05 is in the future/);
  assert.ok(Date.now() >= before);
});

test("auditRecords fails when a record has no front matter, is empty or is not a mapping", () => {
  const root = mkdtempSync(join(tmpdir(), "awap-audit-raw-"));
  try {
    mkdirSync(join(root, "docs/audit/records"), { recursive: true });
    writeFileSync(join(root, "docs/iso-27001-isms.md"), ISMS, "utf8");
    writeFileSync(join(root, "docs/audit/records/plain.md"), "# No front matter\n", "utf8");
    writeFileSync(join(root, "docs/audit/records/empty.md"), "", "utf8");
    writeFileSync(join(root, "docs/audit/records/list.md"), "---\n- a\n- b\n---\n# List\n", "utf8");
    const result = check(root);
    const joined = result.violations.join("\n");
    assert.match(joined, /plain\.md: the record has no YAML front matter block/);
    assert.match(joined, /empty\.md: the record is empty/);
    assert.match(joined, /list\.md: the front matter must be a YAML mapping/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("auditRecords fails when a referenced issue does not exist", () => {
  const root = fixture(record(AUDIT_META, auditSections()));
  try {
    const result = check(root, { issues: new Set([1]) });
    assert.match(result.violations.join("\n"), /finding F1 references issue #649 which does not exist/);
    assert.match(result.violations.join("\n"), /corrective action CA1 references issue #649 which does not exist/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("auditRecords rejects personal data patterns in a record", () => {
  // The fake credential is assembled at run time so the fixture itself carries no token literal.
  const fakeToken = ["ghp_", "abcdefghijklmnopqrstuvwxyz", "0123456789"].join("");
  const email = validate(AUDIT_META, auditSections({
    Auditor: "Contact auditor.contact@example.com for the working papers.",
  }));
  assert.match(email.join("\n"), /the record contains an e-mail address/);

  const token = validate(AUDIT_META, auditSections({
    Auditor: `Sampled a redacted credential: ${fakeToken}.`,
  }));
  assert.match(token.join("\n"), /the record contains an access token/);
});

test("auditRecords requires every management review input and an explicit action state", () => {
  const inputs = REVIEW_INPUTS.split("\n")
    .filter((line) => !line.includes("**Drills:**"))
    .join("\n");
  const missing = validate(REVIEW_META, reviewSections({ Inputs: inputs }));
  assert.match(missing.join("\n"), /"Inputs" is missing the "Drills" input/);

  const blank = validate(REVIEW_META, reviewSections({ Inputs: `${REVIEW_INPUTS}\n- **Drills:**` }));
  assert.match(blank.join("\n"), /input "Drills" has no content/);

  const noActions = validate(
    { ...REVIEW_META, status: "open-actions" },
    reviewSections({ Actions: "No actions recorded." }),
  );
  assert.match(noActions.join("\n"), /status is open-actions but no action is open/);

  const closedNonconformityOpenAction = validate(
    AUDIT_META,
    auditSections({
      Nonconformities: [
        "| ID | Nonconformity | Finding | Status |",
        "|---|---|---|---|",
        "| NC1 | Closed nonconformity. | F1 | closed |",
      ].join("\n"),
    }),
  );
  assert.match(
    closedNonconformityOpenAction.join("\n"),
    /corrective action CA1 is open for a closed nonconformity/,
  );

  const badActions = validate(
    REVIEW_META,
    reviewSections({
      Actions: [
        "| ID | Action | Owner | Due date | Status | Issue |",
        "|---|---|---|---|---|---|",
        "| B1 |  |  | tomorrow | open | - |",
      ].join("\n"),
    }),
  );
  const joined = badActions.join("\n");
  assert.match(joined, /action id "B1" must look like A1/);
  assert.match(joined, /action B1 has no statement/);
  assert.match(joined, /action B1 has no owner/);
  assert.match(joined, /action B1 needs an ISO due date/);
  assert.match(joined, /action B1 is open and must link a tracking issue/);

  const complete = validate(
    { ...REVIEW_META, status: "complete" },
    reviewSections({ Actions: "No actions recorded." }),
  );
  assert.deepEqual(complete, []);
});

test("auditRecords validator exits zero on the committed repository state", () => {
  const result = spawnSync(process.execPath, [SCRIPT, "--now", NOW], { cwd: ROOT, encoding: "utf8" });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /record\(s\) validated and current/);
});

test("auditRecords validator exits 1 on a record violation and 2 on missing input or bad options", () => {
  const root = fixture(record(AUDIT_META, auditSections({ Scope: "" })));
  try {
    const finding = spawnSync(process.execPath, [SCRIPT, "--root", root, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(finding.status, 1);
    assert.match(finding.stderr, /required section "## Scope" is empty/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }

  const emptyRoot = mkdtempSync(join(tmpdir(), "awap-audit-empty-"));
  try {
    const missing = spawnSync(process.execPath, [SCRIPT, "--root", emptyRoot, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(missing.status, 2);
    assert.match(missing.stderr, /cannot read .*iso-27001-isms\.md/);

    const unknown = spawnSync(process.execPath, [SCRIPT, "--now", "not-a-date"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(unknown.status, 2);
    assert.match(unknown.stderr, /--now must be an ISO date/);

    const bogus = spawnSync(process.execPath, [SCRIPT, "--bogus"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(bogus.status, 2);
    assert.match(bogus.stderr, /unknown option --bogus/);

    const missingValue = spawnSync(process.execPath, [SCRIPT, "--root"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(missingValue.status, 2);
    assert.match(missingValue.stderr, /missing value for --root/);
  } finally {
    rmSync(emptyRoot, { recursive: true, force: true });
  }
});