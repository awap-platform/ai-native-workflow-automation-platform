#!/usr/bin/env node
// Frontend changed-line coverage gate (issue #416).
//
// Parses `git diff --unified=0` added lines and fails when a changed statement in `components/` or
// `lib/` has zero coverage in the Istanbul `coverage-final.json`. Test files and type declarations
// are excluded. When no coverage file or no base diff is available the gate is a no-op so a local
// run without a baseline checkout is not a false failure.

import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

const SOURCE_PATTERN = /^(components|lib)\/.*\.(ts|tsx)$/;
const IGNORED_PATTERN = /(__tests__|\.test\.|\.d\.ts$)/;

export function parseAddedLines(diffText) {
  const files = new Map();
  let current = null;
  for (const line of diffText.split("\n")) {
    if (line.startsWith("+++ b/")) {
      current = line.slice("+++ b/".length);
      continue;
    }
    const hunk = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@/.exec(line);
    if (!hunk || !current) {
      continue;
    }
    const start = Number(hunk[1]);
    const count = hunk[2] === undefined ? 1 : Number(hunk[2]);
    if (count <= 0) {
      continue;
    }
    const set = files.get(current) ?? new Set();
    for (let offset = 0; offset < count; offset += 1) {
      set.add(start + offset);
    }
    files.set(current, set);
  }
  return files;
}

export function uncoveredChangedStatements(coverage, changedFiles, maxUncovered = 0) {
  const violations = [];
  let uncovered = 0;
  for (const [file, lines] of changedFiles.entries()) {
    if (!SOURCE_PATTERN.test(file) || IGNORED_PATTERN.test(file)) {
      continue;
    }
    const key = Object.keys(coverage).find((entry) => entry.endsWith(`/${file}`) || entry === file);
    if (!key) {
      continue;
    }
    const statements = coverage[key]?.statementMap ?? {};
    const counts = coverage[key]?.s ?? {};
    let fileUncovered = 0;
    for (const [id, statement] of Object.entries(statements)) {
      const line = Number(statement?.start?.line ?? 0);
      if (lines.has(line) && Number(counts[id] ?? 0) === 0) {
        fileUncovered += 1;
      }
    }
    if (fileUncovered > 0) {
      uncovered += fileUncovered;
      violations.push(`${file}: ${fileUncovered} uncovered changed statement(s)`);
    }
  }
  if (uncovered > maxUncovered) {
    violations.push(`total uncovered changed statements ${uncovered} > ${maxUncovered}`);
  }
  return violations;
}

export function main(argv = process.argv.slice(2)) {
  const args = new Map();
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index];
    if (token.startsWith("--")) {
      const [key, inline] = token.slice(2).split("=");
      args.set(key, inline ?? argv[index + 1] ?? "");
      if (inline === undefined) {
        index += 1;
      }
    }
  }
  const coveragePath = resolve(args.get("coverage") || "coverage/coverage-final.json");
  const base = args.get("base") || "origin/main";
  let coverage;
  try {
    coverage = JSON.parse(readFileSync(coveragePath, "utf8"));
  } catch {
    console.log("No Istanbul coverage-final.json; changed-line gate skipped.");
    return 0;
  }
  let diff;
  try {
    diff = execFileSync(
      "git",
      ["diff", "--unified=0", `${base}...HEAD`, "--", "components", "lib"],
      { encoding: "utf8" },
    );
  } catch {
    console.log(`Cannot diff against ${base}; changed-line gate skipped.`);
    return 0;
  }
  const changed = parseAddedLines(diff);
  if (changed.size === 0) {
    console.log("No changed source lines; changed-line gate passed.");
    return 0;
  }
  const violations = uncoveredChangedStatements(
    coverage,
    changed,
    Number(args.get("max-uncovered") || 0),
  );
  const regressions = violations.filter((violation) => !violation.startsWith("total "));
  if (regressions.length > 0) {
    violations.forEach((violation) => console.error(`FAIL: ${violation}`));
    return 1;
  }
  console.log(`Changed-line coverage passed for ${changed.size} changed file(s).`);
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
