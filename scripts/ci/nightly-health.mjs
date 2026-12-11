#!/usr/bin/env node
// Repeated-failure alert for the nightly mutation suite (issue #531).
//
// Issue #425 moved the full mutation suite to `nightly.yml`. A red nightly run sits in a tab nobody
// opens, so the safety net behind the shortened PR jobs can disappear without anyone noticing. This
// script turns "two bad nights in a row" into one visible, owned tracking issue:
//
//   failure mode: after `--streak-threshold` consecutive failing nightly runs, open or update a
//                 single tracking issue with the failed job names and links to the runs.
//   success mode: when the suite is green again, comment and close the tracking issue.
//
// The GitHub client is injectable, so the streak calculation and the issue lifecycle are unit-tested
// without network access.

import { pathToFileURL } from "node:url";

import { githubRequest as requestGitHub } from "../lib/github-api.mjs";

export const WORKFLOW_FILE = "nightly.yml";
export const DEFAULT_JOB_NAME = "Mutation (full suite)";
export const DEFAULT_ISSUE_TITLE = "ci: the nightly mutation suite is failing repeatedly";
export const ISSUE_MARKER = "<!-- awap-nightly-mutation-alert -->";
export const DEFAULT_THRESHOLD = 2;
const USER_AGENT = "awap-nightly-health";

function githubRequest(options) {
  return requestGitHub({ ...options, userAgent: USER_AGENT });
}

/** True when the failure streak has reached the notification threshold. */
export function shouldNotify(streak, threshold = DEFAULT_THRESHOLD) {
  return Number(streak) >= Number(threshold);
}

/** The open tracking issue, matched by title so a hand-edited body cannot hide it. */
export function findTrackingIssue(issues, title = DEFAULT_ISSUE_TITLE) {
  return (Array.isArray(issues) ? issues : []).find(
    (issue) => !issue.pull_request && issue.state === "open" && issue.title === title,
  );
}

/**
 * Counts consecutive completed nightly runs whose mutation job failed, newest first, stopping at the
 * first green run. `excludeRunId` skips the run that is currently finishing.
 */
export async function countConsecutiveFailures(options = {}) {
  const {
    fetchImpl = fetch,
    token,
    repository,
    workflowFile = WORKFLOW_FILE,
    branch = "main",
    jobName = DEFAULT_JOB_NAME,
    excludeRunId,
    perPage = 20,
  } = options;
  const [owner, repo] = String(repository ?? "").split("/");
  if (!owner || !repo) {
    throw new Error(`Invalid GITHUB_REPOSITORY: ${repository}`);
  }
  const base = `https://api.github.com/repos/${owner}/${repo}`;
  const runsUrl =
    `${base}/actions/workflows/${encodeURIComponent(workflowFile)}/runs` +
    `?branch=${encodeURIComponent(branch)}&status=completed&per_page=${perPage}`;
  const payload = await githubRequest({ fetchImpl, token, url: runsUrl });
  const runs = Array.isArray(payload?.workflow_runs) ? payload.workflow_runs : [];

  let streak = 0;
  const failedRuns = [];
  for (const run of runs) {
    if (String(run.id) === String(excludeRunId)) {
      continue;
    }
    const jobsUrl = `${base}/actions/runs/${run.id}/jobs?filter=latest&per_page=100`;
    const jobs = await githubRequest({ fetchImpl, token, url: jobsUrl });
    const job = (jobs?.jobs ?? []).find((candidate) => candidate.name === jobName);
    if (!job || job.conclusion !== "failure") {
      break;
    }
    streak += 1;
    failedRuns.push({
      id: run.id,
      url: run.html_url,
      sha: run.head_sha,
      createdAt: run.created_at,
      failedSteps: (job.steps ?? [])
        .filter((step) => step.conclusion === "failure")
        .map((step) => step.name),
    });
  }
  return { streak, failedRuns };
}

