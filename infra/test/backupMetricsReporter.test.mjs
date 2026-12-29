import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { parse } from "yaml";
import {
  MetricValidationError,
  formatMetrics,
  normalizeStatus,
  pushMetrics,
  runCli,
  validateLabels,
} from "../k8s/base/backup-metrics-reporter.mjs";

const CATALOG = JSON.parse(readFileSync("infra/grafana/metric-catalog.json", "utf8"));
const CATALOG_NAMES = new Set(CATALOG.metrics.map((entry) => entry.name));

function fakeFetch(response = { ok: true, status: 200 }) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    return response;
  };
  return { calls, fetchImpl };
}

test("metricsExporterTest emits last success, duration and object counts without secret labels", () => {
  const text = formatMetrics("replication", {
    lastSuccessTimestampSeconds: 1700000000,
    failed: 0,
    durationSeconds: 42,
    objectsMirrored: 7,
    bytesMirrored: 2048,
  });
  assert.match(text, /^awap_replication_last_success_timestamp_seconds 1700000000$/m);
  assert.match(text, /^awap_replication_last_run_failed 0$/m);
  assert.match(text, /^awap_replication_last_run_duration_seconds 42$/m);
  assert.match(text, /^awap_replication_objects_mirrored 7$/m);
  assert.match(text, /^awap_replication_bytes_mirrored 2048$/m);
  assert.doesNotMatch(text, /tenant|url=|password|secret/i);

  const backup = formatMetrics("backup", {
    lastSuccessTimestampSeconds: 1700000001,
    failed: 1,
    durationSeconds: 3,
    artifactsUploaded: 0,
  });
  assert.match(backup, /^awap_backup_last_run_failed 1$/m);
  assert.match(backup, /^awap_backup_artifacts_uploaded 0$/m);

  for (const line of text.trim().split("\n").filter((entry) => !entry.startsWith("#"))) {
    assert.ok(CATALOG_NAMES.has(line.split(" ")[0]), `metric ${line} must be catalogued`);
  }
});

test("metricsExporterTest fails when a label contains a URL, password or tenant id", () => {
  for (const labels of [
    { target: "http://minio:9000/awap" },
    { note: "password=abc" },
    { tenantId: "tenant-123" },
    { id: "123e4567-e89b-12d3-a456-426614174000" },
    { "bad-label": "x" },
    { empty: "" },
  ]) {
    assert.throws(() => validateLabels(labels), MetricValidationError);
    assert.throws(
      () =>
        formatMetrics(
          "backup",
          { lastSuccessTimestampSeconds: 1, failed: 0, durationSeconds: 1, artifactsUploaded: 1 },
          labels,
        ),
      MetricValidationError,
    );
  }
});

