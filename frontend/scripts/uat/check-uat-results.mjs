#!/usr/bin/env node
/**
 * UAT results gate (issue 365).
 *
 * The 10-task UAT requires real participants, so this script cannot run the sessions.
 * It makes the acceptance criteria executable and impossible to claim accidentally:
 * a results file must show at least ten consented participants, every task executed ten
 * times, a >= 90% success rate, a SUS average >= 80, no open P0 finding and zero
 * cross-tenant observations.
 *
 * Usage: node scripts/uat/check-uat-results.mjs <results.json>
 */
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

import { CRITICAL_PATH_LIMIT_SECONDS, CRITICAL_PATH_TASKS } from "./uat-plan.mjs";

export const UAT_TASK_IDS = Array.from(
  { length: 10 },
  (_, index) => `UAT-${String(index + 1).padStart(2, "0")}`,
);
export const REQUIRED_PARTICIPANTS = 10;
export const REQUIRED_SUCCESS_RATE = 0.9;
export const REQUIRED_SUS = 80;

export const PERSONAS = new Set([
  "approver",
  "operations",
  "tenant-admin",
  "employee",
  "designer",
]);
const FINDING_SEVERITIES = new Set(["P0", "P1", "P2"]);
const FINDING_STATUSES = new Set(["open", "triaged", "fixed", "closed"]);
const AUTOMATED_TOP_LEVEL = new Set([
  "_note",
  "releaseTag",
  "environment",
  "commit",
  "executedAt",
  "participantCount",
  "taskCount",
  "criticalPathSeconds",
  "participants",
  "sessions",
  "susScores",
  "findings",
  "tenantIsolationFailures",
]);
const PARTICIPANT_FIELDS = new Set(["id", "persona", "consent"]);
const SESSION_FIELDS = new Set([
  "participantId",
  "taskId",
  "success",
  "durationSeconds",
  "errors",
  "notes",
]);
const FINDING_FIELDS = new Set(["id", "severity", "status", "issue", "owner"]);

function isNonEmptyString(value) {
  return typeof value === "string" && value.length > 0;
}

function isNonNegativeNumber(value) {
  return typeof value === "number" && Number.isFinite(value) && value >= 0;
}

function isNonNegativeInteger(value) {
  return Number.isInteger(value) && value >= 0;
}

function checkExtraFields(object, allowed, label, errors) {
  for (const key of Object.keys(object)) {
    if (!allowed.has(key)) {
      errors.push(`${label} has unknown field ${key}`);
    }
  }
}

/**
 * Structural validation of the automated results document against
 * `docs/uat/results.automated.schema.json`. Returns every violation so a malformed, truncated
 * or hand-edited evidence file fails before any threshold is evaluated.
 */
