// Issue #744: the internal dry-run gate validates schema, task coverage, defect fields and the
// policy that internal evidence never claims customer validation or a release approval.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import {
  evaluateDryRun,
  formatDryRunReport,
} from "../uat/check-uat-dry-run.mjs";
import { UAT_TASK_IDS } from "../uat/check-uat-results.mjs";

const CLI = join(import.meta.dirname, "..", "uat", "check-uat-dry-run.mjs");
const ROLES = ["approver", "operations", "tenant-admin", "employee", "designer"];

function participants() {
  return ROLES.map((role) => ({ id: `I-${role}`, role, kind: "internal" }));
}

function sessions({ success = true } = {}) {
  return participants().flatMap((participant) =>
    UAT_TASK_IDS.map((taskId) => ({
      participantId: participant.id,
      taskId,
      success,
      durationSeconds: 12,
      errors: 0,
      notes: `Observed ${taskId} as ${participant.role}.`,
    })),
  );
}

function dryRun(overrides = {}) {
  return {
    _note: "Internal dry run only.",
    scope: "internal-dry-run",
    releaseTag: "v1.8.0-10-gabcdef0",
    commit: "b".repeat(40),
    executedAt: "2027-01-02T14:30:00.000Z",
    environment: "production build on http://localhost:3100",
    method: "single internal conductor per role alias",
    customerValidation: false,
    releaseApproval: "pending-human-panel",
    susStatus: "PEND",
    participants: participants(),
    sessions: sessions(),
    findings: [],
    tenantIsolationFailures: 0,
    ...overrides,
  };
}

function check(result, id) {
  return result.checks.find((entry) => entry.id === id);
}

function runCli(args, options = {}) {
  return spawnSync(process.execPath, [CLI, ...args], { encoding: "utf8", ...options });
}

function writeDocument(contents, cwd) {
  const dir = mkdtempSync(join(tmpdir(), "uat-dry-run-"));
  writeFileSync(join(dir, "results.dry-run.json"), contents, "utf8");
  return { dir, path: join(dir, "results.dry-run.json"), cwd: cwd ?? dir };
}

test("a valid internal dry-run document passes every check and reports the internal scope", () => {
  const result = evaluateDryRun(dryRun());
  assert.equal(result.ok, true, JSON.stringify(result.checks, null, 2));
  assert.equal(result.scope, "dry-run");
  assert.equal(result.summary.participants, 5);
  assert.equal(result.summary.sessions, 50);
  assert.equal(result.summary.sus, "PEND");
  assert.equal(result.summary.customerValidation, false);
  assert.equal(result.summary.releaseApproval, "pending-human-panel");
  assert.match(formatDryRunReport(result), /PASS schema/);
  assert.match(formatDryRunReport(result), /Internal UAT dry-run gate/);
});

test("non-object documents fail with a single schema check", () => {
  for (const value of [null, [], "text", 4]) {
    const result = evaluateDryRun(value);
    assert.equal(result.ok, false);
    assert.equal(result.checks.length, 1);
    assert.equal(result.checks[0].ok, false);
    assert.deepEqual(result.summary, {
      participants: 0,
      sessions: 0,
      findings: 0,
      openP0: 0,
      sus: "PEND",
    });
  }
});

test("schema validation rejects missing metadata and malformed participants", () => {
  const missing = { ...dryRun() };
  delete missing.releaseTag;
  delete missing.environment;
  delete missing.method;
  delete missing.commit;
  delete missing.executedAt;
  missing.tenantIsolationFailures = "none";
  missing.extra = true;
  const missingErrors = evaluateDryRun(missing).checks[0].actual.join("\n");
  for (const pattern of [
    /releaseTag is required/,
    /commit must be a 40-character commit sha/,
    /executedAt must be an ISO timestamp/,
    /environment is required/,
    /method is required/,
    /tenantIsolationFailures must be a non-negative integer/,
    /unknown field extra/,
  ]) {
    assert.match(missingErrors, pattern);
  }

  const badParticipants = dryRun({
    participants: [
      null,
      { id: "", role: "astronaut", kind: "employee", extra: true },
      { id: "I-approver", role: "approver", kind: "internal" },
      { id: "I-approver", role: "approver", kind: "internal" },
    ],
  });
  const participantErrors = evaluateDryRun(badParticipants).checks[0].actual.join("\n");
  assert.match(participantErrors, /participants\[0\] must be an object/);
  assert.match(participantErrors, /participants\[1\]\.id is required/);
  assert.match(participantErrors, /participants\[1\]\.role astronaut is not a known role/);
  assert.match(participantErrors, /participants\[1\]\.kind must be internal/);
  assert.match(participantErrors, /participants\[1\] has unknown field extra/);
  assert.match(participantErrors, /participants\[3\]\.id I-approver is duplicated/);
  assert.match(participantErrors, /must cover all 5 internal roles/);

  const noParticipants = evaluateDryRun(dryRun({ participants: [] }));
  assert.match(noParticipants.checks[0].actual.join("\n"), /participants must be a non-empty array/);
  const stringParticipants = evaluateDryRun(dryRun({ participants: "none" }));
  assert.match(
    stringParticipants.checks[0].actual.join("\n"),
    /participants must be a non-empty array/,
  );
});

