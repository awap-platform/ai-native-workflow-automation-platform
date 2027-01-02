import assert from "node:assert/strict";
import { test } from "node:test";

import {
  REQUIRED_SERVICES,
  THRESHOLDS,
  evaluateThresholds,
  parseCliArgs,
  parseLoadResult,
  runCli,
  summarizeLoadResult,
  USAGE,
} from "../load-result.mjs";

function validResult(scenario = "baseline") {
  const services = {};
  for (const service of REQUIRED_SERVICES) {
    services[service] = { cpuPercent: 12.5, memoryBytes: 1024 * 1024 * 100, samples: 4 };
  }
  return {
    schemaVersion: 1,
    generatedAt: "2027-01-02T15:30:00.000Z",
    commit: "abc123",
    hardware: { cpus: 12, totalMemoryBytes: 30 * 1024 ** 3 },
    scenario,
    config: {
      baseUrl: "http://localhost:8080",
      concurrency: 4,
      durationSeconds: 15,
      warmupSeconds: 3,
      endpoints: ["/api/v1/tasks"],
    },
    totalRequests: 1200,
    elapsedMs: 15000,
    throughputRps: 1500,
    latencyMs: { p50: 4, p95: 8, p99: 11, max: 28 },
    errorRate: 0,
    statusCounts: { "200": 1200 },
    clientErrors: 0,
    serverErrors: 0,
    transportErrors: 0,
    overload:
      scenario === "overload"
        ? {
            attempts: 20,
            statusCounts: { "401": 7, "429": 13 },
            throttleResponses: 13,
            typedThrottleResponses: 13,
            allThrottleResponsesTyped: true,
            serverErrors: 0,
            readinessAfter: "200 UP",
            dataIntegrity: true,
          }
        : null,
    resources: {
      services,
      databaseConnections: { states: { active: 2, idle: 7 }, total: 9, active: 2, idle: 7 },
    },
    snapshotBefore: 0,
  };
}

test("parseLoadResult accepts a valid result object and JSON string", () => {
  const result = validResult("baseline");
  assert.deepEqual(parseLoadResult(result), result);
  assert.deepEqual(parseLoadResult(JSON.stringify(result)), result);
  assert.equal(parseLoadResult(validResult("overload")).scenario, "overload");
});

test("parseLoadResult rejects malformed and incomplete results with named errors", () => {
  assert.throws(() => parseLoadResult("{bad"), /not valid JSON/);
  assert.throws(() => parseLoadResult("null"), /must be a JSON object/);
  assert.throws(() => parseLoadResult([]), /must be a JSON object/);
  assert.throws(() => parseLoadResult({ ...validResult(), schemaVersion: 2 }), /schemaVersion/);
  assert.throws(() => parseLoadResult({ ...validResult(), scenario: "spike" }), /unknown scenario/);
  assert.throws(
    () => parseLoadResult({ ...validResult(), config: { ...validResult().config, concurrency: 0 } }),
    /concurrency must be a positive integer/,
  );
  assert.throws(
    () => parseLoadResult({ ...validResult(), config: { ...validResult().config, baseUrl: "" } }),
    /durationSeconds and config.baseUrl/,
  );
  assert.throws(
    () => parseLoadResult({ ...validResult(), config: { ...validResult().config, warmupSeconds: -1 } }),
    /warmupSeconds/,
  );
  assert.throws(() => parseLoadResult({ ...validResult(), totalRequests: -1 }), /totalRequests/);
  assert.throws(() => parseLoadResult({ ...validResult(), throughputRps: 0 }), /throughputRps is zero/);
  assert.throws(() => parseLoadResult({ ...validResult(), throughputRps: -2 }), /throughputRps/);
  assert.throws(() => parseLoadResult({ ...validResult(), latencyMs: null }), /latencyMs percentiles/);
  assert.throws(
    () => parseLoadResult({ ...validResult(), latencyMs: { p50: 1, p95: 2, p99: 3 } }),
    /latencyMs.max/,
  );
  assert.throws(
    () => parseLoadResult({ ...validResult(), latencyMs: { p50: 9, p95: 2, p99: 3, max: 4 } }),
    /must be ordered/,
  );
  assert.throws(() => parseLoadResult({ ...validResult(), errorRate: 1.2 }), /errorRate/);
  assert.throws(() => parseLoadResult({ ...validResult(), statusCounts: null }), /statusCounts/);
  assert.throws(
    () => parseLoadResult({ ...validResult(), statusCounts: { "200": 10 } }),
    /must cover every request/,
  );
  const noResources = validResult();
  delete noResources.resources;
  assert.throws(() => parseLoadResult(noResources), /resources.services/);
  assert.throws(
    () => parseLoadResult({ ...validResult(), resources: { services: {} } }),
    /missing resource metrics for backend/,
  );
  for (const service of REQUIRED_SERVICES) {
    const result = validResult();
    delete result.resources.services[service];
    assert.throws(() => parseLoadResult(result), new RegExp(`missing resource metrics for ${service}`));
  }
  assert.throws(
    () =>
      parseLoadResult({
        ...validResult(),
        resources: { ...validResult().resources, databaseConnections: { total: 0 } },
      }),
    /database connection sample/,
  );
});

