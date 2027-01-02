import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import {
  evaluateAutomatedUat,
  evaluateUatResults,
  UAT_TASK_IDS,
  validateAutomatedUatShape,
} from "../uat/check-uat-results.mjs";

const CLI = join(import.meta.dirname, "..", "uat", "check-uat-results.mjs");

function automatedResults(overrides = {}) {
  return {
    releaseTag: "v1.8.0-1-gabcdef0",
    environment: "deterministic Playwright chromium stack (mocked API, production build parity)",
    commit: "a".repeat(40),
    executedAt: "2027-01-02T12:00:00.000Z",
    participantCount: 10,
    taskCount: 10,
    criticalPathSeconds: 70,
    participants: participants(),
    sessions: sessions(),
    susScores: [],
    findings: [],
    tenantIsolationFailures: 0,
    ...overrides,
  };
}

function runCli(contents) {
  const dir = mkdtempSync(join(tmpdir(), "uat-results-"));
  try {
    const file = join(dir, "results.json");
    writeFileSync(file, contents, "utf8");
    return spawnSync(
      process.execPath,
      [CLI, "--scope", "automated", file],
      { encoding: "utf8" },
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function participants(count = 10) {
  return Array.from({ length: count }, (_, index) => ({
    id: `P${index + 1}`,
    persona: ["approver", "operations", "tenant-admin", "employee"][index % 4],
    consent: true,
  }));
}

function sessions({ success = true } = {}) {
  return participants().flatMap((participant) =>
    UAT_TASK_IDS.map((taskId) => ({
      participantId: participant.id,
      taskId,
      success,
      durationSeconds: 70,
      errors: 0,
    })),
  );
}

function results(overrides = {}) {
  return {
    releaseTag: "v1.7.0-rc.1",
    environment: "staging",
    participants: participants(),
    sessions: sessions(),
    susScores: participants().map((participant) => ({ participantId: participant.id, score: 88 })),
    findings: [],
    tenantIsolationFailures: 0,
    ...overrides,
  };
}

test("passes when every acceptance threshold is met", () => {
  const evaluation = evaluateUatResults(results());
  assert.equal(evaluation.ok, true);
  assert.equal(evaluation.summary.successRate, 1);
  assert.equal(evaluation.summary.susAverage, 88);
});

test("fails when fewer than ten participants consented", () => {
  const rows = results({ participants: participants(9) });
  const evaluation = evaluateUatResults(rows);
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "participants").ok, false);
});

test("fails when a task was not executed by every participant", () => {
  const rows = results({
    sessions: sessions().filter(
      (session) => session.taskId !== "UAT-07" || session.participantId !== "P10",
    ),
  });
  const evaluation = evaluateUatResults(rows);
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "task-coverage").ok, false);
});

test("fails below a 90% success rate", () => {
  const all = sessions();
  const failing = all.map((session, index) =>
    index < 11 ? { ...session, success: false } : session,
  );
  const evaluation = evaluateUatResults(results({ sessions: failing }));
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "success-rate").ok, false);
});

test("fails when SUS is below 80", () => {
  const evaluation = evaluateUatResults(
    results({
      susScores: participants().map((participant) => ({
        participantId: participant.id,
        score: 70,
      })),
    }),
  );
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "sus").ok, false);
});

test("fails on an open P0 finding or a cross-tenant observation", () => {
  const evaluation = evaluateUatResults(
    results({
      findings: [{ id: "F1", severity: "P0", status: "open", issue: "#1", owner: "team" }],
      tenantIsolationFailures: 1,
    }),
  );
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "open-p0").ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "tenant-isolation").ok, false);
});

test("automated scope passes its objective criteria and reports SUS as pending", () => {
  const evaluation = evaluateAutomatedUat(results({ susScores: [] }));
  assert.equal(evaluation.ok, true);
  assert.equal(evaluation.scope, "automated");
  const sus = evaluation.checks.find((check) => check.id === "sus");
  assert.equal(sus.pending, true);
  assert.equal(sus.blocking, false);
  assert.equal(evaluation.summary.sus, "pending-human-panel");
});

