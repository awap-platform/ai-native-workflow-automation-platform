// The coverage/gate documentation must name jobs that exist (issue 535).
//
// After issue #425 the backend work runs in three places (`Backend`, `Backend mutation`, and the
// nightly `Mutation (full suite)`), so a document that still describes "the Backend job" sends the
// next reader to the wrong file. This test asserts *existence*, never wording: every `workflow → job`
// pair in the gate table has to resolve to a real job in that workflow, and every gate that names a
// script has to still be referenced by the workflow it claims.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const DOC = join(ROOT, "docs/coverage-ratchet.md");
const WORKFLOWS = join(ROOT, ".github/workflows");

const workflow = (name) => readFileSync(join(WORKFLOWS, name), "utf8");

/** Rows of the `## Gate ownership matrix` table, split into cells. */
export function gateRows(markdown) {
  const start = markdown.indexOf("## Gate ownership matrix");
  assert.notEqual(start, -1, "docs/coverage-ratchet.md has no gate ownership matrix");
  const section = markdown.slice(start);
  const end = section.indexOf("\n## ", 1);
  const body = end === -1 ? section : section.slice(0, end);
  return body
    .split("\n")
    .filter((line) => line.trim().startsWith("|"))
    .filter((line) => !/^\|\s*-+/.test(line.trim()))
    .map((line) =>
      line
        .trim()
        .replace(/^\|/, "")
        .replace(/\|$/, "")
        .split("|")
        .map((cell) => cell.trim()),
    )
    .filter((cells) => cells[0] !== "Gate");
}

/** `ci.yml → Backend / End-to-end` -> [{ file: "ci.yml", job: "Backend" }, …]. */
export function documentedJobs(rows) {
  const pairs = [];
  for (const [, , where] of rows) {
    for (const match of where.matchAll(/([a-z-]+\.yml)\s*→\s*([^/|]+?)(?=\s*\/|\s*$)/g)) {
      pairs.push({ file: match[1], job: match[2].trim() });
    }
  }
  return pairs;
}

/** Job `name:` values of a workflow, in declaration order. */
export function jobNames(text) {
  return [...text.matchAll(/^ {4}name: (.+)$/gm)].map((match) => match[1].trim());
}

test("every documented workflow job exists in that workflow", () => {
  const rows = gateRows(readFileSync(DOC, "utf8"));
  assert.ok(rows.length >= 5, "the gate matrix should list the gates");

  const namesByWorkflow = new Map();
  const missing = [];
  for (const { file, job } of documentedJobs(rows)) {
    if (!namesByWorkflow.has(file)) {
      namesByWorkflow.set(file, jobNames(workflow(file)));
    }
    if (!namesByWorkflow.get(file).includes(job)) {
      missing.push(`${file} has no job named '${job}'`);
    }
  }
  assert.deepEqual(missing, [], "the documentation names jobs that do not exist");
});

test("the documented gates still point at their workflow markers", () => {
  const rows = gateRows(readFileSync(DOC, "utf8"));
  const expectations = [
    { gate: /changed-line coverage/i, file: "ci.yml", marker: "check-changed-line-coverage.mjs" },
    { gate: /PIT mutation.*changed profile/i, file: "ci.yml", marker: "select-pit-profile.mjs" },
    { gate: /PIT mutation.*all six/i, file: "nightly.yml", marker: "org.pitest:pitest-maven" },
    { gate: /gate ownership/i, file: "nightly.yml", marker: "gate-matrix.mjs" },
    { gate: /secrets, dependencies, containers/i, file: "ci.yml", marker: "gitleaks" },
  ];
  for (const expectation of expectations) {
    const row = rows.find((cells) => expectation.gate.test(cells[0]));
    assert.ok(row, `the matrix has no row matching ${expectation.gate}`);
    assert.match(row[2], new RegExp(expectation.file.replace(".", "\\.")));
    assert.ok(
      workflow(expectation.file).includes(expectation.marker),
      `${expectation.file} no longer references ${expectation.marker}`,
    );
  }
});

test("the document does not describe a single backend job", () => {
  const text = readFileSync(DOC, "utf8");
  // The stale sentence #535 removed. A future edit may rephrase; this guards the exact claim.
  assert.doesNotMatch(text, /CI runs these tests in the Backend job before the gates/);
});

test("the document cross-links the gate contract and the ownership matrix", () => {
  const text = readFileSync(DOC, "utf8");
  assert.match(text, /ci-gates\.md/);
  assert.match(text, /Gate ownership matrix/);
});
