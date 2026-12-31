// Dependency lockfile guard for the glob and minimatch advisories (issue 734).
//
// The frontend lockfile must not resolve a version inside any open Dependabot range for the glob
// or minimatch families. Each advisory range is collapsed to its vulnerable union and the first
// fixed version: glob >=9.2.0 <15.0.14 (fixed 15.0.14) and minimatch >=7.0.0 <11.0.8 (fixed
// 11.0.8). Entries outside those ranges (for example minimatch 3.x for ESLint) stay allowed.
// Every entry must also carry a well-formed sha256/sha384/sha512 integrity hash.

import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const LOCK_PATH = "frontend/pnpm-lock.yaml";
const GUARDED_PACKAGES = ["glob", "minimatch"];
export const VULNERABLE_RANGES = [
  { package: "glob", min: "9.2.0", fixed: "15.0.14" },
  { package: "minimatch", min: "7.0.0", fixed: "11.0.8" },
];
const INTEGRITY = /^sha(?:256|384|512)-[A-Za-z0-9+/]+={0,2}$/;
const ENTRY = /^ {2}'?((?:@[a-z0-9._-]+\/)?[a-z0-9._-]+)@([^':]+)'?:$/;

/** Parses every package entry block in the `packages:` section of a pnpm lockfile. */
export function lockPackageEntries(lockText) {
  const entries = [];
  let inPackages = false;
  let current = null;
  for (const line of String(lockText ?? "").split(/\r?\n/)) {
    if (line === "packages:") {
      inPackages = true;
      current = null;
      continue;
    }
    if (!inPackages) {
      continue;
    }
    if (/^\S/.test(line)) {
      inPackages = false;
      current = null;
      continue;
    }
    const match = ENTRY.exec(line);
    if (match) {
      current = { name: match[1], version: match[2], body: "" };
      entries.push(current);
      continue;
    }
    if (current) {
      current.body += `${line}\n`;
    }
  }
  return entries.map((entry) => ({
    name: entry.name,
    version: entry.version,
    integrity: /resolution: \{integrity: ([^,}\s]+)/.exec(entry.body)?.[1] ?? null,
  }));
}

function compareVersions(left, right) {
  const a = left.split(".").map(Number);
  const b = right.split(".").map(Number);
  for (let index = 0; index < Math.max(a.length, b.length); index += 1) {
    const difference = (a[index] ?? 0) - (b[index] ?? 0);
    if (difference !== 0) {
      return difference;
    }
  }
  return 0;
}

/** Returns the guard violations for one lockfile text. */
export function checkLockfile(lockText, { lockPath = LOCK_PATH } = {}) {
  if (!/^packages:$/m.test(String(lockText ?? ""))) {
    return [`${lockPath}: malformed pnpm lockfile (no packages section)`];
  }
  const allEntries = lockPackageEntries(lockText);
  if (allEntries.length === 0) {
    return [`${lockPath}: malformed pnpm lockfile (no package entries)`];
  }
  const violations = [];
  const guarded = allEntries.filter((entry) => GUARDED_PACKAGES.includes(entry.name));
  for (const name of GUARDED_PACKAGES) {
    if (!guarded.some((entry) => entry.name === name)) {
      violations.push(`${lockPath}: missing lockfile entry for ${name}`);
    }
  }
  const seen = new Set();
  for (const entry of guarded) {
    const key = `${entry.name}@${entry.version}`;
    if (seen.has(key)) {
      continue;
    }
    seen.add(key);
    if (!INTEGRITY.test(entry.integrity ?? "")) {
      violations.push(`${lockPath}: ${key} has an unexpected integrity value`);
    }
    const range = VULNERABLE_RANGES.find((candidate) => candidate.package === entry.name);
    if (
      range &&
      compareVersions(entry.version, range.min) >= 0 &&
      compareVersions(entry.version, range.fixed) < 0
    ) {
      violations.push(`${lockPath}: vulnerable ${key} (fixed in ${range.fixed})`);
    }
  }
  return violations;
}

/** Reads a lockfile from disk and returns the guard violations; an unreadable file is a violation. */
export function checkLockfileFile(path, { lockPath = LOCK_PATH } = {}) {
  let content;
  try {
    content = readFileSync(path, "utf8");
  } catch (readError) {
    return [`${lockPath}: cannot read lockfile ${path} (${readError.code ?? readError.message})`];
  }
  return checkLockfile(content, { lockPath });
}

const HASH = `sha512-${"A".repeat(64)}==`;

function lockfile(entries) {
  return [
    "lockfileVersion: '9.0'",
    "",
    "packages:",
    ...entries.flatMap(([spec, integrity]) => [
      `  ${spec}:`,
      `    resolution: {integrity: ${integrity}}`,
      "",
    ]),
    "snapshots:",
    "",
  ].join("\n");
}

