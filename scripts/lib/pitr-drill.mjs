// Pure logic for the PITR RPO measurement drill (issue 637). The shell wrapper performs the
// Docker work; this module owns timestamp validation, base-backup selection, archive-window and
// canary boundary assertions, threshold checks and reproducible evidence naming/content.

export const DEFAULT_RPO_THRESHOLD_SECONDS = 900;
const UTC_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z$/;

export function parseUtcInstant(value, label = "timestamp") {
  if (typeof value !== "string" || !UTC_INSTANT.test(value)) {
    throw new Error(`${label} must be a UTC ISO-8601 instant ending in Z (got ${JSON.stringify(value)})`);
  }
  const ms = Date.parse(value);
  if (!Number.isFinite(ms)) {
    throw new Error(`${label} is not a valid instant: ${value}`);
  }
  if (new Date(ms).toISOString().slice(0, 19) !== value.slice(0, 19)) {
    throw new Error(`${label} is not a valid calendar instant: ${value}`);
  }
  return ms;
}

export function selectBaseBackup(backups, targetIso, now = new Date()) {
  const targetMs = parseUtcInstant(targetIso, "target timestamp");
  if (targetMs > now.getTime()) {
    throw new Error(`target timestamp ${targetIso} is in the future`);
  }
  if (!Array.isArray(backups) || backups.length === 0) {
    throw new Error("no base backups are available for the target timestamp");
  }
  const parsed = backups
    .map((backup) => ({
      ...backup,
      takenAtMs: parseUtcInstant(backup.takenAt, `base backup ${backup.name} timestamp`),
    }))
    .sort((a, b) => a.takenAtMs - b.takenAtMs);
  const eligible = parsed.filter((backup) => backup.takenAtMs <= targetMs);
  if (eligible.length === 0) {
    throw new Error(
      `target timestamp ${targetIso} is older than the oldest retained base backup (${parsed[0].name} at ${parsed[0].takenAt})`,
    );
  }
  return eligible[eligible.length - 1];
}

export function validateWalRange(targetIso, walStartIso, walEndIso) {
  const target = parseUtcInstant(targetIso, "target timestamp");
  const start = parseUtcInstant(walStartIso, "WAL archive start");
  const end = parseUtcInstant(walEndIso, "WAL archive end");
  if (end < start) {
    throw new Error(`WAL archive range is invalid: end ${walEndIso} precedes start ${walStartIso}`);
  }
  if (target < start) {
    throw new Error(`target timestamp ${targetIso} is outside the retained WAL window (before ${walStartIso})`);
  }
  if (target > end) {
    throw new Error(`target timestamp ${targetIso} is outside the retained WAL window (after ${walEndIso})`);
  }
  return true;
}

export function measureRpoSeconds(lastRestoredRowIso, targetIso) {
  const lastRow = parseUtcInstant(lastRestoredRowIso, "last restored canary row timestamp");
  const target = parseUtcInstant(targetIso, "target timestamp");
  const lostSeconds = (target - lastRow) / 1000;
  if (lostSeconds < 0) {
    throw new Error(`restored canary row ${lastRestoredRowIso} is after the target ${targetIso}`);
  }
  return lostSeconds;
}

export function assertRpoThreshold(measuredRpoSeconds, thresholdSeconds = DEFAULT_RPO_THRESHOLD_SECONDS) {
  if (!Number.isFinite(measuredRpoSeconds) || measuredRpoSeconds < 0) {
    throw new Error(`measured RPO must be a non-negative number (got ${measuredRpoSeconds})`);
  }
  if (!Number.isFinite(thresholdSeconds) || thresholdSeconds <= 0) {
    throw new Error(`RPO threshold must be a positive number (got ${thresholdSeconds})`);
  }
  if (measuredRpoSeconds > thresholdSeconds) {
    throw new Error(
      `measured RPO ${measuredRpoSeconds}s exceeds the ${thresholdSeconds}s threshold (15 minute target)`,
    );
  }
  return true;
}

export function evaluatePitrCanary({
  seededBefore,
  seededAfter,
  restoredBefore,
  restoredAfter,
  lastRestoredRowIso,
  targetIso,
  maxRpoSeconds = DEFAULT_RPO_THRESHOLD_SECONDS,
}) {
  if (!Number.isInteger(seededBefore) || seededBefore < 1) {
    throw new Error("seeding failed: at least one canary row before the target must be seeded");
  }
  if (!Number.isInteger(seededAfter) || seededAfter < 1) {
    throw new Error("seeding failed: at least one canary row after the target must be seeded");
  }
  if (!Number.isInteger(restoredAfter)) {
    throw new Error("restored rows after the target count is required");
  }
  if (restoredAfter > 0) {
    throw new Error(`restore unexpectedly contains ${restoredAfter} canary row(s) after the target`);
  }
  if (!Number.isInteger(restoredBefore) || restoredBefore < 1) {
    throw new Error("restore contains no canary rows before the target");
  }
  if (restoredBefore > seededBefore) {
    throw new Error("restored before-target row count exceeds the seeded before-target rows");
  }
  const measuredRpoSeconds = measureRpoSeconds(lastRestoredRowIso, targetIso);
  assertRpoThreshold(measuredRpoSeconds, maxRpoSeconds);
  return {
    measuredRpoSeconds,
    lastRestoredRowUtc: new Date(parseUtcInstant(lastRestoredRowIso)).toISOString(),
    targetUtc: new Date(parseUtcInstant(targetIso)).toISOString(),
    restoredBefore,
    restoredAfter,
    passed: true,
  };
}

