import assert from "node:assert/strict";
import { test } from "node:test";

import {
  DEFAULT_ISSUE_TITLE,
  DEFAULT_JOB_NAME,
  ISSUE_MARKER,
  countConsecutiveFailures,
  findTrackingIssue,
  notifyFailure,
  notifySuccess,
  renderIssueBody,
  shouldNotify,
} from "../ci/nightly-health.mjs";

function jsonResponse(payload, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => (payload === undefined ? "" : JSON.stringify(payload)),
  };
}

/** A GitHub stub: runs newest-first, a job list per run, and an issue list. */
function fakeGitHub(options = {}) {
  const { runs = [], jobsByRun = {}, issues = [], comments = [], createdIssueNumber = 77 } = options;
  const calls = [];
  const fetchImpl = async (url, init = {}) => {
    const method = init.method ?? "GET";
    calls.push({ url, method, body: init.body === undefined ? undefined : JSON.parse(init.body) });
    if (url.includes("/actions/workflows/") && url.includes("/runs?")) {
      return jsonResponse({ workflow_runs: runs });
    }
    const jobsMatch = url.match(/\/actions\/runs\/(\d+)\/jobs/);
    if (jobsMatch) {
      return jsonResponse({ jobs: jobsByRun[jobsMatch[1]] ?? [] });
    }
    if (url.includes("/comments") && method === "GET") {
      return jsonResponse(comments);
    }
    if (url.includes("/comments") && method === "POST") {
      return jsonResponse({ id: 1 }, 201);
    }
    if (url.match(/\/issues\/\d+$/) && method === "PATCH") {
      return jsonResponse({ id: 1 });
    }
    if (url.endsWith("/issues") && method === "POST") {
      return jsonResponse({ number: createdIssueNumber }, 201);
    }
    if (url.includes("/issues?state=open")) {
      return jsonResponse(issues);
    }
    throw new Error(`unexpected request: ${method} ${url}`);
  };
  return { fetchImpl, calls };
}

const failingJob = (steps = []) => ({
  name: DEFAULT_JOB_NAME,
  conclusion: "failure",
  steps,
});

const run = (id, sha = "abcdef1234567890") => ({
  id,
  html_url: `https://github.com/o/r/actions/runs/${id}`,
  head_sha: sha,
  created_at: "2026-12-10T02:00:00Z",
});

test("only a streak at or above the threshold notifies", () => {
  assert.equal(shouldNotify(1, 2), false);
  assert.equal(shouldNotify(2, 2), true);
  assert.equal(shouldNotify(3, 2), true);
});

test("counts consecutive failures newest first and stops at the first green run", async () => {
  const { fetchImpl } = fakeGitHub({
    runs: [run(3), run(2), run(1), run(0)],
    jobsByRun: {
      3: [failingJob([{ name: "Mutation testing (PIT >= 80%)", conclusion: "failure" }])],
      2: [failingJob()],
      1: [{ name: DEFAULT_JOB_NAME, conclusion: "success", steps: [] }],
      0: [failingJob()],
    },
  });

  const result = await countConsecutiveFailures({
    fetchImpl,
    token: "t",
    repository: "o/r",
    branch: "main",
  });

  assert.equal(result.streak, 2);
  assert.deepEqual(
    result.failedRuns.map((entry) => entry.id),
    [3, 2],
  );
  assert.deepEqual(result.failedRuns[0].failedSteps, ["Mutation testing (PIT >= 80%)"]);
});

test("the run that is finishing is excluded from the streak", async () => {
  const { fetchImpl } = fakeGitHub({
    runs: [run(9), run(8)],
    jobsByRun: { 9: [failingJob()], 8: [failingJob()] },
  });

  const result = await countConsecutiveFailures({
    fetchImpl,
    token: "t",
    repository: "o/r",
    excludeRunId: 9,
  });

  assert.equal(result.streak, 1);
});

test("an invalid repository is rejected instead of guessing", async () => {
  await assert.rejects(
    countConsecutiveFailures({ fetchImpl: async () => jsonResponse({}), token: "t", repository: "nope" }),
    /Invalid GITHUB_REPOSITORY/,
  );
});

