import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";

import {
  checkDocuments,
  extractMarkdownLinks,
  issueReferences,
  parseCapabilityRows,
  referencedIssueNumbers,
  validateRows,
} from "../check-capability-matrix.mjs";

const HEADER = [
  "## Capability status",
  "",
  "| ID | Capability | Status | Evidence | Issue |",
  "|---|---|---|---|---|",
];

function fixture(files) {
  const root = mkdtempSync(join(tmpdir(), "awap-capabilities-"));
  for (const [relativePath, contents] of Object.entries(files)) {
    const full = join(root, relativePath);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, contents, "utf8");
  }
  return root;
}

function validationErrors(rows, root = process.cwd(), docPath = "docs/test.md") {
  return validateRows(rows, { root, docPath });
}

test("extractMarkdownLinks ignores code spans and keeps relative targets", () => {
  const links = extractMarkdownLinks(
    "[`Test.java`](../backend/src/test/java/Test.java) and `[inline](ignored.md)`",
  );
  assert.deepEqual(links, ["../backend/src/test/java/Test.java"]);
});

test("parseCapabilityRows reads only the capability status table", () => {
  const markdown = [
    "## Other",
    "| ID | Capability | Status | Evidence | Issue |",
    "|---|---|---|---|---|",
    "| NOPE-ONE | Wrong table | Implemented | [x](x) | #1 |",
    "",
    ...HEADER,
    "| COP-TOOLS | Tools | Implemented | [`A.java`](../backend/a/ATest.java) | #305 |",
    "",
    "## After",
  ].join("\n");
  const rows = parseCapabilityRows(markdown);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].id, "COP-TOOLS");
  assert.equal(rows[0].status, "Implemented");
});