export function validateAutomatedUatShape(results) {
  if (!results || typeof results !== "object" || Array.isArray(results)) {
    return ["results must be a JSON object"];
  }
  const errors = [];
  checkExtraFields(results, AUTOMATED_TOP_LEVEL, "results", errors);

  if (!isNonEmptyString(results.releaseTag)) errors.push("releaseTag is required");
  if (!isNonEmptyString(results.environment)) errors.push("environment is required");
  if (typeof results.commit !== "string" || !/^[0-9a-f]{40}$/.test(results.commit)) {
    errors.push("commit must be a 40-character commit sha");
  }
  if (
    typeof results.executedAt !== "string" ||
    Number.isNaN(Date.parse(results.executedAt))
  ) {
    errors.push("executedAt must be an ISO timestamp");
  }
  if (!Number.isInteger(results.participantCount) || results.participantCount < REQUIRED_PARTICIPANTS) {
    errors.push(`participantCount must be an integer >= ${REQUIRED_PARTICIPANTS}`);
  }
  if (results.taskCount !== UAT_TASK_IDS.length) {
    errors.push(`taskCount must be ${UAT_TASK_IDS.length}`);
  }
  if (!isNonNegativeNumber(results.criticalPathSeconds)) {
    errors.push("criticalPathSeconds must be a non-negative number");
  }

  if (!Array.isArray(results.participants) || results.participants.length < REQUIRED_PARTICIPANTS) {
    errors.push(`participants must be an array with at least ${REQUIRED_PARTICIPANTS} entries`);
  } else {
    const ids = new Set();
    results.participants.forEach((participant, index) => {
      const label = `participants[${index}]`;
      if (!participant || typeof participant !== "object" || Array.isArray(participant)) {
        errors.push(`${label} must be an object`);
        return;
      }
      checkExtraFields(participant, PARTICIPANT_FIELDS, label, errors);
      if (!isNonEmptyString(participant.id)) {
        errors.push(`${label}.id is required`);
      } else if (ids.has(participant.id)) {
        errors.push(`${label}.id ${participant.id} is duplicated`);
      } else {
        ids.add(participant.id);
      }
      if (!PERSONAS.has(participant.persona)) {
        errors.push(`${label}.persona ${String(participant.persona)} is not a known persona`);
      }
      if (typeof participant.consent !== "boolean") {
        errors.push(`${label}.consent must be a boolean`);
      }
    });
  }

  if (!Array.isArray(results.sessions)) {
    errors.push("sessions must be an array");
  } else {
    if (results.sessions.length < REQUIRED_PARTICIPANTS * UAT_TASK_IDS.length) {
      errors.push(`sessions must contain at least ${REQUIRED_PARTICIPANTS * UAT_TASK_IDS.length} entries`);
    }
    results.sessions.forEach((session, index) => {
      const label = `sessions[${index}]`;
      if (!session || typeof session !== "object" || Array.isArray(session)) {
        errors.push(`${label} must be an object`);
        return;
      }
      checkExtraFields(session, SESSION_FIELDS, label, errors);
      if (!isNonEmptyString(session.participantId)) {
        errors.push(`${label}.participantId is required`);
      }
      if (!UAT_TASK_IDS.includes(session.taskId)) {
        errors.push(`${label}.taskId ${String(session.taskId)} is not a known task`);
      }
      if (typeof session.success !== "boolean") {
        errors.push(`${label}.success must be a boolean`);
      }
      if (!isNonNegativeNumber(session.durationSeconds)) {
        errors.push(`${label}.durationSeconds must be a non-negative number`);
      }
      if (!isNonNegativeInteger(session.errors)) {
        errors.push(`${label}.errors must be a non-negative integer`);
      }
      if (session.notes !== undefined && typeof session.notes !== "string") {
        errors.push(`${label}.notes must be a string`);
      }
    });
  }

  if (!Array.isArray(results.susScores) || results.susScores.length > 0) {
    errors.push("susScores must be an empty array in the automated scope (human panel only)");
  }

  if (!Array.isArray(results.findings)) {
    errors.push("findings must be an array");
  } else {
    results.findings.forEach((finding, index) => {
      const label = `findings[${index}]`;
      if (!finding || typeof finding !== "object" || Array.isArray(finding)) {
        errors.push(`${label} must be an object`);
        return;
      }
      checkExtraFields(finding, FINDING_FIELDS, label, errors);
      if (!isNonEmptyString(finding.id)) errors.push(`${label}.id is required`);
      if (!FINDING_SEVERITIES.has(finding.severity)) {
        errors.push(`${label}.severity ${String(finding.severity)} is not valid`);
      }
      if (!FINDING_STATUSES.has(finding.status)) {
        errors.push(`${label}.status ${String(finding.status)} is not valid`);
      }
      for (const field of ["issue", "owner"]) {
        if (finding[field] !== undefined && typeof finding[field] !== "string") {
          errors.push(`${label}.${field} must be a string`);
        }
      }
    });
  }

  if (!isNonNegativeInteger(results.tenantIsolationFailures)) {
    errors.push("tenantIsolationFailures must be a non-negative integer");
  }

  if (Array.isArray(results.participants) && results.participantCount !== results.participants.length) {
    errors.push("participantCount must match the participants array length");
  }
  if (Array.isArray(results.sessions)) {
    const completedTasks = new Set(results.sessions.map((session) => session?.taskId));
    if (completedTasks.size !== UAT_TASK_IDS.length) {
      errors.push("sessions must cover every task in the plan");
    }
    const slowestCritical = results.sessions
      .filter((session) => CRITICAL_PATH_TASKS.includes(session?.taskId))
      .reduce((max, session) => Math.max(max, Number(session?.durationSeconds ?? 0)), 0);
    if (
      isNonNegativeNumber(results.criticalPathSeconds) &&
      Math.abs(results.criticalPathSeconds - slowestCritical) > 0.1
    ) {
      errors.push("criticalPathSeconds must match the slowest critical-path session");
    }
  }

  return errors;
}

function isConsented(participant) {
  return participant?.consent === true;
}

