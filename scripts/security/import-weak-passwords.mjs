#!/usr/bin/env node
// Importer for the bundled weak-password list (issue 533).
//
// The password policy rejects the 10 000 most common passwords from a file that shipped once, with no
// recorded source, date or update path. This script makes the file reproducible:
//
//   node scripts/security/import-weak-passwords.mjs --download
//   node scripts/security/import-weak-passwords.mjs --input /tmp/10k-most-common.txt
//
// It normalises (trim, lower-case, drop blanks and comments), de-duplicates, sorts, enforces a
// minimum count, and writes the list with a provenance header plus a sibling `.sha256` that the
// loader verifies at startup.
//
// Exit codes follow the repository contract: 0 written (or already current), 1 the output is
// unusable (too few entries), 2 the input could not be read or parsed.

import { createHash } from "node:crypto";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

export const SOURCE_URL =
  "https://raw.githubusercontent.com/danielmiessler/SecLists/master/Passwords/Common-Credentials/10k-most-common.txt";
export const SOURCE_NAME = "SecLists 10k-most-common.txt";
export const SOURCE_LICENSE = "MIT";
export const MINIMUM_ENTRIES = 9_000;
export const DEFAULT_TARGET = "backend/identity/src/main/resources/security/weak-passwords.txt";
const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const MAX_ENTRY_LENGTH = 128;

/** Every line of the header starts with `#`; the loader skips them. */
export const HEADER_PREFIX = "#";

/** Reads and normalises the raw word list: trimmed, lower-cased, blanks and comments dropped. */
export function normaliseEntries(text) {
  const entries = new Set();
  for (const raw of String(text ?? "").split("\n")) {
    const line = raw.trim();
    if (line === "" || line.startsWith(HEADER_PREFIX)) {
      continue;
    }
    if (line.length > MAX_ENTRY_LENGTH) {
      throw new Error(`entry longer than ${MAX_ENTRY_LENGTH} characters at line: ${line.slice(0, 16)}…`);
    }
    entries.add(line.toLowerCase());
  }
  return [...entries].sort();
}

/** The file body: a provenance header, then one entry per line. */
export function renderList(entries, { retrieved, sha256 }) {
  return [
    `${HEADER_PREFIX} Bundled weak-password list. Generated file: do not edit by hand (issue 533).`,
    `${HEADER_PREFIX} source: ${SOURCE_NAME} (${SOURCE_LICENSE})`,
    `${HEADER_PREFIX} source-url: ${SOURCE_URL}`,
    `${HEADER_PREFIX} retrieved: ${retrieved}`,
    `${HEADER_PREFIX} entries: ${entries.length}`,
    `${HEADER_PREFIX} sha256: ${sha256}`,
    `${HEADER_PREFIX} refresh: node scripts/security/import-weak-passwords.mjs --download`,
    ...entries,
    "",
  ].join("\n");
}

/**
 * SHA-256 of the canonical entry set: one sorted entry per line, no header.
 *
 * <p>The set is sorted here, not by the caller, so the checksum is the same whatever order the
 * caller passes — which is exactly what the Java loader recomputes at startup.
 */
export function canonicalSha256(entries) {
  return createHash("sha256")
    .update(`${[...entries].sort().join("\n")}\n`, "utf8")
    .digest("hex");
}

/** The sibling checksum file body. */
export function renderChecksum(sha256) {
  return `${sha256}\n`;
}

function parseArguments(argv) {
  const options = { target: resolve(ROOT, DEFAULT_TARGET), download: false, input: null, now: new Date() };
  for (let index = 0; index < argv.length; index += 1) {
    const value = argv[index + 1];
    switch (argv[index]) {
      case "--download":
        options.download = true;
        break;
      case "--input":
        options.input = value;
        index += 1;
        break;
      case "--target":
        options.target = resolve(value);
        index += 1;
        break;
      case "--date":
        options.now = new Date(value);
        index += 1;
        break;
      default:
        throw new Error(`Unknown argument: ${argv[index]}`);
    }
  }
  if (!options.download && !options.input) {
    throw new Error("Pass --download or --input <file>");
  }
  return options;
}

async function readInput(options) {
  if (options.input) {
    return readFileSync(options.input, "utf8");
  }
  const response = await fetch(SOURCE_URL);
  if (!response.ok) {
    throw new Error(`download failed: ${response.status} ${response.statusText}`);
  }
  return response.text();
}

export async function main(argv = process.argv.slice(2)) {
  const options = parseArguments(argv);
  let text;
  try {
    text = await readInput(options);
  } catch (error) {
    console.error(`import-weak-passwords: cannot read the source (${error.message})`);
    return 2;
  }
  const entries = normaliseEntries(text);
  if (entries.length < MINIMUM_ENTRIES) {
    console.error(
      `import-weak-passwords: ${entries.length} unique entries is below the ${MINIMUM_ENTRIES} ` +
        "minimum; refusing to ship a list that weakens the policy.",
    );
    return 1;
  }
  const sha256 = canonicalSha256(entries);
  const retrieved = options.now.toISOString().slice(0, 10);
  const body = renderList(entries, { retrieved, sha256 });
  const checksumPath = `${options.target}.sha256`;
  const unchanged =
    existsSync(options.target) &&
    readFileSync(options.target, "utf8") === body &&
    existsSync(checksumPath) &&
    readFileSync(checksumPath, "utf8") === renderChecksum(sha256);
  if (unchanged) {
    console.log(`import-weak-passwords: ${options.target} is already current (${entries.length}).`);
    return 0;
  }
  writeFileSync(options.target, body, "utf8");
  writeFileSync(checksumPath, renderChecksum(sha256), "utf8");
  console.log(
    `import-weak-passwords: wrote ${entries.length} entries to ${options.target} (sha256 ${sha256}).`,
  );
  return 0;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main()
    .then((code) => {
      process.exitCode = code;
    })
    .catch((error) => {
      console.error(`import-weak-passwords: ${error.message}`);
      process.exitCode = 2;
    });
}