test("an Implemented row with an existing test file passes", () => {
  const root = fixture({
    "backend/src/test/java/ATest.java": "class ATest {}",
    "docs/test.md": "unused",
  });
  try {
    const rows = [
      {
        id: "COP-TOOLS",
        capability: "Tools",
        status: "Implemented",
        evidence: "[`ATest.java`](../backend/src/test/java/ATest.java)",
        issue: "#305",
      },
    ];
    assert.deepEqual(validationErrors(rows, root), []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("an Implemented row without evidence fails", () => {
  const errors = validationErrors([
    { id: "COP-TOOLS", capability: "Tools", status: "Implemented", evidence: "see tests", issue: "#1" },
  ]);
  assert.ok(errors.some((error) => error.includes("without a test link")));
});

test("an Implemented row pointing at a non-test file fails", () => {
  const root = fixture({ "docs/readme.md": "# readme" });
  try {
    const errors = validationErrors(
      [
        {
          id: "COP-TOOLS",
          capability: "Tools",
          status: "Implemented",
          evidence: "[readme](readme.md)",
          issue: "#1",
        },
      ],
      root,
    );
    assert.ok(errors.some((error) => error.includes("is not a test file")));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("a broken evidence link fails", () => {
  const errors = validationErrors([
    {
      id: "COP-TOOLS",
      capability: "Tools",
      status: "Implemented",
      evidence: "[missing](../backend/does/not/ExistTest.java)",
      issue: "#1",
    },
  ]);
  assert.ok(errors.some((error) => error.includes("does not exist")));
});

test("Partial and Planned rows must link an issue", () => {
  const missing = validationErrors([
    { id: "COP-BUDGET", capability: "Budget", status: "Partial", evidence: "", issue: "later" },
    { id: "COP-LIMIT", capability: "Limit", status: "Planned", evidence: "", issue: "" },
  ]);
  assert.equal(
    missing.filter((error) => error.includes("must link an issue")).length,
    2,
  );

  const valid = validationErrors([
    { id: "COP-BUDGET", capability: "Budget", status: "Partial", evidence: "", issue: "#294" },
    { id: "COP-LIMIT", capability: "Limit", status: "Planned", evidence: "", issue: "#294" },
  ]);
  assert.deepEqual(valid, []);
});

test("unknown statuses, malformed ids and duplicates are rejected", () => {
  const errors = validationErrors([
    { id: "COP", capability: "Short id", status: "Implemented", evidence: "", issue: "#1" },
    { id: "COP-ONE", capability: "One", status: "Done", evidence: "", issue: "#1" },
    { id: "COP-ONE", capability: "Duplicate", status: "Planned", evidence: "", issue: "#1" },
  ]);
  assert.ok(errors.some((error) => error.includes("invalid capability id 'COP'")));
  assert.ok(errors.some((error) => error.includes("has status 'Done'")));
  assert.ok(errors.some((error) => error.includes("duplicate capability id 'COP-ONE'")));
});

test("checkDocuments aggregates rows and rejects duplicate ids across documents", () => {
  const root = fixture({
    "backend/src/test/java/ATest.java": "class ATest {}",
    "docs/one.md": [
      ...HEADER,
      "| COP-ONE | One | Implemented | [`ATest.java`](../backend/src/test/java/ATest.java) | #1 |",
    ].join("\n"),
    "docs/two.md": [
      ...HEADER,
      "| COP-ONE | Duplicate | Planned | — | #2 |",
      "| COP-TWO | Two | Partial | — | #3 |",
    ].join("\n"),
  });
  try {
    const { rows, errors } = checkDocuments({ root, docs: ["docs/one.md", "docs/two.md"] });
    assert.equal(rows.length, 3);
    assert.ok(errors.some((error) => error.includes("duplicate capability id 'COP-ONE'")));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("checkDocuments rejects a document without a capability table", () => {
  const root = fixture({ "docs/empty.md": "# Nothing here\n" });
  try {
    const { errors } = checkDocuments({ root, docs: ["docs/empty.md"] });
    assert.ok(errors.some((error) => error.includes("no '## Capability status' table")));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("the repository capability matrices are valid", () => {
  const root = resolve(import.meta.dirname, "../..");
  const { rows, errors } = checkDocuments({ root });
  assert.deepEqual(errors, []);
  assert.ok(rows.length >= 25, `expected at least 25 capabilities, found ${rows.length}`);
});

test("issueReferences parses one or more issue numbers and rejects other text", () => {
  assert.deepEqual(issueReferences("#767"), [767]);
  assert.deepEqual(issueReferences("#294, #295"), [294, 295]);
  assert.deepEqual(issueReferences(" `#1` , #2 "), [1, 2]);
  assert.equal(issueReferences(""), null);
  assert.equal(issueReferences("later"), null);
  assert.equal(issueReferences("#294, later"), null);
  assert.equal(issueReferences("294"), null);
});

test("a Partial or Planned row pointing at a closed issue fails with the capability id", () => {
  const rows = [
    {
      id: "COP-APPROVAL-NODE",
      capability: "Approval node binding",
      status: "Partial",
      evidence: "",
      issue: "#767",
    },
    { id: "COP-LIMIT", capability: "Limit", status: "Planned", evidence: "", issue: "#294, #295" },
  ];
  const closed = validateRows(rows, {
    root: process.cwd(),
    docPath: "docs/test.md",
    issues: new Map([
      [767, "closed"],
      [294, "open"],
      [295, "closed"],
    ]),
  });
  assert.deepEqual(closed, [
    "docs/test.md: COP-APPROVAL-NODE is Partial and tracking issue #767 is closed",
    "docs/test.md: COP-LIMIT is Planned and tracking issue #295 is closed",
  ]);
  const open = validateRows(rows, {
    root: process.cwd(),
    docPath: "docs/test.md",
    issues: new Map([
      [767, "open"],
      [294, "open"],
      [295, "open"],
    ]),
  });
  assert.deepEqual(open, []);
});

test("a malformed issue reference fails with the capability id and the found value", () => {
  const errors = validateRows(
    [
      { id: "COP-A", capability: "A", status: "Partial", evidence: "", issue: "#294, later" },
      { id: "COP-B", capability: "B", status: "Planned", evidence: "", issue: "294" },
    ],
    { root: process.cwd(), docPath: "docs/test.md" },
  );
  assert.deepEqual(errors, [
    "docs/test.md: COP-A is Partial and must link an issue (for example #294); found '#294, later'",
    "docs/test.md: COP-B is Planned and must link an issue (for example #294); found '294'",
  ]);
});

test("referencedIssueNumbers collects Partial and Planned issues in ascending order", () => {
  assert.deepEqual(
    referencedIssueNumbers([
      { id: "COP-ONE", status: "Implemented", issue: "#1" },
      { id: "COP-TWO", status: "Partial", issue: "#767" },
      { id: "COP-THREE", status: "Planned", issue: "#294, #295" },
      { id: "COP-FOUR", status: "Planned", issue: "later" },
    ]),
    [294, 295, 767],
  );
});

function capabilityDoc(rows) {
  return [...HEADER, ...rows].join("\n") + "\n";
}

function runCli(args, env = {}) {
  const result = spawnSync(process.execPath, ["scripts/check-capability-matrix.mjs", ...args], {
    cwd: resolve(import.meta.dirname, "../.."),
    encoding: "utf8",
    env: { PATH: process.env.PATH ?? "", ...env },
  });
  return { status: result.status, stdout: result.stdout ?? "", stderr: result.stderr ?? "" };
}

function runCliAsync(args, env) {
  return new Promise((resolveRun) => {
    const child = spawn(process.execPath, ["scripts/check-capability-matrix.mjs", ...args], {
      cwd: resolve(import.meta.dirname, "../.."),
      env: { PATH: process.env.PATH ?? "", ...env },
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (chunk) => {
      stdout += chunk;
    });
    child.stderr.on("data", (chunk) => {
      stderr += chunk;
    });
    child.on("close", (status) => resolveRun({ status, stdout, stderr }));
  });
}

const PARTIAL_ROW =
  "| COP-APPROVAL-NODE | Copilot approval task bound to a real APPROVAL node execution | Partial | [`test_copilot_approval_flow.py`](../ai-layer/tests/test_copilot_approval_flow.py) | #767 |";
const IMPLEMENTED_ROW =
  "| COP-TOOLS | Tools | Implemented | [`ATest.java`](../backend/src/test/java/ATest.java) | #1 |";

test("the --issues snapshot fails a closed Partial issue and accepts an open one", () => {
  const root = fixture({
    "backend/src/test/java/ATest.java": "class ATest {}",
    "ai-layer/tests/test_copilot_approval_flow.py": "def test_ok():\n    pass\n",
    "docs/test.md": capabilityDoc([PARTIAL_ROW]),
    "docs/open.json": JSON.stringify({ 767: "open" }),
    "docs/closed.json": JSON.stringify({ 767: "closed" }),
  });
  try {
    const open = runCli(["--root", root, "--docs", "docs/test.md", "--issues", "docs/open.json"]);
    assert.equal(open.status, 0, open.stderr);
    assert.match(open.stdout, /passed for 1 capabilities/);
    const closed = runCli(["--root", root, "--docs", "docs/test.md", "--issues", "docs/closed.json"]);
    assert.equal(closed.status, 1);
    assert.match(
      closed.stderr,
      /FAIL: docs\/test\.md: COP-APPROVAL-NODE is Partial and tracking issue #767 is closed/,
    );
    writeFileSync(join(root, "docs/bad.json"), "{nope", "utf8");
    const bad = runCli(["--root", root, "--docs", "docs/test.md", "--issues", "docs/bad.json"]);
    assert.equal(bad.status, 2);
    assert.match(bad.stderr, /capability-matrix: .*is not valid JSON/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("the --live mode skips without a token and reads states from the GitHub API", async () => {
  const root = fixture({
    "backend/src/test/java/ATest.java": "class ATest {}",
    "ai-layer/tests/test_copilot_approval_flow.py": "def test_ok():\n    pass\n",
    "docs/test.md": capabilityDoc([PARTIAL_ROW]),
    "docs/implemented.md": capabilityDoc([IMPLEMENTED_ROW]),
  });
  let mode = "open";
  const requests = [];
  const server = createServer((request, response) => {
    requests.push(request.url);
    if (mode === "error") {
      response.writeHead(500, { "content-type": "application/json" });
      response.end("{}");
      return;
    }
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ number: 767, state: mode }));
  });
  await new Promise((resolveListen) => server.listen(0, "127.0.0.1", resolveListen));
  const apiUrl = `http://127.0.0.1:${server.address().port}`;
  try {
    const skipped = runCli(
      ["--root", root, "--docs", "docs/test.md", "--live", "--repo", "octo/repo"],
      { GITHUB_TOKEN: "", GH_TOKEN: "" },
    );
    assert.equal(skipped.status, 0, skipped.stderr);
    assert.match(skipped.stdout, /live issue state unavailable .*; skipped/);

    const env = { GITHUB_TOKEN: "test-token", GITHUB_API_URL: apiUrl, GH_TOKEN: "" };
    const open = await runCliAsync(
      ["--root", root, "--docs", "docs/test.md", "--live", "--repo", "octo/repo"],
      env,
    );
    assert.equal(open.status, 0, open.stderr);
    assert.deepEqual(requests, ["/repos/octo/repo/issues/767"]);

    const noRefs = await runCliAsync(
      ["--root", root, "--docs", "docs/implemented.md", "--live", "--repo", "octo/repo"],
      env,
    );
    assert.equal(noRefs.status, 0, noRefs.stderr);
    assert.equal(requests.length, 1);

    mode = "closed";
    const closed = await runCliAsync(
      ["--root", root, "--docs", "docs/test.md", "--live", "--repo", "octo/repo"],
      env,
    );
    assert.equal(closed.status, 1);
    assert.match(
      closed.stderr,
      /COP-APPROVAL-NODE is Partial and tracking issue #767 is closed/,
    );

    mode = "error";
    const error = await runCliAsync(
      ["--root", root, "--docs", "docs/test.md", "--live", "--repo", "octo/repo"],
      env,
    );
    assert.equal(error.status, 2);
    assert.match(error.stderr, /capability-matrix: GitHub API answered 500 for #767/);
  } finally {
    await new Promise((resolveClose) => server.close(resolveClose));
    rmSync(root, { recursive: true, force: true });
  }
});

test("checkDocuments applies the issue state to every document", () => {
  const root = fixture({
    "backend/src/test/java/ATest.java": "class ATest {}",
    "ai-layer/tests/test_copilot_approval_flow.py": "def test_ok():\n    pass\n",
    "docs/test.md": capabilityDoc([PARTIAL_ROW]),
  });
  try {
    const { errors } = checkDocuments({
      root,
      docs: ["docs/test.md"],
      issues: new Map([[767, "closed"]]),
    });
    assert.deepEqual(errors, [
      "docs/test.md: COP-APPROVAL-NODE is Partial and tracking issue #767 is closed",
    ]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("the committed capability matrices reference only open tracking issues", () => {
  const root = resolve(import.meta.dirname, "../..");
  const { rows, errors } = checkDocuments({ root });
  assert.deepEqual(errors, []);
  assert.deepEqual(referencedIssueNumbers(rows), [767]);
});