test("automated scope fails below the success threshold even without SUS", () => {
  const failing = sessions().map((session, index) =>
    index < 11 ? { ...session, success: false } : session,
  );
  const evaluation = evaluateAutomatedUat(results({ sessions: failing, susScores: [] }));
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "success-rate").ok, false);
});

test("automated scope fails when a critical-path task exceeds two minutes", () => {
  const slow = sessions().map((session) =>
    session.taskId === "UAT-02" ? { ...session, durationSeconds: 180 } : session,
  );
  const evaluation = evaluateAutomatedUat(results({ sessions: slow, susScores: [] }));
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "critical-path").ok, false);
  assert.equal(evaluation.summary.slowestCriticalPathSeconds, 180);
});

test("automated scope fails on a cross-tenant observation", () => {
  const evaluation = evaluateAutomatedUat(results({ susScores: [], tenantIsolationFailures: 2 }));
  assert.equal(evaluation.ok, false);
  assert.equal(evaluation.checks.find((check) => check.id === "tenant-isolation").ok, false);
});

test("automated critical-path boundary: 120 seconds fails and 119.9 passes", () => {
  const atLimit = sessions().map((session) =>
    session.taskId === "UAT-02" ? { ...session, durationSeconds: 120 } : session,
  );
  const failed = evaluateAutomatedUat(automatedResults({ sessions: atLimit }));
  assert.equal(failed.ok, false);
  assert.equal(failed.checks.find((check) => check.id === "critical-path").ok, false);

  const belowLimit = sessions().map((session) =>
    session.taskId === "UAT-02" ? { ...session, durationSeconds: 119.9 } : session,
  );
  const passed = evaluateAutomatedUat(automatedResults({ sessions: belowLimit }));
  assert.equal(passed.ok, true);
  assert.equal(passed.checks.find((check) => check.id === "critical-path").ok, true);
});

test("automated success-rate boundary: exactly 90% passes and 89% fails", () => {
  const ninety = sessions().map((session, index) =>
    index < 10 ? { ...session, success: false } : session,
  );
  assert.equal(evaluateAutomatedUat(automatedResults({ sessions: ninety })).ok, true);

  const eightyNine = sessions().map((session, index) =>
    index < 11 ? { ...session, success: false } : session,
  );
  assert.equal(evaluateAutomatedUat(automatedResults({ sessions: eightyNine })).ok, false);
});

test("an automated document matches the schema shape and keeps SUS pending", () => {
  const rows = automatedResults();
  assert.deepEqual(validateAutomatedUatShape(rows), []);
  const evaluation = evaluateAutomatedUat(rows);
  assert.equal(evaluation.summary.sus, "pending-human-panel");
  assert.equal(evaluation.checks.find((check) => check.id === "sus").pending, true);
});

test("schema validation rejects non-object and unknown-field documents", () => {
  for (const value of [null, [], "text", 3]) {
    assert.deepEqual(validateAutomatedUatShape(value), ["results must be a JSON object"]);
  }
  assert.match(validateAutomatedUatShape({ ...automatedResults(), extra: 1 }).join("\n"), /unknown field extra/);
});

