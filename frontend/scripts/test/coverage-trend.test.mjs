import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import {
  METRICS,
  compare,
  isIgnoredCoverageFile,
  lowBranchFiles,
  main,
  ratchetViolations,
  summarise,
} from "../coverage-trend.mjs";

function summary(overrides = {}) {
  const base = { statements: 80, branches: 75, functions: 70, lines: 82 };
  const total = Object.fromEntries(
    METRICS.map((metric) => [metric, { pct: overrides[metric] ?? base[metric] }]),
  );
  return { total };
}

function fileSummary(entries) {
  const total = Object.fromEntries(
    METRICS.map((metric) => [metric, { pct: 80 }]),
  );
  return { total, ...entries };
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

test("compare reports a statements regression beyond tolerance", () => {
  const baseline = summarise(summary());
  const violations = compare(summarise(summary({ statements: 70 })), baseline, 0.2);
  assert.equal(violations.length, 1);
  assert.match(violations[0], /statements .* regressed below baseline/);
});

test("compare tolerates a small dip in statements", () => {
  const baseline = summarise(summary());
  const violations = compare(summarise(summary({ statements: 79.9 })), baseline, 0.2);
  assert.deepEqual(violations, []);
});

test("a branch value 0.01% below the baseline fails", () => {
  const baseline = summarise(summary());
  const violations = compare(summarise(summary({ branches: 74.99 })), baseline, 0.2);
  assert.equal(violations.length, 1);
  assert.match(violations[0], /branches 74\.99% regressed below baseline 75\.00%/);
});

test("the committed branch baseline passes exactly", () => {
  const baseline = summarise(summary());
  assert.deepEqual(compare(summarise(summary({ branches: 75 })), baseline, 0.2), []);
});

test("write-baseline refuses to lower any metric", () => {
  const violations = ratchetViolations(
    { statements: 80, branches: 74.99, functions: 70, lines: 82 },
    { statements: 80, branches: 75, functions: 70, lines: 82 },
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /branches .* only moves upward/);
});

test("write-baseline accepts an upward move", () => {
  assert.deepEqual(
    ratchetViolations(
      { statements: 81, branches: 76, functions: 71, lines: 83 },
      { statements: 80, branches: 75, functions: 70, lines: 82 },
    ),
    [],
  );
});

test("summarise rejects a summary without a total", () => {
  assert.throws(() => summarise({}), /no total/);
});

test("a missing summary file fails with a clear message", () => {
  const directory = mkdtempSync(join(tmpdir(), "coverage-trend-"));
  const baseline = join(directory, "baseline.json");
  writeFileSync(baseline, JSON.stringify(summarise(summary())), "utf8");
  const code = main([
    "--summary",
    join(directory, "missing.json"),
    "--baseline",
    baseline,
  ]);
  assert.equal(code, 1);
});

test("write-baseline writes a new baseline and rejects a downward rewrite", () => {
  const directory = mkdtempSync(join(tmpdir(), "coverage-trend-"));
  const summaryPath = join(directory, "coverage-summary.json");
  const baselinePath = join(directory, "baseline.json");
  writeFileSync(summaryPath, JSON.stringify(summary()), "utf8");

  assert.equal(main(["--summary", summaryPath, "--baseline", baselinePath, "--write-baseline"]), 0);

  writeFileSync(summaryPath, JSON.stringify(summary({ branches: 74.5 })), "utf8");
  assert.equal(main(["--summary", summaryPath, "--baseline", baselinePath, "--write-baseline"]), 1);
});

test("ignored directories are excluded from the branch report", () => {
  assert.equal(isIgnoredCoverageFile("/repo/node_modules/pkg/index.ts"), true);
  assert.equal(isIgnoredCoverageFile("/repo/.next/server/page.js"), true);
  assert.equal(isIgnoredCoverageFile("/repo/lib/generated/types.ts"), true);
  assert.equal(isIgnoredCoverageFile("/repo/components/__tests__/Thing.test.tsx"), true);
  assert.equal(isIgnoredCoverageFile("/repo/components/tasks/TaskInbox.tsx"), false);

  const report = lowBranchFiles(
    fileSummary({
      "/repo/node_modules/pkg/index.ts": {
        statements: { pct: 100 },
        branches: { pct: 0 },
      },
      "/repo/components/__tests__/Thing.test.tsx": {
        statements: { pct: 100 },
        branches: { pct: 10 },
      },
    }),
  );
  assert.deepEqual(report, []);
});

test("a file with 100% statements but 50% branches is reported", () => {
  const report = lowBranchFiles(
    fileSummary({
      "/repo/components/auth/LoginCard.tsx": {
        statements: { pct: 100 },
        branches: { pct: 50 },
      },
      "/repo/components/tasks/TaskInbox.tsx": {
        statements: { pct: 90 },
        branches: { pct: 75 },
      },
    }),
  );
  assert.equal(report.length, 1);
  assert.match(report[0], /LoginCard\.tsx/);
  assert.match(report[0], /branches 50\.00% < 60%/);
  assert.match(report[0], /statements 100\.00%/);
});
