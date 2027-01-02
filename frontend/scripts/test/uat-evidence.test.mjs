import assert from "node:assert/strict";
import { readFileSync, existsSync } from "node:fs";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
  evaluateAutomatedUat,
  UAT_TASK_IDS,
  validateAutomatedUatShape,
} from "../uat/check-uat-results.mjs";
import { CRITICAL_PATH_TASKS } from "../uat/uat-plan.mjs";

const resultsPath = fileURLToPath(
  new URL("../../../docs/uat/results.automated.json", import.meta.url),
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
