import assert from "node:assert/strict";
import { test } from "node:test";

import {
  ENDPOINTS,
  SERVICE_CONTAINERS,
  SEED_TENANT,
  aggregateServiceSamples,
  checkReadiness,
  collectDuring,
  cookiesToHeader,
  loginSeedTenant,
  measureScenario,
  parseArgs,
  parseConnectionStates,
  parseDockerStatLine,
  parseMemoryBytes,
  percentile,
  probeThrottle,
  readInstanceIds,
  runLoadPhase,
  sampleResources,
  summarizeLatencies,
} from "../capacity-run.mjs";

const response = (status, body = {}, setCookies = []) => ({
  status,
  ok: status >= 200 && status < 300,
  headers: { getSetCookie: () => setCookies },
  async json() {
    return body;
  },
  async text() {
    return JSON.stringify(body);
  },
});

test("cookiesToHeader keeps the last cookie value and handles prior values", () => {
  assert.equal(
    cookiesToHeader(["SESSION=a; Path=/", "XSRF-TOKEN=t%3D1; Path=/"], "SESSION=old; other=x"),
    "SESSION=a; other=x; XSRF-TOKEN=t%3D1",
  );
  assert.equal(cookiesToHeader(["broken"]), "");
});

test("loginSeedTenant returns the session cookie or fails clearly", async () => {
  const ok = await loginSeedTenant({
    baseUrl: "http://api",
    fetchImpl: async (url, options) => {
      assert.equal(url, "http://api/api/v1/auth/login");
      assert.match(options.body, /awap-local/);
      return response(200, {}, ["SESSION=abc; Path=/"]);
    },
  });
  assert.equal(ok.cookie, "SESSION=abc");
  await assert.rejects(
    loginSeedTenant({ baseUrl: "http://api", fetchImpl: async () => response(429, {}) }),
    /seed login failed with status 429/,
  );
  await assert.rejects(
    loginSeedTenant({ baseUrl: "http://api", fetchImpl: async () => response(200, {}, []) }),
    /returned no session cookie/,
  );
  assert.equal(SEED_TENANT.slug, "awap-local");
});

test("percentile helpers handle empty and ordered samples", () => {
  assert.equal(percentile([], 95), 0);
  assert.equal(percentile(null, 50), 0);
  assert.equal(percentile([10, 20, 30, 40], 50), 20);
  assert.equal(percentile([10, 20, 30, 40], 95), 40);
  assert.deepEqual(summarizeLatencies([30, 10, 20]), { p50: 20, p95: 30, p99: 30, max: 30 });
  assert.deepEqual(summarizeLatencies([]), { p50: 0, p95: 0, p99: 0, max: 0 });
});

test("docker stats and connection parsers reject malformed input", () => {
  const parsed = parseDockerStatLine(
    '{"Name":"infra-backend-1","CPUPerc":"8.53%","MemUsage":"2.22GiB / 30.55GiB"}',
  );
  assert.equal(parsed.cpuPercent, 8.53);
  assert.equal(parsed.memoryBytes, Math.round(2.22 * 1024 ** 3));
  assert.throws(() => parseDockerStatLine('{"Name":"x","CPUPerc":"","MemUsage":"1MiB"}'), /no CPU percent/);
  assert.equal(parseMemoryBytes("512B / 1GiB"), 512);
  assert.equal(parseMemoryBytes("1KiB / 1GiB"), 1024);
  assert.equal(parseMemoryBytes("2MB / 1GiB"), 2_000_000);
  assert.equal(parseMemoryBytes("3KB / 1GiB"), 3000);
  assert.equal(parseMemoryBytes("1.5GB / 9GiB"), 1_500_000_000);
  assert.throws(() => parseMemoryBytes("lots"), /not parseable/);

  assert.deepEqual(parseConnectionStates("active|2\nidle|4\n\n"), {
    states: { active: 2, idle: 4 },
    total: 6,
    active: 2,
    idle: 0 + 4,
  });
  assert.equal(parseConnectionStates("idle|3").active, 0);
  assert.throws(() => parseConnectionStates("broken"), /unexpected pg_stat_activity row/);
  assert.throws(() => parseConnectionStates(""), /sample is empty/);
});

test("aggregateServiceSamples requires at least one sample per service", () => {
  const result = aggregateServiceSamples({
    backend: [
      { cpuPercent: 10, memoryBytes: 100 },
      { cpuPercent: 20, memoryBytes: 200 },
    ],
  });
  assert.deepEqual(result.backend, { cpuPercent: 15, memoryBytes: 150, samples: 2 });
  assert.throws(() => aggregateServiceSamples({ backend: [] }), /no resource samples/);
});

