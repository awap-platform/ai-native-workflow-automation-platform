import assert from "node:assert/strict";
import test from "node:test";

import { METRICS, compare, summarise } from "../coverage-trend.mjs";

function summary(overrides = {}) {
  const base = { statements: 80, branches: 75, functions: 70, lines: 82 };
  const total = Object.fromEntries(
    METRICS.map((metric) => [metric, { pct: overrides[metric] ?? base[metric] }]),
  );
  return { total };
}

test("summarise extracts every metric", () => {
  assert.deepEqual(summarise(summary()), {
    statements: 80,
    branches: 75,
    functions: 70,
    lines: 82,
  });
});

test("compare passes when metrics are at or above the baseline", () => {
  assert.deepEqual(compare(summarise(summary()), summarise(summary())), []);
});

test("compare reports a regression beyond tolerance", () => {
  const baseline = summarise(summary());
  const violations = compare(summarise(summary({ statements: 70 })), baseline, 0.2);
  assert.equal(violations.length, 1);
  assert.match(violations[0], /statements .* regressed below baseline/);
});

test("compare tolerates a small dip", () => {
  const baseline = summarise(summary());
  const violations = compare(summarise(summary({ statements: 79.9 })), baseline, 0.2);
  assert.deepEqual(violations, []);
});

test("summarise rejects a summary without a total", () => {
  assert.throws(() => summarise({}), /no total/);
});
