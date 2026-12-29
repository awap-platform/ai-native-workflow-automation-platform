// Compliance test matrix: ISO checklist validator positive and negative fixtures (issue 658).
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { checkIsoControls, validateChecklist } from "../lib/iso-controls.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const NOW = "2026-12-29";
const exists = (path) =>
  ["docs/iso-27001-isms.md", "scripts/check-docs-drift.mjs", "docs/dpa-template.md"].includes(path);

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
    reviewed_at: NOW,
    families: { "A.5": "Organisational controls" },
    controls,
    ...overrides,
  };
}

test("IsoChecklistValidatorTest accepts a complete checklist and the committed repository state", () => {
  const violations = validateChecklist(
    checklist([
      control(),
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "docs/dpa-template.md",
        evidence: "-",
        issue: "#658",
      }),
    ]),
    { root: "/repo", now: NOW, exists, issues: new Map([[658, "open"]]) },
  );
  assert.deepEqual(violations, []);
  const committed = spawnSync(process.execPath, ["scripts/check-iso-controls.mjs"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(committed.status, 0, committed.stderr);
  assert.match(committed.stdout, /iso-controls: 93 control\(s\) validated and the ISMS summary matches/);
});

test("IsoChecklistValidatorTest fails for missing evidence, dead paths and a Partial row without an issue", () => {
  const missingEvidence = validateChecklist(
    checklist([control({ evidence: "-" })]),
    { root: "/repo", now: NOW, exists },
  );
  assert.match(missingEvidence.join("\n"), /A\.5\.1: Implemented control has no evidence path/);

  const deadPath = validateChecklist(
    checklist([control({ implementation: "docs/missing.md", evidence: "scripts/missing.mjs" })]),
    { root: "/repo", now: NOW, exists },
  );
  const deadJoined = deadPath.join("\n");
  assert.match(deadJoined, /A\.5\.1: implementation path does not exist: docs\/missing\.md/);
  assert.match(deadJoined, /A\.5\.1: evidence path does not exist: scripts\/missing\.mjs/);

  const partialWithoutIssue = validateChecklist(
    checklist([
      control({
        id: "A.5.2",
        status: "Partial",
        implementation: "docs/dpa-template.md",
        evidence: "-",
      }),
    ]),
    { root: "/repo", now: NOW, exists },
  );
  assert.match(partialWithoutIssue.join("\n"), /A\.5\.2: Partial control must link a tracking issue/);

  const unsafePath = validateChecklist(
    checklist([control({ implementation: "/etc/passwd", evidence: "../outside.md" })]),
    { root: "/repo", now: NOW, exists },
  );
  assert.match(unsafePath.join("\n"), /must be a repository-relative path/);
  assert.match(unsafePath.join("\n"), /must stay inside the repository/);
});

test("IsoChecklistValidatorTest fails when the ISMS summary drifts from the checklist", () => {
  const dir = mkdtempSync(join(tmpdir(), "iso-validator-"));
  try {
    const checklistText = readFileSync(join(ROOT, "docs/compliance/iso27001-controls.yaml"), "utf8");
    const ismsText = readFileSync(join(ROOT, "docs/iso-27001-isms.md"), "utf8");
    const drifted = ismsText.replace(
      /(\| A\.5 Organisational controls \|)[^\n]+/,
      "$1 37 | 0 | 0 | 0 | 0 | #1 |",
    );
    writeFileSync(join(dir, "iso27001-controls.yaml"), checklistText);
    writeFileSync(join(dir, "isms.md"), drifted);
    const result = checkIsoControls({
      root: dir,
      checklistPath: "iso27001-controls.yaml",
      ismsPath: "isms.md",
      now: NOW,
    });
    assert.match(result.violations.join("\n"), /ISMS summary drifted from the checklist/);
    assert.throws(
      () => checkIsoControls({ root: dir, checklistPath: "missing.yaml", ismsPath: "isms.md" }),
      /cannot read/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
