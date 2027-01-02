#!/usr/bin/env node
/**
 * Full-stack local demo smoke (issue #746).
 *
 * Drives one real business journey against the running Compose stack through the public
 * HTTP APIs: seed tenant and login, publish and start a workflow, submit a form, approve
 * and reject tasks, upload clean and infected documents, observe the completion
 * notification and analytics aggregate, ask the Copilot and verify tracing readiness.
 * Every assertion checks observable state, not only an HTTP 200.
 *
 * Usage:
 *   node infra/scripts/smoke-demo.mjs [--base-url http://localhost:8080]
 *     [--frontend-url http://localhost:3000] [--skip-readiness-negative]
 *     [--evidence docs/smoke/2027-01-02-local-demo.json]
 */
import { spawnSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import process from "node:process";
import { fileURLToPath, pathToFileURL } from "node:url";

import { createSession } from "../observability/prove-observability.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = resolve(HERE, "../..");
const CLEAN_PDF = Buffer.from(
  "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n",
  "utf8",
);
// Standard EICAR test string: ClamAV must mark the upload INFECTED.
const EICAR = Buffer.from(
  "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*",
  "utf8",
);

const sleep = (ms) => new Promise((resolvePromise) => setTimeout(resolvePromise, ms));

export function assertReadiness(response, body) {
  if (response.status !== 200 || body?.status !== "UP") {
    throw new Error(
      `readiness must be 200 UP, got ${response.status} ${JSON.stringify(body?.status ?? body)}`,
    );
  }
  return body;
}

export function assertPublished(definition) {
  if (definition?.status !== "PUBLISHED") {
    throw new Error(`workflow definition must be PUBLISHED, got ${definition?.status}`);
  }
  return definition;
}

export function assertInstanceState(instance, expected) {
  if (instance?.state !== expected) {
    throw new Error(`workflow instance must be ${expected}, got ${instance?.state}`);
  }
  return instance;
}

export function assertTaskState(task, expected) {
  if (task?.status !== expected) {
    throw new Error(`task must be ${expected}, got ${task?.status}`);
  }
  return task;
}

export function assertDocumentState(version, expected) {
  if (version?.scanStatus !== expected) {
    throw new Error(`document scan status must be ${expected}, got ${version?.scanStatus}`);
  }
  const shouldDownload = expected === "PROMOTED";
  if (Boolean(version?.downloadable) !== shouldDownload) {
    throw new Error(
      `document downloadable must be ${shouldDownload} in ${expected}, got ${version?.downloadable}`,
    );
  }
  return version;
}

export function assertBlockedDownload(response, status = 403) {
  if (response.status !== status) {
    throw new Error(`infected document download must be ${status}, got ${response.status}`);
  }
  return response;
}

export function assertNotification(notifications, businessKey) {
  const match = (Array.isArray(notifications) ? notifications : []).find(
    (entry) => entry?.businessKey === businessKey,
  );
  if (!match) {
    throw new Error(`notification ${businessKey} was not delivered`);
  }
  if (match.templateKey !== "workflow-completed") {
    throw new Error(`notification template must be workflow-completed, got ${match.templateKey}`);
  }
  return match;
}

export function assertAnalytics(summary, eventType, minimum = 1) {
  const row = (Array.isArray(summary) ? summary : []).find(
    (entry) => entry?.eventType === eventType,
  );
  const count = Number(row?.count ?? 0);
  if (count < minimum) {
    throw new Error(`analytics ${eventType} count must be >= ${minimum}, got ${count}`);
  }
  return row;
}

export function assertCopilotResponse(body, correlationId) {
  if (!body || typeof body !== "object") {
    throw new Error("copilot response must be an object");
  }
  if (body.correlation_id !== correlationId) {
    throw new Error(`copilot correlation_id must echo ${correlationId}, got ${body.correlation_id}`);
  }
  if (typeof body.answer !== "string" || body.answer.trim() === "") {
    throw new Error("copilot answer must be a non-empty string");
  }
  const citations = body.citations ?? body.data?.citations ?? [];
  const explicitNoAnswer =
    /(don't know|do not know|no answer|no document|could not find|couldn't find|not find.*answer)/i.test(
      body.answer,
    );
  if (!(Array.isArray(citations) && citations.length > 0) && !explicitNoAnswer) {
    throw new Error(
      `copilot must return a citation or an explicit no-answer response (action=${body.action}, answer=${body.answer})`,
    );
  }
  return body;
}

export function assertTracing(output, status) {
  if (status !== 0 || !output.includes("verify-tracing: OK")) {
    throw new Error(`verify-tracing must succeed, got status ${status}: ${output.trim()}`);
  }
  return output;
}

export function assertPdfDownload(response, text) {
  if (!response.ok || typeof text !== "string" || !text.includes("%PDF-1.4")) {
    throw new Error("promoted document bytes must be downloadable");
  }
  return response;
}

export function assertFrontendShell(response, bodyText) {
  if (response.status !== 200 || typeof bodyText !== "string" || bodyText.length === 0) {
    throw new Error(`frontend shell must render while degraded, got ${response.status}`);
  }
  if (/white screen|application error/i.test(bodyText)) {
    throw new Error("frontend shows a blank or application error page while degraded");
  }
  return response;
}

export function expectStatus(response, expected, label) {
  if (response.status !== expected) {
    throw new Error(`${label} failed: ${response.status}`);
  }
  return response;
}

export function expectStatusIn(response, statuses, label) {
  if (!statuses.includes(response.status)) {
    throw new Error(`${label} failed: ${response.status}`);
  }
  return response;
}

export function expectLength(value, expected, label) {
  if (asArray(value).length !== expected) {
    throw new Error(`${label}, got ${JSON.stringify(value)}`);
  }
  return value;
}

export function expectOk(response, label) {
  if (!response.ok) {
    throw new Error(`${label} failed: ${response.status}`);
  }
  return response;
}

export function asArray(value) {
  return Array.isArray(value) ? value : [];
}

export async function jsonBody(response) {
  try {
    return await response.json();
  } catch {
    return {};
  }
}

export async function pollUntil({ attempts = 90, intervalMs = 1000, probe }) {
  let last;
  for (let attempt = 0; attempt < attempts; attempt += 1) {
    last = await probe();
    if (last?.ok) return last.value;
    if (intervalMs > 0) await sleep(intervalMs);
  }
  throw new Error(`condition not met after ${attempts} attempts: ${JSON.stringify(last?.value)}`);
}

/**
 * Stops Redis to prove readiness fails closed with 503, keeps the frontend shell rendering and
 * restores the dependency. Injected exec/fetch make the control flow unit-testable.
 */
export async function runReadinessNegative({
  exec = (command, args) => spawnSync(command, args, { encoding: "utf8" }),
  compose = "infra/docker-compose.yml",
  baseUrl,
  frontendUrl,
  fetchImpl = fetch,
  pollOptions = { attempts: 30, intervalMs: 1000 },
}) {
  const composeArgs = ["compose", "-f", compose, "--profile", "full"];
  const result = exec("docker", [...composeArgs, "stop", "redis"]);
  if (result.status !== 0) {
    throw new Error(`stopping redis failed: ${result.stderr}`);
  }
  try {
    const degraded = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const response = await fetchImpl(`${baseUrl}/actuator/health/readiness`);
        return { ok: response.status === 503, value: response.status };
      },
    });
    const frontend = await fetchImpl(`${frontendUrl}/`);
    assertFrontendShell(frontend, await frontend.text());
    return { degradedStatus: degraded, frontendStatus: frontend.status };
  } finally {
    const restored = exec("docker", [...composeArgs, "start", "redis"]);
    if (restored.status !== 0) {
      throw new Error(`starting redis failed: ${restored.stderr}`);
    }
    await pollUntil({
      ...pollOptions,
      probe: async () => {
        const response = await fetchImpl(`${baseUrl}/actuator/health/readiness`);
        const body = await jsonBody(response);
        return { ok: response.status === 200 && body.status === "UP", value: response.status };
      },
    });
  }
}

