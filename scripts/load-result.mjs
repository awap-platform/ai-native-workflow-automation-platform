#!/usr/bin/env node
// Capacity result parser, threshold gate and summary renderer (issue #747).
//
// Usage:
//   node scripts/load-result.mjs --result docs/benchmarks/2027-01-02-baseline.json \
//     [--step-summary "$GITHUB_STEP_SUMMARY"] [--json]
//
// Exit codes: 0 valid and within thresholds, 1 validation/threshold failure, 2 usage error.
import { readFile, writeFile, appendFile } from "node:fs/promises";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const SCENARIOS = ["baseline", "peak", "overload"];

export const REQUIRED_SERVICES = ["backend", "frontend", "postgres", "redis", "kafka", "aiLayer"];

export const THRESHOLDS = {
  baseline: { p95Ms: 500, maxErrorRate: 0.01, minThroughputRps: 300 },
  peak: { p95Ms: 2000, maxErrorRate: 0.02, minThroughputRps: 1000 },
  overload: { p95Ms: 5000, maxErrorRate: 0.5, minThroughputRps: 1000 },
};

const finite = (value) => typeof value === "number" && Number.isFinite(value);

export function parseLoadResult(input) {
  let result = input;
  if (typeof input === "string") {
    try {
      result = JSON.parse(input);
    } catch (error) {
      throw new Error(`load result is not valid JSON: ${error.message}`);
    }
  }
  if (!result || typeof result !== "object" || Array.isArray(result)) {
    throw new Error("load result must be a JSON object");
  }
  if (result.schemaVersion !== 1) {
    throw new Error(`unsupported schemaVersion: ${result.schemaVersion}`);
  }
  if (!SCENARIOS.includes(result.scenario)) {
    throw new Error(`missing or unknown scenario: ${result.scenario}`);
  }
  if (!result.config || !Number.isInteger(result.config.concurrency) || result.config.concurrency < 1) {
    throw new Error("config.concurrency must be a positive integer");
  }
  if (
    !Number.isInteger(result.config.durationSeconds) ||
    result.config.durationSeconds < 1 ||
    typeof result.config.baseUrl !== "string" ||
    result.config.baseUrl.length === 0
  ) {
    throw new Error("config.durationSeconds and config.baseUrl are required");
  }
  if (
    result.config.warmupSeconds !== undefined &&
    (!Number.isInteger(result.config.warmupSeconds) || result.config.warmupSeconds < 0)
  ) {
    throw new Error("config.warmupSeconds must be a non-negative integer");
  }
  if (!Number.isInteger(result.totalRequests) || result.totalRequests < 0) {
    throw new Error("totalRequests must be a non-negative integer");
  }
  if (!finite(result.throughputRps) || result.throughputRps < 0) {
    throw new Error("throughputRps must be a finite non-negative number");
  }
  if (result.totalRequests > 0 && result.throughputRps === 0) {
    throw new Error("throughputRps is zero with non-zero requests");
  }
  if (!result.latencyMs || typeof result.latencyMs !== "object") {
    throw new Error("latencyMs percentiles are required");
  }
  for (const key of ["p50", "p95", "p99", "max"]) {
    if (!finite(result.latencyMs[key]) || result.latencyMs[key] < 0) {
      throw new Error(`latencyMs.${key} must be a finite non-negative number`);
    }
  }
  if (
    result.latencyMs.p50 > result.latencyMs.p95 ||
    result.latencyMs.p95 > result.latencyMs.p99 ||
    result.latencyMs.p99 > result.latencyMs.max
  ) {
    throw new Error("latency percentiles must be ordered p50 <= p95 <= p99 <= max");
  }
  if (!finite(result.errorRate) || result.errorRate < 0 || result.errorRate > 1) {
    throw new Error("errorRate must be between 0 and 1");
  }
  if (!result.statusCounts || typeof result.statusCounts !== "object") {
    throw new Error("statusCounts is required");
  }
  const counted = Object.values(result.statusCounts).reduce((sum, value) => sum + value, 0);
  if (!Number.isInteger(counted) || counted !== result.totalRequests) {
    throw new Error(
      `statusCounts must cover every request: counted ${counted}, total ${result.totalRequests}`,
    );
  }
  const services = result.resources?.services;
  if (!services || typeof services !== "object") {
    throw new Error("resources.services is required");
  }
  for (const service of REQUIRED_SERVICES) {
    const metrics = services[service];
    if (
      !metrics ||
      !finite(metrics.cpuPercent) ||
      metrics.cpuPercent < 0 ||
      !finite(metrics.memoryBytes) ||
      metrics.memoryBytes <= 0 ||
      !Number.isInteger(metrics.samples) ||
      metrics.samples < 1
    ) {
      throw new Error(`missing resource metrics for ${service}`);
    }
  }
  const connections = result.resources.databaseConnections;
  if (
    !connections ||
    !Number.isInteger(connections.total) ||
    connections.total < 1 ||
    !Number.isInteger(connections.active) ||
    !Number.isInteger(connections.idle)
  ) {
    throw new Error("database connection sample is missing");
  }
  if (result.scenario === "overload") {
    const overload = result.overload;
    if (!overload || typeof overload !== "object") {
      throw new Error("overload result section is required for the overload scenario");
    }
    if (!Number.isInteger(overload.throttleResponses) || overload.throttleResponses < 1) {
      throw new Error("overload scenario must observe at least one 429/503 response");
    }
    if (
      !Number.isInteger(overload.typedThrottleResponses) ||
      overload.typedThrottleResponses < 1 ||
      overload.allThrottleResponsesTyped !== true
    ) {
      throw new Error("overload throttle responses must be typed 429/503 errors");
    }
    if (!Number.isInteger(overload.serverErrors) || overload.serverErrors !== 0) {
      throw new Error("overload scenario must not produce unexpected 5xx errors");
    }
    if (overload.readinessAfter !== "200 UP") {
      throw new Error(`readiness after overload must be 200 UP, got ${overload.readinessAfter}`);
    }
    if (overload.dataIntegrity !== true) {
      throw new Error("overload scenario must preserve data integrity");
    }
  }
  return result;
}

