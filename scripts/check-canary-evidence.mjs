#!/usr/bin/env node
/**
 * Release gate for the canary/rollback drill evidence (issue #367).
 *
 * The checker is intentionally independent of the drill runner: it only reads
 * the committed evidence and the policy, so a hand-edited or partial drill
 * record cannot pass.
 */

import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

import {
  GateInputError,
  readJson,
  reportUndecidable,
  requireObject,
} from "./lib/gate-exit.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, "..");
const DEFAULT_EVIDENCE = join(ROOT, "docs/release/evidence/canary-drill.json");
const POLICY = join(ROOT, "infra/release/canary-policy.json");

const JOURNEYS = ["T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "T9", "T10"];
const UNHAPPY = ["U1", "U2", "U3", "U4", "U5", "U6"];
const RTO_LIMIT_SECONDS = 30 * 60;
const AUTO_ROLLBACK_LIMIT_SECONDS = 5 * 60;
const MAX_EVIDENCE_AGE_DAYS = 90;
const FUTURE_SKEW_MS = 5 * 60 * 1000;

function ids(rows) {
  return new Set((Array.isArray(rows) ? rows : []).map((row) => row?.id));
}

export function validateCanaryEvidence(evidence, policy, now = new Date()) {
  const errors = [];
  if (evidence?.issue !== 367) {
    errors.push("issue must be 367");
  }
  const executedAtMs =
    typeof evidence?.executedAt === "string" ? Date.parse(evidence.executedAt) : Number.NaN;
  if (Number.isNaN(executedAtMs)) {
    errors.push("executedAt must be a timestamp");
  } else if (executedAtMs > now.getTime() + FUTURE_SKEW_MS) {
    errors.push("executedAt must not be in the future");
  } else if (now.getTime() - executedAtMs > MAX_EVIDENCE_AGE_DAYS * 24 * 60 * 60 * 1000) {
    errors.push(`executedAt is stale (older than ${MAX_EVIDENCE_AGE_DAYS} days)`);
  }
  if (typeof evidence?.environment !== "string" || evidence.environment.trim() === "") {
    errors.push("environment is required");
  }
  if (evidence?.liveProduction === true) {
    if (evidence.environment !== "production") {
      errors.push("liveProduction=true requires environment=production");
    }
    const liveCapture = Date.parse(evidence?.productionEvidence?.capturedAt ?? "");
    if (!Number.isFinite(liveCapture)) {
      errors.push("liveProduction=true requires productionEvidence.capturedAt");
    }
  }
  if (evidence?.liveProduction === false) {
    if (!evidence?.riskAcceptance || evidence.riskAcceptance.required !== true) {
      errors.push("a non-production drill must carry riskAcceptance.required=true");
    }
  }
  if (evidence?.riskAcceptance?.required === true) {
    for (const key of ["owner", "reason"]) {
      if (
        typeof evidence.riskAcceptance[key] !== "string" ||
        evidence.riskAcceptance[key].trim() === ""
      ) {
        errors.push(`riskAcceptance is missing ${key}`);
      }
    }
  }

  const thresholds = policy?.thresholds ?? {};
  const expectedStages = policy?.stages ?? [];
  const stages = Array.isArray(evidence?.stages) ? evidence.stages : [];
  if (JSON.stringify(stages.map((stage) => stage.percent)) !== JSON.stringify(expectedStages)) {
    errors.push(`stages must follow the policy: ${expectedStages.join(" -> ")}`);
  }
  for (const stage of stages) {
    if (stage.withinSlo !== true) {
      errors.push(`stage ${stage.percent}% breached its SLO: ${(stage.failures ?? []).join("; ")}`);
    }
    if (!(stage.requests > 0)) {
      errors.push(`stage ${stage.percent}% has no observed requests`);
    }
    if (typeof stage.errorRate !== "number" || typeof stage.p95Ms !== "number") {
      errors.push(`stage ${stage.percent}% is missing measured errorRate or p95Ms`);
    } else {
      if (stage.errorRate > thresholds.errorRate) {
        errors.push(
          `stage ${stage.percent}% errorRate ${stage.errorRate} exceeds policy ${thresholds.errorRate}`,
        );
      }
      if (stage.p95Ms > thresholds.p95LatencyMs) {
        errors.push(
          `stage ${stage.percent}% p95Ms ${stage.p95Ms} exceeds policy ${thresholds.p95LatencyMs}`,
        );
      }
    }
  }
  if (evidence?.promotion?.completed !== true) {
    errors.push("promotion did not complete all policy stages");
  }

  const rollback = evidence?.rollback ?? {};
  if (rollback.auto !== true) {
    errors.push("rollback.auto must be true");
  }
  if (rollback.alertFired !== true) {
    errors.push("the rollback alert did not fire");
  }
  if (rollback.previousVersionServing !== true) {
    errors.push("the previous version was not serving after rollback");
  }
  if (typeof rollback.alertRoutedTo !== "string" || rollback.alertRoutedTo.trim() === "") {
    errors.push("rollback alert route is missing");
  }
  const channel = rollback.fallbackChannel;
  if (
    !channel ||
    typeof channel.primaryDelivered !== "boolean" ||
    typeof channel.fallbackDelivered !== "boolean"
  ) {
    errors.push("rollback fallback channel delivery evidence is missing");
  } else if (channel.primaryDelivered !== true && channel.fallbackDelivered !== true) {
    errors.push("rollback fallback channel did not deliver after primary failure");
  }
  if (
    typeof rollback.rtoSeconds !== "number" ||
    !Number.isFinite(rollback.rtoSeconds) ||
    !(rollback.rtoSeconds >= 0 && rollback.rtoSeconds < RTO_LIMIT_SECONDS)
  ) {
    errors.push(`RTO must be under ${RTO_LIMIT_SECONDS}s (received ${rollback.rtoSeconds})`);
  }
  if (
    typeof rollback.detectedAfterMs !== "number" ||
    !Number.isFinite(rollback.detectedAfterMs) ||
    !(rollback.detectedAfterMs >= 0 && rollback.detectedAfterMs < AUTO_ROLLBACK_LIMIT_SECONDS * 1000)
  ) {
    errors.push(`automatic detection must be under ${AUTO_ROLLBACK_LIMIT_SECONDS}s`);
  }

  if (evidence?.tenantIsolation?.crossTenant !== 0) {
    errors.push("cross-tenant responses were observed");
  }
  if (evidence?.migration?.forwardSafe !== true || evidence?.migration?.backwardSafe !== true) {
    errors.push("the migration must be forward and backward safe");
  }
  if (evidence?.featureFlagKill?.immediate !== true) {
    errors.push("the feature-flag kill switch was not immediate");
  }

  const journeyIds = ids(evidence?.journeys);
  for (const id of JOURNEYS) {
    const row = (evidence?.journeys ?? []).find((entry) => entry?.id === id);
    if (!journeyIds.has(id) || row?.status !== "PASS") {
      errors.push(`${id} is missing or not PASS`);
    }
  }
  const unhappyIds = ids(evidence?.unhappyPaths);
  for (const id of UNHAPPY) {
    const row = (evidence?.unhappyPaths ?? []).find((entry) => entry?.id === id);
    if (!unhappyIds.has(id) || row?.status !== "PASS") {
      errors.push(`${id} is missing or not PASS`);
    }
  }

  if (!Array.isArray(evidence?.findings) || evidence.findings.length > 0) {
    errors.push("findings must be an empty array");
  }

  const recorded = evidence?.policy?.thresholds ?? {};
  for (const key of ["errorRate", "p95LatencyMs"]) {
    if (recorded[key] !== thresholds[key]) {
      errors.push(`policy threshold ${key} does not match infra/release/canary-policy.json`);
    }
  }
  return errors;
}

/** The evidence is only evaluable when the fields the policy compares exist with the right shape. */
export function assertCanarySchema(evidence, policy) {
  requireObject(evidence, "canary-evidence: the drill record");
  requireObject(policy, "canary-evidence: the canary policy");
  if (!Array.isArray(policy.stages) || policy.stages.length === 0) {
    throw new GateInputError("canary-evidence: the policy has no stages array");
  }
  if (!Array.isArray(evidence.stages)) {
    throw new GateInputError("canary-evidence: the drill record has no stages array");
  }
  if (!evidence.rollback || typeof evidence.rollback !== "object") {
    throw new GateInputError("canary-evidence: the drill record has no rollback object");
  }
}

export function runCheck(evidencePath = DEFAULT_EVIDENCE, policyPath = POLICY) {
  const evidence = readJson(evidencePath, "canary-evidence");
  const policy = readJson(policyPath, "canary-evidence");
  assertCanarySchema(evidence, policy);
  return { evidencePath, errors: validateCanaryEvidence(evidence, policy) };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const policyArgument = process.argv.indexOf("--policy");
  const policyPath = policyArgument > -1 ? process.argv[policyArgument + 1] : POLICY;
  try {
    const { evidencePath, errors } = runCheck(process.argv[2], policyPath);
    if (errors.length > 0) {
      console.error(`Canary drill evidence failed (${evidencePath}):`);
      for (const error of errors) {
        console.error(`  - ${error}`);
      }
      process.exitCode = 1;
    } else {
      console.log(`Canary drill evidence is complete and releasable: ${evidencePath}`);
    }
  } catch (error) {
    // Missing, empty, malformed or wrong-schema evidence/policy is "cannot evaluate", not a pass.
    process.exitCode = reportUndecidable("canary-evidence", error);
  }
}
