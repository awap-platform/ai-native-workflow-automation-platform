#!/usr/bin/env node
// Prometheus metrics formatter and Pushgateway reporter for the backup and replication CronJobs.
// It exports only counts, durations and timestamps. Labels that could leak a URL, a credential or
// a tenant identifier are rejected before any text exposition is produced.

import { existsSync, readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const FORBIDDEN_LABEL_PATTERNS = [
  /[a-z][a-z0-9+.-]*:\/\//i,
  /password/i,
  /passwd/i,
  /secret/i,
  /token/i,
  /tenant[-_]?id/i,
  /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i,
];

const MODE_FIELDS = {
  backup: [
    "lastSuccessTimestampSeconds",
    "failed",
    "durationSeconds",
    "artifactsUploaded",
  ],
  replication: [
    "lastSuccessTimestampSeconds",
    "failed",
    "durationSeconds",
    "objectsMirrored",
    "bytesMirrored",
  ],
  restore: [
    "lastSuccessTimestampSeconds",
    "failed",
    "durationSeconds",
    "measuredRpoSeconds",
  ],
};

export class MetricValidationError extends Error {}

export function validateLabels(labels = {}) {
  if (labels === null || typeof labels !== "object" || Array.isArray(labels)) {
    throw new MetricValidationError("metric labels must be an object");
  }
  for (const [key, value] of Object.entries(labels)) {
    if (!/^[a-zA-Z_][a-zA-Z0-9_]*$/.test(key)) {
      throw new MetricValidationError(`invalid metric label name: ${key}`);
    }
    const text = String(value);
    if (
      FORBIDDEN_LABEL_PATTERNS.some(
        (pattern) => pattern.test(key) || pattern.test(text),
      )
    ) {
      throw new MetricValidationError(`metric label ${key} must not contain a URL, secret or tenant id`);
    }
    if (typeof value !== "string" || value.length === 0) {
      throw new MetricValidationError(`metric label ${key} must be a non-empty string`);
    }
  }
  return labels;
}

export function normalizeStatus(mode, status = {}) {
  if (!MODE_FIELDS[mode]) {
    throw new MetricValidationError(`unknown metrics mode: ${mode}`);
  }
  if (status === null || typeof status !== "object" || Array.isArray(status)) {
    throw new MetricValidationError("metric status must be an object");
  }
  if (
    mode === "restore" &&
    (!Object.prototype.hasOwnProperty.call(status, "measuredRpoSeconds") ||
      status.measuredRpoSeconds === null ||
      status.measuredRpoSeconds === "")
  ) {
    throw new MetricValidationError(
      "restore drill status requires measuredRpoSeconds (issue #661: a drill without an RPO measurement must not pass)",
    );
  }
  const normalized = {};
  for (const field of MODE_FIELDS[mode]) {
    const value = status[field] ?? 0;
    if (typeof value !== "number" || !Number.isFinite(value) || value < 0) {
      throw new MetricValidationError(`metric field ${field} must be a non-negative number`);
    }
    normalized[field] = value;
  }
  normalized.failed = normalized.failed === 0 ? 0 : 1;
  return normalized;
}

function renderLabels(labels) {
  const entries = Object.entries(labels);
  if (entries.length === 0) {
    return "";
  }
  const rendered = entries
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([key, value]) => `${key}="${String(value).replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`);
  return `{${rendered.join(",")}}`;
}

export function formatMetrics(mode, status = {}, labels = {}) {
  validateLabels(labels);
  const values = normalizeStatus(mode, status);
  const prefix =
    mode === "backup"
      ? "awap_backup"
      : mode === "replication"
        ? "awap_replication"
        : "awap_restore_drill";
  const labelText = renderLabels(labels);
  const lines = [];
  const add = (name, help, value) => {
    lines.push(`# HELP ${name} ${help}`);
    lines.push(`# TYPE ${name} gauge`);
    lines.push(`${name}${labelText} ${value}`);
  };
  add(
    `${prefix}_last_success_timestamp_seconds`,
    "Unix timestamp of the last successful run (0 when the last run did not succeed).",
    values.lastSuccessTimestampSeconds,
  );
  add(
    `${prefix}_last_run_failed`,
    "1 when the last run failed, 0 when it succeeded.",
    values.failed,
  );
  add(
    `${prefix}_last_run_duration_seconds`,
    "Duration in seconds of the last run.",
    values.durationSeconds,
  );
  if (mode === "backup") {
    add(
      "awap_backup_artifacts_uploaded",
      "Number of encrypted backup artifacts uploaded by the last run.",
      values.artifactsUploaded,
    );
  } else if (mode === "replication") {
    add(
      "awap_replication_objects_mirrored",
      "Number of source objects observed by the last replication run.",
      values.objectsMirrored,
    );
    add(
      "awap_replication_bytes_mirrored",
      "Number of source bytes observed by the last replication run.",
      values.bytesMirrored,
    );
  } else {
    add(
      "awap_restore_drill_measured_rpo_seconds",
      "Measured recovery point objective in seconds reported by the restore drill.",
      values.measuredRpoSeconds,
    );
  }
  return `${lines.join("\n")}\n`;
}