function violation(metric, actual, limit, comparison) {
  return {
    metric,
    actual,
    limit,
    message: `${metric} regression: actual ${actual}, limit ${limit} (${comparison})`,
  };
}

export function evaluateThresholds(result, thresholds = THRESHOLDS[result.scenario]) {
  if (!thresholds || typeof thresholds !== "object") {
    throw new Error(`no thresholds defined for scenario ${result.scenario}`);
  }
  const violations = [];
  if (result.latencyMs.p95 > thresholds.p95Ms) {
    violations.push(violation("latencyMs.p95", result.latencyMs.p95, thresholds.p95Ms, "<="));
  }
  if (result.errorRate > thresholds.maxErrorRate) {
    violations.push(violation("errorRate", result.errorRate, thresholds.maxErrorRate, "<="));
  }
  if (result.throughputRps < thresholds.minThroughputRps) {
    violations.push(
      violation("throughputRps", result.throughputRps, thresholds.minThroughputRps, ">="),
    );
  }
  if (result.scenario === "overload") {
    if (result.overload.typedThrottleResponses < 1) {
      violations.push(violation("overload.typedThrottleResponses", 0, 1, ">="));
    }
    if (result.overload.serverErrors !== 0) {
      violations.push(violation("overload.serverErrors", result.overload.serverErrors, 0, "=="));
    }
    if (result.overload.readinessAfter !== "200 UP") {
      violations.push(
        violation("overload.readinessAfter", result.overload.readinessAfter, "200 UP", "=="),
      );
    }
    if (result.overload.dataIntegrity !== true) {
      violations.push(violation("overload.dataIntegrity", false, true, "=="));
    }
  }
  return { ok: violations.length === 0, violations, thresholds };
}