test("metricsExporterTest handles a failed mirror command and still emits a failure status", async () => {
  const dir = mkdtempSync(join(tmpdir(), "metrics-reporter-"));
  try {
    const statusFile = join(dir, "missing-status.json");
    const { calls, fetchImpl } = fakeFetch();
    const missing = await runCli(
      [
        "--mode",
        "replication",
        "--status-file",
        statusFile,
        "--pushgateway",
        "http://pushgateway:9091",
        "--job",
        "awap-minio-replication",
        "--wait-seconds",
        "0",
      ],
      {},
      { fetchImpl },
    );
    assert.equal(missing.status.failed, 1);
    assert.match(missing.body, /awap_replication_last_run_failed 1/);
    assert.match(missing.body, /awap_replication_last_success_timestamp_seconds 0/);
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, "http://pushgateway:9091/metrics/job/awap-minio-replication");
    assert.match(calls[0].init.body, /awap_replication_last_run_failed 1/);

    const failedFile = join(dir, "failed-status.json");
    writeFileSync(
      failedFile,
      JSON.stringify({
        failed: 1,
        durationSeconds: 12,
        lastSuccessTimestampSeconds: 0,
        objectsMirrored: 3,
        bytesMirrored: 99,
      }),
    );
    const failed = await runCli(
      [
        "--mode",
        "replication",
        "--status-file",
        failedFile,
        "--pushgateway",
        "http://pushgateway:9091",
        "--wait-seconds",
        "0",
      ],
      {},
      { fetchImpl },
    );
    assert.equal(failed.status.failed, 1);
    assert.match(failed.body, /awap_replication_objects_mirrored 3/);
    assert.match(failed.body, /awap_replication_bytes_mirrored 99/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("metricsExporterTest validates status values and reports pushgateway failures", async () => {
  assert.throws(() => normalizeStatus("unknown", {}), MetricValidationError);
  assert.throws(
    () => normalizeStatus("backup", { failed: 0, durationSeconds: -1 }),
    MetricValidationError,
  );
  assert.throws(
    () => normalizeStatus("backup", { failed: 0, durationSeconds: "1" }),
    MetricValidationError,
  );
  const rejected = fakeFetch({ ok: false, status: 503 });
  await assert.rejects(
    () =>
      pushMetrics({
        pushgatewayUrl: "http://pushgateway:9091",
        job: "awap-backup",
        mode: "backup",
        status: { lastSuccessTimestampSeconds: 1, failed: 0, durationSeconds: 1, artifactsUploaded: 1 },
        fetchImpl: rejected.fetchImpl,
      }),
    /HTTP 503/,
  );
  await assert.rejects(
    () =>
      pushMetrics({
        pushgatewayUrl: "",
        job: "awap-backup",
        mode: "backup",
        status: {},
      }),
    /pushgateway URL/,
  );
  await assert.rejects(
    () =>
      pushMetrics({
        pushgatewayUrl: "http://pushgateway:9091",
        job: "bad job/name",
        mode: "backup",
        status: {},
      }),
    /job name/,
  );
});

test("metricsExporterTest asserts both CronJobs mount the reporter, push status and document metrics", () => {
  const backup = parse(readFileSync("infra/k8s/base/pg-backup-cronjob.yaml", "utf8"));
  const replication = parse(readFileSync("infra/k8s/base/minio-replication-cronjob.yaml", "utf8"));
  for (const [job, mode, jobName] of [
    [backup, "backup", "awap-pg-backup"],
    [replication, "replication", "awap-minio-replication"],
  ]) {
    const pod = job.spec.jobTemplate.spec.template.spec;
    const reporter = pod.containers.find((container) => container.name === "metrics-reporter");
    assert.ok(reporter, `${job.metadata.name} needs a metrics-reporter sidecar`);
    const script = reporter.command[reporter.command.length - 1];
    assert.match(script, new RegExp(`--mode ${mode}`));
    assert.match(script, new RegExp(`--job ${jobName}`));
    assert.match(script, /--pushgateway "\$\{PUSHGATEWAY_URL\}"/);
    assert.ok((reporter.volumeMounts ?? []).some((mount) => mount.mountPath === "/app"));
    assert.ok(pod.volumes.some((volume) => volume.name === "reporter"));
    assert.ok(pod.volumes.some((volume) => volume.name === "status"));
  }
  const backupUpload = backup.spec.jobTemplate.spec.template.spec.containers.find(
    (container) => container.name === "upload",
  );
  assert.match(backupUpload.command.at(-1), /backup-status\.json/);
  const replicationMirror = replication.spec.jobTemplate.spec.template.spec.containers.find(
    (container) => container.name === "mirror",
  );
  const mirrorScript = replicationMirror.command.at(-1);
  assert.match(mirrorScript, /replication-status\.json/);
  assert.match(mirrorScript, /objectsMirrored/);
  assert.match(mirrorScript, /bytesMirrored/);
  assert.match(mirrorScript, /trap write_status EXIT/);

  const kustomization = readFileSync("infra/k8s/base/kustomization.yaml", "utf8");
  assert.match(kustomization, /backup-metrics-reporter\.mjs/);
  assert.match(kustomization, /prometheus-pushgateway\.yaml/);
  const pushgateway = readFileSync("infra/k8s/base/prometheus-pushgateway.yaml", "utf8");
  assert.match(pushgateway, /name: prometheus-pushgateway/);
  assert.match(pushgateway, /containerPort: 9091/);
  const prometheus = readFileSync("infra/prometheus/prometheus.yml", "utf8");
  assert.match(prometheus, /job_name: awap-pushgateway/);
  assert.match(prometheus, /targets: \["prometheus-pushgateway:9091"\]/);
  const prod = readFileSync("infra/k8s/overlays/prod/prometheus.prod.yml", "utf8");
  assert.match(prod, /job_name: awap-pushgateway/);

  const rules = readFileSync("infra/prometheus/alert-rules.yml", "utf8");
  for (const alert of [
    "AwapBackupJobFailed",
    "AwapBackupMissing",
    "AwapBackupMetricsMissing",
    "AwapReplicationJobFailed",
    "AwapReplicationLagHigh",
    "AwapReplicationSuccessMissing",
    "AwapReplicationRunSlow",
  ]) {
    assert.match(rules, new RegExp(`- alert: ${alert}`));
  }
  const operations = readFileSync("docs/operations-runbook.md", "utf8");
  assert.match(operations, /## O41 Backup and replication alerts/);
  assert.match(operations, /kubectl -n awap create job --from=cronjob\/awap-pg-backup/);
});


test("restoreMetricsTest exports restore drill outcome, timestamp and measured RPO", () => {
  const text = formatMetrics("restore", {
    lastSuccessTimestampSeconds: 1700000100,
    failed: 0,
    durationSeconds: 120,
    measuredRpoSeconds: 300,
  });
  assert.match(text, /^awap_restore_drill_last_success_timestamp_seconds 1700000100$/m);
  assert.match(text, /^awap_restore_drill_last_run_failed 0$/m);
  assert.match(text, /^awap_restore_drill_last_run_duration_seconds 120$/m);
  assert.match(text, /^awap_restore_drill_measured_rpo_seconds 300$/m);
  for (const line of text.trim().split("\n").filter((entry) => !entry.startsWith("#"))) {
    const name = line.split(" ")[0];
    assert.ok(CATALOG_NAMES.has(name), `restore metric ${name} must be catalogued`);
  }
});

test("restoreMetricsTest refuses a successful drill status without an RPO measurement", async () => {
  assert.throws(
    () => normalizeStatus("restore", { lastSuccessTimestampSeconds: 1, failed: 0, durationSeconds: 10 }),
    /measuredRpoSeconds/,
  );
  assert.throws(
    () =>
      normalizeStatus("restore", {
        lastSuccessTimestampSeconds: 1,
        failed: 0,
        durationSeconds: 10,
        measuredRpoSeconds: null,
      }),
    /measuredRpoSeconds/,
  );
  const dir = mkdtempSync(join(tmpdir(), "restore-metrics-"));
  try {
    const statusFile = join(dir, "restore-status.json");
    writeFileSync(
      statusFile,
      JSON.stringify({ lastSuccessTimestampSeconds: 1, failed: 0, durationSeconds: 10 }),
    );
    const { calls, fetchImpl } = fakeFetch();
    await assert.rejects(
      () =>
        runCli(
          [
            "--mode",
            "restore",
            "--status-file",
            statusFile,
            "--pushgateway",
            "http://pushgateway:9091",
            "--job",
            "awap-restore-drill",
            "--wait-seconds",
            "0",
          ],
          {},
          { fetchImpl },
        ),
      /measuredRpoSeconds/,
    );
    assert.equal(calls.length, 0, "an unmeasured drill must not push a success status");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("restoreMetricsTest pushes a valid restore drill status and fails closed when the file is missing", async () => {
  const dir = mkdtempSync(join(tmpdir(), "restore-metrics-"));
  try {
    const statusFile = join(dir, "restore-status.json");
    writeFileSync(
      statusFile,
      JSON.stringify({
        lastSuccessTimestampSeconds: 1700000200,
        failed: 0,
        durationSeconds: 240,
        measuredRpoSeconds: 900,
      }),
    );
    const { calls, fetchImpl } = fakeFetch();
    const valid = await runCli(
      [
        "--mode",
        "restore",
        "--status-file",
        statusFile,
        "--pushgateway",
        "http://pushgateway:9091",
        "--job",
        "awap-restore-drill",
        "--wait-seconds",
        "0",
      ],
      {},
      { fetchImpl },
    );
    assert.equal(valid.status.failed, 0);
    assert.equal(valid.status.measuredRpoSeconds, 900);
    assert.match(valid.body, /awap_restore_drill_measured_rpo_seconds 900/);
    assert.equal(calls[0].url, "http://pushgateway:9091/metrics/job/awap-restore-drill");

    const missing = await runCli(
      [
        "--mode",
        "restore",
        "--status-file",
        join(dir, "missing.json"),
        "--pushgateway",
        "http://pushgateway:9091",
        "--job",
        "awap-restore-drill",
        "--wait-seconds",
        "0",
      ],
      {},
      { fetchImpl },
    );
    assert.equal(missing.status.failed, 1);
    assert.match(missing.body, /awap_restore_drill_last_run_failed 1/);
    assert.match(missing.body, /awap_restore_drill_measured_rpo_seconds 0/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
