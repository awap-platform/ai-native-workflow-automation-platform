// ISO 27001 control checklist tests (issue 649).
//
// Every validator branch maps to a named test: the closed status set, path existence and path
// safety, the Implemented evidence shape, the Partial tracking issue (including a closed issue),
// unknown fields, duplicate ids, the versioned schema and the summary parity with the ISMS.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import {
  extractSummary,
  renderSummary,
  summaryBlock,
  validateChecklist,
  withSummary,
} from "../lib/iso-controls.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const SCRIPT = join(ROOT, "scripts/check-iso-controls.mjs");
const NOW = "2026-12-27";

function control(overrides = {}) {
  return {
    id: "A.5.1",
    title: "Policies for information security",
    status: "Implemented",
    implementation: "docs/iso-27001-isms.md",
    evidence: "scripts/check-docs-drift.mjs",
    owner: "platform-security",
    ...overrides,
  };
}

function checklist(controls, overrides = {}) {
  return {
    schema: 1,
    title: "ISO/IEC 27001:2022 Annex A control checklist",
    owner: "platform-security",
    reviewed_at: "2026-12-27",
    families: { "A.5": "Organisational controls", "A.8": "Technological controls" },
    controls,
    ...overrides,
  };
}

const exists = (path) =>
  [
    "docs/iso-27001-isms.md",
    "scripts/check-docs-drift.mjs",
    "docs/dpa-template.md",
    "backend/identity/src/test/java/com/awap/identity/infrastructure/TenantIsolationITest.java",
  ].includes(path);

function validate(document, context = {}) {
  return validateChecklist(document, { root: "/repo", now: NOW, exists, ...context });
}

test("isoChecklist accepts a complete checklist with every status", () => {
  const violations = validate(
    checklist([
      control(),
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "docs/dpa-template.md",
        evidence: "-",
        issue: "#650",
      }),
      control({
        id: "A.5.3",
        status: "Planned",
        implementation: "-",
        evidence: "-",
      }),
      control({
        id: "A.5.4",
        status: "Inherited",
        implementation: "-",
        evidence: "-",
        inherited_from: "cloud provider data centre",
      }),
      control({
        id: "A.8.1",
        status: "Implemented",
        evidence: "backend/identity/src/test/java/com/awap/identity/infrastructure/TenantIsolationITest.java",
      }),
    ]),
    { issues: new Map([[650, "open"]]) },
  );
  assert.deepEqual(violations, []);
});

test("isoChecklist accepts a Partial row whose tracking issue is open", () => {
  const document = checklist([
    control({
      id: "A.5.2",
      status: "Partial",
      implementation: "docs/dpa-template.md",
      evidence: "-",
      issue: "#650",
    }),
  ]);
  assert.deepEqual(validate(document, { issues: new Map([[650, "open"]]) }), []);
});

test("isoChecklist fails when an Implemented row has no evidence path", () => {
  const violations = validate(checklist([control({ evidence: "-" })]));
  assert.match(violations.join("\n"), /A\.5\.1: Implemented control has no evidence path/);

  const missingImpl = validate(checklist([control({ implementation: "-" })]));
  assert.match(missingImpl.join("\n"), /A\.5\.1: Implemented control has no implementation path/);
});

test("isoChecklist fails when an Implemented row points at a missing code or test file", () => {
  const violations = validate(
    checklist([
      control({ implementation: "docs/not-there.md", evidence: "scripts/test/not-there.test.mjs" }),
    ]),
    { root: "/repo", exists },
  );
  const joined = violations.join("\n");
  assert.match(joined, /A\.5\.1: implementation path does not exist: docs\/not-there\.md/);
  assert.match(joined, /A\.5\.1: evidence path does not exist: scripts\/test\/not-there\.test\.mjs/);
});

test("isoChecklist fails when Implemented evidence is not a test or script and carries an issue", () => {
  const violations = validate(
    checklist([control({ evidence: "docs/iso-27001-isms.md", issue: "#649" })]),
  );
  const joined = violations.join("\n");
  assert.match(joined, /A\.5\.1: evidence "docs\/iso-27001-isms\.md" is not a test or script/);
  assert.match(joined, /A\.5\.1: Implemented control must not carry a tracking issue/);
});

