#!/usr/bin/env node
// Reports CI duration percentiles so the feedback-time target is measurable (issue #425).
//
// Input: `gh run list --workflow ci.yml --limit 100 --json createdAt,startedAt,updatedAt,conclusion,event`.
// Output: a markdown table plus a non-zero exit when a target is missed.
//
// The budget covers CI execution time, measured from the run's start (`startedAt`). `createdAt`
// is when the run record was created: a run waiting for a runner already accrues minutes there,
// and that queueing delay is GitHub capacity, not a cost the repository can change.

import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

/** Targets from the issue: PR P50 < 20 min, P95 < 30 min, nightly < 60 min. */
export const TARGETS = {
  pull_request: { p50Minutes: 20, p95Minutes: 30 },
  schedule: { p95Minutes: 60 },
};

/**
 * Milliseconds between the run start and its completion, or null for an unfinished run.
 *
 * `startedAt` is used when GitHub reports it; `createdAt` is the fallback so a payload without
 * the field keeps working instead of reporting every run as unmeasured.
 */
export function durationMs(run) {
  const started = run?.startedAt || run?.createdAt;
  if (!started || !run?.updatedAt) {
    return null;
  }
  const start = Date.parse(started);
  const end = Date.parse(run.updatedAt);
  if (Number.isNaN(start) || Number.isNaN(end) || end < start) {
    return null;
  }
  return end - start;
}

/** Nearest-rank percentile; {@code percentile} is 0..1. */
export function percentile(values, fraction) {
  if (values.length === 0) {
    return null;
  }
  const sorted = [...values].sort((a, b) => a - b);
  const rank = Math.ceil(fraction * sorted.length) - 1;
  return sorted[Math.min(sorted.length - 1, Math.max(0, rank))];
}

/** Summarises runs per event; skips cancelled runs and runs without a duration. */
export function summarise(runs) {
  const byEvent = new Map();
  for (const run of runs ?? []) {
    if (!run || run.conclusion === "cancelled") {
      continue;
    }
    const ms = durationMs(run);
    if (ms === null) {
      continue;
    }
    const event = run.event ?? "unknown";
    if (!byEvent.has(event)) {
      byEvent.set(event, []);
    }
    byEvent.get(event).push(ms);
  }
  const summary = {};
  for (const [event, values] of byEvent) {
    summary[event] = {
      count: values.length,
      p50Minutes: toMinutes(percentile(values, 0.5)),
      p95Minutes: toMinutes(percentile(values, 0.95)),
    };
  }
  return summary;
}

/** Human-readable problems against {@link TARGETS}; empty means "inside budget". */
export function violations(summary) {
  const problems = [];
  const pr = summary.pull_request;
  if (pr) {
    if (pr.p50Minutes !== null && pr.p50Minutes > TARGETS.pull_request.p50Minutes) {
      problems.push(`PR P50 ${pr.p50Minutes} min > ${TARGETS.pull_request.p50Minutes} min`);
    }
    if (pr.p95Minutes !== null && pr.p95Minutes > TARGETS.pull_request.p95Minutes) {
      problems.push(`PR P95 ${pr.p95Minutes} min > ${TARGETS.pull_request.p95Minutes} min`);
    }
  }
  const nightly = summary.schedule;
  if (nightly?.p95Minutes !== null && nightly?.p95Minutes > TARGETS.schedule.p95Minutes) {
    problems.push(`nightly P95 ${nightly.p95Minutes} min > ${TARGETS.schedule.p95Minutes} min`);
  }
  return problems;
}

/** Markdown table for a PR comment. */
export function markdown(summary) {
  const lines = ["| Trigger | Runs | P50 | P95 |", "| --- | --- | --- | --- |"];
  for (const [event, value] of Object.entries(summary)) {
    lines.push(
      `| ${event} | ${value.count} | ${value.p50Minutes ?? "-"} min | ${value.p95Minutes ?? "-"} min |`,
    );
  }
  return lines.join("\n");
}

function toMinutes(milliseconds) {
  return milliseconds === null ? null : round(milliseconds / 60_000);
}

function round(minutes) {
  if (minutes === null || minutes === undefined) {
    return null;
  }
  const value = Number(minutes);
  return Number.isFinite(value) ? Math.round(value * 10) / 10 : null;
}

function main(argv) {
  const index = argv.indexOf("--runs");
  const path = index >= 0 ? argv[index + 1] : null;
  const raw = path ? readFileSync(path, "utf8") : readFileSync(0, "utf8");
  const runs = JSON.parse(raw);
  const summary = summarise(runs);
  console.log(markdown(summary));
  const problems = violations(summary);
  if (problems.length > 0) {
    for (const problem of problems) {
      console.error(`missed target: ${problem}`);
    }
    process.exitCode = 1;
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main(process.argv.slice(2));
}
