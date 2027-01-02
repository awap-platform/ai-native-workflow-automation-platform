import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { assertCanarySchema, validateCanaryEvidence } from "../check-canary-evidence.mjs";

const policy = {
  stages: [5, 25, 100],
  thresholds: { errorRate: 0.01, p95LatencyMs: 1500 },
};
const NOW = new Date("2026-11-25T00:00:00.000Z");

function evidence() {
  return {
    issue: 367,
    executedAt: "2026-11-24T15:00:00.000Z",
    environment: "local-http-canary-harness",
    liveProduction: false,
    policy: { stages: [5, 25, 100], thresholds: { errorRate: 0.01, p95LatencyMs: 1500 } },
    stages: [
      { percent: 5, requests: 100, errorRate: 0, p95Ms: 10, withinSlo: true, failures: [] },
      { percent: 25, requests: 100, errorRate: 0, p95Ms: 11, withinSlo: true, failures: [] },
      { percent: 100, requests: 100, errorRate: 0, p95Ms: 12, withinSlo: true, failures: [] },
    ],
    promotion: { completed: true },
    rollback: {
      auto: true,
      alertFired: true,
      alertRoutedTo: "on-call",
      fallbackChannel: { primaryDelivered: false, fallbackDelivered: true },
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
    riskAcceptance: { required: true, owner: "release-engineering", reason: "staging only" },
  };
}

const validate = (record, now = NOW, customPolicy = policy) =>
  validateCanaryEvidence(record, customPolicy, now);

test("accepts a complete canary drill record", () => {
  assert.deepEqual(validate(evidence()), []);
});

test("rejects stale, future or missing executedAt and missing environment", () => {
  const stale = evidence();
  stale.executedAt = "2026-08-01T00:00:00.000Z";
  assert.ok(validate(stale).some((error) => error.includes("stale (older than 90 days)")));

  const future = evidence();
  future.executedAt = "2026-11-26T00:00:00.000Z";
  assert.ok(validate(future).some((error) => error.includes("must not be in the future")));

  const missing = evidence();
  delete missing.executedAt;
  assert.ok(validate(missing).some((error) => error.includes("executedAt must be a timestamp")));

  const noEnv = evidence();
  noEnv.environment = " ";
  assert.ok(validate(noEnv).some((error) => error.includes("environment is required")));
});

test("liveProduction=true requires production environment and captured live evidence", () => {
  const fakeLive = evidence();
  fakeLive.liveProduction = true;
  fakeLive.riskAcceptance = { required: false };
  const errors = validate(fakeLive);
  assert.ok(errors.some((error) => error.includes("requires environment=production")));
  assert.ok(errors.some((error) => error.includes("productionEvidence.capturedAt")));

  const production = evidence();
  production.liveProduction = true;
  production.environment = "production";
  production.riskAcceptance = { required: false };
  assert.ok(validate(production).some((error) => error.includes("productionEvidence.capturedAt")));

  production.productionEvidence = { capturedAt: "2026-11-24T15:05:00.000Z" };
  assert.deepEqual(validate(production), []);
});

test("rejects a breached stage, forged SLO and missing measurements", () => {
  const record = evidence();
  record.stages[1].withinSlo = false;
  record.stages[1].failures = ["errorRate 0.2 > 0.01"];
  record.unhappyPaths = record.unhappyPaths.filter((row) => row.id !== "U4");
  const errors = validate(record);
  assert.ok(errors.some((error) => error.includes("stage 25% breached")));
  assert.ok(errors.some((error) => error.includes("U4 is missing")));

  const forged = evidence();
  forged.stages[0].p95Ms = 5000;
  assert.ok(validate(forged).some((error) => error.includes("p95Ms 5000 exceeds policy 1500")));

  const noisy = evidence();
  noisy.stages[2].errorRate = 0.5;
  assert.ok(validate(noisy).some((error) => error.includes("errorRate 0.5 exceeds policy 0.01")));

  const missing = evidence();
  delete missing.stages[0].p95Ms;
  assert.ok(validate(missing).some((error) => error.includes("missing measured errorRate or p95Ms")));

  const noRequests = evidence();
  noRequests.stages[0].requests = 0;
  assert.ok(validate(noRequests).some((error) => error.includes("has no observed requests")));
});

test("rejects rollback failures, missing alert route and undelivered fallback", () => {
  const record = evidence();
  record.rollback.previousVersionServing = false;
  record.rollback.rtoSeconds = 1800;
  record.rollback.alertFired = false;
  const errors = validate(record);
  assert.ok(errors.some((error) => error.includes("previous version")));
  assert.ok(errors.some((error) => error.includes("RTO must be under")));
  assert.ok(errors.some((error) => error.includes("alert did not fire")));

  const noRoute = evidence();
  noRoute.rollback.alertRoutedTo = "";
  assert.ok(validate(noRoute).some((error) => error.includes("alert route is missing")));

  const noChannel = evidence();
  delete noChannel.rollback.fallbackChannel;
  assert.ok(
    validate(noChannel).some((error) => error.includes("fallback channel delivery evidence")),
  );

  const undelivered = evidence();
  undelivered.rollback.fallbackChannel = { primaryDelivered: false, fallbackDelivered: false };
  assert.ok(
    validate(undelivered).some((error) => error.includes("did not deliver after primary failure")),
  );

  const primaryOnly = evidence();
  primaryOnly.rollback.fallbackChannel = { primaryDelivered: true, fallbackDelivered: false };
  assert.deepEqual(validate(primaryOnly), []);

  const badRto = evidence();
  badRto.rollback.rtoSeconds = "12";
  badRto.rollback.detectedAfterMs = null;
  assert.ok(validate(badRto).some((error) => error.includes("RTO must be under")));
  assert.ok(validate(badRto).some((error) => error.includes("automatic detection")));
});

test("rejects missing risk acceptance, policy drift, tenant leakage and kill-switch failure", () => {
  const noRisk = evidence();
  noRisk.riskAcceptance = { required: false };
  assert.ok(validate(noRisk).some((error) => error.includes("riskAcceptance.required=true")));

  const missingOwner = evidence();
  missingOwner.riskAcceptance = { required: true, owner: "", reason: "x" };
  assert.ok(validate(missingOwner).some((error) => error.includes("riskAcceptance is missing owner")));

  const record = evidence();
  record.policy.thresholds.p95LatencyMs = 9999;
  record.tenantIsolation.crossTenant = 1;
  record.featureFlagKill.immediate = false;
  record.migration.backwardSafe = false;
  record.findings.push("open");
  const errors = validate(record);
  assert.ok(errors.some((error) => error.includes("does not match")));
  assert.ok(errors.some((error) => error.includes("cross-tenant")));
  assert.ok(errors.some((error) => error.includes("kill switch")));
  assert.ok(errors.some((error) => error.includes("forward and backward safe")));
  assert.ok(errors.some((error) => error.includes("findings must be an empty array")));
});

test("assertCanarySchema rejects missing rollback or stages arrays", () => {
  assert.throws(
    () => assertCanarySchema({ stages: [] }, { stages: [], thresholds: {} }),
    /policy has no stages array/,
  );
  assert.throws(
    () => assertCanarySchema({ stages: [] }, { stages: [5], thresholds: {} }),
    /drill record has no rollback object/,
  );
  assert.throws(
    () => assertCanarySchema(null, { stages: [5], thresholds: {} }),
    /document must be a JSON object/,
  );
});

test("rejects wrong issue, stage order, failed promotion, manual rollback and failed journey", () => {
  const record = evidence();
  record.issue = 1;
  record.stages = [{ percent: 25, requests: 100, errorRate: 0, p95Ms: 1, withinSlo: true }];
  record.promotion = { completed: false };
  record.rollback.auto = false;
  record.journeys = record.journeys.map((row) =>
    row.id === "T5" ? { id: "T5", status: "FAIL" } : row,
  );
  const errors = validate(record);
  assert.ok(errors.some((error) => error.includes("issue must be 367")));
  assert.ok(errors.some((error) => error.includes("stages must follow the policy")));
  assert.ok(errors.some((error) => error.includes("promotion did not complete")));
  assert.ok(errors.some((error) => error.includes("rollback.auto must be true")));
  assert.ok(errors.some((error) => error.includes("T5 is missing or not PASS")));

  assert.throws(
    () => assertCanarySchema({ stages: "none", rollback: {} }, policy),
    /drill record has no stages array/,
  );

  const barePolicy = validate(evidence(), NOW, {});
  assert.ok(barePolicy.some((error) => error.includes("policy threshold errorRate does not match")));
  assert.ok(barePolicy.some((error) => error.includes("stages must follow the policy")));

  const noRows = evidence();
  delete noRows.journeys;
  delete noRows.unhappyPaths;
  delete noRows.stages;
  delete noRows.rollback;
  delete noRows.policy;
  const noRowsErrors = validate(noRows);
  assert.ok(noRowsErrors.some((error) => error.includes("T1 is missing")));
  assert.ok(noRowsErrors.some((error) => error.includes("U1 is missing")));
  assert.ok(noRowsErrors.some((error) => error.includes("stages must follow the policy")));
  assert.ok(noRowsErrors.some((error) => error.includes("rollback.auto must be true")));
  assert.ok(noRowsErrors.some((error) => error.includes("policy threshold")));
});

test("CLI fails closed on malformed JSON and missing evidence with exit code 2", () => {
  const dir = mkdtempSync(join(tmpdir(), "canary-check-"));
  try {
    const malformed = join(dir, "bad.json");
    writeFileSync(malformed, "{bad");
    const result = spawnSync(process.execPath, ["scripts/check-canary-evidence.mjs", malformed], {
      encoding: "utf8",
    });
    assert.equal(result.status, 2);
    assert.match(result.stderr, /not valid JSON/);

    const missing = spawnSync(
      process.execPath,
      ["scripts/check-canary-evidence.mjs", join(dir, "gone.json")],
      { encoding: "utf8" },
    );
    assert.equal(missing.status, 2);
    assert.match(missing.stderr, /cannot read/);

    const fresh = evidence();
    fresh.executedAt = new Date().toISOString();
    const validPath = join(dir, "valid.json");
    writeFileSync(validPath, JSON.stringify(fresh));
    const ok = spawnSync(
      process.execPath,
      [
        "scripts/check-canary-evidence.mjs",
        validPath,
        "--policy",
        "infra/release/canary-policy.json",
      ],
      { encoding: "utf8" },
    );
    assert.equal(ok.status, 0, ok.stderr);
    assert.match(ok.stdout, /is complete and releasable/);

    fresh.tenantIsolation.crossTenant = 2;
    const leaked = join(dir, "leaked.json");
    writeFileSync(leaked, JSON.stringify(fresh));
    const failed = spawnSync(process.execPath, ["scripts/check-canary-evidence.mjs", leaked], {
      encoding: "utf8",
    });
    assert.equal(failed.status, 1);
    assert.match(failed.stderr, /Canary drill evidence failed/);
    assert.match(failed.stderr, /cross-tenant/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
