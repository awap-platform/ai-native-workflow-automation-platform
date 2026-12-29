// Issue #656: the committed penetration test record must be complete, redacted and tied to the
// ISMS risk register, with regression tests for closed critical and high findings.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import {
  parseFindingsTable,
  parseReport,
  REQUIRED_SCOPES,
  validatePenetrationReport,
} from "../lib/penetration-report.mjs";

const ROOT = join(import.meta.dirname, "../..");
const REGRESSION_TEST = "scripts/test/penetrationReport.test.mjs";

function fixture(overrides = {}) {
  const meta = {
    type: "penetration-test-report",
    id: "PT-2026-90",
    status: "completed",
    tester: "External security assessor (engagement fixture)",
    test_date: "2026-12-15",
    retest_date: "2026-12-22",
    next_test_date: "2027-12-15",
    environment: "Staging snapshot with synthetic tenant data",
    confidential_report_reference: "SEC-FIXTURE-CONF held by Security",
    outcome: "0 critical, 0 high, 1 medium, 1 low findings; all fixed and retested",
    constraints: ["No production tenant data was accessed"],
    methodology: ["black_box_web_and_api_testing", "authenticated_role_matrix_testing"],
    scope: [...REQUIRED_SCOPES],
    ...overrides.meta,
  };
  const findingRows = overrides.rows ?? [
    "| PT-01 | public_web | Medium | 4.2 | Missing header on one web page. | SEC-FIX-F1 | platform-security | Closed | - | - | 2026-12-22 | SEC-FIX-RETEST |",
    "| PT-02 | rest_api | Low | 1.8 | Verbose validation wording. | SEC-FIX-F2 | platform-security | Closed | - | - | 2026-12-22 | SEC-FIX-RETEST |",
  ];
  const findingsHeading = overrides.findingsHeading ?? "## Findings";
  const tableHeader =
    overrides.tableHeader ??
    "| ID | Area | Severity | CVSS | Description | Reproduction | Owner | Status | Linked issue | Regression test | Retest date | Retest evidence |";
  const scopeSection =
    overrides.scopeSection ?? REQUIRED_SCOPES.map((area) => `- \`${area}\` covered`).join("\n");
  const isms =
    overrides.isms ??
    `| R5 | Penetration-test open findings | Test ${meta.test_date}; outcome: ${meta.outcome}; docs/penetration-test-report.md | Security | Annual |`;
  const nextCycle =
    overrides.nextCycle ??
    `Next test on ${meta.next_test_date}. Acceptance criteria: no open critical or high findings,
every closed finding retested with evidence.`;
  const markdown = `---
${Object.entries(meta)
  .map(([key, value]) => {
    if (Array.isArray(value)) {
      return `${key}:\n${value.map((item) => `  - ${item}`).join("\n")}`;
    }
    return `${key}: "${String(value).replaceAll('"', '\\"')}"`;
  })
  .join("\n")}
---

# Penetration test record

## Scope

${scopeSection}

## Methodology

- \`black_box_web_and_api_testing\`
- \`authenticated_role_matrix_testing\`

## Constraints

- No production tenant data was accessed

${findingsHeading}

${tableHeader}
|---|---|---|---|---|---|---|---|---|---|---|---|
${findingRows.join("\n")}

## Retest evidence

Stored with the Security owner under SEC-FIX-RETEST.

## Next test cycle

${nextCycle}

${overrides.footer ?? ""}`;
  return { markdown, isms };
}

function validate(overrides = {}) {
  const { markdown, isms } = fixture(overrides);
  return validatePenetrationReport({ markdown, root: ROOT, isms });
}

test("penetrationReport.test.mjs accepts a report with scope, methodology, findings table and retest references", () => {
  const { meta, violations } = validate();
  assert.deepEqual(violations, []);
  assert.equal(meta.status, "completed");
  const parsed = parseReport(fixture().markdown);
  assert.equal(parsed.meta.id, "PT-2026-90");
  const table = parseFindingsTable(parsed.body.split("## Findings")[1]);
  assert.equal(table.rows.length, 2);
  assert.equal(table.rows[0].severity, "Medium");
});