test("schema validation rejects missing releaseTag, commit, date, counts and bad findings", () => {
  const missingTag = { ...automatedResults() };
  delete missingTag.releaseTag;
  assert.match(validateAutomatedUatShape(missingTag).join("\n"), /releaseTag is required/);

  const badMeta = automatedResults({
    environment: "",
    commit: "abc",
    executedAt: "not-a-date",
    participantCount: 9,
    taskCount: 9,
    criticalPathSeconds: -1,
    tenantIsolationFailures: 1.5,
  });
  const metaErrors = validateAutomatedUatShape(badMeta).join("\n");
  for (const pattern of [
    /environment is required/,
    /commit must be a 40-character commit sha/,
    /executedAt must be an ISO timestamp/,
    /participantCount must be an integer >= 10/,
    /taskCount must be 10/,
    /criticalPathSeconds must be a non-negative number/,
    /tenantIsolationFailures must be a non-negative integer/,
  ]) {
    assert.match(metaErrors, pattern);
  }

  const blankTag = automatedResults({ releaseTag: "" });
  assert.match(validateAutomatedUatShape(blankTag).join("\n"), /releaseTag is required/);

  const wrongTypes = automatedResults({
    executedAt: 5,
    criticalPathSeconds: "fast",
    tenantIsolationFailures: "none",
    susScores: "none",
    findings: "none",
    participants: "none",
  });
  const typeErrors = validateAutomatedUatShape(wrongTypes).join("\n");
  assert.match(typeErrors, /executedAt must be an ISO timestamp/);
  assert.match(typeErrors, /criticalPathSeconds must be a non-negative number/);
  assert.match(typeErrors, /tenantIsolationFailures must be a non-negative integer/);
  assert.match(typeErrors, /susScores must be an empty array/);
  assert.match(typeErrors, /findings must be an array/);
  assert.match(typeErrors, /participants must be an array with at least 10 entries/);

  const badParticipants = automatedResults({
    participants: [
      null,
      { id: "", persona: "unknown", consent: "yes", extra: true },
      ...participants().slice(0, 9).map((participant) => ({ ...participant })),
    ],
  });
  const participantErrors = validateAutomatedUatShape(badParticipants).join("\n");
  assert.match(participantErrors, /participants\[0\] must be an object/);
  assert.match(participantErrors, /participants\[1\]\.id is required/);
  assert.match(participantErrors, /participants\[1\]\.persona unknown is not a known persona/);
  assert.match(participantErrors, /participants\[1\]\.consent must be a boolean/);
  assert.match(participantErrors, /participants\[1\] has unknown field extra/);

  const duplicatePeople = automatedResults({
    participants: [participants()[0], participants()[0], ...participants().slice(2)],
  });
  assert.match(validateAutomatedUatShape(duplicatePeople).join("\n"), /participants\[1\]\.id P1 is duplicated/);

  const tooFewPeople = automatedResults({ participants: participants(9) });
  assert.match(validateAutomatedUatShape(tooFewPeople).join("\n"), /at least 10 entries/);
});

