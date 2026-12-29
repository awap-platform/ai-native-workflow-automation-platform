// Erasure window enforcement for backup and PITR restores (issue 655).
//
// Completed erasures write the minimum allowed restore point for a tenant. A backup or PITR target
// before that point would resurrect erased data, so the check refuses it unless an audited override
// records the decision together with a mandatory re-erasure follow-up. Missing metadata fails
// closed when erasure metadata is expected.

import { randomUUID } from "node:crypto";
import { existsSync, readFileSync, statSync } from "node:fs";
import { appendFileSync } from "node:fs";

export const UTC_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z$/;

export function parseUtcInstant(value, label = "timestamp") {
  if (typeof value !== "string" || !UTC_INSTANT.test(value)) {
    throw new Error(
      `${label} must be a UTC ISO-8601 instant ending in Z (got ${JSON.stringify(value)})`,
    );
  }
  const ms = Date.parse(value);
  if (!Number.isFinite(ms)) {
    throw new Error(`${label} is not a valid UTC instant: ${value}`);
  }
  return { value, ms };
}

export function resolveRestoreTimestamp({
  backupFile,
  explicitTimestamp,
  metadataFile,
  stat = statSync,
}) {
  if (explicitTimestamp !== undefined && explicitTimestamp !== null && explicitTimestamp !== "") {
    return parseUtcInstant(explicitTimestamp, "restoreTimestamp").value;
  }
  const sidecar = metadataFile || `${backupFile}.metadata.json`;
  if (existsSync(sidecar)) {
    let metadata;
    try {
      metadata = JSON.parse(readFileSync(sidecar, "utf8"));
    } catch (error) {
      throw new Error(`restore metadata ${sidecar} is not valid JSON (${error.message})`);
    }
    const raw = metadata?.restorePoint ?? metadata?.createdAt;
    if (!raw) {
      throw new Error(`restore metadata ${sidecar} has no restorePoint or createdAt`);
    }
    return parseUtcInstant(raw, "restorePoint").value;
  }
  const stats = stat(backupFile);
  const ms = stats?.mtimeMs ?? (stats?.mtime instanceof Date ? stats.mtime.getTime() : NaN);
  if (!Number.isFinite(ms)) {
    throw new Error(`cannot resolve a restore timestamp for ${backupFile}`);
  }
  return new Date(ms).toISOString();
}

export function parseErasureWindow(input, { tenantId = null, source = "erasure window" } = {}) {
  let parsed = input;
  if (typeof input === "string") {
    try {
      parsed = JSON.parse(input);
    } catch (error) {
      throw new Error(`${source} is not valid JSON (${error.message})`);
    }
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error(`${source} must be a JSON object`);
  }
  const declaredTenant = parsed.tenantId ?? null;
  if (tenantId && declaredTenant && declaredTenant !== tenantId) {
    throw new Error(
      `${source} tenant ${declaredTenant} does not match the requested tenant ${tenantId}`,
    );
  }
  const rawLatest = parsed.latestErasureAt ?? parsed.minimumRestorePoint ?? null;
  const latest =
    rawLatest === null || rawLatest === undefined
      ? null
      : parseUtcInstant(rawLatest, "latestErasureAt").value;
  return {
    tenantId: declaredTenant ?? tenantId ?? null,
    latestErasureAt: latest,
    expected: parsed.expected === true,
  };
}

export function loadErasureWindowFile(path, options = {}) {
  if (!path) {
    return null;
  }
  if (!existsSync(path)) {
    if (options.requireMetadata) {
      return { missing: true, tenantId: options.tenantId ?? null, latestErasureAt: null, expected: true };
    }
    throw new Error(`erasure window file ${path} does not exist`);
  }
  return parseErasureWindow(readFileSync(path, "utf8"), {
    tenantId: options.tenantId ?? null,
    source: path,
  });
}

export function assertOverrideFollowUp(decision) {
  if (decision?.overrideUsed) {
    if (!decision.followUpId || decision.reErasureRequired !== true) {
      throw new Error("override decision is missing the mandatory re-erasure follow-up");
    }
    if (!decision.override?.actor || !decision.override?.reason) {
      throw new Error("override decision is missing the actor or reason");
    }
  }
  return true;
}

export function checkRestoreWindow({
  restoreTimestamp,
  tenantId = null,
  erasureWindow = null,
  metadataExpected = false,
  allowOverride = false,
  overrideActor = null,
  overrideReason = null,
  auditWriter = null,
  now = () => new Date(),
}) {
  const restore = parseUtcInstant(restoreTimestamp, "restoreTimestamp");
  const expected = metadataExpected || erasureWindow?.expected === true;
  const latest =
    erasureWindow?.latestErasureAt === null || erasureWindow?.latestErasureAt === undefined
      ? null
      : parseUtcInstant(erasureWindow.latestErasureAt, "latestErasureAt");
  const base = {
    restoreTimestamp: restore.value,
    minimumRestorePoint: latest ? latest.value : null,
    overrideUsed: false,
    reErasureRequired: false,
    followUpId: null,
  };
  if (!latest) {
    return expected
      ? {
          ...base,
          allowed: false,
          reason: "ERASURE_METADATA_MISSING",
          message: "erasure metadata is required for this tenant but no completed erasure is recorded",
        }
      : { ...base, allowed: true, reason: "NO_ERASURE_RECORDS" };
  }
  if (restore.ms >= latest.ms) {
    return { ...base, allowed: true, reason: "AFTER_ERASURE_WINDOW" };
  }
  if (!allowOverride) {
    return {
      ...base,
      allowed: false,
      reason: "RESTORE_BEFORE_ERASURE",
      message: `restore point ${restore.value} is before the latest erasure ${latest.value}`,
    };
  }
  if (
    typeof overrideActor !== "string" ||
    overrideActor.trim() === "" ||
    typeof overrideReason !== "string" ||
    overrideReason.trim() === ""
  ) {
    return {
      ...base,
      allowed: false,
      reason: "INVALID_OVERRIDE",
      message: "an override requires a non-empty actor and reason",
    };
  }
  if (typeof auditWriter !== "function") {
    return {
      ...base,
      allowed: false,
      reason: "OVERRIDE_AUDIT_FAILED",
      message: "override requires an audit destination",
    };
  }
  const followUpId = randomUUID();
  const record = {
    tenantId,
    restoreTimestamp: restore.value,
    latestErasureAt: latest.value,
    actorId: overrideActor,
    reason: overrideReason,
    followUpId,
    reErasureStatus: "PENDING",
    recordedAt: now().toISOString(),
  };
  try {
    auditWriter(record);
  } catch (error) {
    return {
      ...base,
      allowed: false,
      reason: "OVERRIDE_AUDIT_FAILED",
      message: `could not write the override audit record (${error.message})`,
    };
  }
  const decision = {
    ...base,
    allowed: true,
    reason: "OVERRIDE_AUDITED",
    overrideUsed: true,
    reErasureRequired: true,
    followUpId,
    override: { actor: overrideActor, reason: overrideReason, reErasureStatus: "PENDING" },
  };
  assertOverrideFollowUp(decision);
  return decision;
}

export function appendOverrideAudit(file) {
  return (record) => {
    appendFileSync(file, `${JSON.stringify(record)}\n`, { encoding: "utf8", mode: 0o600 });
  };
}
