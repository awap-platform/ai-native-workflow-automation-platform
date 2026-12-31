#!/usr/bin/env node
/**
 * Capability matrix checker (issue #309).
 *
 * Documentation that claims a capability must point at the test that proves it. This checker reads
 * the `## Capability status` tables in the AI Copilot and AI/SCRIPT security documents and enforces:
 *
 * - status is one of Implemented, Partial or Planned;
 * - an Implemented row links at least one existing test file;
 * - a Partial or Planned row links one or more issues (`#123` or `#123, #456`);
 * - capability ids are well formed and unique across the checked documents.
 *
 * Issue #729: `--issues <path>` reads a JSON snapshot of issue states and `--live [--repo <name>]`
 * reads the GitHub REST API (token from GITHUB_TOKEN or GH_TOKEN, GITHUB_API_URL respected). When
 * the state is supplied, a Partial or Planned row that points at a closed issue fails with the
 * capability id; when the repository or token is missing the live check prints that it was skipped.
 *
 * Usage: node scripts/check-capability-matrix.mjs [--root <dir>] [--docs a.md,b.md]
 *                                                [--issues <path>] [--live] [--repo <owner/name>]
 */

import { existsSync, readFileSync } from "node:fs";
import process from "node:process";
import { dirname, resolve, sep } from "node:path";
import { pathToFileURL } from "node:url";

import { GateInputError, reportUndecidable } from "./lib/gate-exit.mjs";
import { fetchIssueStates, loadIssueStates } from "./lib/issue-states.mjs";

export const STATUSES = ["Implemented", "Partial", "Planned"];
export const DEFAULT_DOCS = ["docs/ai-copilot.md", "docs/ai-and-script-security.md"];

