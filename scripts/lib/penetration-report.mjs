// Penetration test report validation (issue 656).
//
// The committed record is a redacted summary: scope, methodology, dates, tester, environment,
// constraints, the findings table and the retest evidence references. The confidential report and
// the raw reproduction details stay with the security owner. This validator fails closed when the
// record is incomplete, when a closed finding has no retest evidence, when a closed critical or
// high finding has no existing regression test, when the placeholder PT-1 row remains, or when the
// summary leaks credentials or exploit payloads.

import { existsSync } from "node:fs";
import { join } from "node:path";
import { parse } from "yaml";

import { GateInputError } from "./gate-exit.mjs";

export const REPORT_PATH = "docs/penetration-test-report.md";
export const ISMS_PATH = "docs/iso-27001-isms.md";

export const REQUIRED_SCOPES = [
  "public_web",
  "rest_api",
  "sso_oidc_saml",
  "tenant_isolation",
  "file_upload_and_scan",
  "outbound_webhook_and_notification",
  "ai_copilot_tool_boundary",
];

export const SEVERITIES = ["Critical", "High", "Medium", "Low", "Info"];
export const STATUSES = ["Open", "Closed", "Accepted"];
export const REQUIRED_COLUMNS = [
  "id",
  "area",
  "severity",
  "cvss",
  "description",
  "reproduction",
  "owner",
  "status",
  "linked_issue",
  "regression_test",
  "retest_date",
  "retest_evidence",
];
export const REQUIRED_SECTIONS = [
  "Scope",
  "Methodology",
  "Constraints",
  "Findings",
  "Retest evidence",
  "Next test cycle",
];

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;
const ISSUE = /^#\d+$/;
const FINDING_ID = /^PT-\d+$/;
const CVSS = /^\d+(\.\d+)?$/;

