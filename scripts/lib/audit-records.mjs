// ISO 27001 audit and management review record validation (issue 648).
//
// The ISMS document declares a quarterly internal audit and an annual management review. This
// module turns those claims into checkable records: each record under docs/audit/records/ carries
// YAML front matter plus named sections, every open finding and corrective action names an owner,
// a due date and a tracking issue, and the newest record of every declared cadence must be younger
// than the cadence window plus 30 days of grace.

import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";

import { parse } from "yaml";

import { GateInputError } from "./gate-exit.mjs";

export const RECORDS_DIR = "docs/audit/records";
export const ISMS_DOC = "docs/iso-27001-isms.md";
export const GRACE_DAYS = 30;
const DAY_MS = 24 * 60 * 60 * 1000;
const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

/** Patterns that must never appear in a committed audit record (synthetic evidence only). */
export const PII_PATTERNS = [
  { name: "an e-mail address", pattern: /[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z]{2,}/ },
  {
    name: "an access token",
    pattern: /\b(?:gh[pousr]_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16})\b/,
  },
];

/** Record types, their cadence window and their required shape. */
export const RECORD_TYPES = {
  "internal-audit": {
    label: "internal audit",
    cadence: "quarterly",
    cadenceDays: 90,
    declaredBy: /quarterly internal audit/i,
    dateField: "audited_at",
    actorField: "auditor",
    idPattern: /^IA-\d{4}-Q[1-4]$/,
    periodPattern: /^\d{4}-Q[1-4]$/,
    requiredSections: [
      "Scope",
      "Criteria",
      "Auditor",
      "Evidence sampled",
      "Findings",
      "Nonconformities",
      "Corrective actions",
      "Sign-off",
    ],
  },
  "management-review": {
    label: "management review",
    cadence: "annual",
    cadenceDays: 365,
    declaredBy: /annual management review/i,
    dateField: "reviewed_at",
    actorField: "chair",
    idPattern: /^MR-\d{4}$/,
    periodPattern: /^\d{4}$/,
    requiredSections: ["Inputs", "Decisions", "Actions", "Sign-off"],
    requiredInputs: ["Findings", "Incidents", "Drills", "Access review", "Risk register"],
  },
};

const FINDINGS_HEADER = ["ID", "Finding", "Severity", "Status", "Issue"];
const NONCONFORMITIES_HEADER = ["ID", "Nonconformity", "Finding", "Status"];
const CORRECTIVE_ACTIONS_HEADER = [
  "ID",
  "Corrective action",
  "Nonconformity",
  "Owner",
  "Due date",
  "Status",
  "Issue",
];
const REVIEW_ACTIONS_HEADER = ["ID", "Action", "Owner", "Due date", "Status", "Issue"];

/** Parses a `YYYY-MM-DD` date (or a YAML date) into a UTC timestamp, or null when invalid. */
export function isoDate(value) {
  if (value instanceof Date && !Number.isNaN(value.getTime())) {
    return value.toISOString().slice(0, 10);
  }
  if (typeof value !== "string" || !ISO_DATE.test(value)) {
    return null;
  }
  const parsed = new Date(`${value}T00:00:00Z`);
  if (Number.isNaN(parsed.getTime()) || parsed.toISOString().slice(0, 10) !== value) {
    return null;
  }
  return value;
}

function dayNumber(value) {
  return Math.floor(Date.parse(`${value}T00:00:00Z`) / DAY_MS);
}

function isBlank(value) {
  return typeof value !== "string" || value.trim() === "";
}

/** Splits a record into its YAML front matter and its Markdown body. */
export function splitFrontMatter(text) {
  const match = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?/.exec(text);
  if (!match) {
    return { error: "the record has no YAML front matter block" };
  }
  let meta;
  try {
    meta = parse(match[1]);
  } catch (parseError) {
    return { error: `the front matter is not valid YAML (${parseError.message})` };
  }
  if (!meta || typeof meta !== "object" || Array.isArray(meta)) {
    return { error: "the front matter must be a YAML mapping" };
  }
  return { meta, body: text.slice(match[0].length) };
}

/** Maps each `## Heading` of a body to its trimmed text. */
export function parseSections(body) {
  const sections = new Map();
  let current = null;
  for (const line of body.split("\n")) {
    const heading = /^##\s+(.+?)\s*$/.exec(line);
    if (heading) {
      current = heading[1];
      sections.set(current, []);
      continue;
    }
    if (current) {
      sections.get(current).push(line);
    }
  }
  return new Map([...sections].map(([name, lines]) => [name, lines.join("\n").trim()]));
}