test("isoChecklist fails when a Partial row has no tracking issue or the issue is closed", () => {
  const noIssue = validate(
    checklist([
      control({ id: "A.5.2", status: "Partial", implementation: "docs/dpa-template.md", evidence: "-" }),
    ]),
  );
  assert.match(noIssue.join("\n"), /A\.5\.2: Partial control must link a tracking issue/);

  const closed = validate(
    checklist([
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "docs/dpa-template.md",
        evidence: "-",
        issue: "#650",
      }),
    ]),
    { issues: new Map([[650, "closed"]]) },
  );
  assert.match(closed.join("\n"), /A\.5\.2: tracking issue #650 is closed while the status is Partial/);

  const noImpl = validate(
    checklist([
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "-",
        evidence: "-",
        issue: "#650",
      }),
    ]),
  );
  assert.match(noImpl.join("\n"), /A\.5\.2: Partial control has no implementation path/);
});

test("isoChecklist rejects a closed issue on a Planned row and a malformed issue reference", () => {
  const plannedClosed = validate(
    checklist([
      control({
        id: "A.5.5",
        status: "Planned",
        implementation: "-",
        evidence: "-",
        issue: "#663",
      }),
    ]),
    { issues: new Map([[663, "closed"]]) },
  );
  assert.match(plannedClosed.join("\n"), /A\.5\.5: tracking issue #663 is closed while the status is Planned/);

  const malformed = validate(
    checklist([
      control({ id: "A.5.6", status: "Planned", implementation: "-", evidence: "-", issue: "issue 663" }),
    ]),
  );
  assert.match(malformed.join("\n"), /A\.5\.6: issue must be a tracking issue reference/);
});

test("isoChecklist fails on an unknown status, a missing owner or title and unknown fields", () => {
  const violations = validate(
    checklist([
      control({ status: "Mostly", owner: "", title: "", review_note: "extra" }),
    ]),
  );
  const joined = violations.join("\n");
  assert.match(joined, /A\.5\.1: unknown field "review_note"/);
  assert.match(joined, /A\.5\.1: title is required/);
  assert.match(joined, /A\.5\.1: owner is required/);
  assert.match(joined, /A\.5\.1: status "Mostly" is not one of Implemented, Partial, Planned, Inherited/);
});

test("isoChecklist rejects an absolute path, a URL or a parent traversal in a path field", () => {
  const violations = validate(
    checklist([
      control({ implementation: "/etc/passwd", evidence: "https://example.com/report.html" }),
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "../outside.md",
        evidence: "-",
        issue: "#650",
      }),
    ]),
  );
  const joined = violations.join("\n");
  assert.match(joined, /A\.5\.1: implementation must be a repository-relative path \(found "\/etc\/passwd"\)/);
  assert.match(joined, /A\.5\.1: evidence must be a repository-relative path \(found "https:\/\/example\.com\/report\.html"\)/);
  assert.match(joined, /A\.5\.2: implementation must stay inside the repository \(found "\.\.\/outside\.md"\)/);
});

test("isoChecklist fails on an invalid machine-readable id, an unknown family and a duplicate id", () => {
  const violations = validate(
    checklist([
      control({ id: "5.1" }),
      control({ id: "A.9.1" }),
      control({ id: "A.5.1" }),
      control({ id: "A.5.1" }),
    ]),
  );
  const joined = violations.join("\n");
  assert.match(joined, /control id "5\.1" must look like A\.5\.1/);
  assert.match(joined, /A\.9\.1: unknown control family "A\.9"/);
  assert.match(joined, /checklist: duplicate control id A\.5\.1/);
});

test("isoChecklist fails on a wrong schema, a future review date and unknown top-level fields", () => {
  const violations = validate(
    checklist([control()], {
      schema: 2,
      title: "",
      owner: "",
      reviewed_at: "2027-06-01",
      extra: true,
    }),
  );
  const joined = violations.join("\n");
  assert.match(joined, /checklist: unknown top-level field "extra"/);
  assert.match(joined, /checklist: "schema" must be the integer 1 \(found 2\)/);
  assert.match(joined, /checklist: title is required/);
  assert.match(joined, /checklist: owner is required/);
  assert.match(joined, /checklist: reviewed_at 2027-06-01 is in the future/);

  const badDate = validate(checklist([control()], { reviewed_at: "27-12-2026" }));
  assert.match(badDate.join("\n"), /checklist: reviewed_at must be an ISO date/);

  const empty = validate(checklist([], {}));
  assert.match(empty.join("\n"), /checklist: controls must not be empty/);
});

test("isoChecklist fails when an Inherited row does not name the owning party", () => {
  const violations = validate(
    checklist([
      control({ id: "A.5.4", status: "Inherited", implementation: "-", evidence: "-" }),
    ]),
  );
  assert.match(violations.join("\n"), /A\.5\.4: Inherited control must name inherited_from/);
});