test("schema validation rejects malformed sessions, findings and SUS data", () => {
  const badSessions = automatedResults({ sessions: "nope" });
  assert.match(validateAutomatedUatShape(badSessions).join("\n"), /sessions must be an array/);

  const shortSessions = automatedResults({ sessions: sessions().slice(0, 99) });
  assert.match(validateAutomatedUatShape(shortSessions).join("\n"), /at least 100 entries/);

  const arraySession = automatedResults({ sessions: [[], ...sessions().slice(0, 99)] });
  assert.match(validateAutomatedUatShape(arraySession).join("\n"), /sessions\[0\] must be an object/);

  const broken = automatedResults({
    sessions: [
      null,
      {
        participantId: "",
        taskId: "UAT-99",
        success: "yes",
        durationSeconds: -1,
        errors: 1.5,
        notes: 7,
        extra: true,
      },
      ...sessions().slice(0, 99),
    ],
  });
  const sessionErrors = validateAutomatedUatShape(broken).join("\n");
  assert.match(sessionErrors, /sessions\[0\] must be an object/);
  assert.match(sessionErrors, /sessions\[1\]\.participantId is required/);
  assert.match(sessionErrors, /\.taskId UAT-99 is not a known task/);
  assert.match(sessionErrors, /\.success must be a boolean/);
  assert.match(sessionErrors, /\.durationSeconds must be a non-negative number/);
  assert.match(sessionErrors, /\.errors must be a non-negative integer/);
  assert.match(sessionErrors, /\.notes must be a string/);
  assert.match(sessionErrors, /sessions\[1\] has unknown field extra/);

  const missingTask = automatedResults({
    sessions: sessions().map((session) =>
      session.taskId === "UAT-10" ? { ...session, taskId: "UAT-09" } : session,
    ),
  });
  assert.match(validateAutomatedUatShape(missingTask).join("\n"), /must cover every task in the plan/);

  const badSus = automatedResults({ susScores: [{ participantId: "P1", score: 90 }] });
  assert.match(validateAutomatedUatShape(badSus).join("\n"), /susScores must be an empty array/);

  const badFindings = automatedResults({ findings: "none" });
  assert.match(validateAutomatedUatShape(badFindings).join("\n"), /findings must be an array/);

  const brokenFindings = automatedResults({
    findings: [
      null,
      { id: "", severity: "P9", status: "pending", issue: 1, owner: false, extra: true },
    ],
  });
  const findingErrors = validateAutomatedUatShape(brokenFindings).join("\n");
  assert.match(findingErrors, /findings\[0\] must be an object/);
  assert.match(findingErrors, /findings\[1\]\.id is required/);
  assert.match(findingErrors, /\.severity P9 is not valid/);
  assert.match(findingErrors, /\.status pending is not valid/);
  assert.match(findingErrors, /\.issue must be a string/);
  assert.match(findingErrors, /\.owner must be a string/);
  assert.match(findingErrors, /findings\[1\] has unknown field extra/);

  const validFinding = automatedResults({
    findings: [{ id: "F1", severity: "P1", status: "triaged", issue: "#1", owner: "team" }],
  });
  assert.deepEqual(validateAutomatedUatShape(validFinding), []);

  const arrayFinding = automatedResults({ findings: [[]] });
  assert.match(validateAutomatedUatShape(arrayFinding).join("\n"), /findings\[0\] must be an object/);

  const mismatches = automatedResults({ participantCount: 11, criticalPathSeconds: 5 });
  const mismatchErrors = validateAutomatedUatShape(mismatches).join("\n");
  assert.match(mismatchErrors, /participantCount must match the participants array length/);
  assert.match(mismatchErrors, /criticalPathSeconds must match the slowest critical-path session/);
});

test("the automated CLI fails schema validation on missing releaseTag and unknown persona", () => {
  const missingTag = automatedResults();
  delete missingTag.releaseTag;
  const tagResult = runCli(JSON.stringify(missingTag));
  assert.equal(tagResult.status, 1);
  assert.match(tagResult.stderr, /UAT results schema failed/);
  assert.match(tagResult.stderr, /releaseTag is required/);

  const unknownPersona = automatedResults();
  unknownPersona.participants[0].persona = "astronaut";
  const personaResult = runCli(JSON.stringify(unknownPersona));
  assert.equal(personaResult.status, 1);
  assert.match(personaResult.stderr, /persona astronaut is not a known persona/);
});

test("the automated CLI reports malformed JSON clearly and exits 2", () => {
  const result = runCli("{not-json");
  assert.equal(result.status, 2);
  assert.match(result.stderr, /UAT results could not be parsed/);
});

test("the automated CLI passes a valid document and reports SUS pending", () => {
  const result = runCli(JSON.stringify(automatedResults()));
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /PEND sus/);
  assert.match(result.stdout, /"sus":"pending-human-panel"/);
});

test("the CLI reports usage errors and evaluates the human scope", () => {
  const usage = spawnSync(process.execPath, [CLI], { encoding: "utf8" });
  assert.equal(usage.status, 2);
  assert.match(usage.stderr, /Usage: node scripts\/uat\/check-uat-results\.mjs/);

  const human = {
    releaseTag: "v1.8.0",
    environment: "staging",
    participants: participants(),
    sessions: sessions(),
    susScores: participants().map((participant) => ({ participantId: participant.id, score: 88 })),
    findings: [],
    tenantIsolationFailures: 0,
  };
  const humanPass = runCliWithScope("human", JSON.stringify(human));
  assert.equal(humanPass.status, 0, humanPass.stderr);
  assert.match(humanPass.stdout, /PASS sus/);

  const humanFail = runCliWithScope(
    "human",
    JSON.stringify({ ...human, susScores: [{ participantId: "P1", score: 40 }] }),
  );
  assert.equal(humanFail.status, 1);
  assert.match(humanFail.stdout, /FAIL sus/);
});

