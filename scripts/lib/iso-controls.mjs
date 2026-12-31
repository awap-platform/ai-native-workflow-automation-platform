// ISO 27001 control checklist validation and summary rendering (issue 649).
//
// The machine-readable checklist in docs/compliance/iso27001-controls.yaml is the single source of
// truth for control status. This module validates every entry (closed status set, existing
// repository paths, evidence that is a test or script for Implemented rows, an open tracking issue
// for Partial rows, no personal data leaking through absolute or URL paths) and renders the family
// summary that docs/iso-27001-isms.md carries between two markers.
//
// Issue 728: tracking issues can also be checked against a state snapshot (--issues) or the live
// GitHub REST API (--live) so a Partial row cannot point at an issue that is already closed.

import { existsSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";

import { parse } from "yaml";

import { GateInputError } from "./gate-exit.mjs";

export const DEFAULT_CHECKLIST = "docs/compliance/iso27001-controls.yaml";
export const DEFAULT_ISMS = "docs/iso-27001-isms.md";
export const SUMMARY_START = "<!-- iso27001-controls:start -->";
export const SUMMARY_END = "<!-- iso27001-controls:end -->";

export const STATUSES = ["Implemented", "Partial", "Planned", "Inherited"];
export const TOP_LEVEL_KEYS = ["schema", "title", "owner", "reviewed_at", "families", "controls"];
export const CONTROL_KEYS = [
  "id",
  "title",
  "status",
  "implementation",
  "evidence",
  "owner",
  "issue",
  "inherited_from",
];

const ID_PATTERN = /^A\.(\d{1,2})\.(\d{1,2})$/;
const ISSUE_PATTERN = /^#(\d+)$/;
const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;
const TEST_OR_SCRIPT_PATTERNS = [
  /(^|\/)test\//,
  /(Test|IT|Tests)\.java$/,
  /^scripts\//,
  /\.test\.[cm]?js$/,
];

function isBlank(value) {
  return typeof value !== "string" || value.trim() === "";
}

/** Loads the YAML checklist; a missing, empty or unparsable file is undecidable input. */
export function loadChecklist(path) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (readError) {
    throw new GateInputError(`iso-controls: cannot read ${path} (${readError.code ?? readError.message})`);
  }
  if (text.trim() === "") {
    throw new GateInputError(`iso-controls: ${path} is empty`);
  }
  let document;
  try {
    document = parse(text);
  } catch (parseError) {
    throw new GateInputError(`iso-controls: ${path} is not valid YAML (${parseError.message})`);
  }
  if (!document || typeof document !== "object" || Array.isArray(document)) {
    throw new GateInputError(`iso-controls: ${path} must be a YAML mapping`);
  }
  if (!Array.isArray(document.controls)) {
    throw new GateInputError(`iso-controls: ${path} has no controls list`);
  }
  if (!document.families || typeof document.families !== "object" || Array.isArray(document.families)) {
    throw new GateInputError(`iso-controls: ${path} has no families mapping`);
  }
  return document;
}

/** The family of a control id: "A.5.12" belongs to "A.5". */
export function familyOf(id) {
  const dot = String(id).lastIndexOf(".");
  return dot < 0 ? "" : String(id).slice(0, dot);
}

function validatePath(value, field, control, { exists, violations }) {
  const id = control.id ?? "(no id)";
  if (value === undefined || value === "-") {
    return false;
  }
  if (typeof value !== "string") {
    violations.push(`${id}: ${field} must be a repository-relative path`);
    return false;
  }
  if (/^[a-z][a-z0-9+.-]*:/i.test(value) || value.startsWith("/") || value.includes("\\")) {
    violations.push(`${id}: ${field} must be a repository-relative path (found "${value}")`);
    return false;
  }
  if (value.split("/").includes("..") || value.includes("\0")) {
    violations.push(`${id}: ${field} must stay inside the repository (found "${value}")`);
    return false;
  }
  if (!exists(value)) {
    violations.push(`${id}: ${field} path does not exist: ${value}`);
    return false;
  }
  return true;
}