test("isoChecklist renders the family summary with counts and open gaps", () => {
  const document = checklist([
    control(),
    control({ id: "A.5.2", status: "Partial", implementation: "docs/dpa-template.md", evidence: "-", issue: "#650" }),
    control({ id: "A.5.3", status: "Planned", implementation: "-", evidence: "-", issue: "#663" }),
    control({ id: "A.5.4", status: "Planned", implementation: "-", evidence: "-" }),
    control({ id: "A.8.1", status: "Implemented", evidence: "scripts/check-docs-drift.mjs" }),
  ]);
  const summary = renderSummary(document);
  assert.match(summary, /\| A\.5 Organisational controls \| 4 \| 1 \| 1 \| 2 \| 0 \| #650, #663 \|/);
  assert.match(summary, /\| A\.8 Technological controls \| 1 \| 1 \| 0 \| 0 \| 0 \| - \|/);
  assert.match(summary, /\| \*\*Total\*\* \| \*\*5\*\* \| \*\*2\*\* \| \*\*1\*\* \| \*\*2\*\* \| \*\*0\*\* \| #650, #663 \|/);

  const block = summaryBlock(document);
  assert.match(block, /^<!-- iso27001-controls:start -->/);
  assert.match(block, /<!-- iso27001-controls:end -->$/);
  assert.equal(extractSummary(`x\n${block}\ny`).trim(), renderSummary(document));
});

test("isoChecklist summary extraction handles missing and reversed markers", () => {
  assert.equal(extractSummary("no markers here"), null);
  assert.equal(extractSummary("<!-- iso27001-controls:end --> then <!-- iso27001-controls:start -->"), null);
  assert.equal(extractSummary("<!-- iso27001-controls:start --> only"), null);

  const inserted = withSummary("# Doc\n", checklist([control()]));
  assert.match(inserted, /<!-- iso27001-controls:start -->/);
  const replaced = withSummary(inserted, checklist([control()], { owner: "other-role" }));
  assert.equal(replaced.match(/iso27001-controls:start/g).length, 1);
});

function fixtureRoot(files) {
  const root = mkdtempSync(join(tmpdir(), "awap-iso-controls-"));
  for (const [relative, content] of Object.entries(files)) {
    const path = join(root, relative);
    mkdirSync(dirname(path), { recursive: true });
    writeFileSync(path, content, "utf8");
  }
  return root;
}

const REVIEWED_TEXT = [
  "schema: 1",
  "title: ISO/IEC 27001:2022 Annex A control checklist",
  "owner: platform-security",
  "reviewed_at: 2026-12-27",
  "families:",
  "  A.5: Organisational controls",
  "controls:",
  "  - id: A.5.1",
  "    title: Policies for information security",
  "    status: Implemented",
  "    implementation: docs/doc.md",
  '    evidence: "scripts/check-iso-controls.mjs"',
  "    owner: platform-security",
  "",
].join("\n");

const ISMS_TEXT = [
  "# ISMS",
  "",
  "## Annex A control checklist",
  "",
  "<!-- iso27001-controls:start -->",
  "<!-- iso27001-controls:end -->",
  "",
].join("\n");

function runCli(args) {
  const result = spawnSync(process.execPath, [SCRIPT, ...args], { cwd: ROOT, encoding: "utf8" });
  return { status: result.status, stdout: result.stdout ?? "", stderr: result.stderr ?? "" };
}

test("isoChecklist validator exits zero on the committed repository state", () => {
  const result = runCli(["--now", NOW]);
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /93 control\(s\) validated and the ISMS summary matches/);
});

test("isoChecklist validator fails on a parity mismatch and --render repairs it", () => {
  const root = fixtureRoot({
    "docs/compliance/iso27001-controls.yaml": REVIEWED_TEXT,
    "docs/iso-27001-isms.md": ISMS_TEXT,
    "docs/doc.md": "# Doc\n",
    "scripts/check-iso-controls.mjs": "#!/usr/bin/env node\n",
  });
  try {
    const drifted = runCli(["--root", root, "--now", NOW]);
    assert.equal(drifted.status, 1);
    assert.match(drifted.stderr, /the ISMS summary drifted from the checklist/);

    const rendered = runCli(["--root", root, "--now", NOW, "--render"]);
    assert.equal(rendered.status, 0, rendered.stderr);
    assert.match(readFileSync(join(root, "docs/iso-27001-isms.md"), "utf8"), /\| A\.5 Organisational controls \| 1 \| 1 \| 0 \| 0 \| 0 \| - \|/);

    const cleared = runCli(["--root", root, "--now", NOW]);
    assert.equal(cleared.status, 0, cleared.stderr);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoChecklist validator fails when the ISMS document has no summary markers", () => {
  const root = fixtureRoot({
    "docs/compliance/iso27001-controls.yaml": REVIEWED_TEXT,
    "docs/iso-27001-isms.md": "# ISMS\n\nNo markers.\n",
    "docs/doc.md": "# Doc\n",
  });
  try {
    const result = runCli(["--root", root, "--now", NOW]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /has no <!-- iso27001-controls:start --> \/ <!-- iso27001-controls:end --> summary block/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoChecklist validator renders nothing and exits 1 when a control is invalid", () => {
  const root = fixtureRoot({
    "docs/compliance/iso27001-controls.yaml": REVIEWED_TEXT.replace(
      '    evidence: "scripts/check-iso-controls.mjs"',
      '    evidence: "-"',
    ),
    "docs/iso-27001-isms.md": ISMS_TEXT,
    "docs/doc.md": "# Doc\n",
  });
  try {
    const result = runCli(["--root", root, "--now", NOW, "--render"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /Implemented control has no evidence path/);
    assert.doesNotMatch(readFileSync(join(root, "docs/iso-27001-isms.md"), "utf8"), /\| A\.5 Organisational controls/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("isoChecklist validator exits 2 for missing, empty, malformed or shape-wrong input", () => {
  const cases = {
    "checklist-missing.yaml": null,
    "checklist-empty.yaml": "",
    "checklist-malformed.yaml": "controls: [\n",
    "checklist-list.yaml": "- a\n- b\n",
    "checklist-no-controls.yaml": "schema: 1\nfamilies:\n  A.5: Organisational controls\n",
    "checklist-no-families.yaml": "schema: 1\ncontrols: []\n",
  };
  const root = fixtureRoot(
    Object.fromEntries(
      Object.entries(cases)
        .filter(([, content]) => content !== null)
        .map(([name, content]) => [`docs/compliance/${name}`, content]),
    ),
  );
  try {
    writeFileSync(join(root, "docs/iso-27001-isms.md"), ISMS_TEXT, "utf8");
    for (const name of Object.keys(cases)) {
      const result = runCli(["--root", root, "--now", NOW, "--checklist", `docs/compliance/${name}`]);
      assert.equal(result.status, 2, `${name}: ${result.stderr}`);
    }
    writeFileSync(join(root, "docs/compliance/ok.yaml"), REVIEWED_TEXT, "utf8");
    const noIsms = runCli([
      "--root",
      root,
      "--now",
      NOW,
      "--checklist",
      "docs/compliance/ok.yaml",
      "--isms",
      "docs/absent-isms.md",
    ]);
    assert.equal(noIsms.status, 2);
    assert.match(noIsms.stderr, /cannot read .*absent-isms\.md/);

    writeFileSync(join(root, "docs/empty-isms.md"), "", "utf8");
    const emptyIsms = runCli([
      "--root",
      root,
      "--checklist",
      "docs/compliance/ok.yaml",
      "--isms",
      "docs/empty-isms.md",
    ]);
    assert.equal(emptyIsms.status, 2);
    assert.match(emptyIsms.stderr, /is empty/);

    writeFileSync(join(root, "docs/doc.md"), "# Doc\n", "utf8");
    mkdirSync(join(root, "scripts"), { recursive: true });
    writeFileSync(join(root, "scripts/check-iso-controls.mjs"), "#!/usr/bin/env node\n", "utf8");
    const ok = runCli(["--root", root, "--now", NOW, "--checklist", "docs/compliance/ok.yaml"]);
    assert.equal(ok.status, 1);
    assert.match(ok.stderr, /the ISMS summary drifted from the checklist/);

    const badDate = runCli(["--now", "27-12-2026"]);
    assert.equal(badDate.status, 2);
    assert.match(badDate.stderr, /--now must be an ISO date/);

    const bogus = runCli(["--bogus"]);
    assert.equal(bogus.status, 2);
    assert.match(bogus.stderr, /unknown option --bogus/);

    const missingValue = runCli(["--root"]);
    assert.equal(missingValue.status, 2);
    assert.match(missingValue.stderr, /missing value for --root/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