const SENSITIVE_PATTERNS = [
  { label: "GitHub token", pattern: /gh[pousr]_[A-Za-z0-9]{20,}/ },
  { label: "GitHub fine-grained token", pattern: /github_pat_[A-Za-z0-9_]{20,}/ },
  { label: "AWS access key", pattern: /AKIA[0-9A-Z]{16}/ },
  { label: "API secret key", pattern: /\bsk-[A-Za-z0-9]{16,}/ },
  { label: "private key", pattern: /-----BEGIN [A-Z ]*PRIVATE KEY-----/ },
  {
    label: "credential assignment",
    pattern: /\b(password|passwd|secret|api[_-]?key)\s*[:=]\s*["']?\S{6,}/i,
  },
  { label: "authorization credential", pattern: /authorization:\s*(bearer|basic)\s+\S+/i },
  { label: "email address", pattern: /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/ },
  { label: "script payload", pattern: /<\s*script\b/i },
  { label: "event handler payload", pattern: /\bon(error|load)\s*=/i },
  { label: "SQL injection payload", pattern: /\bunion\s+select\b/i },
  { label: "SQL injection condition", pattern: /'\s*or\s*'?1'?\s*=\s*'?1/i },
  { label: "scanner output", pattern: /\bsqlmap\b/i },
];

function isBlank(value) {
  if (value === undefined || value === null) {
    return true;
  }
  const text = String(value).trim();
  return text === "" || text === "-" || text.toLowerCase() === "n/a";
}

function isIsoDate(value) {
  if (typeof value !== "string" || !ISO_DATE.test(value)) {
    return false;
  }
  const parsed = new Date(`${value}T00:00:00Z`);
  return !Number.isNaN(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
}

/** Parses the YAML front matter and returns the metadata and the Markdown body. */
export function parseReport(markdown, source = "penetration report") {
  const match = /^---\r?\n([\s\S]*?)\r?\n---\r?\n([\s\S]*)$/.exec(String(markdown ?? ""));
  if (!match) {
    throw new GateInputError(`${source}: missing YAML front matter`);
  }
  let meta;
  try {
    meta = parse(match[1]);
  } catch (error) {
    throw new GateInputError(`${source}: invalid YAML front matter (${error.message})`);
  }
  if (!meta || typeof meta !== "object" || Array.isArray(meta)) {
    throw new GateInputError(`${source}: front matter must be a YAML mapping`);
  }
  return { meta, body: match[2] };
}

/** Returns the text under a level-two Markdown heading, or null when absent. */
export function section(body, heading) {
  const lines = String(body ?? "").split(/\r?\n/);
  const target = heading.toLowerCase();
  const start = lines.findIndex(
    (line) => line.startsWith("## ") && line.slice(3).trim().toLowerCase() === target,
  );
  if (start === -1) {
    return null;
  }
  const end = lines.findIndex((line, index) => index > start && line.startsWith("## "));
  return lines.slice(start + 1, end === -1 ? lines.length : end).join("\n");
}

/** Parses the first Markdown table in a section into header and row objects. */
export function parseFindingsTable(text) {
  const tableLines = String(text ?? "")
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.startsWith("|"));
  if (tableLines.length < 2) {
    return null;
  }
  const split = (line) =>
    line
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((cell) => cell.trim());
  const headers = split(tableLines[0]).map((cell) =>
    cell.toLowerCase().replace(/[\s-]+/g, "_"),
  );
  const rows = [];
  for (const line of tableLines.slice(1)) {
    if (/^\|?\s*:?-{2,}/.test(line)) {
      continue;
    }
    const cells = split(line);
    const row = {};
    headers.forEach((header, index) => {
      row[header] = cells[index] ?? "";
    });
    rows.push(row);
  }
  return { headers, rows };
}

function requiredMetaViolations(meta) {
  const violations = [];
  for (const field of [
    "id",
    "tester",
    "test_date",
    "retest_date",
    "next_test_date",
    "environment",
    "outcome",
    "confidential_report_reference",
  ]) {
    if (isBlank(meta[field])) {
      violations.push(`front matter is missing ${field}`);
    }
  }
  if (meta.status !== "completed") {
    violations.push(`front matter status must be completed (got ${JSON.stringify(meta.status)})`);
  }
  for (const field of ["test_date", "retest_date", "next_test_date"]) {
    if (!isBlank(meta[field]) && !isIsoDate(meta[field])) {
      violations.push(`${field} must be an ISO date (YYYY-MM-DD)`);
    }
  }
  if (isIsoDate(meta.test_date) && isIsoDate(meta.retest_date) && meta.retest_date < meta.test_date) {
    violations.push("retest_date must not be before test_date");
  }
  if (
    isIsoDate(meta.test_date) &&
    isIsoDate(meta.next_test_date) &&
    meta.next_test_date <= meta.test_date
  ) {
    violations.push("next_test_date must be after test_date");
  }
  if (!Array.isArray(meta.scope) || meta.scope.length === 0) {
    violations.push("front matter scope list is missing or empty");
  }
  if (!Array.isArray(meta.methodology) || meta.methodology.length === 0) {
    violations.push("front matter methodology list is missing or empty");
  }
  if (!Array.isArray(meta.constraints) || meta.constraints.length === 0) {
    violations.push("front matter constraints list is missing or empty");
  }
  return violations;
}

function scopeViolations(meta, body) {
  const violations = [];
  const scope = Array.isArray(meta.scope) ? meta.scope.map(String) : [];
  const scopeSection = section(body, "Scope") ?? "";
  for (const required of REQUIRED_SCOPES) {
    if (!scope.includes(required)) {
      violations.push(`scoped area ${required} is missing from the report scope`);
    }
    if (!scopeSection.includes(required)) {
      violations.push(`scoped area ${required} has no Scope section entry`);
    }
  }
  return violations;
}

function findingViolations(row, index, root, violations) {
  const id = row.id?.trim() ?? "";
  const label = id || `row ${index + 1}`;
  if (isBlank(id)) {
    violations.push(`finding row ${index + 1} has no id`);
  } else if (!FINDING_ID.test(id)) {
    violations.push(`finding ${id} id must match PT-<number>`);
  }
  if (id === "PT-1") {
    violations.push("placeholder PT-1 row must be removed from the findings table");
  }
  const severity = row.severity?.trim() ?? "";
  const status = row.status?.trim() ?? "";
  if (isBlank(severity)) {
    violations.push(`finding ${label} has no severity`);
  } else if (!SEVERITIES.includes(severity)) {
    violations.push(`finding ${label} has unknown severity ${severity}`);
  }
  if (isBlank(status)) {
    violations.push(`finding ${label} has no status`);
  } else if (!STATUSES.includes(status)) {
    violations.push(`finding ${label} has unknown status ${status}`);
  }
  if (isBlank(row.owner)) {
    violations.push(`finding ${label} has no owner`);
  }
  if (isBlank(row.area) || !REQUIRED_SCOPES.includes(row.area)) {
    violations.push(`finding ${label} has an unknown or missing scoped area`);
  }
  const cvss = String(row.cvss ?? "").trim();
  if (!CVSS.test(cvss) || Number(cvss) < 0 || Number(cvss) > 10) {
    violations.push(`finding ${label} has an invalid CVSS score`);
  }
  if (isBlank(row.description)) {
    violations.push(`finding ${label} has no description`);
  }
  if (isBlank(row.reproduction)) {
    violations.push(`finding ${label} has no reproduction reference`);
  }
  const linkedIssue = row.linked_issue?.trim() ?? "";
  if (!isBlank(linkedIssue) && !ISSUE.test(linkedIssue)) {
    violations.push(`finding ${label} linked issue must be #<number>`);
  }
  const criticalOrHigh = severity === "Critical" || severity === "High";
  if (criticalOrHigh && isBlank(linkedIssue)) {
    violations.push(`${severity.toLowerCase()} finding ${label} has no linked tracking issue`);
  }
  if (status === "Closed") {
    if (!isIsoDate(row.retest_date)) {
      violations.push(`closed finding ${label} has no retest date`);
    }
    if (isBlank(row.retest_evidence)) {
      violations.push(`closed finding ${label} has no retest evidence reference`);
    }
    if (criticalOrHigh) {
      const testPath = row.regression_test?.trim() ?? "";
      if (isBlank(testPath)) {
        violations.push(
          `closed ${severity.toLowerCase()} finding ${label} has no regression test link`,
        );
      } else if (!existsSync(join(root, testPath))) {
        violations.push(`regression test ${testPath} for finding ${label} does not exist`);
      }
    }
  }
}

function findingsViolations(meta, body, root) {
  const violations = [];
  const findings = section(body, "Findings");
  if (findings === null) {
    return ["report is missing the Findings section"];
  }
  const table = parseFindingsTable(findings);
  if (!table) {
    return ["report has no findings table"];
  }
  for (const column of REQUIRED_COLUMNS) {
    if (!table.headers.includes(column)) {
      violations.push(`findings table is missing the ${column} column`);
    }
  }
  if (violations.length > 0) {
    return violations;
  }
  if (table.rows.length === 0) {
    violations.push("findings table has no findings");
    return violations;
  }
  const seen = new Set();
  table.rows.forEach((row, index) => {
    const id = row.id?.trim() ?? "";
    if (id && seen.has(id)) {
      violations.push(`finding ${id} is listed more than once`);
    }
    if (id) {
      seen.add(id);
    }
    findingViolations(row, index, root, violations);
  });
  return violations;
}

function placeholderViolations(markdown) {
  const violations = [];
  if (/No external report attached/i.test(markdown)) {
    violations.push("placeholder no-external-report statement is still present");
  }
  if (/\bPT-1\b/.test(markdown)) {
    violations.push("placeholder PT-1 status is still present");
  }
  return violations;
}

function sensitiveViolations(markdown) {
  return SENSITIVE_PATTERNS.filter(({ pattern }) => pattern.test(markdown)).map(
    ({ label }) => `committed summary contains a ${label}`,
  );
}

function structureViolations(meta, body) {
  const violations = [];
  for (const heading of REQUIRED_SECTIONS) {
    if (section(body, heading) === null) {
      violations.push(`report is missing the ${heading} section`);
    }
  }
  const methodology = section(body, "Methodology") ?? "";
  if (Array.isArray(meta.methodology)) {
    for (const method of meta.methodology.map(String)) {
      if (!methodology.includes(method)) {
        violations.push(`methodology ${method} has no Methodology section entry`);
      }
    }
  }
  const nextCycle = section(body, "Next test cycle") ?? "";
  if (!/acceptance criteria/i.test(nextCycle)) {
    violations.push("Next test cycle section does not state the acceptance criteria");
  }
  if (!isBlank(meta.next_test_date) && isIsoDate(meta.next_test_date) && !nextCycle.includes(meta.next_test_date)) {
    violations.push("Next test cycle section does not name the next test date");
  }
  const constraints = section(body, "Constraints") ?? "";
  if (Array.isArray(meta.constraints)) {
    for (const constraint of meta.constraints.map(String)) {
      if (!constraints.includes(constraint)) {
        violations.push(`constraint ${constraint} has no Constraints section entry`);
      }
    }
  }
  return violations;
}

function ismsViolations(meta, isms) {
  const violations = [];
  if (!isBlank(meta.test_date) && !isms.includes(String(meta.test_date))) {
    violations.push(`ISMS risk register does not record the test date ${meta.test_date}`);
  }
  if (!isBlank(meta.outcome) && !isms.includes(String(meta.outcome))) {
    violations.push("ISMS risk register does not record the outcome");
  }
  if (!isms.includes("penetration-test-report.md")) {
    violations.push("ISMS risk register does not reference the penetration test report");
  }
  return violations;
}

/** Validates a committed report and optionally the ISMS risk register. */
export function validatePenetrationReport({ markdown, root = ".", isms = null }) {
  const { meta, body } = parseReport(markdown);
  const violations = [
    ...requiredMetaViolations(meta),
    ...structureViolations(meta, body),
    ...scopeViolations(meta, body),
    ...findingsViolations(meta, body, root),
    ...placeholderViolations(markdown),
    ...sensitiveViolations(markdown),
  ];
  if (typeof isms === "string") {
    violations.push(...ismsViolations(meta, isms));
  }
  return { meta, violations };
}
