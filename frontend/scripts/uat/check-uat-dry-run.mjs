#!/usr/bin/env node
/**
 * Internal UAT dry-run gate (issue 744).
 *
 * Validates the committed internal dry-run record produced by `pnpm uat:run:dry-run`:
 * schema and defect fields, task coverage per internal participant, non-empty qualitative
 * observations, zero cross-tenant observations, no open P0 and the policy that an internal
 * dry run never claims customer validation or sets a release approval, and never records
 * a SUS score. Usage:
 *   node scripts/uat/check-uat-dry-run.mjs [--json] <results.dry-run.json>
 */
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

import { PERSONAS, UAT_TASK_IDS } from "./check-uat-results.mjs";
import { CRITICAL_PATH_LIMIT_SECONDS, CRITICAL_PATH_TASKS } from "./uat-plan.mjs";

const ROOT_FIELDS = new Set([
  "_note",
  "scope",
  "releaseTag",
  "commit",
  "executedAt",
  "environment",
  "method",
  "customerValidation",
  "releaseApproval",
  "susStatus",
  "participants",
  "sessions",
  "findings",
  "tenantIsolationFailures",
]);
const PARTICIPANT_FIELDS = new Set(["id", "role", "kind"]);
const SESSION_FIELDS = new Set([
  "participantId",
  "taskId",
  "success",
  "durationSeconds",
  "errors",
  "notes",
]);
const FINDING_FIELDS = new Set(["id", "title", "severity", "status", "owner"]);
const FINDING_SEVERITIES = new Set(["P0", "P1", "P2"]);
const FINDING_STATUSES = new Set(["open", "triaged", "fixed", "closed"]);
const REQUIRED_ROLES = PERSONAS.size;
const COMMENT = "Every internal dry-run claim must stay labelled internal; no customer release.";

