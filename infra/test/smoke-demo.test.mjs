import assert from "node:assert/strict";
import { test } from "node:test";

import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import {
  asArray,
  assertAnalytics,
  assertBlockedDownload,
  assertCopilotResponse,
  assertDocumentState,
  assertFrontendShell,
  assertInstanceState,
  assertNotification,
  assertPdfDownload,
  assertPublished,
  assertReadiness,
  assertTaskState,
  assertTracing,
  expectLength,
  expectOk,
  expectStatus,
  expectStatusIn,
  jsonBody,
  main,
  parseArgs,
  pollUntil,
  runDemoJourney,
  runReadinessNegative,
} from "../scripts/smoke-demo.mjs";

const response = (status, body, text) => ({
  status,
  ok: status >= 200 && status < 300,
  async json() {
    return body ?? JSON.parse(text ?? "{}");
  },
  async text() {
    return text ?? JSON.stringify(body ?? {});
  },
});

const session = {
  slug: "smoke-test",
  tenantId: "tenant-1",
  userId: "user-1",
  headers: { Cookie: "SESSION=x", "X-XSRF-TOKEN": "csrf" },
};

function journeyFetch() {
  const state = {
    documents: [],
    notifications: [],
    analytics: [],
  };
  return async (url, options = {}) => {
    const path = new URL(url).pathname;
    const method = options.method ?? "GET";
    if (path === "/actuator/health/readiness") return response(200, { status: "UP" });
    if (path === "/api/v1/tenants") return response(201, {});
    if (path === "/api/v1/auth/login") {
      return {
        ...response(200, {}),
        headers: { getSetCookie: () => ["SESSION=fake; Path=/"] },
      };
    }
    if (path === "/api/v1/auth/csrf") {
      return {
        ...response(200, { token: "csrf-token" }),
        headers: { getSetCookie: () => [] },
      };
    }
    if (path === "/api/v1/auth/me") {
      return response(200, { id: "user-1", tenantId: "tenant-1" });
    }
    if (path === "/api/v1/workflow-definitions" && method === "POST") {
      return response(201, { id: "wf-1", status: "DRAFT" });
    }
    if (path === "/api/v1/workflow-definitions/wf-1/publish") {
      return response(200, { id: "wf-1", status: "PUBLISHED" });
    }
    if (path === "/api/v1/workflow-instances" && method === "POST") {
      return response(201, { id: "inst-1", state: "RUNNING" });
    }
    if (path === "/api/v1/workflow-instances") {
      return response(200, [{ id: "inst-1", state: "COMPLETED" }]);
    }
    if (path === "/api/v1/forms" && method === "POST") {
      return response(201, { id: "form-1" });
    }
    if (path === "/api/v1/forms/form-1/submissions" && method === "POST") {
      return response(201, { id: "sub-1" });
    }
    if (path === "/api/v1/forms/form-1/submissions") {
      return response(200, [{ id: "sub-1" }]);
    }
    if (path === "/api/v1/tasks" && method === "POST") {
      const body = JSON.parse(options.body);
      return response(201, {
        id: body.title.includes("approve") ? "task-approve" : "task-reject",
        status: "PENDING",
      });
    }
    if (path === "/api/v1/tasks/task-approve/approve") {
      return response(200, { id: "task-approve", status: "APPROVED" });
    }
    if (path === "/api/v1/tasks/task-reject/reject") {
      return response(200, { id: "task-reject", status: "REJECTED" });
    }
    if (path === "/api/v1/documents" && method === "POST") {
      const body = JSON.parse(options.body);
      const id = body.name.includes("clean") ? "file-clean" : "file-eicar";
      return response(201, {
        fileId: id,
        uploadUrl: `http://storage.local/${id}`,
        version: { fileId: id, scanStatus: "QUARANTINED", downloadable: false },
      });
    }
    if (path === "/api/v1/documents" && method === "GET") {
      return response(200, state.documents);
    }
    if (new URL(url).origin === "http://storage.local" && method === "PUT") {
      const id = url.split("/").pop();
      state.documents = state.documents.filter((entry) => entry.fileId !== id);
      state.documents.push({
        fileId: id,
        scanStatus: id === "file-clean" ? "PROMOTED" : "INFECTED",
        downloadable: id === "file-clean",
      });
      return response(200, {});
    }
    if (path.includes("/download")) {
      if (path.includes("file-eicar")) return response(403, {});
      return response(200, { downloadUrl: "http://storage.local/file-clean" });
    }
    if (url === "http://storage.local/file-clean") {
      return response(200, null, "%PDF-1.4 content");
    }
    if (path === "/api/v1/notifications") {
      state.notifications = [
        { businessKey: "WORKFLOW_COMPLETED:inst-1", templateKey: "workflow-completed" },
      ];
      return response(200, state.notifications);
    }
    if (path === "/api/v1/analytics/summary") {
      return response(200, [{ eventType: "WORKFLOW_COMPLETED", count: 1 }]);
    }
    if (path === "/api/v1/copilot/chat") {
      const correlationId = (options.headers ?? {})["X-Correlation-Id"];
      return response(200, {
        correlation_id: correlationId,
        answer: "I do not know the answer because no documents are indexed.",
        action: "chat",
        citations: [],
      });
    }
    throw new Error(`unexpected request ${method} ${url}`);
  };
}

