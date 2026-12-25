// Pure logic for restore drill timing, RTO threshold and evidence (issue 638).

export const DEFAULT_RTO_THRESHOLD_SECONDS = 14400;
export const DEFAULT_REPLICATION_RPO_SECONDS = 900;
export const DEFAULT_PRODUCTION_REFERENCE_BYTES = 100 * 1024 * 1024 * 1024;
export const DEFAULT_SAFETY_FACTOR = 2;
const UTC_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z$/;

function validUtc(value, label) {
  if (typeof value !== "string" || !UTC_INSTANT.test(value)) {
    throw new Error(`${label} must be a UTC ISO-8601 instant ending in Z (got ${JSON.stringify(value)})`);
  }
  const ms = Date.parse(value);
  if (!Number.isFinite(ms) || new Date(ms).toISOString().slice(0, 19) !== value.slice(0, 19)) {
    throw new Error(`${label} is not a valid UTC instant: ${value}`);
  }
  return ms;
}

export function startTimer(clock = () => Date.now()) {
  const startedAtMs = clock();
  if (!Number.isFinite(startedAtMs)) throw new Error("timer clock returned an invalid start time");
  return { startedAtMs, startedAtUtc: new Date(startedAtMs).toISOString() };
}

export function stopTimer(
  timer,
  { clock = () => Date.now(), readinessConfirmed, validationConfirmed },
) {
  if (readinessConfirmed !== true) {
    throw new Error("restore target readiness was not confirmed; refusing to report RTO");
  }
  if (validationConfirmed !== true) {
    throw new Error("Flyway validation was not confirmed; refusing to report RTO");
  }
  const endedAtMs = clock();
  if (!Number.isFinite(endedAtMs)) throw new Error("timer clock returned an invalid end time");
  const elapsedMs = endedAtMs - timer.startedAtMs;
  if (elapsedMs <= 0) {
    throw new Error(`restore duration must be positive (measured ${elapsedMs}ms)`);
  }
  return {
    startedAtUtc: timer.startedAtUtc,
    endedAtUtc: new Date(endedAtMs).toISOString(),
    elapsedMs,
    rtoSeconds: Math.max(1, Math.ceil(elapsedMs / 1000)),
  };
}

export function assertRtoThreshold(rtoSeconds, thresholdSeconds = DEFAULT_RTO_THRESHOLD_SECONDS) {
  if (!Number.isFinite(rtoSeconds) || rtoSeconds <= 0) {
    throw new Error(`measured RTO must be a positive number (got ${rtoSeconds})`);
  }
  if (!Number.isFinite(thresholdSeconds) || thresholdSeconds <= 0) {
    throw new Error(`RTO threshold must be a positive number (got ${thresholdSeconds})`);
  }
  if (rtoSeconds > thresholdSeconds) {
    throw new Error(
      `measured RTO ${rtoSeconds}s exceeds the ${thresholdSeconds}s (4 hour) target`,
    );
  }
  return true;
}

export function evidenceFileBase({ commit, runId, generatedAtUtc, prefix = "restore-rto" }) {
  if (typeof commit !== "string" || !/^[0-9a-f]{7,40}$/i.test(commit)) {
    throw new Error(`commit must be a 7-40 character hex sha (got ${JSON.stringify(commit)})`);
  }
  if (typeof runId !== "string" || !/^[A-Za-z0-9._-]+$/.test(runId)) {
    throw new Error(`run id must contain only letters, digits, dot, underscore or dash (got ${JSON.stringify(runId)})`);
  }
  const generatedMs = validUtc(generatedAtUtc, "generatedAtUtc");
  const stamp = new Date(generatedMs).toISOString().replace(/[-:]/g, "").replace(/\.\d{3}Z$/, "Z");
  return `${prefix}-${stamp}-${commit.slice(0, 12)}-run${runId}`;
}