export function evidenceFileBase({ commit, runId, generatedAtUtc, prefix = "pitr-rpo" }) {
  if (typeof commit !== "string" || !/^[0-9a-f]{7,40}$/i.test(commit)) {
    throw new Error(`commit must be a 7-40 character hex sha (got ${JSON.stringify(commit)})`);
  }
  if (typeof runId !== "string" || !/^[A-Za-z0-9._-]+$/.test(runId)) {
    throw new Error(`run id must contain only letters, digits, dot, underscore or dash (got ${JSON.stringify(runId)})`);
  }
  const generatedMs = parseUtcInstant(generatedAtUtc, "generatedAtUtc");
  const stamp = new Date(generatedMs).toISOString().replace(/[-:]/g, "").replace(/\.\d{3}Z$/, "Z");
  return `${prefix}-${stamp}-${commit.slice(0, 12)}-run${runId}`;
}

export function buildRpoEvidence({
  targetUtc,
  measuredRpoSeconds,
  thresholdSeconds = DEFAULT_RPO_THRESHOLD_SECONDS,
  lastRestoredRowUtc,
  commit,
  runId,
  generatedAtUtc,
  baseBackup,
  walSegmentCount,
  seededBefore,
  seededAfter,
  restoredBefore,
  restoredAfter,
}) {
  if (!Number.isFinite(measuredRpoSeconds) || measuredRpoSeconds < 0) {
    throw new Error(`measuredRpoSeconds must be a non-negative number (got ${measuredRpoSeconds})`);
  }
  assertRpoThreshold(measuredRpoSeconds, thresholdSeconds);
  if (typeof baseBackup !== "string" || baseBackup.length === 0) {
    throw new Error("baseBackup is required in the RPO evidence");
  }
  if (!Number.isInteger(walSegmentCount) || walSegmentCount < 0) {
    throw new Error("walSegmentCount must be a non-negative integer");
  }
  const target = parseUtcInstant(targetUtc, "targetUtc");
  const lastRow = parseUtcInstant(lastRestoredRowUtc, "lastRestoredRowUtc");
  parseUtcInstant(generatedAtUtc, "generatedAtUtc");
  const fileBase = evidenceFileBase({ commit, runId, generatedAtUtc });
  return {
    schemaVersion: 1,
    kind: "pitr-rpo-drill",
    passed: true,
    targetUtc: new Date(target).toISOString(),
    measuredRpoSeconds,
    thresholdSeconds,
    lastRestoredRowUtc: new Date(lastRow).toISOString(),
    baseBackup,
    walSegmentCount,
    seededBefore,
    seededAfter,
    restoredBefore,
    restoredAfter,
    commit,
    runId,
    generatedAtUtc: new Date(parseUtcInstant(generatedAtUtc)).toISOString(),
    fileBase,
  };
}

export function renderRpoMarkdown(evidence) {
  return `# PITR RPO drill evidence

- Result: **${evidence.passed ? "PASS" : "FAIL"}**
- Target UTC: ${evidence.targetUtc}
- Measured RPO: ${evidence.measuredRpoSeconds}s (threshold ${evidence.thresholdSeconds}s)
- Last restored canary row UTC: ${evidence.lastRestoredRowUtc}
- Base backup: ${evidence.baseBackup}
- WAL segments archived: ${evidence.walSegmentCount}
- Canary rows: seeded before/after ${evidence.seededBefore}/${evidence.seededAfter}; restored before/after ${evidence.restoredBefore}/${evidence.restoredAfter}
- Commit: ${evidence.commit}
- Run id: ${evidence.runId}
- Generated: ${evidence.generatedAtUtc}

## Procedure

The drill seeds timestamped canary rows, archives WAL to the durable prefix, restores the latest
base backup plus WAL to the chosen UTC target timestamp in a throwaway PostgreSQL container, and
asserts rows before the target exist while rows after the target do not. The measured loss is the
difference between the target timestamp and the latest restored canary row, and fails above 900
seconds (15 minute RPO). See docs/dr-runbook.md.
`;
}