test("the issue body names the streak, the runs and the failed steps", () => {
  const body = renderIssueBody({
    streak: 2,
    failedRuns: [
      { url: "https://github.com/o/r/actions/runs/1", sha: "abcdef123456", failedSteps: ["PIT"] },
      { url: "https://github.com/o/r/actions/runs/2", sha: "fedcba654321", failedSteps: [] },
    ],
  });

  assert.ok(body.startsWith(ISSUE_MARKER));
  assert.match(body, /\*\*Consecutive failing nights:\*\* 2/);
  assert.match(body, /runs\/1/);
  assert.match(body, /PIT/);
  assert.match(body, /\(job level\)/);
});

test("a second bad night opens the tracking issue with the reliability labels", async () => {
  const { fetchImpl, calls } = fakeGitHub({
    runs: [run(5)],
    jobsByRun: { 5: [failingJob()] },
    issues: [],
  });

  const result = await notifyFailure({
    fetchImpl,
    token: "t",
    repository: "o/r",
    runId: 6,
    runUrl: "https://github.com/o/r/actions/runs/6",
    sha: "abcdef123456",
  });

  assert.equal(result.notified, true);
  assert.equal(result.streak, 2);
  assert.equal(result.created, true);
  const created = calls.find((call) => call.method === "POST" && call.url.endsWith("/issues"));
  assert.equal(created.body.title, DEFAULT_ISSUE_TITLE);
  assert.deepEqual(created.body.labels, ["kind/reliability", "ci-alert"]);
});

test("a single bad night stays quiet", async () => {
  const { fetchImpl, calls } = fakeGitHub({ runs: [], jobsByRun: {} });

  const result = await notifyFailure({
    fetchImpl,
    token: "t",
    repository: "o/r",
    runId: 6,
    runUrl: "https://github.com/o/r/actions/runs/6",
  });

  assert.equal(result.notified, false);
  assert.equal(
    calls.some((call) => call.method === "POST"),
    false,
  );
});

test("an open tracking issue is updated in place, not duplicated", async () => {
  const existing = { number: 12, title: DEFAULT_ISSUE_TITLE, state: "open", body: "" };
  const { fetchImpl, calls } = fakeGitHub({
    runs: [run(5)],
    jobsByRun: { 5: [failingJob()] },
    issues: [existing],
  });

  const result = await notifyFailure({
    fetchImpl,
    token: "t",
    repository: "o/r",
    runId: 6,
    runUrl: "https://github.com/o/r/actions/runs/6",
  });

  assert.equal(result.updated, true);
  assert.equal(calls.some((call) => call.method === "POST" && call.url.endsWith("/issues")), false);
  const patched = calls.find((call) => call.method === "PATCH" && call.url.endsWith("/issues/12"));
  assert.ok(patched);
});

test("a green nightly run comments and closes the tracking issue", async () => {
  const existing = { number: 12, title: DEFAULT_ISSUE_TITLE, state: "open" };
  const { fetchImpl, calls } = fakeGitHub({ issues: [existing] });

  const result = await notifySuccess({
    fetchImpl,
    token: "t",
    repository: "o/r",
    runUrl: "https://github.com/o/r/actions/runs/8",
  });

  assert.equal(result.closed, true);
  const patch = calls.find((call) => call.method === "PATCH");
  assert.deepEqual(patch.body, { state: "closed" });
  const comment = calls.find((call) => call.method === "POST");
  assert.match(comment.body.body, /recovered/);
});

test("a green run without an open issue does nothing", async () => {
  const { fetchImpl, calls } = fakeGitHub({ issues: [] });

  const result = await notifySuccess({ fetchImpl, token: "t", repository: "o/r" });

  assert.equal(result.closed, false);
  assert.equal(calls.some((call) => call.method === "PATCH"), false);
});

test("findTrackingIssue ignores pull requests and closed issues", () => {
  assert.equal(
    findTrackingIssue([
      { number: 1, title: DEFAULT_ISSUE_TITLE, state: "open", pull_request: {} },
      { number: 2, title: DEFAULT_ISSUE_TITLE, state: "closed" },
      { number: 3, title: "other", state: "open" },
    ]),
    undefined,
  );
});