function isObject(value) {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

function isNonEmptyString(value) {
  return typeof value === "string" && value.length > 0;
}

function isNonNegativeNumber(value) {
  return typeof value === "number" && Number.isFinite(value) && value >= 0;
}

function isNonNegativeInteger(value) {
  return Number.isInteger(value) && value >= 0;
}

function extraFields(object, allowed, label, errors) {
  for (const key of Object.keys(object)) {
    if (!allowed.has(key)) {
      errors.push(`${label} has unknown field ${key}`);
    }
  }
}

function validateParticipants(participants, errors) {
  if (!Array.isArray(participants) || participants.length === 0) {
    errors.push("participants must be a non-empty array");
    return new Set();
  }
  const roles = new Set();
  const ids = new Set();
  participants.forEach((participant, index) => {
    const label = `participants[${index}]`;
    if (!isObject(participant)) {
      errors.push(`${label} must be an object`);
      return;
    }
    extraFields(participant, PARTICIPANT_FIELDS, label, errors);
    if (!isNonEmptyString(participant.id)) {
      errors.push(`${label}.id is required`);
    } else if (ids.has(participant.id)) {
      errors.push(`${label}.id ${participant.id} is duplicated`);
    } else {
      ids.add(participant.id);
    }
    if (!PERSONAS.has(participant.role)) {
      errors.push(`${label}.role ${String(participant.role)} is not a known role`);
    } else {
      roles.add(participant.role);
    }
    if (participant.kind !== "internal") {
      errors.push(`${label}.kind must be internal`);
    }
  });
  if (roles.size !== REQUIRED_ROLES) {
    errors.push(`participants must cover all ${REQUIRED_ROLES} internal roles`);
  }
  return ids;
}

function validateSessions(sessions, participantIds, errors) {
  if (!Array.isArray(sessions)) {
    errors.push("sessions must be an array");
    return { attemptsByTask: {}, missingNotes: [], pairs: new Map() };
  }
  const attemptsByTask = Object.fromEntries(UAT_TASK_IDS.map((taskId) => [taskId, new Set()]));
  const missingNotes = [];
  const pairs = new Map();
  sessions.forEach((session, index) => {
    const label = `sessions[${index}]`;
    if (!isObject(session)) {
      errors.push(`${label} must be an object`);
      return;
    }
    extraFields(session, SESSION_FIELDS, label, errors);
    if (!isNonEmptyString(session.participantId) || !participantIds.has(session.participantId)) {
      errors.push(`${label}.participantId must reference an internal participant`);
    }
    if (!UAT_TASK_IDS.includes(session.taskId)) {
      errors.push(`${label}.taskId ${String(session.taskId)} is not a known task`);
    } else {
      if (isNonEmptyString(session.participantId)) {
        attemptsByTask[session.taskId].add(session.participantId);
        const key = `${session.participantId}:${session.taskId}`;
        if (pairs.has(key)) {
          errors.push(`${label} duplicates session ${key}`);
        }
        pairs.set(key, session);
      }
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
    if (typeof session.notes !== "string" || session.notes.trim() === "") {
      missingNotes.push(label);
    }
  });
  return { attemptsByTask, missingNotes, pairs };
}

function validateFindings(findings, errors) {
  if (!Array.isArray(findings)) {
    errors.push("findings must be an array");
    return [];
  }
  const openP0 = [];
  findings.forEach((finding, index) => {
    const label = `findings[${index}]`;
    if (!isObject(finding)) {
      errors.push(`${label} must be an object`);
      return;
    }
    extraFields(finding, FINDING_FIELDS, label, errors);
    if (!isNonEmptyString(finding.id)) errors.push(`${label}.id is required`);
    if (!isNonEmptyString(finding.title)) errors.push(`${label}.title is required`);
    if (!isNonEmptyString(finding.owner)) errors.push(`${label}.owner is required`);
    if (!FINDING_SEVERITIES.has(finding.severity)) {
      errors.push(`${label}.severity ${String(finding.severity)} is not valid`);
    }
    if (!FINDING_STATUSES.has(finding.status)) {
      errors.push(`${label}.status ${String(finding.status)} is not valid`);
    }
    if (finding.severity === "P0" && finding.status !== "closed") {
      openP0.push(finding.id ?? "unnamed");
    }
  });
  return openP0;
}

/** Evaluates a dry-run document and returns schema, policy and threshold checks. */
export function evaluateDryRun(results) {
  if (!isObject(results)) {
    return {
      ok: false,
      scope: "dry-run",
      checks: [
        {
          id: "schema",
          description: "document must be a JSON object",
          actual: ["results must be a JSON object"],
          ok: false,
        },
      ],
      summary: { participants: 0, sessions: 0, findings: 0, openP0: 0, sus: "PEND" },
    };
  }
  const errors = [];
  extraFields(results, ROOT_FIELDS, "results", errors);
  if (!isNonEmptyString(results.releaseTag)) errors.push("releaseTag is required");
  if (typeof results.commit !== "string" || !/^[0-9a-f]{40}$/.test(results.commit)) {
    errors.push("commit must be a 40-character commit sha");
  }
  if (typeof results.executedAt !== "string" || Number.isNaN(Date.parse(results.executedAt))) {
    errors.push("executedAt must be an ISO timestamp");
  }
  if (!isNonEmptyString(results.environment)) errors.push("environment is required");
  if (!isNonEmptyString(results.method)) errors.push("method is required");
  if (!isNonNegativeInteger(results.tenantIsolationFailures)) {
    errors.push("tenantIsolationFailures must be a non-negative integer");
  }

  const participantIds = validateParticipants(results.participants, errors);
  const { attemptsByTask, missingNotes, pairs } = validateSessions(
    results.sessions,
    participantIds,
    errors,
  );
  const openP0 = validateFindings(results.findings, errors);

  const policyErrors = [];
  if (results.scope !== "internal-dry-run") {
    policyErrors.push("scope must be internal-dry-run; customer validation needs the human panel");
  }
  if (results.customerValidation !== false) {
    policyErrors.push("customerValidation must be false for an internal dry run");
  }
  if (results.releaseApproval !== "pending-human-panel") {
    policyErrors.push("releaseApproval must stay pending-human-panel");
  }
  if (results.susStatus !== "PEND") {
    policyErrors.push("susStatus must be PEND; SUS is collected only from the human panel");
  }

  const participantCount = Array.isArray(results.participants) ? results.participants.length : 0;
  const taskCoverageOk =
    participantCount > 0 &&
    UAT_TASK_IDS.every((taskId) => (attemptsByTask[taskId]?.size ?? 0) === participantCount);
  const allPairsPresent =
    Array.isArray(results.participants) &&
    participantCount > 0 &&
    participantIds.size === participantCount &&
    UAT_TASK_IDS.every((taskId) =>
      [...participantIds].every((participantId) => pairs.has(`${participantId}:${taskId}`)),
    );
  const slowestCritical = [...pairs.values()]
    .filter((session) => CRITICAL_PATH_TASKS.includes(session.taskId))
    .reduce((max, session) => Math.max(max, Number(session.durationSeconds ?? 0)), 0);

  const checks = [
    { id: "schema", description: "document matches the dry-run schema", actual: errors, ok: errors.length === 0 },
    {
      id: "customer-policy",
      description: "internal scope only, no customer validation or release approval",
      actual: policyErrors,
      ok: policyErrors.length === 0,
    },
    {
      id: "task-coverage",
      description: "every internal participant executes every task",
      actual: {
        participants: participantCount,
        missing: UAT_TASK_IDS.filter(
          (taskId) => (attemptsByTask[taskId]?.size ?? 0) !== participantCount,
        ),
        complete: allPairsPresent,
      },
      ok: taskCoverageOk && allPairsPresent,
    },
    {
      id: "observations",
      description: "every session carries a non-empty qualitative note",
      actual: missingNotes,
      ok: missingNotes.length === 0,
    },
    {
      id: "open-p0",
      description: "no open P0 defect",
      actual: openP0,
      ok: openP0.length === 0,
    },
    {
      id: "tenant-isolation",
      description: "zero cross-tenant observations",
      actual: Number(results.tenantIsolationFailures ?? 0),
      ok: Number(results.tenantIsolationFailures ?? 0) === 0,
    },
    {
      id: "critical-path",
      description: `critical-path task under ${CRITICAL_PATH_LIMIT_SECONDS}s (T8)`,
      actual: Number(slowestCritical.toFixed(1)),
      ok: slowestCritical < CRITICAL_PATH_LIMIT_SECONDS,
    },
  ];

  return {
    ok: checks.every((check) => check.ok),
    scope: "dry-run",
    checks,
    summary: {
      participants: participantCount,
      sessions: Array.isArray(results.sessions) ? results.sessions.length : 0,
      findings: Array.isArray(results.findings) ? results.findings.length : 0,
      openP0: openP0.length,
      sus: "PEND",
      customerValidation: false,
      releaseApproval: "pending-human-panel",
    },
    comment: COMMENT,
  };
}

export function formatDryRunReport(result) {
  const lines = ["Internal UAT dry-run gate:"];
  for (const check of result.checks) {
    lines.push(
      `  ${check.ok ? "PASS" : "FAIL"} ${check.id}: ${check.description} -> ${JSON.stringify(check.actual)}`,
    );
  }
  lines.push(`Summary: ${JSON.stringify(result.summary)}`);
  return lines.join("\n");
}

function main() {
  const args = process.argv.slice(2);
  let json = false;
  let target;
  for (const arg of args) {
    if (arg === "--json") json = true;
    else target = arg;
  }
  if (!target) {
    console.error("Usage: node scripts/uat/check-uat-dry-run.mjs [--json] <results.dry-run.json>");
    process.exitCode = 2;
    return;
  }
  const resolved = target.startsWith("/") ? target : join(process.cwd(), target);
  let results;
  try {
    results = JSON.parse(readFileSync(resolved, "utf8"));
  } catch (error) {
    console.error(`Dry-run results could not be parsed (${resolved}): ${error.message}`);
    process.exitCode = 2;
    return;
  }
  const result = evaluateDryRun(results);
  console.log(json ? JSON.stringify(result, null, 2) : formatDryRunReport(result));
  if (!result.ok) process.exitCode = 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main();
}
