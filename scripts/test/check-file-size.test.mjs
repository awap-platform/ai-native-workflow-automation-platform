import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import {
  countCountableLines,
  evaluate,
  languageOf,
  main,
  scan,
  THRESHOLDS,
} from "../check-file-size.mjs";

const lines = (count) => Array.from({ length: count }, (_, i) => `int v${i} = ${i};`).join("\n");

function tree(files) {
  const root = mkdtempSync(join(tmpdir(), "file-size-"));
  for (const [path, content] of Object.entries(files)) {
    const full = join(root, path);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, content);
  }
  return root;
}

test("counts non-blank, non-comment lines and normalises CRLF", () => {
  const content = "// comment\r\n\r\nint a = 1;\r\n  /* block */\r\n* continuation\r\nint b = 2;\r\n";
  assert.equal(countCountableLines(content), 2);
});

test("classifies languages and skips generated files", () => {
  assert.equal(languageOf("backend/A.java"), "java");
  assert.equal(languageOf("frontend/a.tsx"), "typescript");
  assert.equal(languageOf("ai-layer/a.py"), "python");
  assert.equal(languageOf("backend/src/main/resources/db/migration/V1__x.sql"), "sql");
  assert.equal(languageOf("infra/other.sql"), null);
  assert.equal(languageOf("frontend/lib/generated/api.d.ts"), null);
  assert.equal(languageOf("ai-layer/proto/x_pb2.py"), null);
});

test("a tree under the budgets passes", () => {
  const root = tree({ "backend/Small.java": lines(10) });
  try {
    assert.deepEqual(scan(root), []);
    assert.equal(main(["--check"], root), 0);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("a new oversized Java file fails with its name and count", () => {
  const root = tree({ "backend/Big.java": lines(THRESHOLDS.java + 100) });
  try {
    const offenders = scan(root);
    assert.equal(offenders.length, 1);
    assert.equal(offenders[0].lines, THRESHOLDS.java + 100);
    const violations = evaluate(offenders, { entries: [] }, () => true);
    assert.match(violations[0], /new oversized file: backend\/Big\.java/);
    assert.equal(main(["--check"], root), 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("a baseline file that grows by one line fails", () => {
  const violations = evaluate(
    [{ path: "backend/Big.java", lines: 601, language: "java" }],
    { entries: [{ path: "backend/Big.java", lines: 600, issue: "WP-11" }] },
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /grew/);
});

test("a stale baseline entry and a missing issue fail", () => {
  const violations = evaluate(
    [{ path: "backend/Big.java", lines: 600, language: "java" }],
    {
      entries: [
        { path: "backend/Big.java", lines: 600 },
        { path: "backend/Gone.java", lines: 700, issue: "WP-11" },
      ],
    },
    (path) => path !== "backend/Gone.java",
  );
  assert.deepEqual(
    violations.sort(),
    [
      "baseline entry without an issue: backend/Big.java",
      "stale baseline entry (file is gone): backend/Gone.java",
    ].sort(),
  );
});

test("an entry that dropped within budget is stale and must be removed", () => {
  const violations = evaluate(
    [],
    { entries: [{ path: "backend/WasBig.java", lines: 700, issue: "WP-11" }] },
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /now within budget/);
});

test("excluded directories and binary files are never counted", () => {
  const root = tree({
    "backend/target/Generated.java": lines(900),
    "frontend/node_modules/pkg/index.ts": lines(900),
    "frontend/lib/generated/api.d.ts": lines(900),
    "ai-layer/big_pb2.py": lines(900),
    "assets/blob.bin": "\u0000\u0001".repeat(900),
  });
  try {
    assert.deepEqual(scan(root), []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("--write-baseline records offenders, preserves issues and shrinks entries", () => {
  const root = tree({
    "backend/Big.java": lines(600),
    "frontend/big.ts": lines(500),
  });
  try {
    assert.equal(main(["--write-baseline"], root), 0);
    const baselinePath = join(root, "scripts", "file-size-baseline.json");
    mkdirSync(join(root, "scripts"), { recursive: true });
    writeFileSync(
      baselinePath,
      JSON.stringify({ entries: [{ path: "backend/Big.java", lines: 650, issue: "WP-11" }] }),
    );
    assert.equal(main(["--write-baseline"], root), 0);
    const baseline = JSON.parse(readFileSync(baselinePath, "utf8"));
    assert.deepEqual(
      baseline.entries.map((entry) => entry.path),
      ["backend/Big.java", "frontend/big.ts"],
    );
    assert.equal(baseline.entries[0].lines, 600);
    assert.equal(baseline.entries[0].issue, "WP-11");
    assert.equal(main(["--check"], root), 0);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
