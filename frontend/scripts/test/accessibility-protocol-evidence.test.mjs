import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import {
  latestEvidence,
  validateEvidence,
  validateProtocolDocument,
} from "../a11y/check-protocol-evidence.mjs";

const CLI = join(import.meta.dirname, "..", "a11y", "check-protocol-evidence.mjs");
const COMMITTED_EVIDENCE = join(
  import.meta.dirname,
  "../../../docs/accessibility/evidence/2027-01-02-screen-reader-protocol.json",
);
const JOURNEYS = ["T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "T9", "T10"];
const UNHAPPY = ["U1", "U2", "U3", "U4", "U5", "U6"];
const NOW = "2026-11-25";
const SPEC_ROWS = [...JOURNEYS, ...UNHAPPY].map((id) => `${id}: placeholder\n`).join("");
const SPEC_HASH = createHash("sha256").update(SPEC_ROWS).digest("hex");

/** Creates a temp tree with one evidence source per row. */
function evidenceTree({ withSpec = true } = {}) {
  const root = mkdtempSync(join(tmpdir(), "a11y-evidence-"));
  const specDir = join(root, "frontend/e2e");
  const docDir = join(root, "docs/accessibility");
  mkdirSync(specDir, { recursive: true });
  mkdirSync(docDir, { recursive: true });
  if (withSpec) {
    writeFileSync(join(specDir, "accessibility-protocol.spec.ts"), SPEC_ROWS);
  }
  writeFileSync(join(docDir, "manual-pass-protocol.md"), SPEC_ROWS);
  return root;
}

function validEvidence() {
  return {
    issue: 366,
    executedAt: "2026-11-24",
    executor: "release-engineering",
    executionMode: "automated-accessibility-tree-protocol",
    artifactHash: SPEC_HASH,
    assistiveTechnology: [
      { name: "NVDA", version: "2025.1", browser: "Chrome 141", platform: "Windows 11" },
      { name: "VoiceOver", version: "macOS 15", browser: "Safari 18", platform: "macOS" },
    ],
    journeys: JOURNEYS.map((id) => ({
      id,
      result: "PASS",
      evidence: "frontend/e2e/accessibility-protocol.spec.ts",
    })),
    unhappyPaths: UNHAPPY.map((id) => ({
      id,
      result: "PASS",
      evidence: "frontend/e2e/accessibility-protocol.spec.ts",
    })),
    findings: [],
    severityCounts: { P0: 0, P1: 0 },
    limitations: "Automated accessibility-tree run; physical AT attestation is tracked separately.",
    riskAcceptance: {
      required: true,
      owner: "release-engineering",
      reason: "Physical AT is not available on the Linux CI runner.",
    },
  };
}

function check(evidence, root, options = { now: NOW }) {
  return validateEvidence(evidence, root, options);
}

test("accepts a complete automated-protocol evidence file", () => {
  assert.deepEqual(check(validEvidence(), evidenceTree()), []);
});

test("accepts a complete physical-at evidence file with reviewer attestation", () => {
  const evidence = validEvidence();
  evidence.executionMode = "physical-at";
  delete evidence.limitations;
  delete evidence.riskAcceptance;
  evidence.attestation = { reviewer: "accessibility-lead", signedAt: "2026-11-24T10:00:00Z" };
  assert.deepEqual(check(evidence, evidenceTree()), []);
});

test("rejects a missing journey and a release-blocking finding", () => {
  const evidence = validEvidence();
  evidence.journeys = evidence.journeys.filter((row) => row.id !== "T7");
  evidence.findings = [{ id: "F1", severity: "P1", summary: "Focus trap" }];
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("missing T7")));
  assert.ok(errors.some((error) => error.includes("open P1")));
});

test("rejects a non-PASS row, an unknown row and a failed item without a defect reference", () => {
  const evidence = validEvidence();
  evidence.unhappyPaths[0] = { ...evidence.unhappyPaths[0], result: "FAIL" };
  evidence.unhappyPaths[1] = {
    ...evidence.unhappyPaths[1],
    result: "FAIL",
    defectRef: "#745",
  };
  evidence.unhappyPaths.push({ id: "U99", result: "PASS", evidence: "x" });
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("release-blocking result")));
  assert.ok(errors.some((error) => error.includes("U1: a failed item must reference a defect")));
  assert.ok(!errors.some((error) => error.includes("U2: a failed item must reference a defect")));
  assert.ok(errors.some((error) => error.includes("unknown id U99")));
});

test("rejects an automated run that claims no limitation or no risk acceptance", () => {
  const evidence = validEvidence();
  evidence.limitations = "";
  evidence.riskAcceptance = { required: false };
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("state its limitations")));
  assert.ok(errors.some((error) => error.includes("riskAcceptance.required=true")));
});