function issueNumber(value) {
  const match = ISSUE_PATTERN.exec(String(value ?? ""));
  return match ? Number(match[1]) : null;
}

/** Every distinct tracking issue number the checklist references, in ascending order. */
export function referencedIssues(checklist) {
  const numbers = new Set();
  for (const control of checklist.controls ?? []) {
    const number = issueNumber(control.issue);
    if (number !== null) {
      numbers.add(number);
    }
  }
  return [...numbers].sort((left, right) => left - right);
}

/** Loads an offline issue-state snapshot: a JSON object such as {"663": "closed"}. */
export function loadIssueStates(path) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (readError) {
    throw new GateInputError(
      `iso-controls: cannot read issue states ${path} (${readError.code ?? readError.message})`,
    );
  }
  let document;
  try {
    document = JSON.parse(text);
  } catch (parseError) {
    throw new GateInputError(`iso-controls: ${path} is not valid JSON (${parseError.message})`);
  }
  if (!document || typeof document !== "object" || Array.isArray(document)) {
    throw new GateInputError(`iso-controls: ${path} must map issue numbers to open or closed`);
  }
  const states = new Map();
  for (const [key, value] of Object.entries(document)) {
    if (!/^\d+$/.test(key)) {
      throw new GateInputError(`iso-controls: ${path} has a non-numeric issue key "${key}"`);
    }
    if (value !== "open" && value !== "closed") {
      throw new GateInputError(
        `iso-controls: ${path} state for #${key} must be open or closed (found ${JSON.stringify(value)})`,
      );
    }
    states.set(Number(key), value);
  }
  return states;
}

