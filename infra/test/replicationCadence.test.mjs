import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { parse } from "yaml";
import {
  parseCronIntervalSeconds,
  RPO_TARGET_SECONDS,
  validateReplicationCadence,
  worstCaseLagSeconds,
} from "../k8s/scripts/replication-cadence.mjs";

const MANIFEST = "infra/k8s/base/minio-replication-cronjob.yaml";

function job() {
  return parse(readFileSync(MANIFEST, "utf8"));
}

test("replicationCadence.test.mjs computes worst-case lag from the configured schedule below 900 seconds", () => {
  assert.equal(parseCronIntervalSeconds("*/5 * * * *"), 300);
  const manifest = job();
  assert.equal(manifest.spec.schedule, "*/5 * * * *");
  assert.equal(manifest.spec.concurrencyPolicy, "Forbid");
  assert.equal(manifest.spec.startingDeadlineSeconds, 60);
  assert.equal(manifest.spec.jobTemplate.spec.activeDeadlineSeconds, 240);
  assert.deepEqual(validateReplicationCadence(manifest), []);
  const worstCase = worstCaseLagSeconds({
    intervalSeconds: 300,
    startingDeadlineSeconds: 60,
    activeDeadlineSeconds: 240,
  });
  assert.equal(worstCase, 600);
  assert.ok(worstCase < RPO_TARGET_SECONDS);
});

test("replicationCadence.test.mjs fails when the interval is widened to 30 minutes or the schedule is malformed", () => {
  const widened = job();
  widened.spec.schedule = "*/30 * * * *";
  const widenedErrors = validateReplicationCadence(widened).join("\n");
  assert.match(widenedErrors, /worst-case replication lag 2100s must stay below the 900s RPO target/);

  const malformed = job();
  malformed.spec.schedule = "every 5 minutes";
  assert.match(validateReplicationCadence(malformed).join("\n"), /malformed replication schedule/);
  assert.throws(() => parseCronIntervalSeconds("*/0 * * * *"), /between 1 and 59/);
  assert.throws(() => parseCronIntervalSeconds("*/60 * * * *"), /between 1 and 59/);
  assert.throws(() => parseCronIntervalSeconds(null), /must be a string/);
});

test("replicationCadence.test.mjs fails when concurrency allows parallel runs or the timeout exceeds the interval", () => {
  const parallel = job();
  parallel.spec.concurrencyPolicy = "Allow";
  assert.match(validateReplicationCadence(parallel).join("\n"), /concurrencyPolicy must be Forbid/);

  const longRun = job();
  longRun.spec.jobTemplate.spec.activeDeadlineSeconds = 400;
  assert.match(
    validateReplicationCadence(longRun).join("\n"),
    /activeDeadlineSeconds 400 must be shorter than the 300s schedule interval/,
  );

  const equalRun = job();
  equalRun.spec.jobTemplate.spec.activeDeadlineSeconds = 300;
  assert.match(
    validateReplicationCadence(equalRun).join("\n"),
    /activeDeadlineSeconds 300 must be shorter than the 300s schedule interval/,
  );

  const badStart = job();
  badStart.spec.startingDeadlineSeconds = -1;
  assert.match(
    validateReplicationCadence(badStart).join("\n"),
    /startingDeadlineSeconds must be a non-negative integer/,
  );

  const badDeadline = job();
  badDeadline.spec.jobTemplate.spec.activeDeadlineSeconds = 0;
  assert.match(
    validateReplicationCadence(badDeadline).join("\n"),
    /activeDeadlineSeconds must be a positive integer/,
  );
});

test("replicationCadence.test.mjs bounds the run deadline, keeps Forbid and uses incremental mirror flags", () => {
  const manifest = job();
  const pod = manifest.spec.jobTemplate.spec.template.spec;
  const mirror = pod.containers.find((container) => container.name === "mirror");
  const script = mirror.command[mirror.command.length - 1];
  assert.match(script, /mc mirror --overwrite --watch=false/);
  assert.ok(manifest.spec.jobTemplate.spec.activeDeadlineSeconds <= 240);
  assert.equal(manifest.spec.concurrencyPolicy, "Forbid");
  assert.throws(
    () =>
      worstCaseLagSeconds({
        intervalSeconds: 300,
        startingDeadlineSeconds: 0,
        activeDeadlineSeconds: -1,
      }),
    /non-negative integer/,
  );
  assert.throws(
    () =>
      worstCaseLagSeconds({
        intervalSeconds: 0,
        startingDeadlineSeconds: 0,
        activeDeadlineSeconds: 0,
      }),
    /greater than zero/,
  );
});

test("replicationCadence.test.mjs documents the worst-case lag formula and measured lag evidence", () => {
  const runbook = readFileSync("docs/dr-runbook.md", "utf8");
  assert.match(runbook, /\*\/5 \* \* \* \*/);
  assert.match(runbook, /worst-case replication lag/i);
  assert.match(runbook, /300\s*\+\s*60\s*\+\s*240\s*=\s*600/);
  assert.match(runbook, /replicationObservedLagSeconds/);
  assert.match(runbook, /REPLICATION_OBSERVED_LAG_SECONDS/);
});