test("assertions reject every incomplete or unsafe state", () => {
  assert.throws(() => assertReadiness(response(503, { status: "DOWN" }), { status: "DOWN" }), /200 UP/);
  assert.throws(() => assertPublished({ status: "DRAFT" }), /PUBLISHED/);
  assert.throws(() => assertInstanceState({ state: "RUNNING" }, "COMPLETED"), /COMPLETED/);
  assert.throws(() => assertTaskState({ status: "PENDING" }, "APPROVED"), /APPROVED/);
  assert.throws(
    () => assertDocumentState({ scanStatus: "CLEAN" }, "PROMOTED"),
    /scan status must be PROMOTED/,
  );
  assert.throws(
    () => assertDocumentState({ scanStatus: "PROMOTED", downloadable: false }, "PROMOTED"),
    /downloadable must be true/,
  );
  assert.throws(
    () => assertDocumentState({ scanStatus: "INFECTED", downloadable: true }, "INFECTED"),
    /downloadable must be false/,
  );
  assert.throws(() => assertBlockedDownload(response(200, {})), /must be 403/);
  assert.throws(() => assertNotification([], "WORKFLOW_COMPLETED:1"), /was not delivered/);
  assert.throws(
    () => assertNotification([{ businessKey: "k", templateKey: "other" }], "k"),
    /template must be workflow-completed/,
  );
  assert.throws(
    () => assertAnalytics([{ eventType: "WORKFLOW_COMPLETED", count: 0 }], "WORKFLOW_COMPLETED"),
    /count must be >= 1/,
  );
  assert.throws(() => assertCopilotResponse(null, "c"), /must be an object/);
  assert.throws(() => assertCopilotResponse({ correlation_id: "x", answer: "a" }, "c"), /correlation_id/);
  assert.throws(() => assertCopilotResponse({ correlation_id: "c", answer: " " }, "c"), /non-empty/);
  assert.throws(
    () => assertCopilotResponse({ correlation_id: "c", answer: "Here is the answer" }, "c"),
    /citation or an explicit no-answer/,
  );
  assert.throws(() => assertTracing("boom", 1), /verify-tracing must succeed/);
  assert.throws(() => assertPdfDownload(response(500, {}, ""), ""), /bytes must be downloadable/);
  assert.throws(() => assertPdfDownload(response(200, {}, "html"), "html"), /bytes must be downloadable/);
  assert.throws(() => assertFrontendShell(response(500, {}, ""), ""), /frontend shell/);
  assert.throws(
    () => assertFrontendShell(response(200, {}, "Application error"), "Application error"),
    /blank or application error/,
  );
});

test("accepts a citation response and an explicit no-answer response", () => {
  const cited = assertCopilotResponse(
    {
      correlation_id: "c",
      answer: "See the policy",
      citations: [{ documentId: "d1" }],
    },
    "c",
  );
  assert.equal(cited.citations.length, 1);
  const nested = assertCopilotResponse(
    {
      correlation_id: "c",
      answer: "Details",
      data: { citations: [{ documentId: "d2" }] },
    },
    "c",
  );
  assert.equal(nested.data.citations.length, 1);
});

test("pollUntil fails with the last observed value after the budget", async () => {
  await assert.rejects(
    pollUntil({ attempts: 2, intervalMs: 0, probe: async () => ({ ok: false, value: "pending" }) }),
    /condition not met after 2 attempts: "pending"/,
  );
  const value = await pollUntil({
    attempts: 2,
    intervalMs: 0,
    probe: async () => ({ ok: true, value: 42 }),
  });
  assert.equal(value, 42);
});

test("runDemoJourney drives the complete journey against a fake backend", async () => {
  const result = await runDemoJourney({
    baseUrl: "http://api.local",
    fetchImpl: journeyFetch(),
    verifyTracing: () => ({ output: "verify-tracing: OK\n", status: 0 }),
    pollOptions: { attempts: 3, intervalMs: 0 },
  });
  assert.equal(result.ok, true);
  const names = result.steps.map((step) => step.name);
  assert.deepEqual(names, [
    "tracing pipeline",
    "backend readiness",
    "seed tenant and login",
    "publish workflow",
    "start workflow to COMPLETED",
    "submit form",
    "approve and reject tasks",
    "upload and scan clean document",
    "infected document stays blocked",
    "notification delivery",
    "analytics event query",
    "copilot query",
  ]);
});

