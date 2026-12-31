// ISO 27001 control tracking issue state tests (issue 728).
//
// Proves the committed checklist is internally consistent (every Implemented row has an existing
// implementation and test/script evidence, no row points at a closed tracking issue), that the
// rendered ISMS summary is byte-stable and its counts match the YAML, and that the --issues and
// --live modes fail closed with the control id on a closed tracking issue.

import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { stringify } from "yaml";

import {
  checkIsoControls,
  fetchIssueStates,
  loadChecklist,
  loadIssueStates,
  referencedIssues,
  renderSummary,
  validateChecklist,
} from "../lib/iso-controls.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const SCRIPT = join(ROOT, "scripts/check-iso-controls.mjs");
const NOW = "2026-12-31";
const FAMILIES = {
  "A.5": "Organisational controls",
  "A.6": "People controls",
  "A.8": "Technological controls",
};
const ISMS = "# ISMS\n\n<!-- iso27001-controls:start -->\n<!-- iso27001-controls:end -->\n";

function control(overrides = {}) {
  return {
    id: "A.5.1",
    title: "Policies for information security",
    status: "Implemented",
    implementation: "docs/iso-27001-isms.md",
    evidence: "scripts/evidence.test.mjs",
    owner: "platform-security",
    ...overrides,
  };
}

function checklist(controls, overrides = {}) {
  return {
    schema: 1,
    title: "ISO/IEC 27001:2022 Annex A control checklist",
    owner: "platform-security",
    reviewed_at: NOW,
    families: FAMILIES,
    controls,
    ...overrides,
  };
}

function tempRoot(controls, options = {}) {
  const root = mkdtempSync(join(tmpdir(), "iso-tracking-"));
  mkdirSync(join(root, "docs/compliance"), { recursive: true });
  mkdirSync(join(root, "scripts"), { recursive: true });
  for (const path of options.files ?? ["scripts/evidence.test.mjs"]) {
    writeFileSync(join(root, path), "#!/usr/bin/env node\n", "utf8");
  }
  writeFileSync(join(root, "docs/iso-27001-isms.md"), options.isms ?? ISMS, "utf8");
  writeFileSync(
    join(root, "docs/compliance/iso27001-controls.yaml"),
    options.rawYaml ?? stringify(checklist(controls)),
    "utf8",
  );
  return root;
}

function cli(args, { cwd = ROOT, env = {} } = {}) {
  return spawnSync(process.execPath, [SCRIPT, ...args], {
    cwd,
    encoding: "utf8",
    env: { PATH: process.env.PATH ?? "", ...env },
  });
}

function cliAsync(args, env) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [SCRIPT, ...args], {
      cwd: ROOT,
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
    child.on("close", (status) => resolve({ status, stdout, stderr }));
  });
}

function partialRepo(issue = "#729") {
  const root = tempRoot([
    control({ id: "A.5.2", status: "Partial", implementation: "docs/iso-27001-isms.md", evidence: "-", issue }),
  ]);
  const rendered = cli(["--root", root, "--now", NOW, "--render"]);
  assert.equal(rendered.status, 0, rendered.stderr);
  return root;
}

test("isoControlTracking.test.mjs validates the committed checklist and its evidence paths", () => {
  const committed = loadChecklist(join(ROOT, "docs/compliance/iso27001-controls.yaml"));
  assert.equal(committed.controls.length, 93);
  assert.deepEqual(referencedIssues(committed), []);
  assert.equal(
    committed.controls.filter((row) => row.issue === "#663" || row.issue === "#665").length,
    0,
    "no control may keep a closed incident or drift issue as a tracking issue",
  );
  const implemented = committed.controls.filter((row) => row.status === "Implemented");
  assert.equal(implemented.length, 56);
  for (const row of implemented) {
    assert.ok(existsSync(join(ROOT, row.implementation)), `${row.id} implementation missing`);
    assert.ok(existsSync(join(ROOT, row.evidence)), `${row.id} evidence missing`);
  }
  const violations = validateChecklist(committed, {
    root: ROOT,
    now: NOW,
    issues: new Map(referencedIssues(committed).map((number) => [number, "open"])),
  });
  assert.deepEqual(violations, []);
  const result = checkIsoControls({ root: ROOT, now: NOW });
  assert.deepEqual(result.violations, []);
});