export function summarizeLoadResult(result) {
  const lines = [
    `### Load result: ${result.scenario}`,
    "",
    `- Commit: \`${result.commit}\``,
    `- Generated: ${result.generatedAt}`,
    `- Config: ${result.config.concurrency} concurrent workers for ${result.config.durationSeconds}s against ${result.config.baseUrl}`,
    `- Throughput: ${result.throughputRps} req/s over ${result.totalRequests} requests`,
    `- Latency: p50 ${result.latencyMs.p50}ms, p95 ${result.latencyMs.p95}ms, p99 ${result.latencyMs.p99}ms, max ${result.latencyMs.max}ms`,
    `- Errors: errorRate ${result.errorRate} (client ${result.clientErrors}, server ${result.serverErrors}, transport ${result.transportErrors})`,
    "",
    "| Service | Avg CPU % | Avg memory (MiB) | Samples |",
    "| --- | ---: | ---: | ---: |",
  ];
  for (const [service, metrics] of Object.entries(result.resources.services)) {
    lines.push(
      `| ${service} | ${metrics.cpuPercent} | ${(metrics.memoryBytes / (1024 * 1024)).toFixed(1)} | ${metrics.samples} |`,
    );
  }
  const connections = result.resources.databaseConnections;
  lines.push(
    "",
    `Database connections: total ${connections.total}, active ${connections.active}, idle ${connections.idle}`,
  );
  if (result.overload) {
    lines.push(
      "",
      `Overload: throttle ${result.overload.throttleResponses}, typed ${result.overload.typedThrottleResponses}, readiness ${result.overload.readinessAfter}, dataIntegrity ${result.overload.dataIntegrity}`,
    );
  }
  return `${lines.join("\n")}\n`;
}

export const USAGE = `usage: node scripts/load-result.mjs --result <path> [options]

  --result <path>        load result JSON to validate (required)
  --step-summary <path>  append the markdown summary (e.g. $GITHUB_STEP_SUMMARY)
  --json                 print the normalized result JSON
  --help                 print this help`;

export function parseCliArgs(argv) {
  const options = { result: null, stepSummary: null, json: false, help: false };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--help") options.help = true;
    else if (arg === "--json") options.json = true;
    else if (arg === "--result" || arg === "--step-summary") {
      index += 1;
      if (argv[index] === undefined || argv[index].startsWith("--")) {
        throw new Error(`${arg} expects a value`);
      }
      if (arg === "--result") options.result = argv[index];
      else options.stepSummary = argv[index];
    } else {
      throw new Error(`unknown option ${arg}`);
    }
  }
  if (!options.help && !options.result) {
    throw new Error("--result is required");
  }
  return options;
}

export async function runCli({
  argv = process.argv.slice(2),
  read = (path) => readFile(path, "utf8"),
  append = (path, text) => appendFile(path, text),
  log = (line) => console.log(line),
  error = (line) => console.error(line),
} = {}) {
  let options;
  try {
    options = parseCliArgs(argv);
  } catch (parseError) {
    error(`load-result: ${parseError.message}`);
    error(USAGE);
    return 2;
  }
  if (options.help) {
    log(USAGE);
    return 0;
  }
  try {
    const raw = await read(options.result);
    const result = parseLoadResult(raw);
    const verdict = evaluateThresholds(result);
    if (!verdict.ok) {
      for (const item of verdict.violations) {
        error(`THRESHOLD REGRESSION ${item.message}`);
      }
      return 1;
    }
    const summary = summarizeLoadResult(result);
    if (options.stepSummary) await append(options.stepSummary, summary);
    log(options.json ? JSON.stringify(result, null, 2) : summary.trimEnd());
    return 0;
  } catch (runError) {
    error(`load-result: ${runError.message}`);
    return 1;
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  runCli().then((code) => {
    process.exitCode = code;
  });
}