export async function runDemoJourney({
  baseUrl = "http://localhost:8080",
  frontendUrl = "http://localhost:3000",
  fetchImpl = fetch,
  suffix = `${Date.now()}`,
  sessionFactory = createSession,
  verifyTracing = () => {
    const result = spawnSync("sh", ["scripts/verify-tracing.sh"], {
      cwd: REPO_ROOT,
      encoding: "utf8",
    });
    return { output: `${result.stdout}${result.stderr}`, status: result.status };
  },
  pollOptions = { attempts: 120, intervalMs: 1000 },
}) {
  const steps = [];
  const step = async (name, action) => {
    const detail = await action();
    steps.push({ name, status: "PASS", detail: detail ?? null });
    return detail;
  };

  await step("tracing pipeline", () => {
    const result = verifyTracing();
    assertTracing(result.output, result.status);
    return "verify-tracing.sh OK";
  });

  await step("backend readiness", async () => {
    const response = await fetchImpl(`${baseUrl}/actuator/health/readiness`);
    assertReadiness(response, await jsonBody(response));
    return "200 UP";
  });

  let session;
  await step("seed tenant and login", async () => {
    session = await sessionFactory({ baseUrl, fetchImpl, suffix: `smoke-${suffix}` });
    return { slug: session.slug, userId: session.userId, tenantId: session.tenantId };
  });
  const headers = { ...session.headers, "X-Tenant-Id": session.tenantId };
  const request = (path, options = {}) =>
    fetchImpl(`${baseUrl}${path}`, {
      ...options,
      headers: { ...headers, ...(options.headers ?? {}) },
    });

  const definition = await step("publish workflow", async () => {
    const created = await request("/api/v1/workflow-definitions", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name: `Demo smoke ${suffix}`,
        description: "Full-stack smoke journey",
        definitionJson: JSON.stringify({
          nodes: [
            { id: "start", type: "START", name: "Start" },
            { id: "end", type: "END", name: "End" },
          ],
          transitions: [{ from: "start", to: "end" }],
        }),
      }),
    });
    expectStatusIn(created, [200, 201], "workflow definition creation");
    const definitionRow = await jsonBody(created);
    const published = await request(`/api/v1/workflow-definitions/${definitionRow.id}/publish`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({}),
    });
    expectOk(published, "workflow publish");
    return assertPublished(await jsonBody(published));
  });

  const instance = await step("start workflow to COMPLETED", async () => {
    const started = await request("/api/v1/workflow-instances", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        workflowDefinitionId: definition.id,
        contextJson: JSON.stringify({ source: "smoke-demo" }),
      }),
    });
    expectOk(started, "workflow start");
    const instanceRow = await jsonBody(started);
    const completed = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const instancesResponse = await request("/api/v1/workflow-instances");
        const instances = await jsonBody(instancesResponse);
        const current = asArray(instances).find((entry) => entry.id === instanceRow.id);
        return { ok: current?.state === "COMPLETED", value: current };
      },
    });
    return assertInstanceState(completed, "COMPLETED");
  });

  await step("submit form", async () => {
    const form = await request("/api/v1/forms", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name: `Smoke form ${suffix}`,
        schemaJson: JSON.stringify({
          fields: [{ id: "name", type: "TEXT", required: true, minLength: 3 }],
        }),
      }),
    });
    expectStatus(form, 201, "form creation");
    const formRow = await jsonBody(form);
    const submitted = await request(`/api/v1/forms/${formRow.id}/submissions`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ dataJson: JSON.stringify({ name: "Smoke Demo" }) }),
    });
    expectStatus(submitted, 201, "form submission");
    const listed = await jsonBody(await request(`/api/v1/forms/${formRow.id}/submissions`));
    expectLength(listed, 1, "form submission must be listed once");
    return `form ${formRow.id} submission stored`;
  });

  await step("approve and reject tasks", async () => {
    const created = await request("/api/v1/tasks", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: `Smoke approve ${suffix}`,
        description: "Approved by smoke",
        assigneeId: session.userId,
      }),
    });
    expectStatus(created, 201, "task creation");
    const approvedTask = await jsonBody(created);

    const recreated = await request("/api/v1/tasks", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        title: `Smoke reject ${suffix}`,
        description: "Rejected by smoke",
        assigneeId: session.userId,
      }),
    });
    expectStatus(recreated, 201, "task creation");
    const rejectedTask = await jsonBody(recreated);

    const approveResponse = await request(`/api/v1/tasks/${approvedTask.id}/approve`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ comment: "smoke approval" }),
    });
    expectOk(approveResponse, "task approve");
    assertTaskState(await jsonBody(approveResponse), "APPROVED");

    const rejectResponse = await request(`/api/v1/tasks/${rejectedTask.id}/reject`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ comment: "smoke rejection" }),
    });
    expectOk(rejectResponse, "task reject");
    assertTaskState(await jsonBody(rejectResponse), "REJECTED");
    return "APPROVED and REJECTED stored";
  });

  await step("upload and scan clean document", async () => {
    const slotResponse = await request("/api/v1/documents", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name: `smoke-clean-${suffix}.pdf`,
        contentType: "application/pdf",
        size: CLEAN_PDF.length,
      }),
    });
    expectStatus(slotResponse, 201, "document slot creation");
    const slot = await jsonBody(slotResponse);
    assertDocumentState(slot.version, "QUARANTINED");
    const uploaded = await fetchImpl(slot.uploadUrl, {
      method: "PUT",
      headers: { "Content-Type": "application/pdf" },
      body: CLEAN_PDF,
    });
    expectOk(uploaded, "document upload");
    const promoted = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const listed = await jsonBody(await request("/api/v1/documents"));
        const current = asArray(listed).find((entry) => entry.fileId === slot.fileId);
        return { ok: current?.scanStatus === "PROMOTED", value: current };
      },
    });
    assertDocumentState(promoted, "PROMOTED");
    const download = await request(`/api/v1/documents/${slot.fileId}/download`);
    expectOk(download, "promoted download");
    const { downloadUrl } = await jsonBody(download);
    const bytes = await fetchImpl(downloadUrl);
    assertPdfDownload(bytes, await bytes.text());
    return `file ${slot.fileId} PROMOTED`;
  });

  await step("infected document stays blocked", async () => {
    const slotResponse = await request("/api/v1/documents", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name: `smoke-eicar-${suffix}.pdf`,
        contentType: "application/pdf",
        size: EICAR.length,
      }),
    });
    expectStatus(slotResponse, 201, "EICAR slot creation");
    const slot = await jsonBody(slotResponse);
    const uploaded = await fetchImpl(slot.uploadUrl, {
      method: "PUT",
      headers: { "Content-Type": "application/pdf" },
      body: EICAR,
    });
    expectOk(uploaded, "EICAR upload");
    const infected = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const listed = await jsonBody(await request("/api/v1/documents"));
        const current = asArray(listed).find((entry) => entry.fileId === slot.fileId);
        return { ok: current?.scanStatus === "INFECTED", value: current };
      },
    });
    assertDocumentState(infected, "INFECTED");
    const blocked = await request(`/api/v1/documents/${slot.fileId}/download`);
    assertBlockedDownload(blocked);
    return `file ${slot.fileId} INFECTED and download blocked`;
  });

  await step("notification delivery", async () => {
    const businessKey = `WORKFLOW_COMPLETED:${instance.id}`;
    const notification = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const notifications = await jsonBody(await request("/api/v1/notifications"));
        const match = asArray(notifications).find((entry) => entry.businessKey === businessKey);
        return { ok: Boolean(match), value: notifications };
      },
    });
    assertNotification(notification, businessKey);
    return businessKey;
  });

  await step("analytics event query", async () => {
    const summary = await pollUntil({
      ...pollOptions,
      probe: async () => {
        const rows = await jsonBody(await request("/api/v1/analytics/summary"));
        const row = asArray(rows).find((entry) => entry.eventType === "WORKFLOW_COMPLETED");
        return { ok: Number(row?.count ?? 0) >= 1, value: rows };
      },
    });
    assertAnalytics(summary, "WORKFLOW_COMPLETED", 1);
    return "WORKFLOW_COMPLETED >= 1";
  });

  await step("copilot query", async () => {
    const correlationId = `smoke-copilot-${suffix}`;
    const response = await request("/api/v1/copilot/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Correlation-Id": correlationId },
      body: JSON.stringify({
        message: "Search tenant documents for the leave policy",
        confirm_high_risk: false,
        idempotency_key: `smoke-${suffix}`,
      }),
    });
    expectOk(response, "copilot chat");
    const body = await jsonBody(response);
    assertCopilotResponse(body, correlationId);
    return `${body.action}: ${body.answer.slice(0, 80)}`;
  });

  return { ok: true, steps, session: { slug: session.slug, tenantId: session.tenantId } };
}