test("isoControlTracking.test.mjs renders the summary twice with byte-identical output and matching counts", () => {
  const ismsPath = join(ROOT, "docs/iso-27001-isms.md");
  const committed = readFileSync(ismsPath, "utf8");
  const first = cli(["--root", ROOT, "--now", NOW, "--render"]);
  assert.equal(first.status, 0, first.stderr);
  const once = readFileSync(ismsPath, "utf8");
  const second = cli(["--root", ROOT, "--now", NOW, "--render"]);
  assert.equal(second.status, 0, second.stderr);
  const twice = readFileSync(ismsPath, "utf8");
  assert.equal(once, committed);
  assert.equal(twice, once);

  const document = loadChecklist(join(ROOT, "docs/compliance/iso27001-controls.yaml"));
  const summary = renderSummary(document);
  for (const line of summary.split("\n").slice(2)) {
    const cells = line.split("|").map((cell) => cell.trim()).filter((cell) => cell.length > 0);
    if (line.startsWith("| **Total**")) {
      const counts = document.controls.reduce(
        (acc, row) => {
          acc.total += 1;
          acc[row.status] += 1;
          return acc;
        },
        { total: 0, Implemented: 0, Partial: 0, Planned: 0, Inherited: 0 },
      );
      assert.equal(Number(cells[1].replaceAll("*", "")), counts.total);
      assert.equal(Number(cells[2].replaceAll("*", "")), counts.Implemented);
      assert.equal(Number(cells[3].replaceAll("*", "")), counts.Partial);
      assert.equal(Number(cells[4].replaceAll("*", "")), counts.Planned);
      assert.equal(Number(cells[5].replaceAll("*", "")), counts.Inherited);
      assert.equal(cells[6], "-");
    }
    assert.ok(committed.includes(line), `summary line missing from the ISMS document: ${line}`);
  }
});

test("isoControlTracking.test.mjs accepts a Partial row with an open issue and rejects a closed one", () => {
  const document = checklist([
    control({
      id: "A.5.2",
      status: "Partial",
      implementation: "docs/iso-27001-isms.md",
      evidence: "-",
      issue: "#729",
    }),
  ]);
  const exists = (path) => ["docs/iso-27001-isms.md"].includes(path);
  assert.deepEqual(
    validateChecklist(document, { root: "/repo", now: NOW, exists, issues: new Map([[729, "open"]]) }),
    [],
  );
  const closed = validateChecklist(document, {
    root: "/repo",
    now: NOW,
    exists,
    issues: new Map([[729, "closed"]]),
  });
  assert.deepEqual(closed, ["A.5.2: tracking issue #729 is closed while the status is Partial"]);
  const planned = checklist([
    control({
      id: "A.5.9",
      status: "Planned",
      implementation: "-",
      evidence: "-",
      issue: "#729",
    }),
  ]);
  assert.deepEqual(
    validateChecklist(planned, { root: "/repo", now: NOW, exists, issues: new Map([[729, "closed"]]) }),
    ["A.5.9: tracking issue #729 is closed while the status is Planned"],
  );
});

test("isoControlTracking.test.mjs rejects missing issue, empty owner, dead paths, unknown status and duplicate ids", () => {
  const exists = (path) =>
    ["docs/iso-27001-isms.md", "scripts/evidence.test.mjs"].includes(path);
  const run = (controls) => validateChecklist(checklist(controls), { root: "/repo", now: NOW, exists });
  assert.deepEqual(
    run([control({ id: "A.5.2", status: "Partial", evidence: "-" })]),
    ["A.5.2: Partial control must link a tracking issue (#123)"],
  );
  assert.deepEqual(run([control({ owner: " " })]), ["A.5.1: owner is required"]);
  assert.deepEqual(
    run([control({ evidence: "scripts/missing.test.mjs" })]),
    ["A.5.1: evidence path does not exist: scripts/missing.test.mjs"],
  );
  assert.deepEqual(run([control({ id: "A.8.2", implementation: "docs/missing.md" })]), [
    "A.8.2: implementation path does not exist: docs/missing.md",
  ]);
  assert.deepEqual(run([control({ status: "Done" })]), [
    "A.5.1: status \"Done\" is not one of Implemented, Partial, Planned, Inherited",
  ]);
  assert.deepEqual(run([control(), control()]), ["checklist: duplicate control id A.5.1"]);
  assert.deepEqual(
    run([control({ id: "A.5.2", status: "Partial", evidence: "-", issue: "729" })]),
    [
      "A.5.2: issue must be a tracking issue reference (#123)",
      "A.5.2: Partial control must link a tracking issue (#123)",
    ],
  );
});