/** Parses the first Markdown table of a section, or null when the section has no table. */
export function parseTable(sectionBody) {
  const lines = sectionBody
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => line.startsWith("|"));
  if (lines.length < 2) {
    return null;
  }
  const cells = (line) =>
    line
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((cell) => cell.trim());
  const header = cells(lines[0]);
  if (!cells(lines[1]).every((cell) => /^:?-+:?$/.test(cell))) {
    return { header, rows: null };
  }
  return { header, rows: lines.slice(2).map(cells) };
}

function sectionText(sections, name) {
  return sections.get(name) ?? "";
}

function hasSentence(text, sentence) {
  return text
    .split("\n")
    .some((line) => line.trim() === sentence);
}

function validateTableHeader(file, sectionName, table, expected, violations) {
  if (!table) {
    violations.push(`${file}: "${sectionName}" must contain a table with the columns ${expected.join(" | ")}`);
    return false;
  }
  if (!table.rows) {
    violations.push(`${file}: "${sectionName}" table has no header separator row`);
    return false;
  }
  if (JSON.stringify(table.header) !== JSON.stringify(expected)) {
    violations.push(
      `${file}: "${sectionName}" table columns must be "${expected.join(" | ")}" (found "${table.header.join(" | ")}")`,
    );
    return false;
  }
  return true;
}

function validateEvidence(file, body, exists, violations) {
  const bullets = body.split("\n").filter((line) => /^\s*-\s+/.test(line));
  if (bullets.length === 0) {
    violations.push(`${file}: "Evidence sampled" must list at least one repository path bullet`);
    return;
  }
  for (const bullet of bullets) {
    const match = /^\s*-\s+`([^`]+)`/.exec(bullet);
    if (!match) {
      violations.push(`${file}: evidence line must start with a backticked repository path: ${bullet.trim()}`);
      continue;
    }
    const target = match[1];
    if (/^(?:[a-z]+:|\/|~)/i.test(target) || target.split("/").includes("..")) {
      violations.push(`${file}: evidence path must be repository-relative without "..": ${target}`);
      continue;
    }
    if (!exists(target)) {
      violations.push(`${file}: evidence path does not exist: ${target}`);
    }
  }
}

function issueRef(value) {
  const match = /^#(\d+)$/.exec(value);
  return match ? Number(match[1]) : null;
}

function validateIssueCell(file, rowId, issue, status, issues, violations) {
  if (status === "open" || status === "accepted") {
    const number = issueRef(issue);
    if (number === null) {
      violations.push(`${file}: ${rowId} is ${status} and must link a tracking issue (#123)`);
      return;
    }
    if (issues && !issues.has(number)) {
      violations.push(`${file}: ${rowId} references issue #${number} which does not exist`);
    }
    return;
  }
  if (issue !== "-" && issueRef(issue) === null) {
    violations.push(`${file}: ${rowId} issue must be #123 or -`);
  }
}