test("parseLoadResult rejects every incomplete overload section", () => {
  const overload = validResult("overload");
  assert.throws(() => parseLoadResult({ ...overload, overload: null }), /overload result section/);
  assert.throws(
    () => parseLoadResult({ ...overload, overload: { ...overload.overload, throttleResponses: 0 } }),
    /at least one 429\/503/,
  );
  assert.throws(
    () =>
      parseLoadResult({
        ...overload,
        overload: { ...overload.overload, allThrottleResponsesTyped: false },
      }),
    /must be typed 429\/503/,
  );
  assert.throws(
    () =>
      parseLoadResult({
        ...overload,
        overload: { ...overload.overload, typedThrottleResponses: 0 },
      }),
    /must be typed 429\/503/,
  );
  assert.throws(
    () => parseLoadResult({ ...overload, overload: { ...overload.overload, serverErrors: 1 } }),
    /unexpected 5xx/,
  );
  assert.throws(
    () => parseLoadResult({ ...overload, overload: { ...overload.overload, readinessAfter: "503 DOWN" } }),
    /readiness after overload/,
  );
  assert.throws(
    () => parseLoadResult({ ...overload, overload: { ...overload.overload, dataIntegrity: false } }),
    /data integrity/,
  );
});

test("thresholds pass valid results and report each regression explicitly", () => {
  for (const scenario of ["baseline", "peak", "overload"]) {
    const result = { ...validResult(scenario), throughputRps: 1500 };
    assert.equal(evaluateThresholds(result).ok, true);
  }
  const slow = validResult();
  slow.latencyMs.p95 = THRESHOLDS.baseline.p95Ms + 1;
  const slowVerdict = evaluateThresholds(slow);
  assert.equal(slowVerdict.ok, false);
  assert.match(slowVerdict.violations[0].message, /latencyMs\.p95 regression/);

  const errors = validResult();
  errors.errorRate = 0.05;
  assert.match(evaluateThresholds(errors).violations[0].message, /errorRate regression/);

  const slowThroughput = validResult();
  slowThroughput.throughputRps = 10;
  assert.match(
    evaluateThresholds(slowThroughput).violations[0].message,
    /throughputRps regression/,
  );

  const overload = validResult("overload");
  overload.overload = {
    ...overload.overload,
    typedThrottleResponses: 0,
    serverErrors: 2,
    readinessAfter: "503 DOWN",
    dataIntegrity: false,
  };
  const overloadVerdict = evaluateThresholds(overload);
  assert.equal(overloadVerdict.ok, false);
  assert.deepEqual(
    overloadVerdict.violations.map((entry) => entry.metric),
    [
      "overload.typedThrottleResponses",
      "overload.serverErrors",
      "overload.readinessAfter",
      "overload.dataIntegrity",
    ],
  );
  assert.throws(() => evaluateThresholds(validResult(), null), /no thresholds defined/);
});

test("summarizeLoadResult renders metrics, resources and overload details", () => {
  const summary = summarizeLoadResult(validResult());
  assert.match(summary, /### Load result: baseline/);
  assert.match(summary, /\| backend \| 12\.5 \| 100\.0 \| 4 \|/);
  assert.match(summary, /Database connections: total 9, active 2, idle 7/);
  assert.doesNotMatch(summary, /Overload:/);
  const overloadSummary = summarizeLoadResult(validResult("overload"));
  assert.match(overloadSummary, /Overload: throttle 13, typed 13, readiness 200 UP, dataIntegrity true/);
});

test("parseCliArgs validates flags", () => {
  assert.deepEqual(parseCliArgs(["--help"]), {
    result: null,
    stepSummary: null,
    json: false,
    help: true,
  });
  assert.deepEqual(
    parseCliArgs(["--result", "a.json", "--step-summary", "s.md", "--json"]),
    { result: "a.json", stepSummary: "s.md", json: true, help: false },
  );
  assert.throws(() => parseCliArgs(["--result"]), /expects a value/);
  assert.throws(() => parseCliArgs(["--bogus"]), /unknown option/);
  assert.throws(() => parseCliArgs([]), /--result is required/);
});

test("runCli reports success, JSON output, threshold regressions and usage errors", async () => {
  const logs = [];
  const errors = [];
  const appended = [];
  const deps = {
    read: async () => JSON.stringify({ ...validResult(), throughputRps: 1500 }),
    append: async (path, text) => appended.push([path, text]),
    log: (line) => logs.push(line),
    error: (line) => errors.push(line),
  };
  assert.equal(
    await runCli({ ...deps, argv: ["--result", "ok.json", "--step-summary", "step.md"] }),
    0,
  );
  assert.match(logs[0], /Load result: baseline/);
  assert.equal(appended[0][0], "step.md");

  logs.length = 0;
  assert.equal(await runCli({ ...deps, argv: ["--result", "ok.json", "--json"] }), 0);
  assert.match(logs[0], /"scenario": "baseline"/);

  assert.equal(await runCli({ ...deps, argv: ["--help"] }), 0);
  assert.equal(logs.at(-1), USAGE);

  const slow = { ...validResult(), throughputRps: 1500, latencyMs: { p50: 1, p95: 9999, p99: 9999, max: 9999 } };
  const regression = await runCli({
    ...deps,
    argv: ["--result", "slow.json"],
    read: async () => JSON.stringify(slow),
  });
  assert.equal(regression, 1);
  assert.ok(errors.some((line) => line.includes("THRESHOLD REGRESSION latencyMs.p95 regression")));

  const badInput = await runCli({ ...deps, argv: ["--result", "bad.json"], read: async () => "{bad" });
  assert.equal(badInput, 1);
  assert.ok(errors.some((line) => line.includes("load result is not valid JSON")));

  const readFailure = await runCli({
    ...deps,
    argv: ["--result", "gone.json"],
    read: async () => {
      throw new Error("ENOENT");
    },
  });
  assert.equal(readFailure, 1);
  assert.ok(errors.some((line) => line.includes("ENOENT")));

  const usage = await runCli({ ...deps, argv: ["--result"] });
  assert.equal(usage, 2);
  assert.ok(errors.some((line) => line.includes("--result expects a value")));
  assert.ok(errors.some((line) => line.includes("usage:")));
});