test("dependencyVersionGuard.test.mjs accepts the committed frontend lockfile", () => {
  const lockPath = join(ROOT, LOCK_PATH);
  assert.deepEqual(checkLockfileFile(lockPath), []);
  const entries = lockPackageEntries(readFileSync(lockPath, "utf8"));
  const globs = entries.filter((entry) => entry.name === "glob");
  const minimatches = entries.filter((entry) => entry.name === "minimatch");
  assert.ok(globs.length > 0, "expected a glob entry");
  assert.ok(minimatches.length > 0, "expected a minimatch entry");
  for (const entry of globs) {
    assert.ok(compareVersions(entry.version, "15.0.14") >= 0 || compareVersions(entry.version, "9.2.0") < 0, entry.version);
  }
  for (const entry of minimatches) {
    assert.ok(compareVersions(entry.version, "11.0.8") >= 0 || compareVersions(entry.version, "7.0.0") < 0, entry.version);
  }
});

test("dependencyVersionGuard.test.mjs rejects vulnerable minimatch versions with name and version", () => {
  for (const version of ["9.0.9", "10.2.6", "11.0.7"]) {
    const violations = checkLockfile(
      lockfile([
        [`glob@15.0.20`, HASH],
        [`minimatch@${version}`, HASH],
      ]),
    );
    assert.deepEqual(violations, [
      `${LOCK_PATH}: vulnerable minimatch@${version} (fixed in 11.0.8)`,
    ]);
  }
});

test("dependencyVersionGuard.test.mjs rejects vulnerable glob versions with name and version", () => {
  for (const version of ["10.5.0", "13.0.7", "15.0.4"]) {
    const violations = checkLockfile(
      lockfile([
        [`glob@${version}`, HASH],
        [`minimatch@11.0.31`, HASH],
      ]),
    );
    assert.deepEqual(violations, [`${LOCK_PATH}: vulnerable glob@${version} (fixed in 15.0.14)`]);
  }
});

test("dependencyVersionGuard.test.mjs allows versions outside every advisory range", () => {
  const text = lockfile([
    ["glob@15.0.14", HASH],
    ["minimatch@3.1.5", HASH],
    ["minimatch@5.1.9", HASH],
    ["minimatch@11.0.8", HASH],
  ]);
  assert.deepEqual(checkLockfile(text), []);
});

test("dependencyVersionGuard.test.mjs rejects a malformed lockfile or a missing guarded entry", () => {
  assert.deepEqual(checkLockfile("version: 1\n"), [
    `${LOCK_PATH}: malformed pnpm lockfile (no packages section)`,
  ]);
  assert.deepEqual(checkLockfile("packages:\nsnapshots:\n"), [
    `${LOCK_PATH}: malformed pnpm lockfile (no package entries)`,
  ]);
  assert.deepEqual(checkLockfile(lockfile([["glob@15.0.20", HASH]])), [
    `${LOCK_PATH}: missing lockfile entry for minimatch`,
  ]);
  assert.deepEqual(checkLockfile(lockfile([["minimatch@11.0.31", HASH]])), [
    `${LOCK_PATH}: missing lockfile entry for glob`,
  ]);
});

test("dependencyVersionGuard.test.mjs rejects an unexpected integrity value", () => {
  const violations = checkLockfile(
    lockfile([
      ["glob@15.0.20", "md5-abc"],
      ["minimatch@11.0.31", HASH],
    ]),
  );
  assert.deepEqual(violations, [
    `${LOCK_PATH}: glob@15.0.20 has an unexpected integrity value`,
  ]);
  const missing = checkLockfile(
    `lockfileVersion: '9.0'\npackages:\n  glob@15.0.20:\n    engines: {node: '>=20'}\n  minimatch@11.0.31:\n    resolution: {integrity: ${HASH}}\nsnapshots:\n`,
  );
  assert.deepEqual(missing, [`${LOCK_PATH}: glob@15.0.20 has an unexpected integrity value`]);
});

test("dependencyVersionGuard.test.mjs fails on a forced downgrade of the committed lockfile", () => {
  const committed = readFileSync(join(ROOT, LOCK_PATH), "utf8");
  const downgraded = committed
    .replaceAll("glob@15.0.20", "glob@13.0.7")
    .replaceAll("minimatch@11.0.31", "minimatch@10.2.6");
  const violations = checkLockfile(downgraded);
  assert.ok(
    violations.includes(`${LOCK_PATH}: vulnerable glob@13.0.7 (fixed in 15.0.14)`),
    violations.join("\n"),
  );
  assert.ok(
    violations.includes(`${LOCK_PATH}: vulnerable minimatch@10.2.6 (fixed in 11.0.8)`),
    violations.join("\n"),
  );
});

test("dependencyVersionGuard.test.mjs fails clearly when the lockfile is missing", () => {
  const root = mkdtempSync(join(tmpdir(), "awap-lock-guard-"));
  try {
    const violations = checkLockfileFile(join(root, "pnpm-lock.yaml"));
    assert.equal(violations.length, 1);
    assert.match(violations[0], /frontend\/pnpm-lock\.yaml: cannot read lockfile .*ENOENT/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