function validateInternalAudit(meta, sections, file, context, violations) {
  const { exists, issues } = context;

  validateEvidence(file, sectionText(sections, "Evidence sampled"), exists, violations);

  const findingsBody = sectionText(sections, "Findings");
  const findingsTable = parseTable(findingsBody);
  const findingIds = new Set();
  if (findingsTable) {
    validateTableHeader(file, "Findings", findingsTable, FINDINGS_HEADER, violations);
    for (const row of findingsTable.rows ?? []) {
      const [id, finding, severity, status, issue] = row;
      if (!/^F\d+$/.test(id)) {
        violations.push(`${file}: finding id "${id}" must look like F1`);
      } else if (findingIds.has(id)) {
        violations.push(`${file}: duplicate finding id ${id}`);
      } else {
        findingIds.add(id);
      }
      if (isBlank(finding)) {
        violations.push(`${file}: finding ${id} has no statement`);
      }
      if (!["low", "medium", "high"].includes(severity)) {
        violations.push(`${file}: finding ${id} severity must be low, medium or high`);
      }
      if (!["open", "closed", "accepted"].includes(status)) {
        violations.push(`${file}: finding ${id} status must be open, closed or accepted`);
      }
      validateIssueCell(file, `finding ${id}`, issue, status, issues, violations);
    }
  }
  if (findingIds.size === 0 && !hasSentence(findingsBody, "No findings recorded.")) {
    violations.push(
      `${file}: "Findings" needs at least one finding row or the explicit statement "No findings recorded."`,
    );
  }

  const nonconformityBody = sectionText(sections, "Nonconformities");
  const nonconformityTable = parseTable(nonconformityBody);
  const nonconformityStatus = new Map();
  if (nonconformityTable) {
    validateTableHeader(file, "Nonconformities", nonconformityTable, NONCONFORMITIES_HEADER, violations);
    for (const row of nonconformityTable.rows ?? []) {
      const [id, statement, finding, status] = row;
      if (!/^NC\d+$/.test(id)) {
        violations.push(`${file}: nonconformity id "${id}" must look like NC1`);
      } else if (nonconformityStatus.has(id)) {
        violations.push(`${file}: duplicate nonconformity id ${id}`);
      }
      if (isBlank(statement)) {
        violations.push(`${file}: nonconformity ${id} has no statement`);
      }
      if (finding !== "-" && !findingIds.has(finding)) {
        violations.push(`${file}: nonconformity ${id} references unknown finding "${finding}"`);
      }
      if (!["open", "closed"].includes(status)) {
        violations.push(`${file}: nonconformity ${id} status must be open or closed`);
      } else {
        nonconformityStatus.set(id, status);
      }
    }
  }
  if (nonconformityStatus.size === 0 && !hasSentence(nonconformityBody, "No nonconformities recorded.")) {
    violations.push(
      `${file}: "Nonconformities" needs at least one row or the explicit statement "No nonconformities recorded."`,
    );
  }

  validateCorrectiveActions(meta, sections, file, context, nonconformityStatus, violations);
}

function validateCorrectiveActions(meta, sections, file, context, nonconformityStatus, violations) {
  const { issues } = context;
  const body = sectionText(sections, "Corrective actions");
  const table = parseTable(body);
  const open = [];
  let rows = 0;
  if (table) {
    validateTableHeader(file, "Corrective actions", table, CORRECTIVE_ACTIONS_HEADER, violations);
    for (const row of table.rows ?? []) {
      const [id, action, nonconformity, owner, dueDate, status, issue] = row;
      rows += 1;
      if (!/^CA\d+$/.test(id)) {
        violations.push(`${file}: corrective action id "${id}" must look like CA1`);
      }
      if (isBlank(action)) {
        violations.push(`${file}: corrective action ${id} has no action statement`);
      }
      if (!nonconformityStatus.has(nonconformity)) {
        violations.push(`${file}: corrective action ${id} references unknown nonconformity "${nonconformity}"`);
      }
      if (isBlank(owner)) {
        violations.push(`${file}: corrective action ${id} has no owner`);
      }
      if (isoDate(dueDate) === null) {
        violations.push(`${file}: corrective action ${id} needs an ISO due date (YYYY-MM-DD)`);
      }
      if (!["open", "closed"].includes(status)) {
        violations.push(`${file}: corrective action ${id} status must be open or closed`);
      }
      validateIssueCell(file, `corrective action ${id}`, issue, status, issues, violations);
      if (status === "open") {
        open.push(id);
        if (nonconformityStatus.get(nonconformity) === "closed") {
          violations.push(`${file}: corrective action ${id} is open for a closed nonconformity`);
        }
      }
    }
  }
  if (rows === 0 && !hasSentence(body, "No corrective actions recorded.")) {
    violations.push(
      `${file}: "Corrective actions" needs at least one row or the explicit statement "No corrective actions recorded."`,
    );
  }
  const openNonconformities = [...nonconformityStatus.entries()]
    .filter(([, status]) => status === "open")
    .map(([id]) => id);
  if (openNonconformities.length > 0 && open.length === 0) {
    violations.push(
      `${file}: nonconformit(ies) ${openNonconformities.join(", ")} are open but no corrective action is open`,
    );
  }
  if (meta.status === "complete" && open.length > 0) {
    violations.push(`${file}: status is complete but corrective action(s) ${open.join(", ")} are open`);
  }
  if (meta.status === "open-actions" && open.length === 0) {
    violations.push(`${file}: status is open-actions but no corrective action is open`);
  }
}