test("rejects a risk acceptance without an owner or reason", () => {
  const evidence = validEvidence();
  evidence.riskAcceptance = { required: true, owner: " ", reason: "" };
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("riskAcceptance is missing owner")));
  assert.ok(errors.some((error) => error.includes("riskAcceptance is missing reason")));
});

test("rejects a missing NVDA row and a missing VoiceOver row", () => {
  const noNvda = validEvidence();
  noNvda.assistiveTechnology = [
    { name: "JAWS", version: "2026", browser: "Chrome", platform: "Windows" },
    { name: "VoiceOver", version: "macOS 15", browser: "Safari", platform: "macOS" },
  ];
  assert.ok(check(noNvda, evidenceTree()).some((error) => error.includes("include NVDA row")));

  const noVoiceOver = validEvidence();
  noVoiceOver.assistiveTechnology = [
    { name: "NVDA", version: "2026", browser: "Chrome", platform: "Windows" },
    { name: "TalkBack", version: "15", browser: "Chrome", platform: "Android" },
  ];
  assert.ok(
    check(noVoiceOver, evidenceTree()).some((error) => error.includes("include VoiceOver row")),
  );
});

test("rejects missing browser and OS metadata and short assistive-technology lists", () => {
  const evidence = validEvidence();
  evidence.assistiveTechnology[0] = { name: "NVDA", version: "2025.1", browser: "", platform: "" };
  const missing = check(evidence, evidenceTree());
  assert.ok(missing.some((error) => error.includes("missing browser")));
  assert.ok(missing.some((error) => error.includes("missing platform")));

  const short = validEvidence();
  short.assistiveTechnology = [null];
  assert.ok(
    check(short, evidenceTree()).some((error) =>
      error.includes("must record both NVDA and VoiceOver"),
    ),
  );
});

test("rejects an expired, future or malformed executedAt date", () => {
  const expired = validEvidence();
  expired.executedAt = "2020-01-01";
  assert.ok(check(expired, evidenceTree()).some((error) => error.includes("older than 365 days")));

  const future = validEvidence();
  future.executedAt = "2027-01-01";
  assert.ok(check(future, evidenceTree()).some((error) => error.includes("cannot be in the future")));

  const invalid = validEvidence();
  invalid.executedAt = "2026-13-45";
  assert.ok(check(invalid, evidenceTree()).some((error) => error.includes("valid calendar date")));

  const wrongFormat = validEvidence();
  wrongFormat.executedAt = "24/11/2026";
  assert.ok(check(wrongFormat, evidenceTree()).some((error) => error.includes("must be an ISO date")));
});

test("rejects a missing, invalid, mismatched or unverifiable artifact hash", () => {
  const missing = validEvidence();
  delete missing.artifactHash;
  assert.ok(check(missing, evidenceTree()).some((error) => error.includes("sha256 hex digest")));

  const bad = validEvidence();
  bad.artifactHash = "abc";
  assert.ok(check(bad, evidenceTree()).some((error) => error.includes("sha256 hex digest")));

  const mismatch = validEvidence();
  mismatch.artifactHash = "0".repeat(64);
  assert.ok(check(mismatch, evidenceTree()).some((error) => error.includes("does not match")));

  assert.ok(
    check(validEvidence(), evidenceTree({ withSpec: false })).some((error) =>
      error.includes("artifactHash target does not exist"),
    ),
  );
});

test("rejects a physical run without a reviewer or signed timestamp", () => {
  const evidence = validEvidence();
  evidence.executionMode = "physical-at";
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("attestation.reviewer")));
  assert.ok(errors.some((error) => error.includes("attestation.signedAt")));

  evidence.attestation = { reviewer: "lead", signedAt: "not-a-date" };
  assert.ok(
    check(evidence, evidenceTree()).some((error) => error.includes("valid attestation.signedAt")),
  );
});

test("rejects non-object evidence, wrong issue, bad executor, mode and findings shape", () => {
  assert.deepEqual(check(null, evidenceTree()), ["evidence must be a JSON object"]);
  const evidence = validEvidence();
  evidence.issue = 1;
  evidence.executor = " ";
  evidence.executionMode = "manual";
  evidence.findings = "none";
  evidence.severityCounts = { P0: 1, P1: 0 };
  const errors = check(evidence, evidenceTree());
  const patterns = [
    /issue must be 366/,
    /executor is required/,
    /executionMode must be physical-at or/,
    /findings must be an array/,
    /severityCounts\.P0 and severityCounts\.P1 must both be 0/,
  ];
  for (const pattern of patterns) {
    assert.ok(errors.some((error) => pattern.test(error)), `missing ${pattern}`);
  }
});