test("schema validation rejects malformed sessions and finding fields", () => {
  const nonArraySessions = evaluateDryRun(dryRun({ sessions: "none" }));
  assert.match(nonArraySessions.checks[0].actual.join("\n"), /sessions must be an array/);

  const broken = dryRun({
    sessions: [
      null,
      {
        participantId: "ghost",
        taskId: "UAT-99",
        success: "yes",
        durationSeconds: -1,
        errors: 1.5,
        notes: "",
        extra: true,
      },
      {
        participantId: "I-approver",
        taskId: "UAT-01",
        success: true,
        errors: 0,
        notes: "Missing duration.",
      },
      ...sessions(),
    ],
  });
  const sessionErrors = evaluateDryRun(broken).checks[0].actual.join("\n");
  assert.match(sessionErrors, /sessions\[0\] must be an object/);
  assert.match(sessionErrors, /sessions\[1\]\.participantId must reference an internal participant/);
  assert.match(sessionErrors, /sessions\[1\]\.taskId UAT-99 is not a known task/);
  assert.match(sessionErrors, /sessions\[1\]\.success must be a boolean/);
  assert.match(sessionErrors, /sessions\[1\]\.durationSeconds must be a non-negative number/);
  assert.match(sessionErrors, /sessions\[1\]\.errors must be a non-negative integer/);
  assert.match(sessionErrors, /sessions\[1\] has unknown field extra/);
  assert.match(sessionErrors, /sessions\[2\]\.durationSeconds must be a non-negative number/);
  assert.match(sessionErrors, /duplicates session I-approver:UAT-01/);
  assert.equal(check(evaluateDryRun(broken), "observations").ok, false);

  const badFindings = evaluateDryRun(dryRun({ findings: "none" }));
  assert.match(badFindings.checks[0].actual.join("\n"), /findings must be an array/);
  const brokenFindings = dryRun({
    findings: [
      null,
      { id: "", title: "", severity: "P9", status: "pending", owner: "", extra: true },
    ],
  });
  const findingErrors = evaluateDryRun(brokenFindings).checks[0].actual.join("\n");
  assert.match(findingErrors, /findings\[0\] must be an object/);
  assert.match(findingErrors, /findings\[1\]\.id is required/);
  assert.match(findingErrors, /findings\[1\]\.title is required/);
  assert.match(findingErrors, /findings\[1\]\.owner is required/);
  assert.match(findingErrors, /findings\[1\]\.severity P9 is not valid/);
  assert.match(findingErrors, /findings\[1\]\.status pending is not valid/);
  assert.match(findingErrors, /findings\[1\] has unknown field extra/);
});

test("a fixture claiming customer validation with internal metadata fails the policy check", () => {
  for (const overrides of [
    { scope: "customer" },
    { scope: undefined },
    { customerValidation: true },
    { releaseApproval: "approved" },
    { susStatus: 84 },
  ]) {
    const result = evaluateDryRun(dryRun(overrides));
    assert.equal(result.ok, false);
    const policy = check(result, "customer-policy");
    assert.equal(policy.ok, false);
    assert.ok(policy.actual.length > 0);
  }
  const claimed = evaluateDryRun(
    dryRun({
      scope: "customer",
      customerValidation: true,
      releaseApproval: "approved",
      susStatus: 84,
    }),
  );
  const messages = check(claimed, "customer-policy").actual.join("\n");
  assert.match(messages, /scope must be internal-dry-run/);
  assert.match(messages, /customerValidation must be false/);
  assert.match(messages, /releaseApproval must stay pending-human-panel/);
  assert.match(messages, /susStatus must be PEND/);
});