function validateManagementReview(meta, sections, file, context, violations) {
  const { issues } = context;
  const spec = RECORD_TYPES["management-review"];
  const inputsBody = sectionText(sections, "Inputs");
  const present = new Map();
  for (const line of inputsBody.split("\n")) {
    const match = /^\s*[-*]\s+\*\*([^*]+?)\*\*\s*:?\s*(.*)$/.exec(line);
    if (match) {
      present.set(match[1].replace(/:\s*$/, "").trim(), match[2].trim());
    }
  }
  for (const required of spec.requiredInputs) {
    if (!present.has(required)) {
      violations.push(`${file}: "Inputs" is missing the "${required}" input`);
    } else if (present.get(required) === "") {
      violations.push(`${file}: input "${required}" has no content`);
    }
  }

  const body = sectionText(sections, "Actions");
  const table = parseTable(body);
  const open = [];
  let rows = 0;
  if (table) {
    validateTableHeader(file, "Actions", table, REVIEW_ACTIONS_HEADER, violations);
    for (const row of table.rows ?? []) {
      const [id, action, owner, dueDate, status, issue] = row;
      rows += 1;
      if (!/^A\d+$/.test(id)) {
        violations.push(`${file}: action id "${id}" must look like A1`);
      }
      if (isBlank(action)) {
        violations.push(`${file}: action ${id} has no statement`);
      }
      if (isBlank(owner)) {
        violations.push(`${file}: action ${id} has no owner`);
      }
      if (isoDate(dueDate) === null) {
        violations.push(`${file}: action ${id} needs an ISO due date (YYYY-MM-DD)`);
      }
      if (!["open", "closed"].includes(status)) {
        violations.push(`${file}: action ${id} status must be open or closed`);
      }
      validateIssueCell(file, `action ${id}`, issue, status, issues, violations);
      if (status === "open") {
        open.push(id);
      }
    }
  }
  if (rows === 0 && !hasSentence(body, "No actions recorded.")) {
    violations.push(`${file}: "Actions" needs at least one row or the explicit statement "No actions recorded."`);
  }
  if (meta.status === "complete" && open.length > 0) {
    violations.push(`${file}: status is complete but action(s) ${open.join(", ")} are open`);
  }
  if (meta.status === "open-actions" && open.length === 0) {
    violations.push(`${file}: status is open-actions but no action is open`);
  }
}

/** Validates the period of a record against its date. Returns a violation or null. */
function periodMismatch(type, period, date) {
  const year = Number(date.slice(0, 4));
  if (type === "management-review") {
    return Number(period) === year
      ? null
      : `period ${period} does not cover the review date ${date}`;
  }
  const quarter = Number(period.slice(-1));
  const startMonth = (quarter - 1) * 3 + 1;
  const start = `${year}-${String(startMonth).padStart(2, "0")}-01`;
  const endMonth = startMonth + 2;
  const end = new Date(Date.UTC(year, endMonth, 0)).toISOString().slice(0, 10);
  if (Number(period.slice(0, 4)) !== year || date < start || date > end) {
    return `period ${period} does not cover the audit date ${date}`;
  }
  return null;
}

/**
 * Validates one parsed record. `context.exists(path)` resolves repository-relative paths and
 * `context.issues` (optional Set of numbers) proves that referenced issues exist.
 */
export function validateRecord(meta, sections, file, context = {}) {
  const violations = [];
  const exists = context.exists ?? (() => true);
  if (!Object.hasOwn(RECORD_TYPES, meta.type)) {
    return [`${file}: type must be one of ${Object.keys(RECORD_TYPES).join(", ")} (found "${String(meta.type)}")`];
  }
  const spec = RECORD_TYPES[meta.type];
  // `period: 2026` is a natural YAML year; accept the integer form for the year-only review period.
  const period =
    typeof meta.period === "number" && Number.isInteger(meta.period) ? String(meta.period) : meta.period;

  for (const [name, value, pattern] of [
    ["id", meta.id, spec.idPattern],
    ["period", period, spec.periodPattern],
  ]) {
    if (typeof value !== "string" || !pattern.test(value)) {
      violations.push(`${file}: "${name}" does not match ${pattern}`);
    }
  }
  const date = isoDate(meta[spec.dateField]);
  if (date === null) {
    violations.push(`${file}: "${spec.dateField}" must be an ISO date (YYYY-MM-DD)`);
  } else if (context.now && dayNumber(date) > dayNumber(context.now)) {
    violations.push(`${file}: "${spec.dateField}" ${date} is in the future`);
  } else if (typeof period === "string" && spec.periodPattern.test(period)) {
    const mismatch = periodMismatch(meta.type, period, date);
    if (mismatch) {
      violations.push(`${file}: ${mismatch}`);
    }
  }
  if (isBlank(meta[spec.actorField])) {
    violations.push(`${file}: "${spec.actorField}" must name the responsible role`);
  }
  if (isBlank(meta.owner)) {
    violations.push(`${file}: "owner" must name the role that retains the record`);
  }
  if (!["complete", "open-actions"].includes(meta.status)) {
    violations.push(`${file}: "status" must be complete or open-actions (found "${String(meta.status)}")`);
  }

  for (const required of spec.requiredSections) {
    const body = sections.get(required);
    if (body === undefined) {
      violations.push(`${file}: required section "## ${required}" is missing`);
    } else if (body === "") {
      violations.push(`${file}: required section "## ${required}" is empty`);
    }
  }
  for (const { name, pattern } of PII_PATTERNS) {
    if (pattern.test(context.text ?? "")) {
      violations.push(`${file}: the record contains ${name}; use synthetic or redacted references only`);
    }
  }
  if (meta.type === "internal-audit") {
    validateInternalAudit(meta, sections, file, { ...context, exists }, violations);
  } else {
    validateManagementReview(meta, sections, file, context, violations);
  }
  return violations;
}