/** Reads the live state of each issue from the GitHub REST API. */
export async function fetchIssueStates(
  numbers,
  { repo, token, fetchImpl = fetch, apiUrl = "https://api.github.com" } = {},
) {
  if (!repo || !token) {
    throw new GateInputError("iso-controls: live issue state needs a repository and a token");
  }
  const base = String(apiUrl || "https://api.github.com").replace(/\/+$/, "");
  const states = new Map();
  for (const number of numbers) {
    const response = await fetchImpl(`${base}/repos/${repo}/issues/${number}`, {
      headers: {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${token}`,
        "X-GitHub-Api-Version": "2022-11-28",
      },
    });
    if (!response.ok) {
      throw new GateInputError(`iso-controls: GitHub API answered ${response.status} for #${number}`);
    }
    const issue = await response.json();
    states.set(number, issue?.state === "closed" ? "closed" : "open");
  }
  return states;
}

function validateIssueState(control, number, status, { issues, violations }) {
  if (!issues || number === null) {
    return;
  }
  const state = issues.get(number);
  if (state === "closed") {
    violations.push(`${control.id}: tracking issue #${number} is closed while the status is ${status}`);
  }
}

/** Validates one control entry. */
export function validateControl(control, { checklist, exists, issues }) {
  const violations = [];
  if (!control || typeof control !== "object" || Array.isArray(control)) {
    return ["checklist: every control entry must be a mapping"];
  }
  const id = control.id;
  if (typeof id !== "string" || !ID_PATTERN.test(id)) {
    violations.push(`checklist: control id "${id ?? ""}" must look like A.5.1`);
  }
  for (const key of Object.keys(control)) {
    if (!CONTROL_KEYS.includes(key)) {
      violations.push(`${id ?? "(no id)"}: unknown field "${key}"`);
    }
  }
  if (isBlank(control.title)) {
    violations.push(`${id}: title is required`);
  }
  if (isBlank(control.owner)) {
    violations.push(`${id}: owner is required`);
  }
  if (!STATUSES.includes(control.status)) {
    violations.push(
      `${id}: status "${String(control.status)}" is not one of ${STATUSES.join(", ")}`,
    );
    return violations;
  }
  if (typeof id === "string" && ID_PATTERN.test(id)) {
    const family = familyOf(id);
    if (!Object.hasOwn(checklist.families ?? {}, family)) {
      violations.push(`${id}: unknown control family "${family}"`);
    }
  }

  validatePath(control.implementation, "implementation", control, { exists, violations });
  const evidenceExists = validatePath(control.evidence, "evidence", control, { exists, violations });
  const issue = control.issue;
  const number = issueNumber(issue);
  if (issue !== undefined && issue !== "-" && number === null) {
    violations.push(`${id}: issue must be a tracking issue reference (#123)`);
  }

  if (control.status === "Implemented") {
    if (control.implementation === undefined || control.implementation === "-") {
      violations.push(`${id}: Implemented control has no implementation path`);
    }
    if (control.evidence === undefined || control.evidence === "-") {
      violations.push(`${id}: Implemented control has no evidence path`);
    } else if (evidenceExists) {
      if (!TEST_OR_SCRIPT_PATTERNS.some((pattern) => pattern.test(control.evidence))) {
        violations.push(`${id}: evidence "${control.evidence}" is not a test or script`);
      }
    }
    if (issue !== undefined && issue !== "-") {
      violations.push(`${id}: Implemented control must not carry a tracking issue`);
    }
  } else if (control.status === "Partial") {
    if (control.implementation === undefined || control.implementation === "-") {
      violations.push(`${id}: Partial control has no implementation path`);
    }
    if (number === null) {
      violations.push(`${id}: Partial control must link a tracking issue (#123)`);
    } else {
      validateIssueState(control, number, "Partial", { issues, violations });
    }
  } else if (control.status === "Planned") {
    if (number !== null) {
      validateIssueState(control, number, "Planned", { issues, violations });
    }
  } else if (control.status === "Inherited") {
    if (isBlank(control.inherited_from)) {
      violations.push(`${id}: Inherited control must name inherited_from`);
    }
  }
  return violations;
}

/** Validates the whole checklist document. */
export function validateChecklist(checklist, { root, now, issues, exists: existsOverride } = {}) {
  const violations = [];
  const exists = existsOverride ?? ((path) => existsSync(join(root ?? ".", path)));
  for (const key of Object.keys(checklist)) {
    if (!TOP_LEVEL_KEYS.includes(key)) {
      violations.push(`checklist: unknown top-level field "${key}"`);
    }
  }
  if (checklist.schema !== 1) {
    violations.push(`checklist: "schema" must be the integer 1 (found ${JSON.stringify(checklist.schema)})`);
  }
  if (isBlank(checklist.title)) {
    violations.push("checklist: title is required");
  }
  if (isBlank(checklist.owner)) {
    violations.push("checklist: owner is required");
  }
  const reviewed = typeof checklist.reviewed_at === "string" ? checklist.reviewed_at : null;
  if (reviewed === null || !ISO_DATE.test(reviewed) || Number.isNaN(Date.parse(`${reviewed}T00:00:00Z`))) {
    violations.push("checklist: reviewed_at must be an ISO date (YYYY-MM-DD)");
  } else if (now && reviewed > now) {
    violations.push(`checklist: reviewed_at ${reviewed} is in the future`);
  }
  if (checklist.controls.length === 0) {
    violations.push("checklist: controls must not be empty");
  }
  const seen = new Set();
  for (const control of checklist.controls) {
    for (const violation of validateControl(control, { checklist, exists, issues })) {
      violations.push(violation);
    }
    if (typeof control?.id === "string") {
      if (seen.has(control.id)) {
        violations.push(`checklist: duplicate control id ${control.id}`);
      }
      seen.add(control.id);
    }
  }
  return violations;
}

/** Renders the family summary table that the ISMS document carries between the markers. */
export function renderSummary(checklist) {
  const families = Object.keys(checklist.families ?? {}).sort();
  const stats = new Map(
    families.map((family) => [
      family,
      { total: 0, Implemented: 0, Partial: 0, Planned: 0, Inherited: 0, issues: new Set() },
    ]),
  );
  for (const control of checklist.controls) {
    const family = familyOf(control.id);
    const bucket = stats.get(family);
    if (!bucket) {
      continue;
    }
    bucket.total += 1;
    if (Object.hasOwn(bucket, control.status)) {
      bucket[control.status] += 1;
    }
    const number = issueNumber(control.issue);
    if (number !== null && control.status !== "Implemented") {
      bucket.issues.add(number);
    }
  }
  const lines = [
    "_Generated from `docs/compliance/iso27001-controls.yaml` by `scripts/check-iso-controls.mjs --render`. Do not edit this table by hand._",
    "",
    "| Control family | Controls | Implemented | Partial | Planned | Inherited | Open gaps |",
    "|---|---|---|---|---|---|---|",
  ];
  const totals = { total: 0, Implemented: 0, Partial: 0, Planned: 0, Inherited: 0, issues: new Set() };
  for (const family of families) {
    const bucket = stats.get(family);
    for (const key of ["total", "Implemented", "Partial", "Planned", "Inherited"]) {
      totals[key] += bucket[key];
    }
    bucket.issues.forEach((number) => totals.issues.add(number));
    const gaps = [...bucket.issues]
      .sort((left, right) => left - right)
      .map((number) => `#${number}`)
      .join(", ");
    lines.push(
      `| ${family} ${checklist.families[family]} | ${bucket.total} | ${bucket.Implemented} | ${bucket.Partial} | ${bucket.Planned} | ${bucket.Inherited} | ${gaps || "-"} |`,
    );
  }
  const totalGaps = [...totals.issues]
    .sort((left, right) => left - right)
    .map((number) => `#${number}`)
    .join(", ");
  lines.push(
    `| **Total** | **${totals.total}** | **${totals.Implemented}** | **${totals.Partial}** | **${totals.Planned}** | **${totals.Inherited}** | ${totalGaps || "-"} |`,
  );
  return lines.join("\n");
}

/** The full marker block that belongs in the ISMS document. */
export function summaryBlock(checklist) {
  return `${SUMMARY_START}\n${renderSummary(checklist)}\n${SUMMARY_END}`;
}

function normalize(text) {
  return text
    .split("\n")
    .map((line) => line.trimEnd())
    .join("\n")
    .trim();
}

/** Extracts the text between the summary markers, or null when either marker is missing. */
export function extractSummary(ismsText) {
  const start = ismsText.indexOf(SUMMARY_START);
  const end = ismsText.indexOf(SUMMARY_END);
  if (start < 0 || end < 0 || end < start) {
    return null;
  }
  return ismsText.slice(start + SUMMARY_START.length, end);
}

/** Returns the ISMS text with its summary block replaced (or the block appended when missing). */
export function withSummary(ismsText, checklist) {
  const block = summaryBlock(checklist);
  const start = ismsText.indexOf(SUMMARY_START);
  const end = ismsText.indexOf(SUMMARY_END);
  if (start >= 0 && end > start) {
    return `${ismsText.slice(0, start)}${block}${ismsText.slice(end + SUMMARY_END.length)}`;
  }
  return `${ismsText.trimEnd()}\n\n${block}\n`;
}

/** Validates the checklist and its parity with the ISMS summary. */
export function checkIsoControls({ root, checklistPath, ismsPath, now, issues } = {}) {
  const base = resolve(root ?? ".");
  const checklist = loadChecklist(resolve(base, checklistPath ?? DEFAULT_CHECKLIST));
  const ismsFile = resolve(base, ismsPath ?? DEFAULT_ISMS);
  let isms;
  try {
    isms = readFileSync(ismsFile, "utf8");
  } catch (readError) {
    throw new GateInputError(`iso-controls: cannot read ${ismsFile} (${readError.code ?? readError.message})`);
  }
  if (isms.trim() === "") {
    throw new GateInputError(`iso-controls: ${ismsFile} is empty`);
  }
  const violations = validateChecklist(checklist, { root: base, now, issues });
  const current = extractSummary(isms);
  if (current === null) {
    violations.push(
      `iso-controls: ${ismsPath ?? DEFAULT_ISMS} has no ${SUMMARY_START} / ${SUMMARY_END} summary block`,
    );
  } else if (normalize(current) !== normalize(renderSummary(checklist))) {
    violations.push(
      `iso-controls: the ISMS summary drifted from the checklist; run node scripts/check-iso-controls.mjs --render`,
    );
  }
  return { checklist, controls: checklist.controls.length, violations };
}
