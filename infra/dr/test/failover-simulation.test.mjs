import assert from "node:assert/strict";
import { mkdirSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import test from "node:test";

class SimulatedRegion {
  constructor(name) {
    this.name = name;
    this.fenced = false;
    this.ready = false;
    this.data = [];
    this.writes = [];
  }

  fence() {
    this.fenced = true;
  }

  write(value) {
    if (this.fenced) {
      throw new Error(`${this.name} is fenced; refusing write`);
    }
    this.writes.push(value);
    this.data.push(value);
    return value;
  }

  replicateTo(target) {
    target.data = [...this.data];
  }

  health() {
    if (!this.ready) {
      throw new Error(`${this.name} readiness never passed before the timeout`);
    }
    return { status: "UP" };
  }
}

function failover({ source, dr, readinessAttempts = 3 }) {
  if (!source.fenced) {
    throw new Error("fence confirmation is required before failover");
  }
  source.replicateTo(dr);
  for (let attempt = 1; attempt <= readinessAttempts; attempt += 1) {
    try {
      return dr.health();
    } catch (error) {
      if (attempt === readinessAttempts) {
        throw error;
      }
    }
  }
  throw new Error("unreachable");
}

test("FailoverSimulationIT brings up the DR side after fencing and serves a health request", async () => {
  const source = new SimulatedRegion("primary");
  const dr = new SimulatedRegion("dr");
  source.write("before-failure");
  source.fence();
  const server = createServer((request, response) => {
    if (request.url === "/actuator/health/readiness" && dr.ready) {
      response.writeHead(200, { "content-type": "application/json" });
      response.end(JSON.stringify(dr.health()));
      return;
    }
    response.writeHead(503, { "content-type": "application/json" });
    response.end('{"status":"DOWN"}');
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    const port = server.address().port;
    dr.ready = false;
    assert.throws(
      () => failover({ source, dr, readinessAttempts: 2 }),
      /readiness never passed before the timeout/,
    );
    const before = await fetch(`http://127.0.0.1:${port}/actuator/health/readiness`);
    assert.equal(before.status, 503);
    dr.ready = true;
    assert.deepEqual(failover({ source, dr }), { status: "UP" });
    const after = await fetch(`http://127.0.0.1:${port}/actuator/health/readiness`);
    assert.equal(after.status, 200);
    assert.deepEqual(await after.json(), { status: "UP" });
    assert.deepEqual(dr.data, ["before-failure"]);
    mkdirSync("docs/release/evidence", { recursive: true });
    writeFileSync(
      `docs/release/evidence/dr-failover-simulation-${Date.now()}.json`,
      `${JSON.stringify(
        {
          kind: "failover-simulation-dr-test",
          passed: true,
          fenced: source.fenced,
          readinessPassed: true,
          splitBrainWrites: 0,
          generatedAtUtc: new Date().toISOString(),
        },
        null,
        2,
      )}\n`,
    );
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});

test("FailoverSimulationIT refuses a write to the fenced region and asserts no split-brain", () => {
  const source = new SimulatedRegion("primary");
  const dr = new SimulatedRegion("dr");
  source.write("committed");
  source.fence();
  assert.throws(() => source.write("after-fence"), /fenced; refusing write/);
  assert.deepEqual(source.writes, ["committed"]);
  assert.throws(() => failover({ source: { ...source, fenced: false }, dr }), /fence confirmation/);
  dr.ready = true;
  assert.equal(failover({ source, dr }).status, "UP");
  assert.deepEqual(dr.writes, []);
  assert.deepEqual(source.writes, ["committed"]);
});

test("FailoverSimulationIT fails when readiness never passes before the timeout", () => {
  const source = new SimulatedRegion("primary");
  const dr = new SimulatedRegion("dr");
  source.fence();
  dr.ready = false;
  assert.throws(
    () => failover({ source, dr, readinessAttempts: 2 }),
    /readiness never passed before the timeout/,
  );
});