const REQUIRED_HEADERS = ["id", "capability", "status", "evidence", "issue"];
const ID_PATTERN = /^[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+$/;
const TEST_PATH_PATTERNS = [
  /(^|\/)tests?\//,
  /(^|\/)e2e\//,
  /\.spec\.[cm]?[jt]sx?$/,
  /(Test|IT|Tests)\.java$/,
  /(^|\/)test_[^/]+\.py$/,
];
const LINK_PATTERN = /\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g;
const ISSUE_REFERENCE_PATTERN = /^#\d+(?:\s*,\s*#\d+)*$/;

/** Extracts the tracking issue numbers from one `issue` cell, or null when it is malformed. */
export function issueReferences(cell) {
  const trimmed = String(cell ?? "").replaceAll("`", "").trim();
  if (!ISSUE_REFERENCE_PATTERN.test(trimmed)) {
    return null;
  }
  return trimmed.split(",").map((part) => Number(part.trim().slice(1)));
}

/** Every tracking issue number referenced by a Partial or Planned row, in ascending order. */
export function referencedIssueNumbers(rows) {
  const numbers = new Set();
  for (const row of rows) {
    if (row.status === "Implemented") {
      continue;
    }
    for (const number of issueReferences(row.issue) ?? []) {
      numbers.add(number);
    }
  }
  return [...numbers].sort((left, right) => left - right);
}

/** Extracts the markdown link targets from one table cell, ignoring inline code spans. */
export function extractMarkdownLinks(cell) {
  const withoutCodeSpans = cell.replace(/`[^`]*`/g, "");
  return [...withoutCodeSpans.matchAll(LINK_PATTERN)].map((match) => match[1].trim());
}

/** Parses every `## Capability status` table in a document. */
export function parseCapabilityRows(markdown) {
  const rows = [];
  let inSection = false;
  let headers = null;
  for (const raw of markdown.split("\n")) {
    const line = raw.trim();
    if (/^#{2,4}\s+Capability status\b/i.test(line)) {
      inSection = true;
      headers = null;
      continue;
    }
    if (!inSection) {
      continue;
    }
    if (/^#{1,6}\s/.test(line)) {
      inSection = false;
      continue;
    }
    if (!line.startsWith("|")) {
      if (headers) {
        break;
      }
      continue;
    }
    const cells = line
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((cell) => cell.trim());
    if (!headers) {
      headers = cells.map((cell) => cell.toLowerCase());
      continue;
    }
    if (cells.every((cell) => /^:?-{2,}:?$/.test(cell))) {
      continue;
    }
    const row = {};
    headers.forEach((header, index) => {
      row[header] = cells[index] ?? "";
    });
    rows.push(row);
  }
  return rows;
}

/** Validates parsed rows; returns a list of human-readable errors. */
export function validateRows(rows, { root, docPath, issues }) {
  const errors = [];
  const seen = new Map();
  for (const row of rows) {
    const id = (row.id ?? "").replaceAll("`", "");
    if (!ID_PATTERN.test(id)) {
      errors.push(`${docPath}: invalid capability id '${row.id ?? ""}'`);
      continue;
    }
    if (!row.capability) {
      errors.push(`${docPath}: ${id} has no capability description`);
    }
    if (seen.has(id)) {
      errors.push(`${docPath}: duplicate capability id '${id}' (already used in ${seen.get(id)})`);
    } else {
      seen.set(id, docPath);
    }
    if (!STATUSES.includes(row.status)) {
      errors.push(
        `${docPath}: ${id} has status '${row.status ?? ""}' (expected ${STATUSES.join(", ")})`,
      );
      continue;
    }
    if (row.status === "Implemented") {
      const links = extractMarkdownLinks(row.evidence ?? "");
      if (links.length === 0) {
        errors.push(`${docPath}: ${id} is Implemented without a test link`);
        continue;
      }
      for (const target of links) {
        if (/^[a-z][a-z0-9+.-]*:/i.test(target) || target.startsWith("#")) {
          errors.push(`${docPath}: ${id} evidence '${target}' must be a repository test file`);
          continue;
        }
        const file = resolve(dirname(resolve(root, docPath)), target.split("#")[0]);
        if (!existsSync(file)) {
          errors.push(`${docPath}: ${id} evidence '${target}' does not exist`);
          continue;
        }
        const normalized = file.split(sep).join("/");
        if (!TEST_PATH_PATTERNS.some((pattern) => pattern.test(normalized))) {
          errors.push(`${docPath}: ${id} evidence '${target}' is not a test file`);
        }
      }
    } else {
      const references = issueReferences(row.issue);
      if (references === null) {
        const found = String(row.issue ?? "").trim();
        errors.push(
          found === ""
            ? `${docPath}: ${id} is ${row.status} and must link an issue (for example #294)`
            : `${docPath}: ${id} is ${row.status} and must link an issue (for example #294); found '${found}'`,
        );
      } else {
        for (const number of references) {
          if (issues?.get(number) === "closed") {
            errors.push(
              `${docPath}: ${id} is ${row.status} and tracking issue #${number} is closed`,
            );
          }
        }
      }
    }
  }
  return errors;
}

/** Checks every configured document; returns the rows seen and the accumulated errors. */
export function checkDocuments({ root = process.cwd(), docs = DEFAULT_DOCS, issues } = {}) {
  const errors = [];
  // Inputs the gate could not evaluate at all (missing, empty, no table, missing column). These
  // make the script exit 2 instead of reporting a documentation finding (issue #525).
  const inputErrors = [];
  const rows = [];
  const ids = new Map();
  for (const docPath of docs) {
    const file = resolve(root, docPath);
    if (!existsSync(file)) {
      const message = `${docPath}: document does not exist`;
      errors.push(message);
      inputErrors.push(message);
      continue;
    }
    const markdown = readFileSync(file, "utf8");
    if (markdown.trim() === "") {
      const message = `${docPath}: document is empty`;
      errors.push(message);
      inputErrors.push(message);
      continue;
    }
    const parsed = parseCapabilityRows(markdown);
    if (parsed.length === 0) {
      const message = `${docPath}: no '## Capability status' table found`;
      errors.push(message);
      inputErrors.push(message);
      continue;
    }
    const headers = Object.keys(parsed[0]);
    for (const header of REQUIRED_HEADERS) {
      if (!headers.includes(header)) {
        const message = `${docPath}: capability table is missing the '${header}' column`;
        errors.push(message);
        inputErrors.push(message);
      }
    }
    for (const row of parsed) {
      rows.push({ docPath, ...row });
    }
    errors.push(...validateRows(parsed, { root, docPath, issues }));
    for (const row of parsed) {
      const id = (row.id ?? "").replaceAll("`", "");
      if (id && ids.has(id)) {
        errors.push(`${docPath}: duplicate capability id '${id}' (already used in ${ids.get(id)})`);
      } else if (id) {
        ids.set(id, docPath);
      }
    }
  }
  return { rows, errors, inputErrors };
}

function parseArgs(argv) {
  const options = { root: process.cwd(), docs: DEFAULT_DOCS, issues: undefined, live: false, repo: undefined };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (flag === "--live") {
      options.live = true;
    } else if (flag === "--root" && argv[index + 1]) {
      options.root = resolve(argv[index + 1]);
      index += 1;
    } else if (flag === "--docs" && argv[index + 1]) {
      options.docs = argv[index + 1]
        .split(",")
        .map((value) => value.trim())
        .filter(Boolean);
      index += 1;
    } else if (flag === "--issues" && argv[index + 1]) {
      options.issues = argv[index + 1];
      index += 1;
    } else if (flag === "--repo" && argv[index + 1]) {
      options.repo = argv[index + 1];
      index += 1;
    }
  }
  return options;
}

async function resolveIssueStates(options) {
  if (options.issues) {
    return loadIssueStates(resolve(options.root, options.issues), "capability-matrix");
  }
  if (!options.live) {
    return undefined;
  }
  const repo = options.repo || process.env.GITHUB_REPOSITORY || "";
  const token = process.env.GITHUB_TOKEN || process.env.GH_TOKEN || "";
  if (!repo || !token) {
    console.log(
      "capability-matrix: live issue state unavailable (repository or token is missing); skipped",
    );
    return undefined;
  }
  const { rows } = checkDocuments({ root: options.root, docs: options.docs });
  const numbers = referencedIssueNumbers(rows);
  if (numbers.length === 0) {
    return undefined;
  }
  return fetchIssueStates(numbers, {
    repo,
    token,
    label: "capability-matrix",
    apiUrl: process.env.GITHUB_API_URL,
  });
}

export async function main(argv = process.argv.slice(2)) {
  try {
    const options = parseArgs(argv);
    const issues = await resolveIssueStates(options);
    const { rows, errors, inputErrors } = checkDocuments({
      root: options.root,
      docs: options.docs,
      issues,
    });
    if (inputErrors.length > 0) {
      // The documents could not be evaluated (missing, empty, wrong format): exit 2, not a finding.
      return reportUndecidable(
        "capability-matrix",
        new GateInputError(`capability-matrix: ${inputErrors.join("; ")}`),
      );
    }
    if (errors.length > 0) {
      for (const error of errors) {
        console.error(`FAIL: ${error}`);
      }
      console.error(`Capability matrix check failed with ${errors.length} error(s).`);
      return 1;
    }
    console.log(`Capability matrix check passed for ${rows.length} capabilities.`);
    return 0;
  } catch (error) {
    return reportUndecidable("capability-matrix", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().then((code) => {
    process.exitCode = code;
  });
}
