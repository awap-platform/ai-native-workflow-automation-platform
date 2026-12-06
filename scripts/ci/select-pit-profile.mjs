#!/usr/bin/env node
// Chooses the PIT mutation profile(s) a pull request has to run (issue #425).
//
// The full suite is six profiles; running all of them on every PR is what made the backend job
// long enough that people merged on "looks fine". The selector maps changed paths to the profile
// that owns them and falls back to the complete suite whenever it cannot be sure — a fast CI that
// silently skips a gate is worse than a slow one.

import { pathToFileURL } from "node:url";

/** Profile id -> the maven profile flag and the modules it covers. */
export const PROFILES = {
  default: { flag: "-Ppit", modules: ["identity"] },
  notification: { flag: "-Ppit-notification", modules: ["identity"] },
  "notification-read": { flag: "-Ppit-notification-read", modules: ["identity"] },
  saga: { flag: "-Ppit-saga", modules: ["identity"] },
  organization: { flag: "-Ppit-organization", modules: ["identity"] },
  knowledge: { flag: "-Ppit-knowledge", modules: ["common"] },
};

const ALL_PROFILES = Object.keys(PROFILES);

/** Ordered rules: first match wins, so specific packages are listed before their parents. */
const RULES = [
  { match: /(^|\/)common\/.*knowledge\//, profile: "knowledge" },
  { match: /(^|\/)notification\/.*(read|suppression)/i, profile: "notification-read" },
  { match: /(^|\/)notification\//, profile: "notification" },
  { match: /(^|\/)saga\/|Saga[A-Za-z]*\.java$/i, profile: "saga" },
  { match: /(^|\/)organization\//, profile: "organization" },
  { match: /(^|\/)backend\/.*src\/main\/java\//, profile: "default" },
];

const BACKEND_BUILD_FILES = [
  /^backend\/pom\.xml$/,
  /^backend\/[^/]+\/pom\.xml$/,
  /^backend\/mvnw(\.cmd)?$/,
  /^backend\/\.mvn\//,
];

/**
 * Returns the profile ids that must run for a change set.
 *
 * @param {string[]} files repository-relative paths from `git diff --name-only`
 * @returns {string[]} profile ids; empty means "no mutation testing needed"
 */
export function selectProfiles(files) {
  const changed = (files ?? []).map((file) => file.trim()).filter(Boolean);
  if (changed.length === 0) {
    return [];
  }
  const backendTouched = changed.some(
    (file) => file.startsWith("backend/") || file.startsWith("contracts/") || file.startsWith("scripts/ci/"),
  );
  if (!backendTouched) {
    // Frontend-only, docs-only or infra-only changes cannot move a Java mutant.
    return [];
  }
  if (changed.some((file) => BACKEND_BUILD_FILES.some((pattern) => pattern.test(file)))) {
    // A build-file change can affect every module: run everything.
    return [...ALL_PROFILES];
  }
  const selected = new Set();
  for (const file of changed) {
    const rule = RULES.find((candidate) => candidate.match.test(file));
    if (rule) {
      selected.add(rule.profile);
    } else if (file.startsWith("backend/")) {
      // Unknown backend path: never guess, run the whole suite.
      return [...ALL_PROFILES];
    }
  }
  return ALL_PROFILES.filter((profile) => selected.has(profile));
}

/** The maven arguments for one profile. */
export function mavenArgsFor(profile) {
  const entry = PROFILES[profile];
  if (!entry) {
    throw new Error(`Unknown PIT profile: ${profile}`);
  }
  return ["-B", entry.flag, "test-compile", "org.pitest:pitest-maven:mutationCoverage"];
}

/** Renders the value the workflow consumes (`profile=` and `command=` lines). */
export function renderPlan(profiles) {
  if (profiles.length === 0) {
    return "profile=none\ncommand=";
  }
  const commands = profiles.map((profile) => `mvn ${mavenArgsFor(profile).join(" ")}`);
  return `profile=${profiles.join(",")}\ncommand=${commands.join(" && ")}`;
}

function main(argv) {
  const args = new Map();
  for (let i = 0; i < argv.length; i += 2) {
    if (argv[i]?.startsWith("--")) {
      args.set(argv[i].slice(2), argv[i + 1]);
    }
  }
  if (args.has("files")) {
    const files = String(args.get("files"))
      .split(/\r?\n|,/)
      .map((value) => value.trim())
      .filter(Boolean);
    process.stdout.write(`${renderPlan(selectProfiles(files))}\n`);
    return;
  }
  process.stderr.write("Usage: node scripts/ci/select-pit-profile.mjs --files <path,path,...>\n");
  process.exitCode = 2;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main(process.argv.slice(2));
}