function runCliWithScope(scope, contents) {
  const dir = mkdtempSync(join(tmpdir(), "uat-results-"));
  try {
    const file = join(dir, "results.json");
    writeFileSync(file, contents, "utf8");
    return spawnSync(process.execPath, [CLI, "--scope", scope, file], { encoding: "utf8" });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test("both scopes fail closed on a document with missing collections", () => {
  const automated = evaluateAutomatedUat({});
  assert.equal(automated.ok, false);
  assert.equal(automated.checks.find((check) => check.id === "success-rate").ok, false);
  assert.equal(automated.checks.find((check) => check.id === "participants").ok, false);

  const human = evaluateUatResults({});
  assert.equal(human.ok, false);
  assert.equal(human.checks.find((check) => check.id === "sus").ok, false);
  assert.equal(human.checks.find((check) => check.id === "success-rate").ok, false);
});

test("the CLI resolves a relative results path from the working directory", () => {
  const result = spawnSync(
    process.execPath,
    [CLI, "--scope", "automated", "../docs/uat/results.automated.json"],
    { encoding: "utf8", cwd: join(import.meta.dirname, "..", "..") },
  );
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /PASS success-rate/);
});

test("sessions and findings without optional fields are handled without throwing", () => {
  const sessionsWithoutDuration = [
    { participantId: "P1", taskId: "UAT-01", success: true, errors: 0 },
    ...sessions().slice(1),
  ];
  const shapeErrors = validateAutomatedUatShape(
    automatedResults({ sessions: sessionsWithoutDuration }),
  ).join("\n");
  assert.match(shapeErrors, /\.durationSeconds must be a non-negative number/);

  const automated = evaluateAutomatedUat(automatedResults({ sessions: sessionsWithoutDuration }));
  assert.equal(automated.ok, true);
  assert.equal(automated.checks.find((check) => check.id === "critical-path").ok, true);

  const automatedWithP0 = evaluateAutomatedUat(
    automatedResults({ findings: [{ severity: "P0", status: "open" }] }),
  );
  assert.equal(automatedWithP0.ok, false);
  assert.deepEqual(
    automatedWithP0.checks.find((check) => check.id === "open-p0").actual,
    ["unnamed"],
  );

  const human = evaluateUatResults(
    results({
      susScores: [null],
      findings: [{ severity: "P0", status: "open" }],
    }),
  );
  assert.equal(human.ok, false);
  assert.deepEqual(human.checks.find((check) => check.id === "open-p0").actual, ["unnamed"]);
  assert.equal(human.checks.find((check) => check.id === "sus").ok, false);
});

test("human gate fails on duplicate participant ids, missing ids and unknown roles", () => {
  const duplicated = participants();
  duplicated[1].id = duplicated[0].id;
  const duplicateEval = evaluateUatResults(results({ participants: duplicated }));
  const duplicateCheck = duplicateEval.checks.find(
    (check) => check.id === "participant-identity",
  );
  assert.equal(duplicateCheck.ok, false);
  assert.equal(duplicateCheck.actual.duplicateOrMissingIds, 1);
  assert.deepEqual(duplicateCheck.actual.unknownRoles, []);

  const badRoles = participants();
  badRoles[0].persona = "observer";
  delete badRoles[1].persona;
  const roleEval = evaluateUatResults(results({ participants: badRoles }));
  const roleCheck = roleEval.checks.find((check) => check.id === "participant-identity");
  assert.equal(roleCheck.ok, false);
  assert.deepEqual(roleCheck.actual.unknownRoles, ["P1", "P2"]);

  const withNull = [null, ...participants().slice(1)];
  const nullEval = evaluateUatResults(results({ participants: withNull }));
  const nullCheck = nullEval.checks.find((check) => check.id === "participant-identity");
  assert.equal(nullCheck.ok, false);
  assert.equal(nullCheck.actual.duplicateOrMissingIds, 1);
  assert.deepEqual(nullCheck.actual.unknownRoles, ["unnamed"]);
});
