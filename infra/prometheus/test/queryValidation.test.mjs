// Live query expectation classification tests (issue #660).
import assert from "node:assert/strict";
import { test } from "node:test";

import { evaluateQueryExpectation, failedChecksSummary } from "../lib/query-validation.mjs";

test("a query expectation of series passes only when at least one series is returned", () => {
  const ok = evaluateQueryExpectation({
    expected: "series",
    count: 2,
    label: 'panel "SLO: remaining error budget" [A]',
    expr: "awap:slo:backend_http_error_budget_remaining:ratio",
  });
  assert.equal(ok.ok, true);
  assert.match(ok.detail, /2 series/);
  const failed = evaluateQueryExpectation({
    expected: "series",
    count: 0,
    label: 'panel "SLO: remaining error budget" [A]',
    expr: "awap:slo:backend_http_error_budget_remaining:ratio",
  });
  assert.equal(failed.ok, false);
  assert.match(failed.detail, /query returned no series for: awap:slo:/);
});

test("a query expectation of empty passes only when no series is returned", () => {
  assert.equal(evaluateQueryExpectation({ expected: "empty", count: 0, label: "x", expr: "y" }).ok, true);
  assert.equal(evaluateQueryExpectation({ expected: "empty", count: 1, label: "x", expr: "y" }).ok, false);
});

test("the failed-check summary names every failed query with its clear message", () => {
  const summary = failedChecksSummary([
    { name: 'panel "A" [A] (series)', ok: true, detail: "1 series" },
    {
      name: 'panel "SLO: burn rate" [A] (series)',
      ok: false,
      detail: 'panel "SLO: burn rate" [A]: query returned no series for: awap:slo:missing',
    },
  ]);
  assert.match(summary, /1 check\(s\) failed/);
  assert.match(summary, /SLO: burn rate.*query returned no series/);
  assert.equal(failedChecksSummary([{ name: "ok", ok: true, detail: "" }]), "");
});
