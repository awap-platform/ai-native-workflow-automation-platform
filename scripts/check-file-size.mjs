#!/usr/bin/env node
// File-size budget with a ratchet (issue 432).
//
// Three files carried outsized change cost (frontend/lib/api.ts, ai-layer/app/copilot/agent.py,
// WorkflowEngineService.java). This guard stops new files from reaching the same state and makes
// the existing debt visible and monotonically decreasing, like the inline-style and coverage
// ratchets.
//
// Rules
//   - Count non-blank, non-comment lines (CRLF normalised).
//   - Budgets: Java <= 500, TypeScript/TSX <= 400, Python <= 500, SQL migrations <= 300.
//   - Generated files (`**/generated/**`, `*.d.ts`, `*_pb2.py`), build output, tests output and
//     dependencies are never counted.
//   - A file in the baseline may only shrink; a new offender fails; a baseline entry whose file
//     disappeared, that dropped below the budget, or that has no `issue` fails.
//
// Usage:
//   node scripts/check-file-size.mjs --check [--summary <file>]
//   node scripts/check-file-size.mjs --write-baseline

import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { dirname, extname, join, relative, resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const THRESHOLDS = { java: 500, typescript: 400, python: 500, sql: 300 };

export const SKIPPED_DIRS = new Set([
  ".git",
  "node_modules",
  "target",
  ".next",
  "dist",
  "build",
  "coverage",
  ".venv",
  "venv",
  "generated",
  "playwright-report",
  "test-results",
  "a11y-report",
  "references",
  ".bin",
]);

const LANGUAGE_BY_EXTENSION = {
  ".java": "java",
  ".ts": "typescript",
  ".tsx": "typescript",
  ".py": "python",
  ".sql": "sql",
};

const COMMENT_PREFIXES = ["//", "#", "*", "/*", "*/", "--", "REM "];

/** Language for a path, or null when the file is not budgeted. */
export function languageOf(path) {
  const normalised = path.split("\\").join("/");
  if (normalised.endsWith(".d.ts") || normalised.endsWith("_pb2.py")) {
    return null;
  }
  if (normalised.endsWith(".sql")) {
    return /\/(migration|migrations)\//.test(normalised) ? "sql" : null;
  }
  return LANGUAGE_BY_EXTENSION[extname(normalised)] ?? null;
}

/** Counts non-blank, non-comment lines with CRLF normalised. */
export function countCountableLines(content) {
  return content
    .replace(/\r\n/g, "\n")
    .split("\n")
    .filter((line) => {
      const trimmed = line.trim();
      if (trimmed === "") {
        return false;
      }
      return !COMMENT_PREFIXES.some((prefix) => trimmed.startsWith(prefix));
    }).length;
}

function collect(dir, files) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) {
      if (!SKIPPED_DIRS.has(entry.name)) {
        collect(join(dir, entry.name), files);
      }
    } else if (entry.isFile()) {
      files.push(join(dir, entry.name));
    }
  }
}

/** Returns every file over its budget: `[{path, lines, language}]`. */
export function scan(root) {
  const files = [];
  collect(root, files);
  const offenders = [];
  for (const file of files) {
    const relPath = relative(root, file).split("\\").join("/");
    const language = languageOf(relPath);
    if (!language) {
      continue;
    }
    const content = readFileSync(file, "utf8");
    if (content.includes("\u0000")) {
      continue; // Binary file: skipped, never counted.
    }
    const lines = countCountableLines(content);
    if (lines > THRESHOLDS[language]) {
      offenders.push({ path: relPath, lines, language });
    }
  }
  return offenders.sort((a, b) => b.lines - a.lines || a.path.localeCompare(b.path));
}

/** Compares the scan with the baseline; returns violation strings. */
export function evaluate(offenders, baseline, fileExists) {
  const violations = [];
  const entries = new Map((baseline.entries ?? []).map((entry) => [entry.path, entry]));
  for (const offender of offenders) {
    const entry = entries.get(offender.path);
    if (!entry) {
      violations.push(
        `new oversized file: ${offender.path} has ${offender.lines} countable lines ` +
          `(budget ${THRESHOLDS[offender.language]}); split it or add a reasoned baseline entry`,
      );
      continue;
    }
    if (typeof entry.issue !== "string" || entry.issue.trim() === "") {
      violations.push(`baseline entry without an issue: ${offender.path}`);
    }
    if (offender.lines > entry.lines) {
      violations.push(
        `baseline file grew: ${offender.path} was ${entry.lines} lines, now ${offender.lines}`,
      );
    }
  }
  for (const entry of entries.values()) {
    if (!fileExists(entry.path)) {
      violations.push(`stale baseline entry (file is gone): ${entry.path}`);
      continue;
    }
    if (!offenders.some((offender) => offender.path === entry.path)) {
      violations.push(
        `stale baseline entry (now within budget): ${entry.path}; run --write-baseline`,
      );
    }
  }
  return violations;
}

function defaultIssue(path) {
  if (path.startsWith("ai-layer/")) {
    return "WP-35";
  }
  if (path.startsWith("frontend/")) {
    return "WP-13";
  }
  return "WP-11";
}

/** Rebuilds the baseline, preserving an existing issue for a path and assigning by area. */
export function buildBaseline(offenders, previous) {
  const issues = new Map((previous?.entries ?? []).map((entry) => [entry.path, entry.issue]));
  return {
    description:
      "Files over the size budget. Every entry names the refactor work package that owns it; " +
      "an entry may only shrink. Regenerate with --write-baseline, never by hand.",
    thresholds: THRESHOLDS,
    entries: offenders.map((offender) => ({
      path: offender.path,
      lines: offender.lines,
      issue: issues.get(offender.path) ?? defaultIssue(offender.path),
    })),
  };
}

function summary(offenders, violations) {
  const rows = offenders.map(
    (offender) => `| \`${offender.path}\` | ${offender.lines} | ${THRESHOLDS[offender.language]} |`,
  );
  return [
    "### File size budget",
    "",
    violations.length === 0 ? "Result: pass" : `Result: fail (${violations.length} violation(s))`,
    "",
    "| File | Countable lines | Budget |",
    "| --- | --- | --- |",
    ...rows,
    "",
  ].join("\n");
}

export function main(argv = process.argv.slice(2), root = resolve(".")) {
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
  const baselinePath = join(root, args.get("baseline") || "scripts/file-size-baseline.json");
  const offenders = scan(root);

  if (args.has("write-baseline")) {
    const previous = existsSync(baselinePath)
      ? JSON.parse(readFileSync(baselinePath, "utf8"))
      : null;
    mkdirSync(dirname(baselinePath), { recursive: true });
    writeFileSync(baselinePath, `${JSON.stringify(buildBaseline(offenders, previous), null, 2)}\n`);
    console.log(`File size baseline written to ${baselinePath} (${offenders.length} entries)`);
    return 0;
  }

  const baseline = existsSync(baselinePath)
    ? JSON.parse(readFileSync(baselinePath, "utf8"))
    : { entries: [] };
  const violations = evaluate(offenders, baseline, (path) => existsSync(join(root, path)));
  if (args.has("summary") && args.get("summary")) {
    writeFileSync(args.get("summary"), summary(offenders, violations));
  }
  if (violations.length > 0) {
    console.error(`file size: ${violations.length} violation(s)`);
    for (const violation of violations) {
      console.error(`  ${violation}`);
    }
    return 1;
  }
  console.log(`file size: ok (${offenders.length} baselined file(s) within the ratchet)`);
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
