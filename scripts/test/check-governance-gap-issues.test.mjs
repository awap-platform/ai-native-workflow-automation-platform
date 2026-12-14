import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { governanceGapIssues } from "../check-docs-drift.mjs";
import { checkIssues, main } from "../check-governance-gap-issues.mjs";

const GOVERNANCE = `# Governance & Verification Rules

| Rule Group | Verification Tool | Enforced by | Gap |
|---|---|---|---|
| A | x | [\`ci.yml\`](.github/workflows/ci.yml) | None |
| B | x | [\`ci.yml\`](.github/workflows/ci.yml) | tracked in #12 |
| C | x | [\`ci.yml\`](.github/workflows/ci.yml) | see [#34](https://github.com/o/r/issues/34) |
`;

test("governanceGapIssues reads the table and ignores None", () => {
  assert.deepEqual(governanceGapIssues(GOVERNANCE), [12, 34]);
});

test("open issues pass and closed issues warn", async () => {
  const calls = [];
  const result = await checkIssues([12, 34], {
    repo: "awap-platform/ai-native-workflow-automation-platform",
    token: "test",
    fetchImpl: async (url, init) => {
      calls.push({ url, auth: init.headers.Authorization });
      return {
        ok: true,
        status: 200,
        json: async () => ({ state: url.endsWith("/12") ? "open" : "closed" }),
      };
    },
  });

  assert.equal(result.skipped, false);
  assert.equal(calls.length, 2);
  assert.match(calls[0].auth, /^Bearer test$/);
  assert.equal(result.warnings.length, 1);
  assert.match(result.warnings[0], /#34 is closed/);
});

test("a closed issue produces a warning naming the issue", async () => {
  const result = await checkIssues([34], {
    repo: "awap-platform/ai-native-workflow-automation-platform",
    token: "test",
    fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ state: "closed" }) }),
  });
  assert.equal(result.skipped, false);
  assert.equal(result.warnings.length, 1);
  assert.match(result.warnings[0], /#34 is closed/);
});

test("API failures and network errors warn without throwing", async () => {
  const result = await checkIssues([1, 2, 3], {
    repo: "o/r",
    token: "t",
    fetchImpl: async (url) => {
      if (url.endsWith("/1")) {
        return { ok: false, status: 410, json: async () => ({}) };
      }
      if (url.endsWith("/2")) {
        throw new Error("network down");
      }
      return { ok: true, status: 200, json: async () => ({ state: "open" }) };
    },
  });
  assert.equal(result.warnings.length, 2);
  assert.match(result.warnings[0], /could not read #1: HTTP 410/);
  assert.match(result.warnings[1], /could not read #2: network down/);
});

test("missing credentials or repository skip the network check", async () => {
  const result = await checkIssues([1], { repo: "o/r", token: "" });
  assert.equal(result.skipped, true);
  assert.match(result.warnings[0], /skipped/);
});

test("main returns 0 when the table has no gap issues and 1 for a missing file", async () => {
  const directory = mkdtempSync(join(tmpdir(), "gap-issues-"));
  const document = join(directory, "CLAUDE.md");
  writeFileSync(document, GOVERNANCE, "utf8");
  assert.equal(
    await main(["--document", join(directory, "missing.md")]),
    1,
  );
  const onlyNone = join(directory, "CLAUDE-NONE.md");
  writeFileSync(
    onlyNone,
    GOVERNANCE.split("\n")
      .filter((line) => !line.includes("#12") && !line.includes("#34"))
      .join("\n"),
    "utf8",
  );
  assert.equal(await main(["--document", onlyNone]), 0);
});