/** The issue body: the streak, one line per failed run, and the failed step names. */
export function renderIssueBody({ streak, threshold = DEFAULT_THRESHOLD, failedRuns = [], runUrl }) {
  const lines = [
    ISSUE_MARKER,
    "## The nightly mutation suite is failing repeatedly",
    "",
    `**Consecutive failing nights:** ${streak} (notification threshold: ${threshold})`,
    `**Latest run:** ${runUrl ?? failedRuns[0]?.url ?? "(unknown)"}`,
    "",
    "The full PIT suite runs only at night, so a regression here is the safety net behind the",
    "scoped PR mutation job. Do not close this issue by hand while the suite is red; a green nightly",
    "run comments and closes it automatically.",
    "",
    "| Run | Commit | Failed steps |",
    "| --- | --- | --- |",
  ];
  for (const run of failedRuns) {
    const steps = run.failedSteps?.length ? run.failedSteps.join(", ") : "(job level)";
    lines.push(`| ${run.url} | \`${String(run.sha ?? "").slice(0, 12)}\` | ${steps} |`);
  }
  return lines.join("\n");
}

async function listOpenIssues({ fetchImpl, token, repository }) {
  const [owner, repo] = String(repository ?? "").split("/");
  const url = `https://api.github.com/repos/${owner}/${repo}/issues?state=open&per_page=100`;
  const issues = await githubRequest({ fetchImpl, token, url });
  return Array.isArray(issues) ? issues : [];
}

async function commentOnce({ fetchImpl, token, repository, issueNumber, marker, body }) {
  const [owner, repo] = String(repository ?? "").split("/");
  const commentsUrl = `https://api.github.com/repos/${owner}/${repo}/issues/${issueNumber}/comments?per_page=100`;
  const comments = await githubRequest({ fetchImpl, token, url: commentsUrl });
  const present = (Array.isArray(comments) ? comments : []).some((comment) =>
    String(comment.body ?? "").includes(marker),
  );
  if (present) {
    return false;
  }
  await githubRequest({
    fetchImpl,
    token,
    url: commentsUrl.split("?")[0],
    method: "POST",
    body: { body },
  });
  return true;
}

/**
 * Escalates a failed nightly run.
 *
 * @returns {Promise<{notified: boolean, streak: number, created: boolean, updated: boolean}>}
 */
export async function notifyFailure(options = {}) {
  const {
    fetchImpl = fetch,
    token,
    repository,
    runId,
    runUrl,
    threshold = DEFAULT_THRESHOLD,
    workflowFile = WORKFLOW_FILE,
    jobName = DEFAULT_JOB_NAME,
    branch = "main",
    dryRun = false,
  } = options;

  const previous = await countConsecutiveFailures({
    fetchImpl,
    token,
    repository,
    workflowFile,
    jobName,
    branch,
    excludeRunId: runId,
  });
  const streak = previous.streak + 1;
  const failedRuns = [
    { id: runId, url: runUrl, sha: options.sha, failedSteps: options.failedSteps ?? [] },
    ...previous.failedRuns,
  ];

  if (!shouldNotify(streak, threshold)) {
    console.log(
      `Nightly failure streak is ${streak}; the alert threshold is ${threshold}. ` +
        "The run page is the signal for this night.",
    );
    return { notified: false, streak, created: false, updated: false };
  }

  const body = renderIssueBody({ streak, threshold, failedRuns, runUrl });
  if (dryRun) {
    console.log(`[dry-run] would open or update the tracking issue:\n${body}`);
    return { notified: true, streak, created: false, updated: false };
  }

  const issues = await listOpenIssues({ fetchImpl, token, repository });
  const existing = findTrackingIssue(issues);
  const [owner, repo] = String(repository ?? "").split("/");

  if (!existing) {
    await githubRequest({
      fetchImpl,
      token,
      url: `https://api.github.com/repos/${owner}/${repo}/issues`,
      method: "POST",
      body: { title: DEFAULT_ISSUE_TITLE, body, labels: ["kind/reliability", "ci-alert"] },
    });
    console.log(`Opened the nightly-mutation tracking issue (streak ${streak}).`);
    return { notified: true, streak, created: true, updated: false };
  }

  await githubRequest({
    fetchImpl,
    token,
    url: `https://api.github.com/repos/${owner}/${repo}/issues/${existing.number}`,
    method: "PATCH",
    body: { body },
  });
  await commentOnce({
    fetchImpl,
    token,
    repository,
    issueNumber: existing.number,
    marker: `${ISSUE_MARKER} run-${runId}`,
    body: `${ISSUE_MARKER} run-${runId}\n\nStill failing: ${streak} consecutive nightly run(s). Latest: ${runUrl}`,
  });
  console.log(`Updated the tracking issue #${existing.number} (streak ${streak}).`);
  return { notified: true, streak, created: false, updated: true };
}

