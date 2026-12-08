#!/usr/bin/env node
// Console policy (issue 429).
//
// The API client must not write production console output: production builds emit one redacted
// telemetry event through `lib/monitoring.ts` instead. ESLint enforces the same policy; this
// grep-style gate runs it separately so a config regression cannot silently re-open the hole.
//
// Policy
//   - `lib/**`: no `console.*` at all, except `lib/monitoring.ts`.
//   - `app/**` and `components/**`: `console.warn`, `console.error` and `console.info`
//     (server-route ingest) are allowed; every other console method fails.
//   - tests, stories, generated output and `node_modules` are not scanned.
//
// Usage: node scripts/check-console-usage.mjs [--root <dir>]

import { readFileSync, readdirSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

const SCANNED_ROOTS = ["app", "components", "lib"];
const EXTENSIONS = new Set([".ts", ".tsx"]);
const CLOSED_PREFIX = "lib/";
const CLOSED_ALLOWLIST = new Set(["lib/monitoring.ts"]);
const ALLOWED_METHODS = new Set(["warn", "error", "info"]);
const SKIPPED_DIRS = new Set(["node_modules", ".next", "coverage", "__tests__", "generated"]);
const CONSOLE_PATTERN = /\bconsole\s*\.\s*([A-Za-z]+)\s*\(/g;

function isTestFile(path) {
  return /\.(test|spec)\.[cm]?[jt]sx?$/.test(path) || path.endsWith(".d.ts");
}

/** Returns the console methods called in `source`. */
export function consoleMethods(source) {
  const methods = [];
  for (const match of source.matchAll(CONSOLE_PATTERN)) {
    methods.push(match[1]);
  }
  return methods;
}

/** Policy check for one repository-relative path; returns violation messages. */
export function checkFile(relPath, source) {
  const normalised = relPath.split("\\").join("/");
  if (isTestFile(normalised)) {
    return [];
  }
  if (CLOSED_ALLOWLIST.has(normalised)) {
    return [];
  }
  const methods = consoleMethods(source);
  if (normalised.startsWith(CLOSED_PREFIX)) {
    return methods.map((method) => `${normalised}: console.${method} is not allowed in lib/`);
  }
  return methods
    .filter((method) => !ALLOWED_METHODS.has(method))
    .map(
      (method) =>
        `${normalised}: console.${method} is not allowed in app/ or components/ ` +
        "(warn, error and info only)",
    );
}

function collectFiles(dir, files) {
  let entries;
  try {
    entries = readdirSync(dir, { withFileTypes: true });
  } catch {
    return;
  }
  for (const entry of entries) {
    if (entry.isDirectory()) {
      if (!SKIPPED_DIRS.has(entry.name)) {
        collectFiles(join(dir, entry.name), files);
      }
    } else if (entry.isFile()) {
      const dot = entry.name.lastIndexOf(".");
      if (dot > 0 && EXTENSIONS.has(entry.name.slice(dot))) {
        files.push(join(dir, entry.name));
      }
    }
  }
}

/** Scans a repository root; returns every policy violation. */
export function scan(root) {
  const violations = [];
  for (const scannedRoot of SCANNED_ROOTS) {
    const files = [];
    collectFiles(join(root, scannedRoot), files);
    for (const file of files.sort()) {
      const relPath = relative(root, file).split("\\").join("/");
      violations.push(...checkFile(relPath, readFileSync(file, "utf8")));
    }
  }
  return violations;
}

export function main(root = resolve(".")) {
  const violations = scan(root);
  if (violations.length > 0) {
    console.error(`console policy: ${violations.length} violation(s)`);
    for (const violation of violations) {
      console.error(`  ${violation}`);
    }
    return 1;
  }
  console.log("console policy: ok");
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