function summarizeSessions(sessions) {
  const attemptsByTask = Object.fromEntries(
    UAT_TASK_IDS.map((taskId) => [
      taskId,
      new Set(
        sessions
          .filter((session) => session?.taskId === taskId)
          .map((session) => session?.participantId)
          .filter(Boolean),
      ).size,
    ]),
  );
  const executed = sessions.filter(
    (session) => session?.success === true || session?.success === false,
  );
  const successes = executed.filter((session) => session?.success === true).length;
  return {
    attemptsByTask,
    executed,
    successes,
    successRate: executed.length === 0 ? 0 : successes / executed.length,
  };
}

/**
 * Automated-scope evaluation (issue 365).
 *
 * The objective criteria — participation, task coverage, success rate, open P0,
 * tenant isolation and the critical-path time budget — can be measured by executing
 * the scripted scenarios. SUS is a human judgement and is *reported as pending*
 * instead of being invented; the strict `uat:check` run still requires it.
 */
export function evaluateAutomatedUat(results) {
  const participants = Array.isArray(results?.participants) ? results.participants : [];
  const sessions = Array.isArray(results?.sessions) ? results.sessions : [];
  const findings = Array.isArray(results?.findings) ? results.findings : [];

  const consented = participants.filter(isConsented);
  const { attemptsByTask, executed, successes, successRate } = summarizeSessions(sessions);
  const openP0 = findings.filter(
    (finding) => finding?.severity === "P0" && finding?.status !== "closed",
  );
  const critical = executed.filter((session) => CRITICAL_PATH_TASKS.includes(session?.taskId));
  const slowest = critical.reduce(
    (max, session) => Math.max(max, Number(session?.durationSeconds ?? 0)),
    0,
  );

  const checks = [
    {
      id: "participants",
      description: `>= ${REQUIRED_PARTICIPANTS} participants`,
      actual: consented.length,
      ok: consented.length >= REQUIRED_PARTICIPANTS,
    },
    {
      id: "task-coverage",
      description: "every task executed by at least ten distinct participants",
      actual: attemptsByTask,
      ok: UAT_TASK_IDS.every((taskId) => attemptsByTask[taskId] >= REQUIRED_PARTICIPANTS),
    },
    {
      id: "success-rate",
      description: `>= ${Math.round(REQUIRED_SUCCESS_RATE * 100)}% task success`,
      actual: Number(successRate.toFixed(4)),
      ok: successRate >= REQUIRED_SUCCESS_RATE,
    },
    {
      id: "open-p0",
      description: "no open P0 finding",
      actual: openP0.map((finding) => finding.id ?? "unnamed"),
      ok: openP0.length === 0,
    },
    {
      id: "tenant-isolation",
      description: "zero cross-tenant observations",
      actual: Number(results?.tenantIsolationFailures ?? 0),
      ok: Number(results?.tenantIsolationFailures ?? 0) === 0,
    },
    {
      id: "critical-path",
      description: `critical-path task under ${CRITICAL_PATH_LIMIT_SECONDS}s (T8)`,
      actual: Number(slowest.toFixed(1)),
      ok: slowest < CRITICAL_PATH_LIMIT_SECONDS,
    },
    {
      id: "sus",
      description: `SUS average >= ${REQUIRED_SUS} (human panel only)`,
      actual: "pending-human-panel",
      ok: true,
      pending: true,
      blocking: false,
    },
  ];

  return {
    ok: checks.every((check) => check.ok),
    scope: "automated",
    checks,
    summary: {
      participants: participants.length,
      consentedParticipants: consented.length,
      sessions: executed.length,
      successes,
      successRate: Number(successRate.toFixed(4)),
      slowestCriticalPathSeconds: Number(slowest.toFixed(1)),
      openP0: openP0.length,
      sus: "pending-human-panel",
    },
  };
}

/**
 * Evaluates a parsed UAT results document. Returns every check with its measured value so the
 * report is explicitly evidence-based rather than a pass/fail guess.
 */
