#!/usr/bin/env node
/**
 * Evidence gate for the manual screen-reader protocol (issue #366, issue #745).
 *
 * It enforces the structure of `docs/accessibility/evidence/*.json`, ties every
 * protocol row back to an executable test or a committed spec, requires both an
 * NVDA and a VoiceOver row with browser/OS metadata, checks freshness and the
 * artifact hash, and ties every failed row to a defect reference. It never
 * claims a physical NVDA/VoiceOver run: an automated run must say so and carry
 * a risk acceptance, and a physical run must carry a reviewer attestation.
 */

import { createHash } from "node:crypto";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, "../../..");
const PROTOCOL = join(ROOT, "docs/accessibility/manual-pass-protocol.md");
const HASH_FILE = "frontend/e2e/accessibility-protocol.spec.ts";
const MAX_AGE_DAYS = 365;

const JOURNEY_IDS = ["T1", "T2", "T3", "T4", "T5", "T6", "T7", "T8", "T9", "T10"];
const UNHAPPY_IDS = ["U1", "U2", "U3", "U4", "U5", "U6"];
const VALID_RESULTS = new Set(["PASS", "FAIL", "NOT_EXECUTED"]);
const REQUIRED_AT_ROWS = ["NVDA", "VoiceOver"];

function readJson(path) {
  try {
    return JSON.parse(readFileSync(path, "utf8"));
  } catch (error) {
    throw new Error(`${path}: ${error.message}`);
  }
}

function isNonEmpty(value) {
  return typeof value === "string" && value.trim() !== "";
}

/** Every evidence row must point at a file that really contains the ID. */
function validateEvidenceLink(root, row) {
  if (!isNonEmpty(row?.evidence)) {
    return [`${row?.id}: evidence path is missing`];
  }
  const [pathPart, anchor] = row.evidence.split("#");
  const absolute = join(root, pathPart);
  if (!existsSync(absolute)) {
    return [`${row.id}: evidence file does not exist (${pathPart})`];
  }
  const source = readFileSync(absolute, "utf8");
  if (anchor && !source.includes(anchor)) {
    return [`${row.id}: evidence file does not contain the anchor ${anchor}`];
  }
  if (!anchor && !source.includes(row.id)) {
    return [`${row.id}: evidence file does not mention ${row.id}`];
  }
  return [];
}

function validateRows(rows, requiredIds, label, root) {
  const errors = [];
  if (!Array.isArray(rows)) {
    return [`${label} must be an array`];
  }
  const seen = new Map(rows.map((row) => [row?.id, row]));
  for (const id of requiredIds) {
    const row = seen.get(id);
    if (!row) {
      errors.push(`${label}: missing ${id}`);
      continue;
    }
    if (!VALID_RESULTS.has(row.result)) {
      errors.push(`${id}: result must be PASS, FAIL or NOT_EXECUTED`);
    }
    if (row.result !== "PASS") {
      errors.push(`${id}: release-blocking result ${row.result}`);
    }
    if (row.result === "FAIL" && !isNonEmpty(row.defectRef)) {
      errors.push(`${id}: a failed item must reference a defect (defectRef)`);
    }
    errors.push(...validateEvidenceLink(root, row));
  }
  for (const row of rows) {
    if (!requiredIds.includes(row?.id)) {
      errors.push(`${label}: unknown id ${row?.id}`);
    }
  }
  return errors;
}

function validateAssistiveTechnology(entries) {
  if (!Array.isArray(entries) || entries.length < 2) {
    return ["assistiveTechnology must record both NVDA and VoiceOver"];
  }
  const errors = [];
  for (const name of REQUIRED_AT_ROWS) {
    if (!entries.some((entry) => String(entry?.name ?? "").toLowerCase().includes(name.toLowerCase()))) {
      errors.push(`assistiveTechnology must include ${name} row`);
    }
  }
  for (const entry of entries) {
    for (const key of ["name", "version", "browser", "platform"]) {
      if (!isNonEmpty(entry?.[key])) {
        errors.push(`assistiveTechnology entry is missing ${key}`);
      }
    }
  }
  return errors;
}

function validateArtifactHash(root, artifactHash) {
  if (typeof artifactHash !== "string" || !/^[0-9a-f]{64}$/.test(artifactHash)) {
    return ["artifactHash must be a sha256 hex digest"];
  }
  const target = join(root, HASH_FILE);
  if (!existsSync(target)) {
    return [`artifactHash target does not exist (${HASH_FILE})`];
  }
  const actual = createHash("sha256").update(readFileSync(target)).digest("hex");
  return actual === artifactHash ? [] : [`artifactHash does not match ${HASH_FILE}`];
}

