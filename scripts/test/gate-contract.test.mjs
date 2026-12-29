// Exit-code contract fixtures for the remaining gates (issue #525).
//
// Issue #426 defined the contract (0 pass, 1 finding, 2 cannot evaluate) and implemented it for
// Trivy. These fixtures prove it for every other gate: a missing, empty, malformed or wrong-schema
// input must exit 2 — never 0, and never silently downgraded to a finding.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");

/** Runs one gate CLI and returns its exit status plus combined output. */
function runGate(args, cwd = ROOT) {
  const result = spawnSync(process.execPath, args, { cwd, encoding: "utf8" });
  return { status: result.status, output: `${result.stdout ?? ""}${result.stderr ?? ""}` };
}

/** A directory with the given relative files written into it; a null value omits the file. */
function fixture(files, prefix = "awap-gate-") {
  const root = mkdtempSync(join(tmpdir(), prefix));
  for (const [relativePath, contents] of Object.entries(files)) {
    if (contents === null) {
      continue;
    }
    const full = join(root, relativePath);
    mkdirSync(dirname(full), { recursive: true });
    writeFileSync(full, contents, "utf8");
  }
  return root;
}

const JACOCO = (covered) => `<report name="awap">
  <package name="com/awap/demo">
    <sourcefile name="Demo.java">
      <line nr="10" mi="${covered ? 0 : 1}" ci="${covered ? 1 : 0}"/>
    </sourcefile>
  </package>
</report>`;

const DIFF = `diff --git a/backend/identity/src/main/java/com/awap/demo/Demo.java b/backend/identity/src/main/java/com/awap/demo/Demo.java
index 111..222 100644
--- a/backend/identity/src/main/java/com/awap/demo/Demo.java
+++ b/backend/identity/src/main/java/com/awap/demo/Demo.java
@@ -1,0 +10,1 @@
+    int added = 1;
`;

test("changed-line coverage: missing, empty, malformed and wrong-schema reports are exit 2", () => {
  const root = fixture({
    "empty.xml": "",
    "not-a-report.txt": "this is not a JaCoCo report",
    "no-sources.xml": '<report name="awap"></report>',
    "covered.xml": JACOCO(true),
    "uncovered.xml": JACOCO(false),
    "diff.txt": DIFF,
  });
  const base = ["scripts/check-changed-line-coverage.mjs", "--diff", join(root, "diff.txt")];

  const missing = runGate([...base, "--xml", join(root, "absent.xml")]);
  assert.equal(missing.status, 2);
  assert.match(missing.output, /cannot read/);

  assert.equal(runGate([...base, "--xml", join(root, "empty.xml")]).status, 2);
  assert.equal(runGate([...base, "--xml", join(root, "not-a-report.txt")]).status, 2);
  assert.equal(runGate([...base, "--xml", join(root, "no-sources.xml")]).status, 2);

  // The same gate still decides: covered lines pass, uncovered lines are a finding.
  assert.equal(runGate([...base, "--xml", join(root, "covered.xml")]).status, 0);
  assert.equal(runGate([...base, "--xml", join(root, "uncovered.xml")]).status, 1);
});

const CAPABILITY_HEADER = [
  "## Capability status",
  "",
  "| ID | Capability | Status | Evidence | Issue |",
  "|---|---|---|---|---|",
];

test("capability matrix: missing, empty, table-less and wrong-schema docs are exit 2", () => {
  const root = fixture({
    "docs/empty.md": "",
    "docs/prose.md": "# No matrix here\n\nJust prose.\n",
    "docs/wrong-schema.md": [
      "## Capability status",
      "",
      "| ID | Capability | Evidence | Issue |",
      "|---|---|---|---|",
      "| AI-01 | Example | [t](../backend/src/test/java/Test.java) | #1 |",
      "",
    ].join("\n"),
    "docs/finding.md": [
      ...CAPABILITY_HEADER,
      "| AI-01 | Example | Broken | #1 |",
      "",
    ].join("\n"),
  });
  const args = (doc) => ["scripts/check-capability-matrix.mjs", "--root", root, "--docs", doc];

  assert.equal(runGate(args("docs/absent.md")).status, 2);
  assert.equal(runGate(args("docs/empty.md")).status, 2);
  assert.equal(runGate(args("docs/prose.md")).status, 2);
  assert.equal(runGate(args("docs/wrong-schema.md")).status, 2);

  // A well-formed table with a bad status is a finding, not an undecidable input.
  assert.equal(runGate(args("docs/finding.md")).status, 1);
});

