import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import test from "node:test";
import { parse } from "yaml";

test("drSuiteContract.test.mjs wires the DR suite into a scheduled workflow with evidence upload", () => {
  const workflowText = readFileSync(".github/workflows/dr-tests.yml", "utf8");
  const workflow = parse(workflowText);
  const on = workflow.on ?? workflow[true] ?? {};
  assert.ok(Array.isArray(on.schedule) && on.schedule.some((entry) => entry.cron === "0 5 * * 2"));
  assert.ok(Object.hasOwn(on, "workflow_dispatch"));
  assert.equal(workflow.permissions?.contents, "read");
  const job = workflow.jobs["dr-integration"];
  assert.ok(job, "dr-integration job is required");
  const runStep = job.steps.find((step) => String(step.run ?? "").includes("infra/dr/test/*.test.mjs"));
  assert.ok(runStep, "suite command is missing");
  assert.equal(runStep.env.DR_INTEGRATION_TESTS, "1");
  const upload = job.steps.find((step) => String(step.uses ?? "").startsWith("actions/upload-artifact@"));
  assert.ok(upload, "evidence upload step is missing");
  assert.equal(upload.if, "always()");
  assert.match(String(upload.with.path), /docs\/release\/evidence\/dr-\*\.json/);
  assert.match(String(upload.with.path), /pitr-rpo-\*\.json/);
  assert.equal(upload.with["retention-days"], 90);
  assert.doesNotMatch(workflowText, /continue-on-error/);
});

test("drSuiteContract.test.mjs contains every required DR suite and documents it in the runbook", () => {
  for (const path of [
    "infra/dr/test/pitr-restore.test.mjs",
    "infra/dr/test/minio-replication.test.mjs",
    "infra/dr/test/encrypted-restore.test.mjs",
    "infra/dr/test/failover-simulation.test.mjs",
    "infra/dr/test/restore-consistency.test.mjs",
  ]) {
    assert.ok(existsSync(path), `missing DR suite file ${path}`);
  }
  const runbook = readFileSync("docs/dr-runbook.md", "utf8");
  assert.match(runbook, /DR integration test suite/);
  for (const name of [
    "PitrRestoreIT",
    "MinioReplicationIT",
    "EncryptedRestoreIT",
    "FailoverSimulationIT",
    "RestoreConsistencyTest",
  ]) {
    assert.ok(runbook.includes(name), `runbook must document ${name}`);
  }
  assert.match(runbook, /\.github\/workflows\/dr-tests\.yml/);
  assert.match(runbook, /RESTORE_CONSISTENCY_MANIFEST/);
  const restore = readFileSync("scripts/restore-drill.sh", "utf8");
  assert.match(restore, /restore-consistency\.mjs/);
  assert.match(restore, /RESTORE_CONSISTENCY_MANIFEST/);
  const consistency = readFileSync("scripts/restore-consistency.mjs", "utf8");
  assert.match(consistency, /--container/);
  assert.match(consistency, /flyway_schema_history/);
});

test("drSuiteContract.test.mjs keeps integration work out of pull request globs unless explicitly enabled", () => {
  const pitr = readFileSync("infra/dr/test/pitr-restore.test.mjs", "utf8");
  const minio = readFileSync("infra/dr/test/minio-replication.test.mjs", "utf8");
  const encrypted = readFileSync("infra/dr/test/encrypted-restore.test.mjs", "utf8");
  assert.match(pitr, /skip: !integrationEnabled/);
  assert.match(minio, /skip: !integrationEnabled/);
  assert.match(encrypted, /skip: !integrationEnabled/);
  const ci = readFileSync(".github/workflows/ci.yml", "utf8");
  assert.doesNotMatch(ci, /infra\/dr\/test/);
});
