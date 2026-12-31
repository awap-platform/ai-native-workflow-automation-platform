#!/usr/bin/env node
// Documentation drift gate (issue 431).
//
// Three claims in the documentation produce cost when they drift from the code:
//
//   1. README capability rows must carry a status from a closed set and link to both the
//      implementation and the test/eval/fixture that proves it.
//   2. Every CLAUDE.md governance rule must name a verification surface (a link into the
//      workflows/scripts) and state its enforcement gap explicitly ("None" is a claim too).
//   3. The version matrix is single-sourced in scripts/version-matrix.json and must agree with
//      COMPATIBILITY.md, README.md and CLAUDE.md.
//
// Usage: node scripts/check-docs-drift.mjs [--root <dir>]

import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const STATUSES = new Set(["Implemented", "Partial", "Not implemented"]);

const CAPABILITY_HEADING = "## AI layer capabilities";
const GOVERNANCE_HEADING = "# Governance & Verification Rules";
const LINK_PATTERN = /\[[^\]]*\]\(([^)]+)\)/g;

/** Labels in COMPATIBILITY.md mapped to the canonical matrix keys. */
export const COMPATIBILITY_LABELS = {
  Java: "java",
  "Spring Boot": "springBoot",
  Maven: "maven",
  TypeScript: "typescript",
  "Next.js": "next",
  React: "react",
  "Node.js": "node",
  pnpm: "pnpm",
  Python: "python",
  FastAPI: "fastapi",
  LangChain: "langchain",
  LangGraph: "langgraph",
};