const CANARY_POLICY = JSON.stringify({
  stages: [5, 25, 100],
  thresholds: { errorRate: 0.01, p95LatencyMs: 1500 },
});

function canaryEvidence(overrides = {}) {
  return {
    issue: 367,
    executedAt: "2026-11-24T15:00:00.000Z",
    liveProduction: false,
    riskAcceptance: { required: true, owner: "release-engineering", reason: "staging" },
    policy: { stages: [5, 25, 100], thresholds: { errorRate: 0.01, p95LatencyMs: 1500 } },
    stages: [
      { percent: 5, requests: 100, withinSlo: true, failures: [] },
      { percent: 25, requests: 100, withinSlo: true, failures: [] },
      { percent: 100, requests: 100, withinSlo: true, failures: [] },
    ],
    promotion: { completed: true },
    rollback: {
      auto: true,
      alertFired: true,
      previousVersionServing: true,
      rtoSeconds: 12,
      detectedAfterMs: 30_000,
    },
    tenantIsolation: { crossTenant: 0 },
    migration: { forwardSafe: true, backwardSafe: true },
    featureFlagKill: { immediate: true },
    journeys: ["T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "T9", "T10"].map((id) => ({
      id,
      status: "PASS",
    })),
    unhappyPaths: ["U1", "U2", "U3", "U4", "U5", "U6"].map((id) => ({ id, status: "PASS" })),
    findings: [],
    ...overrides,
  };
}

test("zap gate: missing, empty, malformed and wrong-schema inputs are exit 2", () => {
  const root = fixture({
    "empty.json": "",
    "malformed.json": "{ not json",
    "list.json": "[]",
    "no-site.json": '{"alerts":[]}',
    "empty-site.json": '{"site":[]}',
    "clean.json": JSON.stringify({ site: [{ "@name": "http://localhost:3000", alerts: [] }] }),
    "baseline.json": JSON.stringify({ schema: 1, entries: [] }),
  });
  const base = ["scripts/zap-gate.mjs", "--baseline", join(root, "baseline.json")];

  assert.equal(runGate([...base, "--report", join(root, "absent.json")]).status, 2);
  assert.equal(runGate([...base, "--report", join(root, "empty.json")]).status, 2);
  assert.equal(runGate([...base, "--report", join(root, "malformed.json")]).status, 2);
  assert.equal(runGate([...base, "--report", join(root, "list.json")]).status, 2);
  assert.equal(runGate([...base, "--report", join(root, "no-site.json")]).status, 2);
  assert.equal(runGate([...base, "--report", join(root, "empty-site.json")]).status, 2);

  const clean = runGate([
    "scripts/zap-gate.mjs",
    "--report",
    join(root, "clean.json"),
    "--baseline",
    join(root, "baseline.json"),
  ]);
  assert.equal(clean.status, 0);
});

test("canary evidence: missing, empty, malformed and wrong-schema input is exit 2", () => {
  const root = fixture({
    "policy.json": CANARY_POLICY,
    "empty.json": "",
    "malformed.json": "{ not json",
    "wrong-schema.json": "[]",
    "incomplete.json": JSON.stringify(canaryEvidence({ journeys: [] })),
  });
  const args = (evidence) => [
    "scripts/check-canary-evidence.mjs",
    join(root, evidence),
    "--policy",
    join(root, "policy.json"),
  ];

  assert.equal(runGate(args("absent.json")).status, 2);
  assert.equal(runGate(args("empty.json")).status, 2);
  assert.equal(runGate(args("malformed.json")).status, 2);
  assert.equal(runGate(args("wrong-schema.json")).status, 2);

  const incomplete = runGate(args("incomplete.json"));
  assert.equal(incomplete.status, 1);
  assert.match(incomplete.output, /T1 is missing or not PASS/);
});