test("rejects a dangling evidence path, an unnamed finding and a non-array row list", () => {
  const tree = evidenceTree();
  writeFileSync(join(tree, "frontend/e2e/empty.spec.ts"), "no rows here\n");
  const evidence = validEvidence();
  evidence.journeys[0].evidence = "frontend/e2e/missing.spec.ts";
  evidence.journeys[1].evidence = "";
  evidence.journeys[2].evidence = "frontend/e2e/accessibility-protocol.spec.ts#NOPE";
  evidence.journeys[3].evidence = "frontend/e2e/empty.spec.ts";
  evidence.journeys[4].result = "PASSED";
  evidence.unhappyPaths = "none";
  evidence.findings = [{ severity: "P0" }];
  const errors = check(evidence, tree);
  assert.ok(errors.some((error) => error.includes("does not exist")));
  assert.ok(errors.some((error) => error.includes("T2: evidence path is missing")));
  assert.ok(errors.some((error) => error.includes("does not contain the anchor NOPE")));
  assert.ok(errors.some((error) => error.includes("T4: evidence file does not mention T4")));
  assert.ok(errors.some((error) => error.includes("T5: result must be PASS, FAIL or NOT_EXECUTED")));
  assert.ok(errors.some((error) => error.includes("unhappyPaths must be an array")));
  assert.ok(errors.some((error) => error.includes("finding: open P0 finding blocks release")));
});

test("rejects evidence without severity counts", () => {
  const evidence = validEvidence();
  delete evidence.severityCounts;
  assert.ok(
    check(evidence, evidenceTree()).some((error) =>
      error.includes("severityCounts.P0 and severityCounts.P1 must both be 0"),
    ),
  );
});

test("rejects an assistive-technology entry with no name", () => {
  const evidence = validEvidence();
  evidence.assistiveTechnology = [
    null,
    { name: "NVDA", version: "2026", browser: "Chrome", platform: "Windows" },
    { name: "VoiceOver", version: "macOS 15", browser: "Safari", platform: "macOS" },
  ];
  const errors = check(evidence, evidenceTree());
  assert.ok(errors.some((error) => error.includes("assistiveTechnology entry is missing name")));
});

test("the protocol document names every row and reports missing ids", () => {
  assert.deepEqual(validateProtocolDocument(), []);
  const root = evidenceTree();
  writeFileSync(join(root, "docs/accessibility/manual-pass-protocol.md"), "T1 T2");
  const errors = validateProtocolDocument(root);
  assert.ok(errors.includes("protocol document is missing T10"));
  assert.ok(!errors.includes("protocol document is missing T1"));
});

test("latestEvidence picks the newest file and reports an empty directory", () => {
  const root = mkdtempSync(join(tmpdir(), "a11y-latest-"));
  const dir = join(root, "docs/accessibility/evidence");
  mkdirSync(dir, { recursive: true });
  assert.throws(() => latestEvidence(root), /no evidence files/);
  writeFileSync(join(dir, "2026-01-01-a.json"), "{}");
  writeFileSync(join(dir, "2026-02-01-b.json"), "{}");
  writeFileSync(join(dir, "notes.txt"), "ignored");
  assert.equal(latestEvidence(root), join(dir, "2026-02-01-b.json"));
  rmSync(root, { recursive: true, force: true });
});

test("the CLI validates the committed evidence or a given file and fails clearly", () => {
  const dir = mkdtempSync(join(tmpdir(), "a11y-cli-"));
  try {
    const ok = spawnSync(process.execPath, [CLI], { encoding: "utf8" });
    assert.equal(ok.status, 0, ok.stderr);
    assert.match(ok.stdout, /complete and consistent/);

    const committed = JSON.parse(readFileSync(COMMITTED_EVIDENCE, "utf8"));
    const validPath = join(dir, "valid.json");
    writeFileSync(validPath, JSON.stringify(committed));
    const explicit = spawnSync(process.execPath, [CLI, validPath], { encoding: "utf8" });
    assert.equal(explicit.status, 0, explicit.stderr);

    const brokenPath = join(dir, "broken.json");
    writeFileSync(brokenPath, JSON.stringify({ ...committed, artifactHash: "0".repeat(64) }));
    const failed = spawnSync(process.execPath, [CLI, brokenPath], { encoding: "utf8" });
    assert.equal(failed.status, 1);
    assert.match(failed.stderr, /artifactHash does not match/);

    const malformedPath = join(dir, "malformed.json");
    writeFileSync(malformedPath, "{not-json");
    const malformed = spawnSync(process.execPath, [CLI, malformedPath], { encoding: "utf8" });
    assert.equal(malformed.status, 1);
    assert.match(malformed.stderr, /malformed\.json/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