test("sampleResources parses docker stats and pg connections", async () => {
  const containerNames = Object.values(SERVICE_CONTAINERS);
  const exec = async (command, args) => {
    if (command === "docker" && args[0] === "stats") {
      return {
        stdout: containerNames
          .map((name, index) =>
            JSON.stringify({
              Name: name,
              CPUPerc: `${index + 1}.0%`,
              MemUsage: `${index + 1}MiB / 1GiB`,
            }),
          )
          .join("\n"),
      };
    }
    return { stdout: "active|1\nidle|2\n" };
  };
  const sample = await sampleResources({ exec });
  assert.equal(sample.services.backend.cpuPercent, 1);
  assert.equal(sample.services.aiLayer.cpuPercent, 6);
  assert.equal(sample.databaseConnections.total, 3);
  await assert.rejects(
    sampleResources({
      exec: async (command, args) =>
        command === "docker" && args[0] === "stats" ? { stdout: "" } : { stdout: "idle|1" },
    }),
    /no row for infra-backend-1/,
  );
});

test("collectDuring samples immediately and aggregates on stop", async () => {
  let calls = 0;
  const sampler = async () => {
    calls += 1;
    const services = {};
    for (const service of Object.keys(SERVICE_CONTAINERS)) {
      services[service] = { cpuPercent: calls, memoryBytes: 1024 * calls };
    }
    return {
      services,
      databaseConnections: { states: { idle: 1 }, total: 1, active: 0, idle: 1 },
    };
  };
  const collector = await collectDuring({ sampler, intervalMs: 5 });
  const resources = await collector.stop();
  assert.ok(calls >= 1);
  assert.ok(resources.services.backend.samples >= 1);
  assert.equal(resources.databaseConnections.total, 1);

  let fallbackCalls = 0;
  const slowSampler = async () => {
    fallbackCalls += 1;
    return {
      services: Object.fromEntries(
        Object.keys(SERVICE_CONTAINERS).map((service) => [
          service,
          { cpuPercent: 1, memoryBytes: 2048 },
        ]),
      ),
      databaseConnections: { states: { active: 1 }, total: 1, active: 1, idle: 0 },
    };
  };
  const collector2 = await collectDuring({ sampler: slowSampler, intervalMs: 1000 });
  const resources2 = await collector2.stop();
  assert.equal(fallbackCalls, 1);
  assert.equal(resources2.services.backend.samples, 1);
});

test("runLoadPhase records statuses, errors and transport failures", async () => {
  let tick = 0;
  const clock = { now: () => tick++, sleep: async () => {} };
  let calls = 0;
  const fetchImpl = async () => {
    calls += 1;
    if (calls % 3 === 1) return response(200, {});
    if (calls % 3 === 2) return response(500, {});
    throw new Error("socket hang up");
  };
  const phase = await runLoadPhase({
    baseUrl: "http://api",
    headers: { Cookie: "x" },
    concurrency: 2,
    durationMs: 200,
    fetchImpl,
    clock,
  });
  assert.ok(phase.totalRequests > 0);
  assert.ok(phase.statusCounts["200"] > 0);
  assert.ok(phase.serverErrors > 0);
  assert.ok(phase.transportErrors > 0);
  assert.equal(phase.statusCounts.transport, phase.transportErrors);

  let tick2 = 0;
  const phase2 = await runLoadPhase({
    baseUrl: "http://api",
    headers: {},
    concurrency: 1,
    durationMs: 10,
    endpoints: ENDPOINTS,
    fetchImpl: async () => response(404, {}),
    clock: { now: () => tick2++, sleep: async () => {} },
  });
  assert.equal(phase2.clientErrors, phase2.totalRequests);
});

test("probeThrottle distinguishes typed 429 from untyped failures", async () => {
  const typed = await probeThrottle({
    baseUrl: "http://api",
    attempts: 2,
    fetchImpl: async () =>
      response(429, { status: 429, title: "Too Many Requests" }),
  });
  assert.equal(typed.typedThrottleResponses, 2);
  assert.equal(typed.allThrottleResponsesTyped, true);
  assert.equal(typed.serverErrors, 0);

  const untyped = await probeThrottle({
    baseUrl: "http://api",
    attempts: 2,
    fetchImpl: async (url, options) => {
      if (JSON.parse(options.body).password === "wrong-password") {
        return response(401, { status: 401, title: "Unauthorized" });
      }
      return response(200, {});
    },
  });
  assert.equal(untyped.throttleResponses, 0);
  assert.equal(untyped.allThrottleResponsesTyped, false);

  const mixed = await probeThrottle({
    baseUrl: "http://api",
    attempts: 2,
    fetchImpl: async () => response(503, { status: 503, title: "Unavailable" }),
  });
  assert.equal(mixed.throttleResponses, 2);
  assert.equal(mixed.typedThrottleResponses, 0);
  assert.equal(mixed.allThrottleResponsesTyped, false);
  assert.equal(mixed.serverErrors, 0);

  const broken = await probeThrottle({
    baseUrl: "http://api",
    attempts: 1,
    fetchImpl: async () => ({
      ...response(429, {}),
      async text() {
        throw new Error("stream reset");
      },
    }),
  });
  assert.equal(broken.typedThrottleResponses, 0);
});