export async function pushMetrics({
  pushgatewayUrl,
  job,
  mode,
  status,
  labels = {},
  fetchImpl = fetch,
}) {
  if (!pushgatewayUrl) {
    throw new MetricValidationError("pushgateway URL is required");
  }
  if (!job || !/^[A-Za-z0-9_.-]+$/.test(job)) {
    throw new MetricValidationError("job name is required and must be a simple identifier");
  }
  const body = formatMetrics(mode, status, labels);
  const url = `${String(pushgatewayUrl).replace(/\/+$/, "")}/metrics/job/${encodeURIComponent(job)}`;
  const response = await fetchImpl(url, {
    method: "POST",
    headers: { "content-type": "text/plain; charset=utf-8" },
    body,
  });
  if (!response || !response.ok) {
    throw new Error(`pushgateway rejected metrics with HTTP ${response?.status ?? "unknown"}`);
  }
  return { url, body };
}

function failureStatus(mode) {
  return {
    lastSuccessTimestampSeconds: 0,
    failed: 1,
    durationSeconds: 0,
    ...(mode === "backup"
      ? { artifactsUploaded: 0 }
      : mode === "replication"
        ? { objectsMirrored: 0, bytesMirrored: 0 }
        : { measuredRpoSeconds: 0 }),
  };
}

function parseArgs(argv) {
  const options = { mode: "", statusFile: "", pushgateway: "", job: "", waitSeconds: 120 };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--mode") options.mode = argv[++index];
    else if (arg === "--status-file") options.statusFile = argv[++index];
    else if (arg === "--pushgateway") options.pushgateway = argv[++index];
    else if (arg === "--job") options.job = argv[++index];
    else if (arg === "--wait-seconds") options.waitSeconds = Number(argv[++index]);
    else throw new MetricValidationError(`unknown option: ${arg}`);
  }
  if (!options.mode || !MODE_FIELDS[options.mode]) {
    throw new MetricValidationError("--mode must be backup, replication or restore");
  }
  if (!options.statusFile) {
    throw new MetricValidationError("--status-file is required");
  }
  options.pushgateway = options.pushgateway || process.env.PUSHGATEWAY_URL || "";
  options.job = options.job || `awap-${options.mode}`;
  if (!Number.isFinite(options.waitSeconds) || options.waitSeconds < 0) {
    throw new MetricValidationError("--wait-seconds must be a non-negative number");
  }
  return options;
}

const sleep = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

export async function runCli(argv = process.argv.slice(2), env = process.env, deps = {}) {
  const options = parseArgs(argv);
  const waitSeconds = options.waitSeconds;
  const pollMs = deps.pollMs ?? 200;
  let waited = 0;
  while (!existsSync(options.statusFile) && waited < waitSeconds * 1000) {
    await sleep(pollMs);
    waited += pollMs;
  }
  let rawStatus = failureStatus(options.mode);
  if (existsSync(options.statusFile)) {
    try {
      rawStatus = JSON.parse(readFileSync(options.statusFile, "utf8"));
    } catch {
      rawStatus = failureStatus(options.mode);
    }
  }
  const status = normalizeStatus(options.mode, rawStatus);
  await pushMetrics({
    pushgatewayUrl: options.pushgateway,
    job: options.job,
    mode: options.mode,
    status,
    labels: {},
    fetchImpl: deps.fetchImpl ?? deps.fetch ?? fetch,
  });
  return { status, body: formatMetrics(options.mode, status) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  runCli()
    .then(({ status }) => {
      console.log(`metrics-reporter: pushed metrics failed=${status.failed}`);
    })
    .catch((error) => {
      console.error(`metrics-reporter: ${error.message}`);
      process.exitCode = 1;
    });
}
