#!/usr/bin/env node
/**
 * Accessibility matrix coverage gate (issue 740).
 *
 * The axe matrix in `e2e/accessibility.spec.ts` writes one report entry per screen and state it
 * scanned to `a11y-report/report.json`. This gate compares that report with the shared route and
 * state matrix in `e2e/a11yFixtures.ts`, so a route that is dropped from the spec or left out of
 * the fixture run fails instead of appearing green.
 */

import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const FRONTEND_ROOT = resolve(HERE, "../..");

export const DEFAULT_FIXTURES = resolve(FRONTEND_ROOT, "e2e/a11yFixtures.ts");
export const DEFAULT_REPORT = resolve(FRONTEND_ROOT, "a11y-report/report.json");

function pairKey(name, state) {
  return `${name}:${state}`;
}

/** Every screen/state pair the fixtures declare, in declaration order. */
export function expectedPairs(screens) {
  return screens.flatMap((screen) => screen.states.map((state) => pairKey(screen.name, state)));
}

/** Returns the list of coverage problems, empty when the report matches the matrix exactly. */
export function compareCoverage(screens, report) {
  if (!Array.isArray(screens) || screens.length === 0) {
    return ["screens must be a non-empty array"];
  }
  if (!Array.isArray(report)) {
    return ["accessibility report must be an array"];
  }

  const errors = [];
  const expected = expectedPairs(screens);
  const known = new Set(expected);
  const recorded = new Set();

  for (const entry of report) {
    if (typeof entry?.screen !== "string" || typeof entry?.state !== "string") {
      errors.push("report entry is missing screen or state");
      continue;
    }
    const key = pairKey(entry.screen, entry.state);
    if (recorded.has(key)) {
      errors.push(`duplicate report entry ${key}`);
      continue;
    }
    recorded.add(key);
    if (!known.has(key)) {
      errors.push(`unexpected route/state ${key}`);
    }
  }

  for (const key of expected) {
    if (!recorded.has(key)) {
      errors.push(`missing route/state ${key}`);
    }
  }

  return errors;
}

/** Loads the shared screen matrix from the TypeScript fixtures module. */
export async function loadScreens(path = DEFAULT_FIXTURES) {
  const fixtures = await import(pathToFileURL(path).href);
  if (!Array.isArray(fixtures.SCREENS)) {
    throw new Error(`${path}: SCREENS export is missing`);
  }
  return fixtures.SCREENS;
}

/** Runs the gate and returns the problems found for the given report. */
export async function runCheck(reportPath = DEFAULT_REPORT, fixturesPath = DEFAULT_FIXTURES) {
  const screens = await loadScreens(fixturesPath);
  let report;
  try {
    report = JSON.parse(readFileSync(reportPath, "utf8"));
  } catch (error) {
    return { reportPath, screens, errors: [`${reportPath}: ${error.message}`] };
  }
  return { reportPath, screens, errors: compareCoverage(screens, report) };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const { reportPath, screens, errors } = await runCheck(process.argv[2] ?? DEFAULT_REPORT);
    if (errors.length > 0) {
      console.error(`Accessibility matrix coverage failed (${reportPath}):`);
      for (const error of errors) {
        console.error(`  - ${error}`);
      }
      process.exit(1);
    }
    const states = screens.reduce((total, screen) => total + screen.states.length, 0);
    console.log(
      `Accessibility matrix covers all ${screens.length} routes and ${states} states: ${reportPath}`,
    );
  } catch (error) {
    console.error(error.message);
    process.exit(1);
  }
}
