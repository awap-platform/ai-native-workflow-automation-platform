// Cadence validation for the MinIO replication CronJob (issue 644).

export const RPO_TARGET_SECONDS = 900;
export const REPLICATION_INTERVAL_SECONDS = 300;
export const REPLICATION_DEADLINE_SECONDS = 240;
export const REPLICATION_STARTING_DEADLINE_SECONDS = 60;

export function parseCronIntervalSeconds(expression) {
  if (typeof expression !== "string") {
    throw new Error("replication schedule must be a string");
  }
  const match = /^\*\/(\d+) \* \* \* \*$/.exec(expression.trim());
  if (!match) {
    throw new Error(`malformed replication schedule: ${expression}`);
  }
  const minutes = Number(match[1]);
  if (!Number.isInteger(minutes) || minutes < 1 || minutes > 59) {
    throw new Error(`replication interval must be between 1 and 59 minutes: ${expression}`);
  }
  return minutes * 60;
}

export function worstCaseLagSeconds({
  intervalSeconds,
  startingDeadlineSeconds,
  activeDeadlineSeconds,
}) {
  for (const [name, value] of [
    ["intervalSeconds", intervalSeconds],
    ["startingDeadlineSeconds", startingDeadlineSeconds],
    ["activeDeadlineSeconds", activeDeadlineSeconds],
  ]) {
    if (!Number.isInteger(value) || value < 0) {
      throw new Error(`${name} must be a non-negative integer`);
    }
  }
  if (intervalSeconds === 0) {
    throw new Error("intervalSeconds must be greater than zero");
  }
  return intervalSeconds + startingDeadlineSeconds + activeDeadlineSeconds;
}

export function validateReplicationCadence(job, options = {}) {
  const rpoTargetSeconds = options.rpoTargetSeconds ?? RPO_TARGET_SECONDS;
  const errors = [];
  const spec = job?.spec ?? {};
  let intervalSeconds;
  try {
    intervalSeconds = parseCronIntervalSeconds(spec.schedule);
  } catch (error) {
    errors.push(error.message);
  }
  if (spec.concurrencyPolicy !== "Forbid") {
    errors.push("replication concurrencyPolicy must be Forbid to prevent overlapping mirrors");
  }
  const startingDeadlineSeconds = spec.startingDeadlineSeconds;
  const activeDeadlineSeconds = spec.jobTemplate?.spec?.activeDeadlineSeconds;
  if (!Number.isInteger(startingDeadlineSeconds) || startingDeadlineSeconds < 0) {
    errors.push("startingDeadlineSeconds must be a non-negative integer");
  }
  if (!Number.isInteger(activeDeadlineSeconds) || activeDeadlineSeconds <= 0) {
    errors.push("jobTemplate.spec.activeDeadlineSeconds must be a positive integer");
  }
  if (intervalSeconds !== undefined) {
    if (
      Number.isInteger(activeDeadlineSeconds) &&
      activeDeadlineSeconds >= intervalSeconds
    ) {
      errors.push(
        `activeDeadlineSeconds ${activeDeadlineSeconds} must be shorter than the ${intervalSeconds}s schedule interval`,
      );
    }
    if (
      Number.isInteger(startingDeadlineSeconds) &&
      startingDeadlineSeconds >= intervalSeconds
    ) {
      errors.push("startingDeadlineSeconds must be shorter than the schedule interval");
    }
    if (
      Number.isInteger(activeDeadlineSeconds) &&
      activeDeadlineSeconds > 0 &&
      Number.isInteger(startingDeadlineSeconds) &&
      startingDeadlineSeconds >= 0
    ) {
      const worstCase = worstCaseLagSeconds({
        intervalSeconds,
        startingDeadlineSeconds,
        activeDeadlineSeconds,
      });
      if (worstCase >= rpoTargetSeconds) {
        errors.push(
          `worst-case replication lag ${worstCase}s must stay below the ${rpoTargetSeconds}s RPO target`,
        );
      }
    }
  }
  return errors;
}