test("the report lists each critical and high finding with an owner, status and linked issue", () => {
  const highRows = [
    "| PT-10 | rest_api | High | 8.1 | Access control gap on one endpoint. | SEC-FIX-F3 | platform-security | Open | #690 | - | - | - |",
    "| PT-11 | tenant_isolation | Critical | 9.4 | Cross-tenant path requires release-blocking fix. | SEC-FIX-F4 | platform-security | Open | #691 | - | - | - |",
  ];
  assert.deepEqual(validate({ rows: highRows }).violations, []);

  const missingOwner = [
    "| PT-10 | rest_api | High | 8.1 | Access control gap on one endpoint. | SEC-FIX-F3 | - | Open | #690 | - | - | - |",
  ];
  assert.match(
    validate({ rows: missingOwner }).violations.join("\n"),
    /finding PT-10 has no owner/,
  );
  const missingStatus = [
    "| PT-10 | rest_api | High | 8.1 | Access control gap on one endpoint. | SEC-FIX-F3 | platform-security | - | #690 | - | - | - |",
  ];
  assert.match(
    validate({ rows: missingStatus }).violations.join("\n"),
    /finding PT-10 has no status/,
  );
  const missingIssue = [
    "| PT-10 | rest_api | High | 8.1 | Access control gap on one endpoint. | SEC-FIX-F3 | platform-security | Open | - | - | - | - |",
  ];
  assert.match(
    validate({ rows: missingIssue }).violations.join("\n"),
    /high finding PT-10 has no linked tracking issue/,
  );
  const badIssue = [
    "| PT-10 | rest_api | High | 8.1 | Access control gap on one endpoint. | SEC-FIX-F3 | platform-security | Open | GH-690 | - | - | - |",
  ];
  assert.match(validate({ rows: badIssue }).violations.join("\n"), /linked issue must be #/);
});

test("each closed critical and high finding has a linked regression test file", () => {
  const closedHigh = [
    `| PT-12 | sso_oidc_saml | High | 8.0 | Replay window issue. | SEC-FIX-F5 | platform-security | Closed | #692 | ${REGRESSION_TEST} | 2026-12-22 | SEC-FIX-RETEST |`,
  ];
  assert.deepEqual(validate({ rows: closedHigh }).violations, []);

  const withoutTest = [
    "| PT-12 | sso_oidc_saml | High | 8.0 | Replay window issue. | SEC-FIX-F5 | platform-security | Closed | #692 | - | 2026-12-22 | SEC-FIX-RETEST |",
  ];
  assert.match(
    validate({ rows: withoutTest }).violations.join("\n"),
    /closed high finding PT-12 has no regression test link/,
  );
  const missingFile = [
    "| PT-12 | sso_oidc_saml | High | 8.0 | Replay window issue. | SEC-FIX-F5 | platform-security | Closed | #692 | scripts/test/does-not-exist.test.mjs | 2026-12-22 | SEC-FIX-RETEST |",
  ];
  assert.match(
    validate({ rows: missingFile }).violations.join("\n"),
    /does not exist/,
  );
});

test("the ISMS risk register includes the test date and outcome", () => {
  assert.deepEqual(validate().violations, []);
  const missingDate = fixture({ isms: "penetration-test-report.md only" });
  assert.match(
    validatePenetrationReport({ markdown: missingDate.markdown, root: ROOT, isms: missingDate.isms })
      .violations.join("\n"),
    /does not record the test date/,
  );
  const missingOutcome = fixture({
    isms: "2026-12-15 penetration-test-report.md only",
  });
  assert.match(
    validatePenetrationReport({
      markdown: missingOutcome.markdown,
      root: ROOT,
      isms: missingOutcome.isms,
    }).violations.join("\n"),
    /does not record the outcome/,
  );
  const missingRef = fixture({ isms: "2026-12-15 0 critical, 0 high, 1 medium, 1 low findings; all fixed and retested" });
  assert.match(
    validatePenetrationReport({ markdown: missingRef.markdown, root: ROOT, isms: missingRef.isms })
      .violations.join("\n"),
    /does not reference the penetration test report/,
  );
});

test("penetrationReport.test.mjs fails when a finding has no severity, owner or status", () => {
  const noSeverity = [
    "| PT-01 | public_web | - | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Open | - | - | - | - |",
  ];
  assert.match(validate({ rows: noSeverity }).violations.join("\n"), /has no severity/);
  const badSeverity = [
    "| PT-01 | public_web | Urgent | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Open | - | - | - | - |",
  ];
  assert.match(validate({ rows: badSeverity }).violations.join("\n"), /unknown severity Urgent/);
  const noOwner = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | - | Open | - | - | - | - |",
  ];
  assert.match(validate({ rows: noOwner }).violations.join("\n"), /has no owner/);
  const noStatus = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | - | - | - | - | - |",
  ];
  assert.match(validate({ rows: noStatus }).violations.join("\n"), /has no status/);
  const badStatus = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Done | - | - | - | - |",
  ];
  assert.match(validate({ rows: badStatus }).violations.join("\n"), /unknown status Done/);
});