test("task coverage fails when a task session is missing, note is empty or tenant leaks", () => {
  const missingTask = sessions().filter(
    (session) => !(session.participantId === "I-approver" && session.taskId === "UAT-07"),
  );
  const missingResult = evaluateDryRun(dryRun({ sessions: missingTask }));
  assert.equal(missingResult.ok, false);
  assert.equal(check(missingResult, "task-coverage").ok, false);
  assert.deepEqual(check(missingResult, "task-coverage").actual.missing, ["UAT-07"]);
  assert.equal(check(missingResult, "task-coverage").actual.complete, false);

  const emptyNote = dryRun({
    sessions: sessions().map((session, index) =>
      index === 0 ? { ...session, notes: "   " } : session,
    ),
  });
  const noteResult = evaluateDryRun(emptyNote);
  assert.equal(check(noteResult, "observations").ok, false);
  assert.deepEqual(check(noteResult, "observations").actual, ["sessions[0]"]);

  const leak = evaluateDryRun(dryRun({ tenantIsolationFailures: 2 }));
  assert.equal(check(leak, "tenant-isolation").ok, false);

  const sessionsWithoutDurations = sessions().map((session, index) => {
    if (index !== 1) return session;
    const copy = { ...session };
    delete copy.durationSeconds;
    return copy;
  });
  const fallback = evaluateDryRun(dryRun({ sessions: sessionsWithoutDurations }));
  assert.equal(fallback.ok, false);
  assert.equal(check(fallback, "critical-path").actual, 12);
});

test("a dry run fails on an open P0 defect but accepts a closed P0", () => {
  const open = evaluateDryRun(
    dryRun({
      findings: [
        { id: "F1", title: "Blocked approval", severity: "P0", status: "open", owner: "frontend" },
        { title: "Unnamed blocker", severity: "P0", status: "open", owner: "frontend" },
      ],
    }),
  );
  assert.equal(open.ok, false);
  assert.deepEqual(check(open, "open-p0").actual, ["F1", "unnamed"]);
  assert.equal(open.summary.openP0, 2);

  const closed = evaluateDryRun(
    dryRun({
      findings: [
        { id: "F1", title: "Blocked approval", severity: "P0", status: "closed", owner: "frontend" },
      ],
    }),
  );
  assert.equal(closed.ok, true);
  assert.equal(closed.summary.findings, 1);
});

test("the dry-run critical-path boundary is strict: 120 s fails and 119.9 s passes", () => {
  const atLimit = evaluateDryRun(
    dryRun({
      sessions: sessions().map((session) =>
        session.taskId === "UAT-02" ? { ...session, durationSeconds: 120 } : session,
      ),
    }),
  );
  assert.equal(atLimit.ok, false);
  assert.equal(check(atLimit, "critical-path").ok, false);

  const below = evaluateDryRun(
    dryRun({
      sessions: sessions().map((session) =>
        session.taskId === "UAT-02" ? { ...session, durationSeconds: 119.9 } : session,
      ),
    }),
  );
  assert.equal(below.ok, true);
});

test("sessions with an unknown participant do not satisfy task coverage", () => {
  const ghost = sessions().map((session) =>
    session.participantId === "I-approver" ? { ...session, participantId: "ghost" } : session,
  );
  const result = evaluateDryRun(dryRun({ sessions: ghost }));
  assert.equal(result.ok, false);
  assert.equal(check(result, "schema").ok, false);
  assert.equal(check(result, "task-coverage").ok, false);
});

test("missing tenant isolation and missing collections fail closed", () => {
  const missing = { ...dryRun() };
  delete missing.tenantIsolationFailures;
  delete missing.sessions;
  delete missing.findings;
  const result = evaluateDryRun(missing);
  assert.equal(result.ok, false);
  assert.equal(result.summary.sessions, 0);
  assert.equal(result.summary.findings, 0);
  assert.equal(check(result, "tenant-isolation").ok, true);
  assert.equal(check(result, "task-coverage").ok, false);
});

test("the dry-run CLI reports usage errors and parses failures clearly", () => {
  const usage = runCli([]);
  assert.equal(usage.status, 2);
  assert.match(usage.stderr, /Usage: node scripts\/uat\/check-uat-dry-run\.mjs/);

  const { dir, path } = writeDocument("{not-json");
  try {
    const malformed = runCli([path]);
    assert.equal(malformed.status, 2);
    assert.match(malformed.stderr, /Dry-run results could not be parsed/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the dry-run CLI passes a valid document, supports --json and resolves relative paths", () => {
  const { dir, cwd } = writeDocument(JSON.stringify(dryRun()), undefined);
  try {
    const relative = runCli(["results.dry-run.json"], { cwd: dir });
    assert.equal(relative.status, 0, relative.stderr);
    assert.match(relative.stdout, /PASS customer-policy/);

    const json = runCli(["--json", "results.dry-run.json"], { cwd });
    assert.equal(json.status, 0, json.stderr);
    const parsed = JSON.parse(json.stdout);
    assert.equal(parsed.scope, "dry-run");
    assert.equal(parsed.summary.sus, "PEND");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the dry-run CLI exits 1 on a policy violation", () => {
  const { dir, path } = writeDocument(JSON.stringify(dryRun({ customerValidation: true })));
  try {
    const failed = runCli([path]);
    assert.equal(failed.status, 1);
    assert.match(failed.stdout, /FAIL customer-policy/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
