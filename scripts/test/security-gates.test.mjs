// Issue #426: security gates must fail closed on garbage input.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import { classify, explain, EXIT, runGate } from "../ci/run-gate.mjs";
import { findDisabledGates, isSecurityText } from "../ci/check-workflow-safety.mjs";

const REPORT = "scripts/trivy-regression-report.mjs";

function workspace() {
  return mkdtempSync(join(tmpdir(), "awap-gate-"));
}

function writeReport(directory, contents) {
  const path = join(directory, "trivy.json");
  writeFileSync(path, contents);
  return path;
}

function runTrivy(reportPath, extra = []) {
  return spawnSync(
    process.execPath,
    [REPORT, "--input", reportPath, "--no-summary", "--json-out", join(workspace(), "out.json"), ...extra],
    { encoding: "utf8" },
  );
}

test("T27-N01: a missing Trivy report is undecidable, not a pass", () => {
  const result = runTrivy(join(workspace(), "absent.json"));

  assert.equal(result.status, 2);
  assert.match(result.stderr, /Unable to read the Trivy JSON report/);
});

test("T27-N02: an empty file is undecidable", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, ""));

  assert.equal(result.status, 2);
});

test("T27-N03: JSON without Results is undecidable", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, JSON.stringify({ SchemaVersion: 2 })));

  assert.equal(result.status, 2);
  assert.match(result.stderr, /no Results entries/);
});

test("T27-N04: an empty Results array from a crashed scan is undecidable", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, JSON.stringify({ Results: [] })));

  assert.equal(result.status, 2);
  assert.match(result.stderr, /did not cover any target/);
});

test("an explicit opt-out still allows an intentionally empty report", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, JSON.stringify({ Results: [] })), [
    "--allow-empty-results",
    "true",
  ]);

  assert.equal(result.status, 0);
});

test("T27-N05: truncated JSON is undecidable and keeps stdout quiet", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, '{"Results": [{"Target": "x"'));

  assert.equal(result.status, 2);
  assert.doesNotMatch(result.stdout, /at Object|\n\s+at /);
});

test("a non-array Results field is undecidable", () => {
  const directory = workspace();
  const result = runTrivy(writeReport(directory, JSON.stringify({ Results: { Target: "x" } })));

  assert.equal(result.status, 2);
  assert.match(result.stderr, /non-array Results/);
});

test("T27-H01: a clean report passes", () => {
  const directory = workspace();
  const report = writeReport(
    directory,
    JSON.stringify({ Results: [{ Target: "app.jar", Vulnerabilities: [] }] }),
  );

  assert.equal(runTrivy(report).status, 0);
});

test("T27-H02: one HIGH finding fails and names the CVE", () => {
  const directory = workspace();
  const report = writeReport(
    directory,
    JSON.stringify({
      Results: [
        {
          Target: "app.jar",
          Vulnerabilities: [
            { VulnerabilityID: "CVE-2026-0001", Severity: "HIGH", PkgName: "jackson-databind" },
          ],
        },
      ],
    }),
  );

  const result = runTrivy(report);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Trivy gate failed/);
  assert.match(result.stdout, /CVE-2026-0001/);
});

test("the wrapper maps 0, 1 and anything else to the CI contract", () => {
  assert.equal(classify(EXIT.PASS), 0);
  assert.equal(classify(EXIT.FAIL), 1);
  assert.equal(classify(EXIT.UNDECIDABLE), 2);
  assert.equal(classify(137), 2, "a killed scanner is undecidable");
  assert.equal(classify(null), 2, "a missing status is undecidable");
  assert.match(explain(2, ["node", "gate.mjs"]), /could not evaluate/);
  assert.match(explain(1, ["node", "gate.mjs"]), /Gate failed/);
  assert.match(explain(0, ["node", "gate.mjs"]), /Gate passed/);
});

test("the wrapper retries an undecidable gate once and then fails", () => {
  const statuses = [2, 0];
  const result = runGate(() => statuses.shift(), ["node", "gate.mjs"], { retries: 1 });
  assert.deepEqual(result, { status: 0, attempts: 2 });

  const alwaysUndecidable = runGate(() => 2, ["node", "gate.mjs"], { retries: 1 });
  assert.deepEqual(alwaysUndecidable, { status: 2, attempts: 2 });

  const failing = runGate(() => 1, ["node", "gate.mjs"], { retries: 3 });
  assert.deepEqual(failing, { status: 1, attempts: 1 }, "a real failure is never retried");
});

test("T27-N09: a security step allowed to fail is reported", () => {
  const workflow = [
    "jobs:",
    "  trivy:",
    "    name: Vulnerability Scan",
    "    steps:",
    "      - name: Scan the image",
    "        continue-on-error: true",
    "        run: trivy image app:latest",
  ].join("\n");

  const violations = findDisabledGates(workflow, "ci.yml");
  assert.equal(violations.length, 1);
  assert.match(violations[0], /Scan the image/);
});

test("a job-level flag on a security job is reported", () => {
  const workflow = [
    "jobs:",
    "  gitleaks:",
    "    name: Secret Scan",
    "    continue-on-error: true",
    "    steps:",
    "      - name: Run the scanner",
    "        run: gitleaks detect",
  ].join("\n");

  assert.equal(findDisabledGates(workflow).length, 1);
});

test("an operational step inside a security job may stay best-effort", () => {
  const workflow = [
    "jobs:",
    "  trivy:",
    "    name: Vulnerability Scan",
    "    steps:",
    "      - name: Open or update the repeated-failure issue",
    "        continue-on-error: true",
    "        run: scripts/trivy-regression-notify.mjs",
  ].join("\n");

  assert.deepEqual(findDisabledGates(workflow), []);
});

test("a non-security step may keep continue-on-error", () => {
  const workflow = [
    "jobs:",
    "  backend:",
    "    name: Backend",
    "    steps:",
    "      - name: Comment the coverage delta",
    "        continue-on-error: true",
    "        run: node scripts/pr-comment-hygiene.mjs sticky",
  ].join("\n");

  assert.deepEqual(findDisabledGates(workflow), []);
});

test("T27-H05: the real workflows do not let a security gate fail", async () => {
  const { scanWorkflows } = await import("../ci/check-workflow-safety.mjs");
  assert.deepEqual(scanWorkflows(), []);
});

test("markers are matched case-insensitively", () => {
  assert.equal(isSecurityText("name: Trivy scan"), true);
  assert.equal(isSecurityText("name: Unit tests"), false);
});