export function evaluateUatResults(results) {
  const participants = Array.isArray(results?.participants) ? results.participants : [];
  const sessions = Array.isArray(results?.sessions) ? results.sessions : [];
  const susScores = Array.isArray(results?.susScores) ? results.susScores : [];
  const findings = Array.isArray(results?.findings) ? results.findings : [];

  const consented = participants.filter(isConsented);
  const attemptsByTask = Object.fromEntries(
    UAT_TASK_IDS.map((taskId) => [
      taskId,
      new Set(
        sessions
          .filter((session) => session?.taskId === taskId)
          .map((session) => session?.participantId)
          .filter(Boolean),
      ).size,
    ]),
  );
  const executedSessions = sessions.filter(
    (session) => session?.success === true || session?.success === false,
  );
  const successes = executedSessions.filter((session) => session?.success === true).length;
  const successRate = executedSessions.length === 0 ? 0 : successes / executedSessions.length;
  const susAverage =
    susScores.length === 0
      ? 0
      : susScores.reduce((sum, entry) => sum + Number(entry?.score ?? 0), 0) / susScores.length;
  const openP0 = findings.filter(
    (finding) => finding?.severity === "P0" && finding?.status !== "closed",
  );
  const participantIds = participants.map((participant) => participant?.id ?? "");
  const duplicateIds = participantIds.filter(
    (id, index) => id === "" || participantIds.indexOf(id) !== index,
  );
  const unknownRoles = participants
    .filter((participant) => !PERSONAS.has(participant?.persona))
    .map((participant) => participant?.id ?? "unnamed");

  const checks = [
    {
      id: "participants",
      description: `>= ${REQUIRED_PARTICIPANTS} consented participants`,
      actual: consented.length,
      ok: consented.length >= REQUIRED_PARTICIPANTS,
    },
    {
      id: "participant-identity",
      description: "every participant has a unique id and a known role",
      actual: { duplicateOrMissingIds: duplicateIds.length, unknownRoles },
      ok: duplicateIds.length === 0 && unknownRoles.length === 0,
    },
    {
      id: "task-coverage",
      description: "every task executed by at least ten distinct participants",
      actual: attemptsByTask,
      ok: UAT_TASK_IDS.every((taskId) => attemptsByTask[taskId] >= REQUIRED_PARTICIPANTS),
    },
    {
      id: "success-rate",
      description: `>= ${Math.round(REQUIRED_SUCCESS_RATE * 100)}% task success`,
      actual: Number(successRate.toFixed(4)),
      ok: successRate >= REQUIRED_SUCCESS_RATE,
    },
    {
      id: "sus",
      description: `SUS average >= ${REQUIRED_SUS}`,
      actual: Number(susAverage.toFixed(2)),
      ok: susAverage >= REQUIRED_SUS,
    },
    {
      id: "open-p0",
      description: "no open P0 finding",
      actual: openP0.map((finding) => finding.id ?? "unnamed"),
      ok: openP0.length === 0,
    },
    {
      id: "tenant-isolation",
      description: "zero cross-tenant observations",
      actual: Number(results?.tenantIsolationFailures ?? 0),
      ok: Number(results?.tenantIsolationFailures ?? 0) === 0,
    },
  ];

  return {
    ok: checks.every((check) => check.ok),
    checks,
    summary: {
      participants: participants.length,
      consentedParticipants: consented.length,
      sessions: executedSessions.length,
      successes,
      successRate: Number(successRate.toFixed(4)),
      susAverage: Number(susAverage.toFixed(2)),
      openP0: openP0.length,
    },
  };
}

export function formatReport(result) {
  const lines = [`UAT results gate (${result.scope ?? "human"}):`];
  for (const check of result.checks) {
    const label = check.pending ? "PEND" : check.ok ? "PASS" : "FAIL";
    lines.push(`  ${label} ${check.id}: ${check.description} -> ${JSON.stringify(check.actual)}`);
  }
  lines.push(`Summary: ${JSON.stringify(result.summary)}`);
  return lines.join("\n");
}

function main() {
  const args = process.argv.slice(2);
  let scope = "human";
  let target;
  for (let index = 0; index < args.length; index += 1) {
    if (args[index] === "--scope") {
      scope = args[index + 1];
      index += 1;
    } else {
      target = args[index];
    }
  }
  if (!target) {
    console.error(
      "Usage: node scripts/uat/check-uat-results.mjs [--scope human|automated] <results.json>",
    );
    process.exitCode = 2;
    return;
  }
  const resolved = target.startsWith("/") ? target : join(process.cwd(), target);
  let results;
  try {
    results = JSON.parse(readFileSync(resolved, "utf8"));
  } catch (error) {
    console.error(`UAT results could not be parsed (${resolved}): ${error.message}`);
    process.exitCode = 2;
    return;
  }
  let result;
  if (scope === "automated") {
    const schemaErrors = validateAutomatedUatShape(results);
    if (schemaErrors.length > 0) {
      console.error(`UAT results schema failed (${resolved}):`);
      for (const error of schemaErrors) {
        console.error(`  - ${error}`);
      }
      process.exitCode = 1;
      return;
    }
    result = evaluateAutomatedUat(results);
  } else {
    result = evaluateUatResults(results);
  }
  console.log(formatReport(result));
  if (!result.ok) {
    process.exitCode = 1;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main();
}