function section(markdown, heading) {
  const start = markdown.indexOf(heading);
  if (start < 0) {
    return "";
  }
  const rest = markdown.slice(start + heading.length);
  const end = rest.search(/\n#{1,2} /);
  return end < 0 ? rest : rest.slice(0, end);
}

function tableRows(markdown) {
  return markdown
    .split("\n")
    .filter((line) => line.trim().startsWith("|"))
    .filter((line) => !/^\|\s*-+/.test(line.trim()))
    .map((line) =>
      line
        .split("|")
        .slice(1, -1)
        .map((cell) => cell.trim()),
    )
    .filter((cells) => cells.length > 0);
}

/** Repository-relative link targets that are neither external nor pure anchors. */
export function localLinks(text) {
  const links = [];
  for (const match of text.matchAll(LINK_PATTERN)) {
    const target = match[1].trim();
    if (/^(https?:|mailto:|#)/.test(target)) {
      continue;
    }
    links.push(target.split("#")[0]);
  }
  return links;
}

/** Validates the README capability table. Returns violation strings. */
export function validateCapabilities(markdown, fileExists) {
  const violations = [];
  const rows = tableRows(section(markdown, CAPABILITY_HEADING)).filter(
    (cells) => cells[0] !== "Capability",
  );
  if (rows.length === 0) {
    return [`${CAPABILITY_HEADING}: no capability rows found`];
  }
  for (const cells of rows) {
    const name = cells[0] ?? "";
    const status = cells[1] ?? "";
    if (!STATUSES.has(status)) {
      violations.push(
        `capability "${name}": status "${status}" is not one of ${[...STATUSES].join(", ")}`,
      );
    }
    const links = localLinks(cells.join(" "));
    if (links.length < 2) {
      violations.push(
        `capability "${name}": needs a link to the implementation and to its proof (found ${links.length})`,
      );
      continue;
    }
    for (const link of links) {
      if (!fileExists(link)) {
        violations.push(`capability "${name}": link target does not exist: ${link}`);
      }
    }
  }
  return violations;
}

/**
 * The issue references in a Gap cell: `#123`, `[#123](...)` or a bare markdown link to an issue.
 * Returns `{ issues, malformed }` where `issues` are valid numeric references and `malformed` are
 * every `#token` that is not a positive issue number.
 */
export function gapIssueReferences(gap) {
  const prose = String(gap ?? "").replace(/\]\([^)]*\)/g, "]");
  const issues = [];
  const malformed = [];
  for (const match of prose.matchAll(/#([^\s)\].,;]*)/g)) {
    const token = match[1];
    if (/^\d+$/.test(token)) {
      issues.push(Number(token));
    } else {
      malformed.push(`#${token}`);
    }
  }
  return { issues, malformed };
}

/** Every issue number referenced by a governance Gap cell in CLAUDE.md (nightly closure check). */
export function governanceGapIssues(markdown) {
  const rows = tableRows(section(markdown, GOVERNANCE_HEADING)).filter(
    (cells) => cells[0] !== "Rule Group",
  );
  const issues = new Set();
  for (const cells of rows) {
    for (const issue of gapIssueReferences(cells[3] ?? "").issues) {
      issues.add(issue);
    }
  }
  return [...issues].sort((left, right) => left - right);
}

/**
 * Issue 550: a Gap cell is exactly "None" or contains a link to an issue (#123) or a tracked file.
 * A plain sentence is invisible debt and fails; uppercase/spurious "none" is handled explicitly.
 */
export function validateGapCell(rawGap, fileExists) {
  const gap = String(rawGap ?? "").trim();
  if (gap === "") {
    return ['the Gap cell must say "None" or name the gap'];
  }
  if (gap === "None") {
    return [];
  }
  if (gap.toLowerCase().startsWith("none")) {
    return ['the Gap cell must be exactly "None" (capitalised, no extra text)'];
  }
  const violations = [];
  for (const link of localLinks(gap)) {
    if (!fileExists(link)) {
      violations.push(`the Gap cell links a missing tracked file: ${link}`);
    }
  }
  const { issues, malformed } = gapIssueReferences(gap);
  if (malformed.length > 0) {
    violations.push(`the Gap cell has a malformed issue reference: ${malformed.join(", ")}`);
  }
  if (issues.length === 0 && localLinks(gap).length === 0) {
    violations.push(
      'the Gap cell must be exactly "None" or link a tracking issue (#123) or a tracked file',
    );
  }
  return violations;
}

/** Validates the CLAUDE.md governance table. Returns violation strings. */
export function validateGovernance(markdown, fileExists) {
  const violations = [];
  const rows = tableRows(section(markdown, GOVERNANCE_HEADING)).filter(
    (cells) => cells[0] !== "Rule Group",
  );
  if (rows.length === 0) {
    return [`${GOVERNANCE_HEADING}: no governance rows found`];
  }
  for (const cells of rows) {
    const name = cells[0] ?? "";
    if (cells.length < 4) {
      violations.push(`governance "${name}": needs Rule Group | Verification Tool | Enforced by | Gap`);
      continue;
    }
    const links = localLinks(cells.join(" "));
    if (links.length === 0) {
      violations.push(`governance "${name}": no link to the verification surface`);
    }
    for (const link of links) {
      if (!fileExists(link)) {
        violations.push(`governance "${name}": link target does not exist: ${link}`);
      }
    }
    const gap = cells[3] ?? "";
    for (const violation of validateGapCell(gap, fileExists)) {
      violations.push(`governance "${name}": ${violation}`);
    }
  }
  return violations;
}

/** Validates the version matrix against the three documents. Returns violation strings. */
export function validateVersions(matrix, docs) {
  const violations = [];
  const compatibility = docs.compatibility ?? "";
  for (const [label, key] of Object.entries(COMPATIBILITY_LABELS)) {
    const value = matrix[key];
    if (typeof value !== "string") {
      violations.push(`version-matrix.json: missing "${key}"`);
      continue;
    }
    const row = compatibility
      .split("\n")
      .find((line) => line.trim().startsWith(`| ${label} |`));
    if (!row) {
      violations.push(`COMPATIBILITY.md: no row for "${label}"`);
      continue;
    }
    const cell = row.split("|")[2]?.trim() ?? "";
    if (!cell.startsWith(value)) {
      violations.push(
        `COMPATIBILITY.md: "${label}" says "${cell}" but version-matrix.json says "${value}"`,
      );
    }
  }
  const required = [
    ["README.md", `Java ${matrix.java}`],
    ["README.md", `Spring Boot ${matrix.springBoot}`],
    ["README.md", `Python ${matrix.python}`],
    ["CLAUDE.md", `Java ${matrix.java}`],
    ["CLAUDE.md", `Python ${matrix.python}`],
  ];
  const bodies = { "README.md": docs.readme ?? "", "CLAUDE.md": docs.claude ?? "" };
  for (const [file, needle] of required) {
    if (!bodies[file].includes(needle)) {
      violations.push(`${file}: missing the canonical version string "${needle}"`);
    }
  }
  return violations;
}

export function check(root) {
  const read = (path) => readFileSync(join(root, path), "utf8");
  const fileExists = (path) => existsSync(join(root, path));
  const matrix = JSON.parse(read("scripts/version-matrix.json"));
  return [
    ...validateCapabilities(read("README.md"), fileExists),
    ...validateGovernance(read("CLAUDE.md"), fileExists),
    ...validateVersions(matrix, {
      compatibility: read("COMPATIBILITY.md"),
      readme: read("README.md"),
      claude: read("CLAUDE.md"),
    }),
  ];
}

export function main(argv = process.argv.slice(2), root = resolve(".")) {
  const rootIndex = argv.indexOf("--root");
  const base = rootIndex >= 0 && argv[rootIndex + 1] ? resolve(argv[rootIndex + 1]) : root;
  const violations = check(base);
  if (violations.length > 0) {
    console.error(`docs drift: ${violations.length} violation(s)`);
    for (const violation of violations) {
      console.error(`  ${violation}`);
    }
    return 1;
  }
  console.log("docs drift: ok");
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
