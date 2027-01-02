import assert from "node:assert/strict";
import { readFileSync, existsSync } from "node:fs";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
  evaluateAutomatedUat,
  UAT_TASK_IDS,
  validateAutomatedUatShape,
} from "../uat/check-uat-results.mjs";
import { evaluateDryRun } from "../uat/check-uat-dry-run.mjs";
import { CRITICAL_PATH_TASKS } from "../uat/uat-plan.mjs";

const resultsPath = fileURLToPath(
  new URL("../../../docs/uat/results.automated.json", import.meta.url),
);
const dryRunPath = fileURLToPath(
  new URL("../../../docs/uat/results.dry-run.json", import.meta.url),
);
const evidenceIndexPath = fileURLToPath(
  new URL("../../../docs/uat/evidence-index.md", import.meta.url),
);

function evidence() {
  return JSON.parse(readFileSync(resultsPath, "utf8"));
}

function runLogPath() {
  const executedDate = evidence().executedAt.slice(0, 10);
  return fileURLToPath(
    new URL(`../../../docs/uat/runs/${executedDate}-automated.md`, import.meta.url),
  );
}

test("the committed automated UAT evidence passes schema validation and its gate", () => {
  const rows = evidence();
  assert.deepEqual(validateAutomatedUatShape(rows), []);
  const evaluation = evaluateAutomatedUat(rows);
  assert.equal(evaluation.ok, true, JSON.stringify(evaluation.checks, null, 2));
  assert.equal(evaluation.checks.find((check) => check.id === "success-rate").ok, true);
  assert.equal(evaluation.checks.find((check) => check.id === "tenant-isolation").ok, true);
});

test("the evidence records one real session per participant and task", () => {
  const rows = evidence();
  assert.equal(rows.participants.length, 10);
  assert.equal(rows.sessions.length, 100);
  for (const taskId of UAT_TASK_IDS) {
    const participants = new Set(
      rows.sessions
        .filter((session) => session.taskId === taskId)
        .map((session) => session.participantId),
    );
    assert.equal(participants.size, 10, `${taskId} must be executed by ten participants`);
  }
  const personas = new Set(rows.participants.map((participant) => participant.persona));
  for (const persona of ["approver", "operations", "tenant-admin", "employee", "designer"]) {
    assert.ok(personas.has(persona), `missing persona ${persona}`);
  }
});

test("the evidence is traceable to a commit and date and does not fake SUS", () => {
  const rows = evidence();
  assert.match(rows.releaseTag, /^[0-9a-f]{7,40}$|^v\d/);
  assert.match(rows.commit, /^[0-9a-f]{40}$/);
  assert.equal(Number.isNaN(Date.parse(rows.executedAt)), false);
  assert.ok(rows.environment.length > 0);
  assert.equal(rows.participantCount, 10);
  assert.equal(rows.taskCount, 10);
  const slowestCritical = Math.max(
    ...rows.sessions
      .filter((session) => CRITICAL_PATH_TASKS.includes(session.taskId))
      .map((session) => session.durationSeconds),
  );
  assert.equal(rows.criticalPathSeconds, slowestCritical);
  assert.ok(rows.criticalPathSeconds < 120);
  assert.deepEqual(rows.susScores, []);
  assert.equal(rows._note?.includes("SUS"), true);
});

test("the run log exists for the evidence date and reports no failed sessions", () => {
  const rows = evidence();
  const path = runLogPath();
  assert.equal(existsSync(path), true);
  const log = readFileSync(path, "utf8");
  assert.ok(log.includes(`- Generated: ${rows.executedAt}`));
  assert.ok(log.includes(`- Commit: \`${rows.commit}\``));
  assert.match(log, /- Sessions: 100/);
  assert.match(log, /- Findings raised: 0/);
  assert.match(log, /## Failed sessions\n\nNone\./);
});

test("the internal dry-run evidence is labelled internal and passes its own gate", () => {
  const rows = JSON.parse(readFileSync(dryRunPath, "utf8"));
  const evaluation = evaluateDryRun(rows);
  assert.equal(evaluation.ok, true, JSON.stringify(evaluation.checks, null, 2));
  assert.equal(rows.scope, "internal-dry-run");
  assert.equal(rows.customerValidation, false);
  assert.equal(rows.releaseApproval, "pending-human-panel");
  assert.equal(rows.susStatus, "PEND");
  assert.equal(Object.hasOwn(rows, "susScores"), false);
  assert.match(rows._note, /No customer/);
  assert.match(rows.method, /internal conductor/i);
  assert.equal(rows.participants.length, 5);
  assert.equal(rows.sessions.length, 50);
  for (const participant of rows.participants) {
    assert.equal(participant.kind, "internal");
  }
  assert.equal(evaluation.summary.sus, "PEND");
  assert.equal(evaluation.summary.customerValidation, false);
  assert.equal(evaluation.summary.releaseApproval, "pending-human-panel");
});

test("the internal dry-run log exists for the evidence date and stays internal", () => {
  const rows = JSON.parse(readFileSync(dryRunPath, "utf8"));
  const date = rows.executedAt.slice(0, 10);
  const logPath = fileURLToPath(
    new URL(`../../../docs/uat/runs/${date}-internal-dry-run.md`, import.meta.url),
  );
  assert.equal(existsSync(logPath), true);
  const log = readFileSync(logPath, "utf8");
  assert.ok(log.includes(`- Generated: ${rows.executedAt}`));
  assert.ok(log.includes(`- Commit: \`${rows.commit}\``));
  assert.match(log, /- Scope: internal dry run only/);
  assert.match(log, /- Sessions: 50/);
  assert.match(log, /- Findings raised: 0/);
  assert.match(log, /customer panel gate \(`pnpm uat:check`\) stays red/);
});

test("the evidence index keeps customer validation pending beside the internal dry run", () => {
  const index = readFileSync(evidenceIndexPath, "utf8");
  assert.match(index, /internal dry run/i);
  assert.match(index, /not executed/i);
  assert.match(index, /pending-human-panel|stays red until/);
});