test("penetrationReport.test.mjs fails when a closed finding has no retest date or evidence reference", () => {
  const noRetestDate = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Closed | - | - | - | SEC-FIX-RETEST |",
  ];
  assert.match(validate({ rows: noRetestDate }).violations.join("\n"), /has no retest date/);
  const noEvidence = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Closed | - | - | 2026-12-22 | - |",
  ];
  assert.match(
    validate({ rows: noEvidence }).violations.join("\n"),
    /has no retest evidence reference/,
  );
  const badDate = [
    "| PT-01 | public_web | Medium | 4.2 | Missing header. | SEC-FIX-F1 | platform-security | Closed | - | - | 22-12-2026 | SEC-FIX-RETEST |",
  ];
  assert.match(validate({ rows: badDate }).violations.join("\n"), /has no retest date/);
});

test("penetrationReport.test.mjs fails when the placeholder PT-1 status remains", () => {
  const rows = [
    "| PT-1 | public_web | Process | 0 | No external report attached. | - | Security owner | Open | - | - | - | - |",
  ];
  const violations = validate({ rows, footer: "No external report attached." }).violations.join("\n");
  assert.match(violations, /placeholder PT-1/);
  assert.match(violations, /no-external-report statement/);
  assert.match(violations, /unknown severity Process/);
  const disabled = validate({ meta: { status: "placeholder" } }).violations.join("\n");
  assert.match(disabled, /status must be completed/);
});

test("penetrationReport.test.mjs fails when any scoped area is missing from the report", () => {
  const scopeWithoutTenant = REQUIRED_SCOPES.filter((area) => area !== "tenant_isolation");
  const missingScope = validate({
    meta: { scope: scopeWithoutTenant },
    scopeSection: scopeWithoutTenant.map((area) => `- \`${area}\` covered`).join("\n"),
  }).violations.join("\n");
  assert.match(missingScope, /tenant_isolation is missing from the report scope/);
  assert.match(missingScope, /tenant_isolation has no Scope section entry/);

  const scopeWithoutSectionEntry = validate({
    scopeSection: REQUIRED_SCOPES.filter((area) => area !== "ai_copilot_tool_boundary")
      .map((area) => `- \`${area}\` covered`)
      .join("\n"),
  }).violations.join("\n");
  assert.match(scopeWithoutSectionEntry, /ai_copilot_tool_boundary has no Scope section entry/);
});

test("penetrationReport.test.mjs flags a credential, token or exploit payload in the committed summary", () => {
  const cases = [
    ["ghp_" + "a".repeat(24), /GitHub token/],
    ["github_pat_" + "b".repeat(24), /GitHub fine-grained token/],
    ["AKIA" + "1234567890ABCDEF", /AWS access key/],
    ["sk-" + "c".repeat(20), /API secret key/],
    ["-----BEGIN RSA PRIVATE KEY-----", /private key/],
    ["password=supersecret", /credential assignment/],
    ["Authorization: Bearer abcdef123456", /authorization credential/],
    ["tester@example.com", /email address/],
    ["<script>alert(1)</script>", /script payload/],
    ["<svg onload=alert(1)>", /event handler payload/],
    ["' OR 1=1 --", /SQL injection condition/],
    ["UNION SELECT password FROM users", /SQL injection payload/],
    ["run sqlmap against the endpoint", /scanner output/],
  ];
  for (const [payload, expected] of cases) {
    const violations = validate({ footer: `Redacted note: ${payload}` }).violations.join("\n");
    assert.match(violations, expected, payload);
  }
});

test("penetrationReport.test.mjs fails when a critical finding is closed without a regression test link", () => {
  const row = [
    "| PT-13 | ai_copilot_tool_boundary | Critical | 9.1 | Tool boundary issue. | SEC-FIX-F6 | platform-security | Closed | #693 | - | 2026-12-22 | SEC-FIX-RETEST |",
  ];
  assert.match(
    validate({ rows: row }).violations.join("\n"),
    /closed critical finding PT-13 has no regression test link/,
  );
});