test("isoControlTracking.test.mjs fails with a clear error on corrupt YAML and missing input files", () => {
  const corrupt = tempRoot([], { rawYaml: "controls: [unterminated\n" });
  const corruptResult = cli(["--root", corrupt, "--now", NOW]);
  assert.equal(corruptResult.status, 2);
  assert.match(corruptResult.stderr, /is not valid YAML/);
  rmSync(corrupt, { recursive: true, force: true });

  const missing = tempRoot([control()]);
  rmSync(join(missing, "docs/compliance/iso27001-controls.yaml"));
  const missingResult = cli(["--root", missing, "--now", NOW]);
  assert.equal(missingResult.status, 2);
  assert.match(missingResult.stderr, /cannot read .*iso27001-controls\.yaml/);
  rmSync(missing, { recursive: true, force: true });

  const noIsms = tempRoot([control()]);
  rmSync(join(noIsms, "docs/iso-27001-isms.md"));
  const noIsmsResult = cli(["--root", noIsms, "--now", NOW]);
  assert.equal(noIsmsResult.status, 2);
  assert.match(noIsmsResult.stderr, /cannot read .*iso-27001-isms\.md/);
  rmSync(noIsms, { recursive: true, force: true });
});

test("isoControlTracking.test.mjs fails when an evidence file is removed from the tree", () => {
  const root = tempRoot([control()]);
  try {
    const rendered = cli(["--root", root, "--now", NOW, "--render"]);
    assert.equal(rendered.status, 0, rendered.stderr);
    const ok = cli(["--root", root, "--now", NOW]);
    assert.equal(ok.status, 0, ok.stderr);
    rmSync(join(root, "scripts/evidence.test.mjs"));
    const failed = cli(["--root", root, "--now", NOW]);
    assert.equal(failed.status, 1);
    assert.match(failed.stderr, /A\.5\.1: evidence path does not exist: scripts\/evidence\.test\.mjs/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoControlTracking.test.mjs applies the --issues snapshot to check and render", () => {
  const root = partialRepo();
  try {
    const statesDir = join(root, "docs/compliance");
    writeFileSync(join(statesDir, "states-open.json"), JSON.stringify({ 729: "open" }), "utf8");
    writeFileSync(join(statesDir, "states-closed.json"), JSON.stringify({ 729: "closed" }), "utf8");
    const open = cli(["--root", root, "--now", NOW, "--issues", "docs/compliance/states-open.json"]);
    assert.equal(open.status, 0, open.stderr);
    const closed = cli(["--root", root, "--now", NOW, "--issues", "docs/compliance/states-closed.json"]);
    assert.equal(closed.status, 1);
    assert.match(closed.stderr, /A\.5\.2: tracking issue #729 is closed while the status is Partial/);
    const ismsPath = join(root, "docs/iso-27001-isms.md");
    const before = readFileSync(ismsPath, "utf8");
    const blockedRender = cli([
      "--root",
      root,
      "--now",
      NOW,
      "--render",
      "--issues",
      "docs/compliance/states-closed.json",
    ]);
    assert.equal(blockedRender.status, 1);
    assert.match(blockedRender.stderr, /A\.5\.2: tracking issue #729 is closed/);
    assert.equal(readFileSync(ismsPath, "utf8"), before);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoControlTracking.test.mjs rejects a malformed or unreadable issue-state snapshot", () => {
  const root = partialRepo();
  try {
    const cases = [
      ["not-json.json", "{nope", /is not valid JSON/],
      ["array.json", "[]", /must map issue numbers to open or closed/],
      ["key.json", JSON.stringify({ "abc": "open" }), /non-numeric issue key "abc"/],
      ["value.json", JSON.stringify({ 729: "maybe" }), /state for #729 must be open or closed/],
    ];
    for (const [name, content, pattern] of cases) {
      writeFileSync(join(root, name), content, "utf8");
      const result = cli(["--root", root, "--now", NOW, "--issues", name]);
      assert.equal(result.status, 2, `${name}: ${result.stderr}`);
      assert.match(result.stderr, pattern);
    }
    assert.throws(
      () => loadIssueStates(join(root, "missing.json")),
      /cannot read issue states .*ENOENT/,
    );
    writeFileSync(join(root, "states-open.json"), JSON.stringify({ 729: "open" }), "utf8");
    assert.equal(loadIssueStates(join(root, "states-open.json")).get(729), "open");
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoControlTracking.test.mjs skips the live check when the repository or token is missing", () => {
  const root = partialRepo();
  try {
    const skipped = cli(["--root", root, "--now", NOW, "--live"], {
      env: { GITHUB_TOKEN: "", GH_TOKEN: "", GITHUB_REPOSITORY: "" },
    });
    assert.equal(skipped.status, 0, skipped.stderr);
    assert.match(skipped.stdout, /live issue state unavailable .*; skipped/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoControlTracking.test.mjs checks the live GitHub state through the API", async () => {
  const root = partialRepo();
  let mode = "open";
  const requests = [];
  const server = createServer((request, response) => {
    requests.push({ url: request.url, authorization: request.headers.authorization });
    if (mode === "error") {
      response.writeHead(500, { "content-type": "application/json" });
      response.end("{}");
      return;
    }
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ number: 729, state: mode }));
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const apiUrl = `http://127.0.0.1:${server.address().port}`;
  const env = { GITHUB_TOKEN: "test-token", GITHUB_REPOSITORY: "", GH_TOKEN: "" };
  try {
    const open = await cliAsync(
      ["--root", root, "--now", NOW, "--live", "--repo", "octo/repo"],
      { ...env, GITHUB_API_URL: apiUrl },
    );
    assert.equal(open.status, 0, open.stderr);
    assert.equal(requests[0].url, "/repos/octo/repo/issues/729");
    assert.equal(requests[0].authorization, "Bearer test-token");

    const noRefs = await cliAsync(["--now", NOW, "--live", "--repo", "octo/repo"], {
      GITHUB_TOKEN: "test-token",
      GITHUB_API_URL: apiUrl,
    });
    assert.equal(noRefs.status, 0, noRefs.stderr);
    assert.equal(requests.length, 1);

    mode = "closed";
    const closed = await cliAsync(
      ["--root", root, "--now", NOW, "--live", "--repo", "octo/repo"],
      { ...env, GITHUB_API_URL: apiUrl },
    );
    assert.equal(closed.status, 1);
    assert.match(closed.stderr, /A\.5\.2: tracking issue #729 is closed while the status is Partial/);

    mode = "error";
    const error = await cliAsync(
      ["--root", root, "--now", NOW, "--live", "--repo", "octo/repo"],
      { ...env, GITHUB_API_URL: apiUrl },
    );
    assert.equal(error.status, 2);
    assert.match(error.stderr, /GitHub API answered 500 for #729/);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoControlTracking.test.mjs reads issue states from the GitHub client helper", async () => {
  const seen = [];
  const fetchImpl = async (url, options) => {
    seen.push({ url, authorization: options.headers.Authorization });
    return { ok: true, status: 200, json: async () => ({ state: seen.length === 1 ? "closed" : "open" }) };
  };
  const states = await fetchIssueStates([663, 665], { repo: "octo/repo", token: "t", fetchImpl });
  assert.deepEqual([...states.entries()], [
    [663, "closed"],
    [665, "open"],
  ]);
  assert.equal(seen[0].url, "https://api.github.com/repos/octo/repo/issues/663");
  assert.equal(seen[0].authorization, "Bearer t");

  const custom = [];
  await fetchIssueStates([7], {
    repo: "octo/repo",
    token: "t",
    apiUrl: "http://api.test///",
    fetchImpl: async (url) => {
      custom.push(url);
      return { ok: true, status: 200, json: async () => ({}) };
    },
  });
  assert.deepEqual(custom, ["http://api.test/repos/octo/repo/issues/7"]);
  assert.deepEqual([...(await fetchIssueStates([], { repo: "octo/repo", token: "t", fetchImpl }))], []);
  await assert.rejects(
    () => fetchIssueStates([7], { repo: "", token: "t", fetchImpl }),
    /live issue state needs a repository and a token/,
  );
  await assert.rejects(
    () => fetchIssueStates([7], { repo: "octo/repo", token: "", fetchImpl }),
    /live issue state needs a repository and a token/,
  );
  await assert.rejects(
    () =>
      fetchIssueStates([7], {
        repo: "octo/repo",
        token: "t",
        fetchImpl: async () => ({ ok: false, status: 404, text: async () => "" }),
      }),
    /GitHub API answered 404 for #7/,
  );
});

test("isoControlTracking.test.mjs collects referenced issues in ascending unique order", () => {
  assert.deepEqual(referencedIssues({}), []);
  assert.deepEqual(
    referencedIssues(
      checklist([
        control({ id: "A.5.1", issue: "#731" }),
        control({ id: "A.5.2", issue: "#729" }),
        control({ id: "A.5.3", issue: "#731" }),
        control({ id: "A.5.4", status: "Planned", implementation: "-", evidence: "-", issue: "-" }),
      ]),
    ),
    [729, 731],
  );
});