test("runReadinessNegative stops Redis, expects 503 and restores readiness", async () => {
  const calls = [];
  const responses = [response(503, { status: "DOWN" }), response(200, { status: "UP" })];
  const result = await runReadinessNegative({
    baseUrl: "http://api.local",
    frontendUrl: "http://web.local",
    exec: (command, args) => {
      calls.push([command, ...args].join(" "));
      return { status: 0, stderr: "" };
    },
    fetchImpl: async (url) => {
      if (new URL(url).origin === "http://web.local") return response(200, null, "<html>app</html>");
      return responses.shift() ?? response(200, { status: "UP" });
    },
    pollOptions: { attempts: 2, intervalMs: 0 },
  });
  assert.equal(result.degradedStatus, 503);
  assert.equal(result.frontendStatus, 200);
  assert.match(calls[0], /stop redis/);
  assert.match(calls[1], /start redis/);
});

test("runReadinessNegative fails closed when Redis cannot be stopped or restored", async () => {
  await assert.rejects(
    runReadinessNegative({
      baseUrl: "http://api.local",
      frontendUrl: "http://web.local",
      exec: () => ({ status: 1, stderr: "no docker" }),
      fetchImpl: async () => response(200, { status: "UP" }),
      pollOptions: { attempts: 1, intervalMs: 0 },
    }),
    /stopping redis failed: no docker/,
  );
  let calls = 0;
  await assert.rejects(
    runReadinessNegative({
      baseUrl: "http://api.local",
      frontendUrl: "http://web.local",
      exec: () => {
        calls += 1;
        return calls === 1
          ? { status: 0, stderr: "" }
          : { status: 1, stderr: "restart failed" };
      },
      fetchImpl: async () => response(503, { status: "DOWN" }),
      pollOptions: { attempts: 1, intervalMs: 0 },
    }),
    /starting redis failed: restart failed/,
  );
});

test("generic response helpers fail with the operation label", async () => {
  assert.throws(() => expectStatus(response(500, {}), 201, "create"), /create failed: 500/);
  assert.throws(() => expectStatusIn(response(400, {}), [200, 201], "create"), /create failed: 400/);
  assert.throws(() => expectOk(response(500, {}), "create"), /create failed: 500/);
  assert.throws(() => expectLength([1, 2], 1, "must be listed once"), /must be listed once/);
  assert.deepEqual(asArray(null), []);
  assert.deepEqual(asArray([1]), [1]);
  assert.deepEqual(await jsonBody({ async json() { throw new Error("bad"); } }), {});
});

test("parseArgs honours CLI flags and defaults", () => {
  const defaults = parseArgs([]);
  assert.equal(defaults.baseUrl, "http://localhost:8080");
  assert.equal(defaults.skipReadinessNegative, false);
  const parsed = parseArgs([
    "--base-url", "http://api:8080",
    "--frontend-url", "http://web:3000",
    "--evidence", "docs/smoke/out.json",
    "--skip-readiness-negative",
  ]);
  assert.equal(parsed.baseUrl, "http://api:8080");
  assert.equal(parsed.frontendUrl, "http://web:3000");
  assert.equal(parsed.skipReadinessNegative, true);
  assert.match(parsed.evidence, /docs\/smoke\/out.json$/);
});

test("main writes evidence and appends the readiness negative step", async () => {
  const dir = mkdtempSync(join(tmpdir(), "smoke-demo-"));
  try {
    const evidencePath = join(dir, "evidence.json");
    const lines = [];
    const evidence = await main({
      argv: ["--evidence", evidencePath],
      runJourney: async () => ({
        steps: [{ name: "step one", status: "PASS", detail: "ok" }],
      }),
      runNegative: async () => ({ degradedStatus: 503, frontendStatus: 200 }),
      gitHead: () => "abc123",
      log: (line) => lines.push(line),
    });
    assert.equal(evidence.commit, "abc123");
    assert.equal(evidence.steps.length, 2);
    assert.equal(evidence.steps[1].name, "readiness fails closed when Redis stops");
    assert.ok(lines.some((line) => line.startsWith("Wrote ")));
    const written = JSON.parse(readFileSync(evidencePath, "utf8"));
    assert.equal(written.ok, true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("main can skip the readiness negative check", async () => {
  const evidence = await main({
    argv: ["--skip-readiness-negative"],
    runJourney: async () => ({ steps: [] }),
    runNegative: async () => {
      throw new Error("must not run");
    },
  });
  assert.equal(evidence.steps.length, 0);
  assert.match(evidence.commit, /^[0-9a-f]{7,}$/);
});

test("runDemoJourney rejects when verify-tracing fails", async () => {
  await assert.rejects(
    runDemoJourney({
      baseUrl: "http://api.local",
      fetchImpl: async () => response(503, {}),
      verifyTracing: () => ({ output: "verify-tracing: FAIL", status: 1 }),
      pollOptions: { attempts: 1, intervalMs: 0 },
    }),
    /verify-tracing must succeed/,
  );
});