const OVERLAYS = ["dev", "staging", "prod"];
const FLAGS = "- FEATURE_AI_COPILOT=true\n- FEATURE_IN_APP_TOUR=true\n- FEATURE_RUM=false\n";

function releasePolicyFixture(overrides = {}) {
  return {
    "infra/release/canary-policy.json": JSON.stringify({
      version: 1,
      owner: "release-engineering",
      notes: "5 -> 25 -> 100 with an automatic rollback",
      automaticRollback: true,
      stages: [5, 25, 100],
      observationWindowMinutes: 15,
      thresholds: {
        errorRate: 0.01,
        p95LatencyMs: 1500,
        lcpMs: 2000,
        cls: 0.05,
        tbtMs: 150,
        inpMs: 150,
      },
    }),
    "frontend/lib/featureFlags.ts": `export const FLAGS = [
  { id: "copilot", envVar: "FEATURE_AI_COPILOT", owner: "ai", expiresAt: "2030-01-01T00:00:00.000Z" },
];`,
    "docs/operations-runbook.md": "## O35 — Release guard and rollback\nrollback\n",
    "docs/release-runbook.md": "## Canary\nRTO < 30 minutes\ndrill\n",
    ...Object.fromEntries(
      OVERLAYS.map((environment) => [
        `infra/k8s/overlays/${environment}/kustomization.yaml`,
        `literals:\n${FLAGS}`,
      ]),
    ),
    ...overrides,
  };
}

test("release policy: missing, empty, malformed and wrong-schema inputs are exit 2", () => {
  const args = (root) => ["scripts/check-release-policy.mjs", "--root", root];

  const missing = fixture(
    releasePolicyFixture({ "infra/release/canary-policy.json": null }),
    "awap-release-missing-",
  );
  const empty = fixture(
    releasePolicyFixture({ "infra/release/canary-policy.json": "" }),
    "awap-release-empty-",
  );
  const malformed = fixture(
    releasePolicyFixture({ "infra/release/canary-policy.json": "{ broken" }),
    "awap-release-malformed-",
  );
  const wrongSchema = fixture(
    releasePolicyFixture({ "infra/release/canary-policy.json": "[]" }),
    "awap-release-schema-",
  );

  assert.equal(runGate(args(missing)).status, 2);
  assert.equal(runGate(args(empty)).status, 2);
  assert.equal(runGate(args(malformed)).status, 2);
  assert.equal(runGate(args(wrongSchema)).status, 2);

  const consistent = fixture(releasePolicyFixture(), "awap-release-ok-");
  assert.equal(runGate(args(consistent)).status, 0);

  const drifted = fixture(
    releasePolicyFixture({
      "infra/release/canary-policy.json": JSON.stringify({
        version: 1,
        owner: "release-engineering",
        notes: "missing the intermediate stage",
        automaticRollback: true,
        stages: [5, 100],
        observationWindowMinutes: 15,
        thresholds: { errorRate: 0.01, p95LatencyMs: 1500, lcpMs: 2000, cls: 0.05, tbtMs: 150, inpMs: 150 },
      }),
    }),
    "awap-release-drift-",
  );
  assert.equal(runGate(args(drifted)).status, 1);
});

test("sbom validate: missing, empty, malformed and wrong-schema files are exit 2", () => {
  const root = fixture({
    "empty.json": "",
    "malformed.json": "{ nope",
    "wrong-schema.json": JSON.stringify({ bomFormat: "SPDX", specVersion: "2.3" }),
  });
  const args = (file) => ["scripts/sbom/sbom.mjs", "validate", "--file", join(root, file)];

  assert.equal(runGate(args("absent.json")).status, 2);
  assert.equal(runGate(args("empty.json")).status, 2);
  assert.equal(runGate(args("malformed.json")).status, 2);
  assert.equal(runGate(args("wrong-schema.json")).status, 2);
});