test("penetrationReport.test.mjs rejects malformed metadata, missing sections and bad table rows", () => {
  assert.throws(() => parseReport("no front matter"), /missing YAML front matter/);
  assert.throws(() => parseReport("---\n: bad: yaml: [\n---\nbody"), /invalid YAML front matter/);
  assert.throws(() => parseReport("---\n- list\n---\nbody"), /must be a YAML mapping/);
  const badMeta = validate({
    meta: {
      id: "-",
      scope: [],
      methodology: [],
      constraints: [],
      status: "draft",
    },
  }).violations.join("\n");
  assert.match(badMeta, /missing id/);
  assert.match(badMeta, /scope list is missing/);
  assert.match(badMeta, /methodology list is missing/);
  assert.match(badMeta, /constraints list is missing/);
  assert.match(
    validate({ meta: { test_date: "2026-13-40" } }).violations.join("\n"),
    /test_date must be an ISO date/,
  );
  const badDates = validate({
    meta: { test_date: "2026-12-30", retest_date: "2026-12-01", next_test_date: "2026-12-15" },
  }).violations.join("\n");
  assert.match(badDates, /retest_date must not be before test_date/);
  assert.match(badDates, /next_test_date must be after test_date/);

  const missingSections = validate({
    findingsHeading: "## Notes",
    footer: "",
  });
  assert.match(missingSections.violations.join("\n"), /missing the Findings section/);

  const missingColumn = validate({
    tableHeader:
      "| ID | Area | Severity | CVSS | Description | Reproduction | Owner | Status | Regression test | Retest date | Retest evidence |",
  }).violations.join("\n");
  assert.match(missingColumn, /missing the linked_issue column/);

  const emptyRows = validate({ rows: [] }).violations.join("\n");
  assert.match(emptyRows, /findings table has no findings/);

  const duplicates = validate({
    rows: [
      "| PT-01 | public_web | Medium | 4.2 | One. | SEC-FIX-F1 | platform-security | Open | - | - | - | - |",
      "| PT-01 | public_web | Low | 1.2 | Two. | SEC-FIX-F2 | platform-security | Closed | - | - | 2026-12-22 | SEC-FIX-RETEST |",
    ],
  }).violations.join("\n");
  assert.match(duplicates, /listed more than once/);

  const badRows = validate({
    rows: [
      "| - | nowhere | Medium | 12 | - | - | platform-security | Open | #12x | - | - | - |",
    ],
  }).violations.join("\n");
  assert.match(badRows, /has no id/);
  assert.match(badRows, /unknown or missing scoped area/);
  assert.match(badRows, /invalid CVSS score/);
  assert.match(badRows, /has no description/);
  assert.match(badRows, /has no reproduction reference/);
  assert.match(badRows, /linked issue must be #/);
});

test("penetrationReport.test.mjs requires methodology and constraint entries and the next cycle acceptance criteria", () => {
  const noMethod = validate({
    meta: {
      methodology: ["unlisted_method"],
      constraints: ["unlisted constraint"],
    },
    footer: "",
  }).violations.join("\n");
  assert.match(noMethod, /methodology unlisted_method has no Methodology section entry/);
  assert.match(noMethod, /constraint unlisted constraint has no Constraints section entry/);
  const missingCriteria = validate({
    nextCycle: "Next test on 2027-12-15.",
  }).violations.join("\n");
  assert.match(missingCriteria, /does not state the acceptance criteria/);
  const missingDate = validate({
    meta: { next_test_date: "2028-01-01" },
    nextCycle: "Acceptance criteria: no open critical or high findings.",
  }).violations.join("\n");
  assert.match(missingDate, /does not name the next test date/);
});

test("check-penetration-report CLI validates the real report and fails closed on bad input", () => {
  const run = (...args) =>
    spawnSync(process.execPath, ["scripts/check-penetration-report.mjs", ...args], {
      cwd: ROOT,
      encoding: "utf8",
    });
  const ok = run();
  assert.equal(ok.status, 0, ok.stderr);
  assert.match(ok.stdout, /PT-2026-01 validated/);

  const dir = mkdtempSync(join(tmpdir(), "penetration-cli-"));
  try {
    const broken = fixture({
      rows: [
        "| PT-01 | public_web | Medium | 4.2 | Missing. | SEC-FIX-F1 | platform-security | Closed | - | - | - | - |",
      ],
    });
    const report = join(dir, "report.md");
    const isms = join(dir, "isms.md");
    writeFileSync(report, broken.markdown);
    writeFileSync(isms, broken.isms);
    const failed = run("--report", report, "--isms", isms);
    assert.equal(failed.status, 1, failed.stderr);
    assert.match(failed.stderr, /has no retest date/);

    writeFileSync(report, fixture().markdown);
    const passed = run("--report", report, "--isms", isms);
    assert.equal(passed.status, 0, passed.stderr);
    assert.match(passed.stdout, /validated/);

    assert.equal(run("--bad").status, 2);
    assert.equal(run("--report").status, 2);
    assert.equal(run("--report", join(dir, "missing.md")).status, 2);
    writeFileSync(report, "");
    assert.equal(run("--report", report, "--isms", isms).status, 2);
    writeFileSync(report, fixture().markdown);
    assert.equal(run("--report", report, "--isms", join(dir, "missing-isms.md")).status, 2);
    writeFileSync(isms, "");
    assert.equal(run("--report", report, "--isms", isms).status, 2);
    writeFileSync(report, "---\n: bad: [\n---\nbody");
    assert.equal(run("--report", report, "--isms", isms).status, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