function validateExecutedAt(executedAt, now) {
  if (typeof executedAt !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(executedAt)) {
    return ["executedAt must be an ISO date"];
  }
  const parsed = Date.parse(`${executedAt}T00:00:00Z`);
  if (Number.isNaN(parsed)) {
    return ["executedAt must be a valid calendar date"];
  }
  const errors = [];
  const nowTs = Date.parse(`${now}T00:00:00Z`);
  if (parsed > nowTs) {
    errors.push("executedAt cannot be in the future");
  }
  const ageDays = Math.floor((nowTs - parsed) / 86_400_000);
  if (ageDays > MAX_AGE_DAYS) {
    errors.push(`executedAt is older than ${MAX_AGE_DAYS} days and is expired`);
  }
  return errors;
}

export function validateEvidence(evidence, root = ROOT, options = {}) {
  const errors = [];
  if (!evidence || typeof evidence !== "object") {
    return ["evidence must be a JSON object"];
  }
  const now = options.now ?? new Date().toISOString().slice(0, 10);
  if (evidence.issue !== 366) {
    errors.push("issue must be 366");
  }
  errors.push(...validateExecutedAt(evidence.executedAt, now));
  if (!isNonEmpty(evidence.executor)) {
    errors.push("executor is required");
  }
  if (!["physical-at", "automated-accessibility-tree-protocol"].includes(evidence.executionMode)) {
    errors.push("executionMode must be physical-at or automated-accessibility-tree-protocol");
  }
  errors.push(...validateAssistiveTechnology(evidence.assistiveTechnology));
  errors.push(...validateArtifactHash(root, evidence.artifactHash));
  if (evidence.executionMode === "automated-accessibility-tree-protocol") {
    if (!isNonEmpty(evidence.limitations)) {
      errors.push("an automated run must state its limitations");
    }
    if (evidence.riskAcceptance?.required !== true) {
      errors.push("an automated run must carry riskAcceptance.required=true");
    }
  }
  if (evidence.executionMode === "physical-at") {
    if (!isNonEmpty(evidence.attestation?.reviewer)) {
      errors.push("a physical run must carry attestation.reviewer");
    }
    if (
      typeof evidence.attestation?.signedAt !== "string" ||
      Number.isNaN(Date.parse(evidence.attestation.signedAt))
    ) {
      errors.push("a physical run must carry a valid attestation.signedAt");
    }
  }
  if (evidence.riskAcceptance?.required === true) {
    for (const key of ["owner", "reason"]) {
      if (!isNonEmpty(evidence.riskAcceptance[key])) {
        errors.push(`riskAcceptance is missing ${key}`);
      }
    }
  }
  errors.push(...validateRows(evidence.journeys, JOURNEY_IDS, "journeys", root));
  errors.push(...validateRows(evidence.unhappyPaths, UNHAPPY_IDS, "unhappyPaths", root));

  if (!Array.isArray(evidence.findings)) {
    errors.push("findings must be an array");
  } else {
    for (const finding of evidence.findings) {
      if (finding?.severity === "P0" || finding?.severity === "P1") {
        errors.push(`${finding.id ?? "finding"}: open ${finding.severity} finding blocks release`);
      }
    }
  }
  const counts = evidence.severityCounts ?? {};
  if (counts.P0 !== 0 || counts.P1 !== 0) {
    errors.push("severityCounts.P0 and severityCounts.P1 must both be 0");
  }
  return errors;
}

/** The protocol document must describe every ID the gate requires. */
export function validateProtocolDocument(root = ROOT) {
  const protocolPath =
    root === ROOT ? PROTOCOL : join(root, "docs/accessibility/manual-pass-protocol.md");
  const source = readFileSync(protocolPath, "utf8");
  return [...JOURNEY_IDS, ...UNHAPPY_IDS]
    .filter((id) => !new RegExp(`\\b${id}\\b`).test(source))
    .map((id) => `protocol document is missing ${id}`);
}

/** Chooses the newest evidence file unless an explicit path is passed. */
export function latestEvidence(root = ROOT) {
  const evidenceDir = join(root, "docs/accessibility/evidence");
  const files = readdirSync(evidenceDir)
    .filter((name) => name.endsWith(".json"))
    .sort();
  if (files.length === 0) {
    throw new Error(`no evidence files under ${evidenceDir}`);
  }
  return join(evidenceDir, files[files.length - 1]);
}

export function runCheck(path = latestEvidence(), options = {}) {
  const errors = [
    ...validateProtocolDocument(),
    ...validateEvidence(readJson(path), ROOT, options),
  ];
  return { path, errors };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const { path, errors } = runCheck(process.argv[2]);
    if (errors.length > 0) {
      console.error(`Screen-reader protocol evidence failed (${path}):`);
      for (const error of errors) {
        console.error(`  - ${error}`);
      }
      process.exit(1);
    }
    console.log(`Screen-reader protocol evidence is complete and consistent: ${path}`);
  } catch (error) {
    console.error(error.message);
    process.exit(1);
  }
}