export function parseArgs(argv) {
  const options = {
    baseUrl: "http://localhost:8080",
    frontendUrl: "http://localhost:3000",
    skipReadinessNegative: false,
    evidence: null,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--base-url") options.baseUrl = argv[++index];
    else if (arg === "--frontend-url") options.frontendUrl = argv[++index];
    else if (arg === "--evidence") options.evidence = resolve(process.cwd(), argv[++index]);
    else if (arg === "--skip-readiness-negative") options.skipReadinessNegative = true;
  }
  return options;
}

export async function main({
  argv = process.argv.slice(2),
  runJourney = runDemoJourney,
  runNegative = runReadinessNegative,
  gitHead = () =>
    spawnSync("git", ["rev-parse", "HEAD"], {
      cwd: REPO_ROOT,
      encoding: "utf8",
    }).stdout.trim(),
  log = (line) => console.log(line),
} = {}) {
  const options = parseArgs(argv);
  const started = new Date().toISOString();
  const journey = await runJourney({
    baseUrl: options.baseUrl,
    frontendUrl: options.frontendUrl,
  });
  if (!options.skipReadinessNegative) {
    const negative = await runNegative({
      baseUrl: options.baseUrl,
      frontendUrl: options.frontendUrl,
    });
    journey.steps.push({
      name: "readiness fails closed when Redis stops",
      status: "PASS",
      detail: negative,
    });
  }
  const commit = gitHead();
  const evidence = {
    executedAt: started,
    finishedAt: new Date().toISOString(),
    commit,
    baseUrl: options.baseUrl,
    frontendUrl: options.frontendUrl,
    environment: "local Compose full profile",
    ok: true,
    steps: journey.steps,
  };
  for (const stepRow of journey.steps) {
    log(`PASS ${stepRow.name}: ${JSON.stringify(stepRow.detail)}`);
  }
  log(`Smoke demo passed: ${journey.steps.length} steps.`);
  if (options.evidence) {
    mkdirSync(dirname(options.evidence), { recursive: true });
    writeFileSync(options.evidence, `${JSON.stringify(evidence, null, 2)}\n`, "utf8");
    log(`Wrote ${options.evidence}`);
  }
  return evidence;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main().catch((error) => {
    console.error(`smoke-demo failed: ${error.message}`);
    process.exit(1);
  });
}
