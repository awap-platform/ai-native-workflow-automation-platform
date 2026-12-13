#!/usr/bin/env node
// Asserts that every CI gate still runs somewhere (issue #425).
//
// Splitting the backend job and moving mutation testing to nightly is only safe if no gate can
// quietly disappear. Each gate below names the workflow file and the step/job text that must be
// present in at least one workflow.

import { readFileSync, readdirSync } from "node:fs";
import { pathToFileURL } from "node:url";

/** A gate is a piece of behaviour that must be exercised on some trigger. */
export const GATES = [
  { id: "unit-and-integration", file: "ci.yml", marker: "mvn -B verify" },
  { id: "changed-line-coverage", file: "ci.yml", marker: "check-changed-line-coverage.mjs" },
  { id: "coverage-ratchet", file: null, marker: "coverage-baseline" },
  { id: "spotless", file: "ci.yml", marker: "spotless:check" },
  { id: "mutation-pit", file: null, marker: "org.pitest:pitest-maven:mutationCoverage" },
  { id: "mutation-profiles", file: null, marker: "-Ppit-knowledge" },
  { id: "e2e", file: "ci.yml", marker: "playwright" },
  // Issue 542: the knowledge mapping migration runs against the real cluster in the e2e job.
  { id: "knowledge-migration", file: "ci.yml", marker: "knowledge-reindex.integration.test.mjs" },
  // Issue 541: the cross-browser @negative matrix lives in the nightly workflow.
  { id: "e2e-cross-browser", file: "nightly.yml", marker: "E2E_BROWSERS" },
  { id: "openapi-contract", file: "ci.yml", marker: "openapi-breaking-change.mjs" },
  { id: "frontend-lint", file: null, marker: "pnpm lint" },
  { id: "frontend-types", file: null, marker: "openapi:types" },
  { id: "secrets", file: "ci.yml", marker: "gitleaks" },
  { id: "dependencies", file: "ci.yml", marker: "owasp" },
  { id: "sbom-completeness", file: "ci.yml", marker: "check-sbom-completeness.mjs" },
];

const WORKFLOW_DIR = ".github/workflows";

/** Returns the workflows that contain {@code marker}, optionally restricted to one file. */
export function findGate(marker, file, readWorkflow) {
  const candidates = file ? [file] : null;
  if (candidates) {
    return candidates.filter((name) => readWorkflow(name).toLowerCase().includes(marker.toLowerCase()));
  }
  return readWorkflow
    .list()
    .filter((name) => readWorkflow(name).toLowerCase().includes(marker.toLowerCase()));
}

/** Every gate that is missing from the workflows, as human-readable strings. */
export function missingGates(readWorkflow) {
  const missing = [];
  for (const gate of GATES) {
    const hits = findGate(gate.marker, gate.file, readWorkflow);
    if (hits.length === 0) {
      missing.push(`${gate.id} (${gate.marker})`);
    }
  }
  return missing;
}

/** A reader bound to a directory, so tests can pass a fake file system. */
export function fileReader(directory = WORKFLOW_DIR, fs = { readFileSync, readdirSync }) {
  const read = (name) => {
    try {
      return fs.readFileSync(`${directory}/${name}`, "utf8");
    } catch {
      return "";
    }
  };
  read.list = () => fs.readdirSync(directory).filter((name) => name.endsWith(".yml"));
  return read;
}

function main() {
  const missing = missingGates(fileReader());
  if (missing.length > 0) {
    console.error("Gates missing from every workflow:");
    for (const gate of missing) {
      console.error(`  - ${gate}`);
    }
    process.exitCode = 1;
    return;
  }
  console.log(`All ${GATES.length} gates are present in ${WORKFLOW_DIR}.`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main();
}