/** Closes the tracking issue after a green nightly run. Returns whether one was closed. */
export async function notifySuccess(options = {}) {
  const { fetchImpl = fetch, token, repository, runUrl, dryRun = false } = options;
  const issues = await listOpenIssues({ fetchImpl, token, repository });
  const existing = findTrackingIssue(issues);
  if (!existing) {
    console.log("No nightly-mutation tracking issue is open.");
    return { closed: false };
  }
  if (dryRun) {
    console.log(`[dry-run] would close the tracking issue #${existing.number}.`);
    return { closed: false };
  }
  const [owner, repo] = String(repository ?? "").split("/");
  const commentsUrl = `https://api.github.com/repos/${owner}/${repo}/issues/${existing.number}/comments`;
  await githubRequest({
    fetchImpl,
    token,
    url: commentsUrl,
    method: "POST",
    body: {
      body: `${ISSUE_MARKER} recovered\n\nThe nightly mutation suite is green again${
        runUrl ? `: ${runUrl}` : ""
      }. Closing automatically.`,
    },
  });
  await githubRequest({
    fetchImpl,
    token,
    url: `https://api.github.com/repos/${owner}/${repo}/issues/${existing.number}`,
    method: "PATCH",
    body: { state: "closed" },
  });
  console.log(`Closed the tracking issue #${existing.number} after a green nightly run.`);
  return { closed: true };
}

function parseArguments(argv) {
  const options = { mode: "failure", threshold: DEFAULT_THRESHOLD, dryRun: false };
  for (let index = 0; index < argv.length; index += 1) {
    const value = argv[index + 1];
    switch (argv[index]) {
      case "--mode":
        options.mode = value;
        index += 1;
        break;
      case "--threshold":
        options.threshold = Number(value);
        index += 1;
        break;
      case "--run-id":
        options.runId = value;
        index += 1;
        break;
      case "--run-url":
        options.runUrl = value;
        index += 1;
        break;
      case "--sha":
        options.sha = value;
        index += 1;
        break;
      case "--dry-run":
        options.dryRun = true;
        break;
      default:
        throw new Error(`Unknown argument: ${argv[index]}`);
    }
  }
  return options;
}

async function main(argv = process.argv.slice(2)) {
  const options = parseArguments(argv);
  const common = {
    token: process.env.GITHUB_TOKEN,
    repository: process.env.GITHUB_REPOSITORY,
    dryRun: options.dryRun,
  };
  const result =
    options.mode === "success"
      ? await notifySuccess({ ...common, runUrl: options.runUrl })
      : await notifyFailure({
          ...common,
          runId: options.runId ?? process.env.GITHUB_RUN_ID,
          runUrl: options.runUrl,
          sha: options.sha ?? process.env.GITHUB_SHA,
          threshold: options.threshold,
        });
  // Exit 1 when the alert condition is met, so the workflow job itself is visibly red.
  process.exitCode = options.mode === "success" ? 0 : result.notified ? 1 : 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((error) => {
    console.error(`nightly-health: ${error.message}`);
    process.exitCode = 2;
  });
}