export function buildRtoEvidence({
  rtoSeconds,
  thresholdSeconds = DEFAULT_RTO_THRESHOLD_SECONDS,
  fixtureSizeBytes,
  fixtureRowCount,
  commit,
  runId,
  generatedAtUtc,
  productionReferenceBytes = DEFAULT_PRODUCTION_REFERENCE_BYTES,
  safetyFactor = DEFAULT_SAFETY_FACTOR,
  replicationObservedLagSeconds,
  replicationRpoTargetSeconds = DEFAULT_REPLICATION_RPO_SECONDS,
}) {
  assertRtoThreshold(rtoSeconds, thresholdSeconds);
  if (replicationObservedLagSeconds !== undefined) {
    if (
      !Number.isInteger(replicationObservedLagSeconds) ||
      replicationObservedLagSeconds < 0
    ) {
      throw new Error("observed replication lag must be a non-negative integer");
    }
    if (
      !Number.isInteger(replicationRpoTargetSeconds) ||
      replicationRpoTargetSeconds <= 0
    ) {
      throw new Error("replication RPO target must be a positive integer");
    }
    if (replicationObservedLagSeconds > replicationRpoTargetSeconds) {
      throw new Error(
        `observed replication lag ${replicationObservedLagSeconds}s exceeds the ${replicationRpoTargetSeconds}s RPO target`,
      );
    }
  }
  if (!Number.isInteger(fixtureSizeBytes) || fixtureSizeBytes <= 0) {
    throw new Error("fixture size in bytes is required and must be a positive integer");
  }
  if (!Number.isInteger(fixtureRowCount) || fixtureRowCount < 0) {
    throw new Error("fixture row count must be a non-negative integer");
  }
  if (typeof commit !== "string" || !/^[0-9a-f]{7,40}$/i.test(commit)) {
    throw new Error("commit is required and must be a 7-40 character hex sha");
  }
  if (!Number.isInteger(productionReferenceBytes) || productionReferenceBytes <= 0) {
    throw new Error("production reference size must be a positive integer");
  }
  if (!Number.isFinite(safetyFactor) || safetyFactor <= 0) {
    throw new Error("safety factor must be a positive number");
  }
  validUtc(generatedAtUtc, "generatedAtUtc");
  const base = evidenceFileBase({ commit, runId, generatedAtUtc });
  return {
    schemaVersion: 1,
    kind: "restore-rto-drill",
    passed: true,
    rtoSeconds,
    thresholdSeconds,
    fixtureSizeBytes,
    fixtureRowCount,
    productionReferenceBytes,
    safetyFactor,
    projectedProductionRtoSeconds: Math.ceil(
      rtoSeconds * (productionReferenceBytes / fixtureSizeBytes) * safetyFactor,
    ),
    projectionMethodology:
      "Linear fixture-size ratio to the documented production reference size with a 2x safety factor; see docs/dr-runbook.md RTO measurement.",
    commit,
    runId,
    generatedAtUtc: new Date(validUtc(generatedAtUtc, "generatedAtUtc")).toISOString(),
    ...(replicationObservedLagSeconds !== undefined
      ? {
          replicationObservedLagSeconds,
          replicationRpoTargetSeconds,
        }
      : {}),
    fileBase: base,
  };
}

export function renderRtoMarkdown(evidence) {
  return `# Restore RTO drill evidence

- Result: **${evidence.passed ? "PASS" : "FAIL"}**
- Measured RTO: ${evidence.rtoSeconds}s (threshold ${evidence.thresholdSeconds}s / 4 hour target)
- Fixture size: ${evidence.fixtureSizeBytes} bytes; fixture row count: ${evidence.fixtureRowCount}
- Projected production RTO: ${evidence.projectedProductionRtoSeconds}s
${evidence.replicationObservedLagSeconds === undefined ? "" : `- Observed replication lag: ${evidence.replicationObservedLagSeconds}s (RPO target ${evidence.replicationRpoTargetSeconds}s)\n`}- Projection methodology: ${evidence.projectionMethodology}
- Commit: ${evidence.commit}
- Run id: ${evidence.runId}
- Generated: ${evidence.generatedAtUtc}

The timer starts before the throwaway restore target is prepared and stops after the restored
database passes readiness and Flyway validation. The fixture is a fixed test database, so the
production estimate is a linear byte-size projection with a safety factor and is not a claim
about production without the documented methodology. See docs/dr-runbook.md.
`;
}

export function writeEvidenceFiles(dir, base, json, markdown, fs) {
  let candidate = base;
  let attempt = 1;
  for (;;) {
    try {
      fs.writeFileSync(`${dir}/${candidate}.json`, `${JSON.stringify(json, null, 2)}\n`, { flag: "wx" });
      try {
        fs.writeFileSync(`${dir}/${candidate}.md`, markdown, { flag: "wx" });
      } catch (error) {
        fs.rmSync(`${dir}/${candidate}.json`, { force: true });
        throw error;
      }
      return candidate;
    } catch (error) {
      if (error?.code !== "EEXIST") throw error;
      attempt += 1;
      candidate = `${base}-${attempt}`;
    }
  }
}
