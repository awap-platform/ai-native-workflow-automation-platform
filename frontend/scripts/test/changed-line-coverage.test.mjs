import assert from "node:assert/strict";
import test from "node:test";

import {
  parseAddedLines,
  uncoveredChangedStatements,
} from "../check-changed-line-coverage.mjs";

const DIFF = `diff --git a/components/Example.tsx b/components/Example.tsx
--- a/components/Example.tsx
+++ b/components/Example.tsx
@@ -10,0 +11,3 @@
+const a = 1;
+const b = 2;
+const c = 3;
diff --git a/components/__tests__/Example.test.tsx b/components/__tests__/Example.test.tsx
--- a/components/__tests__/Example.test.tsx
+++ b/components/__tests__/Example.test.tsx
@@ -1,0 +2,1 @@
+it("works", () => {});
`;

function coverage(count) {
  return {
    "/repo/components/Example.tsx": {
      statementMap: {
        0: { start: { line: 11 } },
        1: { start: { line: 12 } },
        2: { start: { line: 13 } },
      },
      s: { 0: count, 1: 1, 2: 1 },
    },
  };
}

test("parseAddedLines keeps hunk line ranges", () => {
  const files = parseAddedLines(DIFF);
  assert.deepEqual([...files.get("components/Example.tsx")], [11, 12, 13]);
  assert.deepEqual([...files.get("components/__tests__/Example.test.tsx")], [2]);
});

test("uncoveredChangedStatements flags an uncovered changed line", () => {
  const violations = uncoveredChangedStatements(coverage(0), parseAddedLines(DIFF));
  assert.equal(violations.some((item) => item.includes("Example.tsx")), true);
});

test("uncoveredChangedStatements passes when changed lines are covered", () => {
  const violations = uncoveredChangedStatements(coverage(1), parseAddedLines(DIFF));
  assert.deepEqual(violations, []);
});

test("test files and declarations are ignored", () => {
  const changed = new Map([
    ["components/__tests__/Example.test.tsx", new Set([2])],
    ["lib/types.d.ts", new Set([1])],
  ]);
  assert.deepEqual(uncoveredChangedStatements({}, changed), []);
});