/** Reads and validates one record file; unreadable files are undecidable input. */
export function loadRecord(path, context) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (readError) {
    throw new GateInputError(`audit-records: cannot read ${path} (${readError.code ?? readError.message})`);
  }
  if (text.trim() === "") {
    return { violations: [`${path}: the record is empty`] };
  }
  const { meta, body, error } = splitFrontMatter(text);
  if (error) {
    return { violations: [`${path}: ${error}`] };
  }
  return {
    meta,
    violations: validateRecord(meta, parseSections(body), path, { ...context, now: context.now, text }),
  };
}

/** True when the ISMS section declares the cadence that requires this record type. */
export function ismsDeclares(ismsText, type) {
  return RECORD_TYPES[type].declaredBy.test(ismsText);
}

/**
 * Validates every record and the currency of each cadence the ISMS document declares.
 * Returns the violations; the ISMS document itself is required input.
 */
export function checkAuditRecords({ root, now, issues }) {
  const ismsPath = join(root, ISMS_DOC);
  let isms;
  try {
    isms = readFileSync(ismsPath, "utf8");
  } catch (readError) {
    throw new GateInputError(`audit-records: cannot read ${ismsPath} (${readError.code ?? readError.message})`);
  }
  if (isms.trim() === "") {
    throw new GateInputError(`audit-records: ${ismsPath} is empty`);
  }
  const exists = (path) => existsSync(join(root, path));
  const recordsDir = join(root, RECORDS_DIR);
  if (!existsSync(recordsDir)) {
    return {
      records: 0,
      violations: [`audit-records: ${RECORDS_DIR} does not exist; the ISMS cadence has no records`],
    };
  }
  const files = readdirSync(recordsDir)
    .filter((name) => name.endsWith(".md"))
    .sort();
  const violations = [];
  const newest = new Map();
  for (const name of files) {
    const path = join(RECORDS_DIR, name);
    const { meta, violations: recordViolations } = loadRecord(join(recordsDir, name), {
      root,
      now,
      exists,
      issues,
    });
    violations.push(...recordViolations);
    if (!meta || !Object.hasOwn(RECORD_TYPES, meta.type)) {
      continue;
    }
    const spec = RECORD_TYPES[meta.type];
    const date = isoDate(meta[spec.dateField]);
    if (date === null) {
      continue;
    }
    const current = newest.get(meta.type);
    if (!current || dayNumber(date) > dayNumber(current.date)) {
      newest.set(meta.type, { date, id: meta.id ?? path });
    }
  }
  for (const [type, spec] of Object.entries(RECORD_TYPES)) {
    if (!ismsDeclares(isms, type)) {
      continue;
    }
    const latest = newest.get(type);
    if (!latest) {
      violations.push(
        `audit-records: the ISMS declares a ${spec.cadence} ${spec.label} but ${RECORDS_DIR} has no ${type} record`,
      );
      continue;
    }
    const age = dayNumber(now) - dayNumber(latest.date);
    const window = spec.cadenceDays + GRACE_DAYS;
    if (age > window) {
      violations.push(
        `audit-records: the latest ${type} record (${latest.id}, ${latest.date}) is ${age} days old; the ${spec.cadence} cadence allows ${window} days (${spec.cadenceDays} plus ${GRACE_DAYS} grace)`,
      );
    }
  }
  return { records: files.length, violations };
}
