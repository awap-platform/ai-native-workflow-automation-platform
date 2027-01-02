#!/usr/bin/env node
// Local capacity measurement runner (issue #747).
//
// Drives a fixed synthetic mix of authenticated read endpoints against the local Compose stack at
// a chosen concurrency for a fixed duration, samples per-service CPU/memory from Docker and
// PostgreSQL connection counts, and writes a structured JSON result consumed by
// scripts/load-result.mjs. The overload scenario additionally bursts auth attempts to trigger the
// typed 429 rate-limit response and checks readiness and data integrity afterwards.
//
// Usage:
//   node load-test/capacity-run.mjs --scenario baseline --concurrency 4 --duration 15 \
//     --output load-test/results/capacity-baseline.json

import { execFile } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { cpus, totalmem } from "node:os";
import { dirname, resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

export const SEED_TENANT = {
  slug: "awap-local",
  email: "admin@awap.local",
  password: "Str0ng-Passw0rd!",
};

export const ENDPOINTS = [
  "/api/v1/workflow-instances",
  "/api/v1/tasks",
  "/api/v1/notifications",
  "/api/v1/analytics/summary",
  "/api/v1/documents",
];

export const SERVICE_CONTAINERS = {
  backend: "infra-backend-1",
  frontend: "infra-frontend-1",
  postgres: "infra-postgres-1",
  redis: "infra-redis-1",
  kafka: "infra-kafka-1",
  aiLayer: "infra-ai-layer-1",
};

const sleep = (ms) => new Promise((resolvePromise) => setTimeout(resolvePromise, ms));

/** Collects Set-Cookie values into a Cookie header, keeping the last value per name. */
export function cookiesToHeader(setCookies, previous = "") {
  const jar = new Map();
  for (const pair of previous.split(";")) {
    const [name, ...rest] = pair.trim().split("=");
    if (name) jar.set(name, rest.join("="));
  }
  for (const cookie of setCookies) {
    const [pair] = cookie.split(";");
    const separator = pair.indexOf("=");
    if (separator > 0) {
      jar.set(pair.slice(0, separator).trim(), pair.slice(separator + 1).trim());
    }
  }
  return [...jar.entries()].map(([name, value]) => `${name}=${value}`).join("; ");
}

/** Logs into the seeded tenant and returns the session cookie header. */
export async function loginSeedTenant({ baseUrl, fetchImpl = fetch, tenant = SEED_TENANT }) {
  const response = await fetchImpl(`${baseUrl}/api/v1/auth/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ tenantSlug: tenant.slug, email: tenant.email, password: tenant.password }),
  });
  if (response.status !== 200) {
    throw new Error(`seed login failed with status ${response.status}`);
  }
  const cookie = cookiesToHeader(response.headers?.getSetCookie?.() ?? []);
  if (!cookie) {
    throw new Error("seed login returned no session cookie");
  }
  return { cookie };
}

/** Nearest-rank percentile over an ascending numeric list; 0 for an empty sample. */
export function percentile(sortedValues, p) {
  if (!sortedValues || sortedValues.length === 0) return 0;
  const index = Math.min(
    sortedValues.length - 1,
    Math.max(0, Math.ceil((p / 100) * sortedValues.length) - 1),
  );
  return sortedValues[index];
}

export function summarizeLatencies(latencies) {
  const sorted = [...latencies].sort((a, b) => a - b);
  return {
    p50: percentile(sorted, 50),
    p95: percentile(sorted, 95),
    p99: percentile(sorted, 99),
    max: sorted.length === 0 ? 0 : sorted[sorted.length - 1],
  };
}

/** Parses one `docker stats --no-stream --format '{{json .}}'` line. */
export function parseDockerStatLine(line) {
  const raw = JSON.parse(line);
  const cpuPercent = Number.parseFloat(String(raw.CPUPerc ?? "").replace("%", ""));
  if (!Number.isFinite(cpuPercent)) {
    throw new Error(`docker stats line for ${raw.Name ?? "?"} has no CPU percent`);
  }
  const memoryBytes = parseMemoryBytes(raw.MemUsage);
  return { container: raw.Name ?? raw.Container ?? "?", cpuPercent, memoryBytes };
}

export function parseMemoryBytes(usage) {
  const used = String(usage ?? "").split("/")[0].trim();
  const match = /^([0-9.]+)\s*([KMG]?i?B|B)$/.exec(used);
  if (!match) {
    throw new Error(`docker stats memory usage is not parseable: ${usage}`);
  }
  const value = Number.parseFloat(match[1]);
  const unit = match[2];
  const multiplier = {
    B: 1,
    KiB: 1024,
    MiB: 1024 ** 2,
    GiB: 1024 ** 3,
    KB: 1000,
    MB: 1000 ** 2,
    GB: 1000 ** 3,
  }[unit];
  return Math.round(value * multiplier);
}

/** Parses `psql -tAc "select state, count(*) ... group by state"` output. */
export function parseConnectionStates(output) {
  const states = {};
  for (const line of String(output ?? "").split("\n")) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    const [state, count] = trimmed.split("|");
    const parsed = Number.parseInt(count, 10);
    if (!state || !Number.isFinite(parsed)) {
      throw new Error(`unexpected pg_stat_activity row: ${trimmed}`);
    }
    states[state] = (states[state] ?? 0) + parsed;
  }
  const total = Object.values(states).reduce((sum, value) => sum + value, 0);
  if (total === 0) {
    throw new Error("pg_stat_activity sample is empty");
  }
  return { states, total, active: states.active ?? 0, idle: states.idle ?? 0 };
}

function average(values) {
  if (values.length === 0) return 0;
  return values.reduce((sum, value) => sum + value, 0) / values.length;
}

export function aggregateServiceSamples(samplesByService) {
  const services = {};
  for (const [service, samples] of Object.entries(samplesByService)) {
    if (!samples || samples.length === 0) {
      throw new Error(`no resource samples collected for service ${service}`);
    }
    services[service] = {
      cpuPercent: Number(average(samples.map((sample) => sample.cpuPercent)).toFixed(2)),
      memoryBytes: Math.round(average(samples.map((sample) => sample.memoryBytes))),
      samples: samples.length,
    };
  }
  return services;
}

/** Runs one docker/pg sample with injectable exec for tests. */
export async function sampleResources({
  exec = (command, args) => execFileAsync(command, args, { encoding: "utf8" }),
} = {}) {
  const containers = Object.values(SERVICE_CONTAINERS);
  const { stdout: stats } = await exec("docker", [
    "stats",
    "--no-stream",
    "--format",
    "{{json .}}",
    ...containers,
  ]);
  const byContainer = new Map();
  for (const line of stats.split("\n")) {
    if (!line.trim()) continue;
    const parsed = parseDockerStatLine(line);
    byContainer.set(parsed.container, parsed);
  }
  const sample = {};
  for (const [service, container] of Object.entries(SERVICE_CONTAINERS)) {
    const stat = byContainer.get(container);
    if (!stat) throw new Error(`docker stats returned no row for ${container}`);
    sample[service] = { cpuPercent: stat.cpuPercent, memoryBytes: stat.memoryBytes };
  }
  const { stdout: connections } = await exec("docker", [
    "exec",
    "infra-postgres-1",
    "psql",
    "-U",
    "awap",
    "-d",
    "awap",
    "-tAc",
    "select state, count(*) from pg_stat_activity where datname='awap' group by state",
  ]);
  return { services: sample, databaseConnections: parseConnectionStates(connections) };
}

/** Samples resources on an interval until stop() resolves. */
export async function collectDuring({ sampler = sampleResources, intervalMs = 2000 } = {}) {
  const samplesByService = {};
  Object.keys(SERVICE_CONTAINERS).forEach((service) => {
    samplesByService[service] = [];
  });
  let lastConnections = null;
  let stopped = false;
  const loop = (async () => {
    while (!stopped) {
      const sample = await sampler();
      for (const [service, values] of Object.entries(sample.services)) {
        samplesByService[service].push(values);
      }
      lastConnections = sample.databaseConnections;
      if (intervalMs > 0) await sleep(intervalMs);
    }
  })();
  return {
    async stop() {
      stopped = true;
      await loop.catch(() => {});
      if (!lastConnections) {
        const sample = await sampler();
        for (const [service, values] of Object.entries(sample.services)) {
          samplesByService[service].push(values);
        }
        lastConnections = sample.databaseConnections;
      }
      return {
        services: aggregateServiceSamples(samplesByService),
        databaseConnections: lastConnections,
      };
    },
  };
}

/** Drives concurrent requests until durationMs elapses; injectable fetch/clock for tests. */
export async function runLoadPhase({
  baseUrl,
  headers,
  endpoints = ENDPOINTS,
  concurrency,
  durationMs,
  fetchImpl = fetch,
  clock = { now: () => Date.now(), sleep },
}) {
  const startedAt = clock.now();
  const deadline = startedAt + durationMs;
  const latencies = [];
  const statusCounts = {};
  let totalRequests = 0;
  let clientErrors = 0;
  let serverErrors = 0;
  let transportErrors = 0;
  let cursor = 0;

  const worker = async () => {
    while (clock.now() < deadline) {
      const endpoint = endpoints[cursor % endpoints.length];
      cursor += 1;
      const requestStarted = clock.now();
      try {
        const response = await fetchImpl(`${baseUrl}${endpoint}`, { headers });
        await response.text();
        const elapsed = Math.max(0, clock.now() - requestStarted);
        totalRequests += 1;
        latencies.push(elapsed);
        const statusKey = String(response.status);
        statusCounts[statusKey] = (statusCounts[statusKey] ?? 0) + 1;
        if (response.status >= 500) serverErrors += 1;
        else if (response.status >= 400) clientErrors += 1;
      } catch {
        totalRequests += 1;
        transportErrors += 1;
        statusCounts.transport = (statusCounts.transport ?? 0) + 1;
      }
    }
  };
  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  const elapsedMs = Math.max(1, clock.now() - startedAt);
  return {
    elapsedMs,
    totalRequests,
    clientErrors,
    serverErrors,
    transportErrors,
    statusCounts,
    latencies,
  };
}

/** Bursts wrong-password logins to trigger the typed 429 auth rate limit response. */
export async function probeThrottle({ baseUrl, fetchImpl = fetch, attempts = 20, tenant = SEED_TENANT }) {
  const responses = await Promise.all(
    Array.from({ length: attempts }, async () => {
      try {
        const response = await fetchImpl(`${baseUrl}/api/v1/auth/login`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ tenantSlug: tenant.slug, email: tenant.email, password: "wrong-password" }),
        });
        const text = await response.text();
        let body = {};
        try {
          body = JSON.parse(text);
        } catch {
          body = {};
        }
        return { status: response.status, body };
      } catch {
        return { status: 0, body: {} };
      }
    }),
  );
  const typedThrottle = responses.filter(
    (entry) =>
      entry.status === 429 &&
      entry.body &&
      entry.body.status === 429 &&
      typeof entry.body.title === "string" &&
      entry.body.title.length > 0,
  );
  const throttleStatuses = responses
    .filter((entry) => entry.status === 429 || entry.status === 503)
    .map((entry) => entry.status);
  return {
    attempts,
    statusCounts: responses.reduce((counts, entry) => {
      const key = String(entry.status);
      counts[key] = (counts[key] ?? 0) + 1;
      return counts;
    }, {}),
    throttleResponses: throttleStatuses.length,
    typedThrottleResponses: typedThrottle.length,
    allThrottleResponsesTyped:
      throttleStatuses.length === typedThrottle.length && throttleStatuses.length > 0,
    serverErrors: responses.filter((entry) => entry.status >= 500 && entry.status !== 503).length,
  };
}

export async function checkReadiness({ baseUrl, fetchImpl = fetch }) {
  try {
    const response = await fetchImpl(`${baseUrl}/actuator/health/readiness`);
    if (response.status !== 200) return `${response.status} DOWN`;
    const body = await response.json();
    return `${response.status} ${body.status ?? "UNKNOWN"}`;
  } catch {
    return "0 DOWN";
  }
}

export async function readInstanceIds({ baseUrl, headers, fetchImpl = fetch }) {
  const response = await fetchImpl(`${baseUrl}/api/v1/workflow-instances`, { headers });
  if (!response.ok) {
    throw new Error(`instance snapshot failed with status ${response.status}`);
  }
  const rows = await response.json();
  if (!Array.isArray(rows)) {
    throw new Error("instance snapshot was not an array");
  }
  return rows.map((row) => row.id).sort();
}

/** Full measured run; injectable dependencies keep the orchestration testable. */
export async function measureScenario({
  baseUrl = "http://localhost:8080",
  scenario,
  concurrency,
  durationSeconds,
  warmupSeconds = 3,
  fetchImpl = fetch,
  sampler = sampleResources,
  sampleIntervalMs = 2000,
  login = loginSeedTenant,
  throttle = probeThrottle,
  readiness = checkReadiness,
  snapshot = readInstanceIds,
  clock = { now: () => Date.now(), sleep },
  commit = null,
  hardware = { cpus: cpus().length, totalMemoryBytes: totalmem() },
  generatedAt = new Date().toISOString(),
} = {}) {
  const { cookie } = await login({ baseUrl, fetchImpl });
  const headers = { Cookie: cookie };
  const beforeOverloadIds = scenario === "overload" ? await snapshot({ baseUrl, headers, fetchImpl }) : [];

  const collector = await collectDuring({ sampler, intervalMs: sampleIntervalMs });
  if (warmupSeconds > 0) {
    await runLoadPhase({
      baseUrl,
      headers,
      concurrency,
      durationMs: warmupSeconds * 1000,
      fetchImpl,
      clock,
    });
  }
  const phase = await runLoadPhase({
    baseUrl,
    headers,
    concurrency,
    durationMs: durationSeconds * 1000,
    fetchImpl,
    clock,
  });
  const resources = await collector.stop();

  let overload = null;
  if (scenario === "overload") {
    const probe = await throttle({ baseUrl, fetchImpl });
    const readinessAfter = await readiness({ baseUrl, fetchImpl });
    const afterIds = await snapshot({ baseUrl, headers, fetchImpl }).catch(() => null);
    overload = {
      ...probe,
      readinessAfter,
      dataIntegrity:
        beforeOverloadIds.length === afterIds?.length &&
        beforeOverloadIds.every((id, index) => id === afterIds[index]),
    };
  }

  const latencies = summarizeLatencies(phase.latencies);
  const failures = phase.totalRequests - (phase.statusCounts["200"] ?? 0) - (phase.statusCounts["201"] ?? 0);
  const result = {
    schemaVersion: 1,
    generatedAt,
    commit: commit ?? "unknown",
    hardware,
    scenario,
    config: {
      baseUrl,
      concurrency,
      durationSeconds,
      warmupSeconds,
      endpoints: ENDPOINTS,
    },
    totalRequests: phase.totalRequests,
    elapsedMs: phase.elapsedMs,
    throughputRps: Number((phase.totalRequests / (phase.elapsedMs / 1000)).toFixed(2)),
    latencyMs: latencies,
    errorRate: Number((Math.max(0, failures) / Math.max(1, phase.totalRequests)).toFixed(4)),
    statusCounts: phase.statusCounts,
    clientErrors: phase.clientErrors,
    serverErrors: phase.serverErrors,
    transportErrors: phase.transportErrors,
    overload,
    resources,
    snapshotBefore: beforeOverloadIds.length,
  };
  return result;
}

export function parseArgs(argv) {
  const options = {
    baseUrl: "http://localhost:8080",
    scenario: "baseline",
    concurrency: 4,
    durationSeconds: 15,
    warmupSeconds: 3,
    output: null,
    commit: null,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    const next = () => {
      index += 1;
      if (argv[index] === undefined) throw new Error(`${arg} expects a value`);
      return argv[index];
    };
    if (arg === "--api") options.baseUrl = next();
    else if (arg === "--scenario") options.scenario = next();
    else if (arg === "--concurrency") options.concurrency = Number.parseInt(next(), 10);
    else if (arg === "--duration") options.durationSeconds = Number.parseInt(next(), 10);
    else if (arg === "--warmup") options.warmupSeconds = Number.parseInt(next(), 10);
    else if (arg === "--output") options.output = resolve(process.cwd(), next());
    else if (arg === "--commit") options.commit = next();
    else throw new Error(`unknown option ${arg}`);
  }
  if (!["baseline", "peak", "overload"].includes(options.scenario)) {
    throw new Error(`scenario must be baseline, peak or overload: ${options.scenario}`);
  }
  if (!Number.isInteger(options.concurrency) || options.concurrency < 1) {
    throw new Error("concurrency must be a positive integer");
  }
  if (!Number.isInteger(options.durationSeconds) || options.durationSeconds < 1) {
    throw new Error("duration must be a positive integer");
  }
  if (!Number.isInteger(options.warmupSeconds) || options.warmupSeconds < 0) {
    throw new Error("warmup must be a non-negative integer");
  }
  return options;
}

async function main(argv = process.argv.slice(2)) {
  const options = parseArgs(argv);
  let commit = options.commit;
  if (!commit) {
    try {
      const { stdout } = await execFileAsync("git", ["rev-parse", "HEAD"], { encoding: "utf8" });
      commit = stdout.trim();
    } catch {
      commit = "unknown";
    }
  }
  const result = await measureScenario({
    baseUrl: options.baseUrl,
    scenario: options.scenario,
    concurrency: options.concurrency,
    durationSeconds: options.durationSeconds,
    warmupSeconds: options.warmupSeconds,
    sampleIntervalMs: 1000,
    commit,
  });
  if (options.output) {
    mkdirSync(dirname(options.output), { recursive: true });
    writeFileSync(options.output, `${JSON.stringify(result, null, 2)}\n`, "utf8");
  }
  console.log(
    `${result.scenario}: ${result.totalRequests} requests, ${result.throughputRps} rps, ` +
      `p50=${result.latencyMs.p50}ms p95=${result.latencyMs.p95}ms ` +
      `p99=${result.latencyMs.p99}ms errors=${result.errorRate}`,
  );
  return result;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main().catch((error) => {
    console.error(`capacity-run failed: ${error.message}`);
    process.exit(1);
  });
}