test("readiness and instance snapshot checks report failures", async () => {
  assert.equal(
    await checkReadiness({ baseUrl: "http://api", fetchImpl: async () => response(200, { status: "UP" }) }),
    "200 UP",
  );
  assert.equal(
    await checkReadiness({ baseUrl: "http://api", fetchImpl: async () => response(503, { status: "DOWN" }) }),
    "503 DOWN",
  );
  assert.equal(
    await checkReadiness({
      baseUrl: "http://api",
      fetchImpl: async () => {
        throw new Error("connection refused");
      },
    }),
    "0 DOWN",
  );
  assert.deepEqual(
    await readInstanceIds({
      baseUrl: "http://api",
      headers: {},
      fetchImpl: async () => response(200, [{ id: "b" }, { id: "a" }]),
    }),
    ["a", "b"],
  );
  await assert.rejects(
    readInstanceIds({ baseUrl: "http://api", headers: {}, fetchImpl: async () => response(401, {}) }),
    /instance snapshot failed with status 401/,
  );
  await assert.rejects(
    readInstanceIds({ baseUrl: "http://api", headers: {}, fetchImpl: async () => response(200, {}) }),
    /instance snapshot was not an array/,
  );
});

test("measureScenario builds baseline results and validates overload integrity", async () => {
  let tick = 0;
  const clock = { now: () => tick++, sleep: async () => {} };
  const sampler = async () => ({
    services: Object.fromEntries(
      Object.keys(SERVICE_CONTAINERS).map((service) => [
        service,
        { cpuPercent: 5, memoryBytes: 1024 * 1024 },
      ]),
    ),
    databaseConnections: { states: { idle: 2 }, total: 2, active: 0, idle: 2 },
  });
  const baseline = await measureScenario({
    baseUrl: "http://api",
    scenario: "baseline",
    concurrency: 1,
    durationSeconds: 1,
    warmupSeconds: 0,
    sampleIntervalMs: 5,
    fetchImpl: async () => response(200, {}),
    sampler,
    login: async () => ({ cookie: "SESSION=x" }),
    clock,
    commit: "abc123",
    hardware: { cpus: 2, totalMemoryBytes: 1024 },
    generatedAt: "2027-01-02T00:00:00.000Z",
    snapshot: async () => [],
  });
  assert.equal(baseline.scenario, "baseline");
  assert.equal(baseline.errorRate, 0);
  assert.ok(baseline.totalRequests > 0);
  assert.equal(baseline.overload, null);
  assert.equal(baseline.resources.services.backend.samples >= 1, true);

  const overload = await measureScenario({
    baseUrl: "http://api",
    scenario: "overload",
    concurrency: 1,
    durationSeconds: 1,
    warmupSeconds: 0,
    sampleIntervalMs: 5,
    fetchImpl: async () => response(200, {}),
    sampler,
    login: async () => ({ cookie: "SESSION=x" }),
    clock,
    commit: "abc123",
    hardware: { cpus: 2, totalMemoryBytes: 1024 },
    generatedAt: "2027-01-02T00:00:00.000Z",
    snapshot: async () => ["a"],
    throttle: async () => ({
      attempts: 2,
      statusCounts: { "429": 2 },
      throttleResponses: 2,
      typedThrottleResponses: 2,
      allThrottleResponsesTyped: true,
      serverErrors: 0,
    }),
    readiness: async () => "200 UP",
  });
  assert.equal(overload.overload.dataIntegrity, true);
  assert.equal(overload.overload.readinessAfter, "200 UP");
});

test("parseArgs validates scenario, concurrency, duration and options", () => {
  const defaults = parseArgs([]);
  assert.equal(defaults.scenario, "baseline");
  const parsed = parseArgs([
    "--api", "http://api:8080",
    "--scenario", "peak",
    "--concurrency", "32",
    "--duration", "15",
    "--warmup", "3",
    "--output", "out.json",
    "--commit", "abc",
  ]);
  assert.equal(parsed.baseUrl, "http://api:8080");
  assert.equal(parsed.concurrency, 32);
  assert.equal(parsed.durationSeconds, 15);
  assert.equal(parsed.warmupSeconds, 3);
  assert.match(parsed.output, /out.json$/);
  assert.equal(parsed.commit, "abc");
  assert.throws(() => parseArgs(["--api"]), /expects a value/);
  assert.throws(() => parseArgs(["--bogus"]), /unknown option/);
  assert.throws(() => parseArgs(["--scenario", "spike"]), /scenario must be/);
  assert.throws(() => parseArgs(["--concurrency", "0"]), /concurrency must be/);
  assert.throws(() => parseArgs(["--duration", "x"]), /duration must be/);
  assert.throws(() => parseArgs(["--warmup", "-1"]), /warmup must be/);
});
