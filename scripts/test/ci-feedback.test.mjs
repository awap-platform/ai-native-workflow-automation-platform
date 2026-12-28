// Issue #425: the profile selector, the gate matrix and the duration reporter.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";

import {
  mavenArgsFor,
  PROFILES,
  renderPlan,
  selectProfiles,
} from "../ci/select-pit-profile.mjs";
import { GATES, missingGates } from "../ci/gate-matrix.mjs";
import {
  durationMs,
  markdown,
  percentile,
  summarise,
  violations,
} from "../ci/report-durations.mjs";

test("T26-H01: a task change runs the default identity profile", () => {
  assert.deepEqual(
    selectProfiles(["backend/identity/src/main/java/com/awap/task/application/TaskService.java"]),
    ["default"],
  );
});

test("T26-H02: a knowledge change runs the knowledge profile on common", () => {
  assert.deepEqual(
    selectProfiles(["backend/common/src/main/java/com/awap/common/knowledge/KnowledgeSearchService.java"]),
    ["knowledge"],
  );
  assert.deepEqual(PROFILES.knowledge.modules, ["common"]);
});

test("notification, saga and organization changes pick their own profile", () => {
  assert.deepEqual(
    selectProfiles(["backend/identity/src/main/java/com/awap/notification/application/X.java"]),
    ["notification"],
  );
  assert.deepEqual(
    selectProfiles([
      "backend/identity/src/main/java/com/awap/notification/domain/NotificationSuppression.java",
    ]),
    ["notification-read"],
  );
  assert.deepEqual(
    selectProfiles(["backend/identity/src/main/java/com/awap/engine/application/SagaService.java"]),
    ["saga"],
  );
  assert.deepEqual(
    selectProfiles(["backend/identity/src/main/java/com/awap/organization/domain/Team.java"]),
    ["organization"],
  );
});

test("T26-N01: a frontend-only change runs no mutation testing", () => {
  assert.deepEqual(selectProfiles(["frontend/components/auth/RegisterWizard.tsx"]), []);
  assert.deepEqual(selectProfiles(["docs/tenant-onboarding.md"]), []);
  assert.deepEqual(selectProfiles([]), []);
  assert.equal(renderPlan([]), "profile=none\ncommand=");
});

test("T26-N03: an unknown backend path falls back to the full suite", () => {
  assert.deepEqual(
    selectProfiles(["backend/identity/src/main/java/com/awap/identity/domain/NewThing.java"]),
    ["default"],
  );
  assert.deepEqual(
    selectProfiles(["backend/somewhere-unknown/Thing.java"]),
    Object.keys(PROFILES),
  );
});

test("a build-file change runs every profile", () => {
  assert.deepEqual(selectProfiles(["backend/pom.xml"]), Object.keys(PROFILES));
  assert.deepEqual(selectProfiles(["backend/identity/pom.xml"]), Object.keys(PROFILES));
});

test("mixed changes run each matching profile once", () => {
  const profiles = selectProfiles([
    "backend/common/src/main/java/com/awap/common/knowledge/A.java",
    "backend/identity/src/main/java/com/awap/saga/B.java",
    "backend/identity/src/main/java/com/awap/saga/C.java",
  ]);
  assert.deepEqual(profiles, ["saga", "knowledge"]);
});

test("the plan renders the maven commands the workflow runs", () => {
  const plan = renderPlan(["knowledge"]);
  assert.match(plan, /^profile=knowledge$/m);
  assert.match(plan, /command=mvn -B -Ppit-knowledge test-compile org\.pitest:pitest-maven:mutationCoverage/);
  assert.deepEqual(mavenArgsFor("default"), [
    "-B",
    "-Ppit",
    "test-compile",
    "org.pitest:pitest-maven:mutationCoverage",
  ]);
  assert.throws(() => mavenArgsFor("nope"), /Unknown PIT profile/);
});

test("T26-H04: every gate is present in the real workflows", () => {
  const readWorkflow = (name) => {
    try {
      return readFileSync(`.github/workflows/${name}`, "utf8");
    } catch {
      return "";
    }
  };
  readWorkflow.list = () => ["ci.yml", "nightly.yml"];
  assert.deepEqual(missingGates(readWorkflow), []);
  assert.ok(GATES.length >= 12);
});

test("T26-N04: a gate removed from both workflows is reported", () => {
  const readWorkflow = () => "";
  readWorkflow.list = () => [];
  const missing = missingGates(readWorkflow);
  assert.equal(missing.length, GATES.length);
});

test("durations and percentiles", () => {
  const run = { createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T10:12:00Z" };
  assert.equal(durationMs(run), 12 * 60 * 1000);
  assert.equal(durationMs({}), null);
  assert.equal(durationMs({ createdAt: "nope", updatedAt: "2026-12-05T10:12:00Z" }), null);
  assert.equal(durationMs({ createdAt: "2026-12-05T10:12:00Z", updatedAt: "2026-12-05T10:00:00Z" }), null);
  assert.equal(percentile([], 0.5), null);
  assert.equal(percentile([1, 2, 3, 4], 0.5), 2);
  assert.equal(percentile([1, 2, 3, 4], 0.95), 4);
});

test("T26-H06: a healthy set of runs is inside the targets", () => {
  const runs = [
    { event: "pull_request", conclusion: "success", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T10:15:00Z" },
    { event: "pull_request", conclusion: "success", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T10:18:00Z" },
    { event: "pull_request", conclusion: "cancelled", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T11:00:00Z" },
    { event: "schedule", conclusion: "success", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T10:40:00Z" },
  ];
  const summary = summarise(runs);
  assert.equal(summary.pull_request.count, 2);
  assert.equal(summary.pull_request.p50Minutes, 15);
  assert.equal(summary.schedule.p95Minutes, 40);
  assert.deepEqual(violations(summary), []);
  assert.match(markdown(summary), /\| pull_request \| 2 \| 15 min \| 18 min \|/);
});

test("a slow PR run misses the target and is reported", () => {
  const runs = [
    { event: "pull_request", conclusion: "success", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T10:45:00Z" },
    { event: "schedule", conclusion: "success", createdAt: "2026-12-05T10:00:00Z", updatedAt: "2026-12-05T11:30:00Z" },
  ];
  const problems = violations(summarise(runs));
  assert.equal(problems.length, 3);
  assert.match(problems[0], /PR P50 45 min/);
  assert.match(problems[2], /nightly P95 90 min/);
});

test("the budget measures execution time from startedAt, not runner queue time", () => {
  // A run that waited 37 minutes for a runner and then executed for 19 minutes is inside budget.
  const run = {
    event: "pull_request",
    conclusion: "success",
    createdAt: "2026-12-22T19:16:04Z",
    startedAt: "2026-12-22T19:53:33Z",
    updatedAt: "2026-12-22T20:12:33Z",
  };
  assert.equal(durationMs(run), 19 * 60 * 1000);
  const summary = summarise([run]);
  assert.equal(summary.pull_request.p50Minutes, 19);
  assert.deepEqual(violations(summary), []);
});

test("a scheduled ci.yml run queues behind the push run instead of cancelling it", () => {
  // 10bc34af: the 09:23 scheduled run cancelled the in-flight push run of the merge commit, so
  // main's merge gate ended as a cancelled run while the same jobs were green afterwards.
  const workflow = readFileSync(".github/workflows/ci.yml", "utf8");
  assert.match(workflow, /concurrency:\n {2}group: ci-\$\{\{ github\.ref \}\}\n/);
  assert.match(workflow, /cancel-in-progress: \$\{\{ github\.event_name != 'schedule' \}\}/);
});
