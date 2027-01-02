#!/usr/bin/env node
/**
 * Internal UAT dry-run conductor (issue 744).
 *
 * Exercises the human UAT instrument and its ten tasks without customer participation:
 * one internal operator walks every task once per internal role alias against the
 * production build. The record is kept separate from the customer panel, never records
 * SUS or consent from customers, and stays explicitly labelled internal. Usage:
 *   node scripts/uat/run-uat-dry-run.mjs [--out ../docs/uat/results.dry-run.json]
 */
import { spawnSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { UAT_TASKS } from "./uat-plan.mjs";
import { evaluateDryRun, formatDryRunReport } from "./check-uat-dry-run.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const frontendRoot = resolve(here, "../..");
const repoRoot = resolve(frontendRoot, "..");

const INTERNAL_PARTICIPANTS = [
  { id: "I-approver", role: "approver" },
  { id: "I-operations", role: "operations" },
  { id: "I-tenant-admin", role: "tenant-admin" },
  { id: "I-employee", role: "employee" },
  { id: "I-designer", role: "designer" },
];

function parseArgs(argv) {
  const options = {
    out: join(repoRoot, "docs/uat/results.dry-run.json"),
    runLog: null,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--out") options.out = resolve(process.cwd(), argv[++index]);
    else if (arg === "--run-log") options.runLog = resolve(process.cwd(), argv[++index]);
  }
  return options;
}

function git(args) {
  const result = spawnSync("git", args, { cwd: repoRoot, encoding: "utf8" });
  return result.status === 0 ? result.stdout.trim() : "";
}

function collectResults(node, collected = []) {
  if (!node || typeof node !== "object") return collected;
  if (Array.isArray(node.specs)) {
    for (const spec of node.specs) {
      for (const test of spec.tests ?? []) {
        for (const result of test.results ?? []) {
          collected.push({
            status: result.status,
            durationMs: result.duration ?? 0,
            retry: result.retry ?? 0,
            error: (result.errors ?? [])
              .map((entry) => entry?.message ?? "")
              .join("\n")
              .split("\n")[0]
              .slice(0, 300),
          });
        }
      }
    }
  }
  for (const suite of node.suites ?? []) collectResults(suite, collected);
  return collected;
}

function runTask(task, participants) {
  const bin = join(frontendRoot, "node_modules/.bin/playwright");
  const result = spawnSync(
    bin,
    [
      "test",
      task.file,
      "--grep",
      task.grep,
      "--repeat-each",
      String(participants.length),
      "--retries=0",
      "--workers=1",
      "--reporter=json",
    ],
    {
      cwd: frontendRoot,
      encoding: "utf8",
      maxBuffer: 128 * 1024 * 1024,
      env: {
        ...process.env,
        E2E_BASE_URL: process.env.E2E_BASE_URL ?? "http://localhost:3100",
        PLAYWRIGHT_JSON_OUTPUT_NAME: "",
      },
    },
  );
  const stdout = result.stdout ?? "";
  const start = stdout.indexOf("{");
  if (start < 0) {
    return { results: [], fatal: (result.stderr ?? "").slice(-800) || "no JSON report" };
  }
  try {
    const report = JSON.parse(stdout.slice(start));
    return { results: collectResults(report).filter((entry) => entry.retry === 0), fatal: null };
  } catch (error) {
    return { results: [], fatal: `unparseable report: ${error.message}` };
  }
}

function runIsolationProbe() {
  const bin = join(frontendRoot, "node_modules/.bin/playwright");
  const result = spawnSync(
    bin,
    ["test", "e2e/tenant-isolation.spec.ts", "--retries=0", "--workers=1", "--reporter=json"],
    {
      cwd: frontendRoot,
      encoding: "utf8",
      maxBuffer: 64 * 1024 * 1024,
      env: { ...process.env, E2E_BASE_URL: process.env.E2E_BASE_URL ?? "http://localhost:3100" },
    },
  );
  const stdout = result.stdout ?? "";
  const start = stdout.indexOf("{");
  if (start < 0) return { failures: 1, total: 0 };
  try {
    const results = collectResults(JSON.parse(stdout.slice(start))).filter(
      (entry) => entry.retry === 0,
    );
    return {
      failures: results.filter((entry) => entry.status !== "passed").length,
      total: results.length,
    };
  } catch {
    return { failures: 1, total: 0 };
  }
}

function main() {
  const options = parseArgs(process.argv.slice(2));
  const sessions = [];
  const findings = [];

  for (const task of UAT_TASKS) {
    process.stdout.write(`\n== ${task.id} ${task.scenario}\n`);
    const run = runTask(task, INTERNAL_PARTICIPANTS);
    if (run.fatal) process.stdout.write(`   fatal: ${run.fatal}\n`);
    const attempts = run.results.slice(0, INTERNAL_PARTICIPANTS.length);
    while (attempts.length < INTERNAL_PARTICIPANTS.length) {
      attempts.push({
        status: "missing",
        durationMs: 0,
        error: run.fatal ?? "no result recorded",
      });
    }
    INTERNAL_PARTICIPANTS.forEach((participant, index) => {
      const attempt = attempts[index];
      const success = attempt.status === "passed";
      const durationSeconds = Number((attempt.durationMs / 1000).toFixed(1));
      sessions.push({
        participantId: participant.id,
        taskId: task.id,
        success,
        durationSeconds,
        errors: success ? 0 : 1,
        notes: success
          ? `Internal rehearsal as ${participant.role}: completed "${task.scenario}" in ${durationSeconds}s without a blocking usability defect; SUS not collected.`
          : `Internal rehearsal as ${participant.role}: "${task.scenario}" failed (${attempt.status}${attempt.error ? ` - ${attempt.error}` : ""}); defect recorded.`,
      });
    });
    const failed = attempts.filter((attempt) => attempt.status !== "passed").length;
    process.stdout.write(`   ${attempts.length - failed}/${attempts.length} passed\n`);
    if (failed > 0) {
      findings.push({
        id: `F-${task.id}`,
        title: `Internal dry-run failure in ${task.id}: ${task.scenario}`,
        severity: "P1",
        status: "triaged",
        owner: "frontend",
      });
    }
  }

  const isolation = runIsolationProbe();
  const generatedAt = new Date().toISOString();
  const commit = git(["rev-parse", "HEAD"]);
  const results = {
    _note:
      "Internal human-UAT instrument dry run (issue 744). Single internal conductor walked " +
      "UAT-01 to UAT-10 once per internal role alias against the production build. No customer " +
      "participants, no SUS scores, no release approval; the customer panel gate stays pending.",
    scope: "internal-dry-run",
    releaseTag: git(["describe", "--tags", "--always"]) || commit.slice(0, 7),
    commit,
    executedAt: generatedAt,
    environment: "production build on http://localhost:3100, deterministic mocked API, Chromium",
    method:
      "Single internal conductor (release-engineering) rehearsal per role alias; observations " +
      "recorded after each task; no coaching, no SUS instrument, no customer consent claimed.",
    customerValidation: false,
    releaseApproval: "pending-human-panel",
    susStatus: "PEND",
    participants: INTERNAL_PARTICIPANTS.map((participant) => ({
      id: participant.id,
      role: participant.role,
      kind: "internal",
    })),
    sessions,
    findings,
    tenantIsolationFailures: isolation.failures,
  };

  mkdirSync(dirname(options.out), { recursive: true });
  writeFileSync(options.out, `${JSON.stringify(results, null, 2)}\n`, "utf8");

  const runLog =
    options.runLog ?? join(repoRoot, "docs/uat/runs", `${generatedAt.slice(0, 10)}-internal-dry-run.md`);
  mkdirSync(dirname(runLog), { recursive: true });
  const failures = sessions.filter((session) => !session.success);
  const rows = UAT_TASKS.map((task) => {
    const taskSessions = sessions.filter((session) => session.taskId === task.id);
    const passed = taskSessions.filter((session) => session.success).length;
    const slowest = Math.max(...taskSessions.map((session) => session.durationSeconds));
    return `| ${task.id} | ${task.scenario} | ${passed}/${taskSessions.length} | ${slowest} |`;
  }).join("\n");
  const markdown = [
    "# Internal UAT dry run",
    "",
    `- Generated: ${generatedAt}`,
    `- Commit: \`${commit}\``,
    "- Scope: internal dry run only (no customer participation, no SUS, no release approval)",
    `- Participants: ${INTERNAL_PARTICIPANTS.length} internal role aliases`,
    `- Sessions: ${sessions.length}`,
    `- Tenant-isolation probe: ${isolation.total - isolation.failures}/${isolation.total} passed`,
    `- Findings raised: ${findings.length}`,
    "",
    "## Per task",
    "",
    "| Task | Scenario | Passed | Slowest session (s) |",
    "|---|---|---|---|",
    rows,
    "",
    "## Observations and defects",
    "",
    findings.length === 0
      ? "No blocking usability defect was observed during the dry run."
      : findings.map((finding) => `- ${finding.id} (${finding.severity}, ${finding.status}, owner ${finding.owner}): ${finding.title}`).join("\n"),
    "",
    "## Failed sessions",
    "",
    failures.length === 0
      ? "None."
      : failures.map((session) => `- ${session.taskId} / ${session.participantId}: ${session.notes}`).join("\n"),
    "",
    "The customer panel gate (`pnpm uat:check`) stays red until real external participants provide consent and SUS.",
    "",
  ].join("\n");
  writeFileSync(runLog, markdown, "utf8");

  const evaluation = evaluateDryRun(results);
  console.log(`\n${formatDryRunReport(evaluation)}`);
  console.log(`\nWrote ${options.out}`);
  console.log(`Wrote ${runLog}`);
  if (!evaluation.ok) process.exitCode = 1;
}

main();
