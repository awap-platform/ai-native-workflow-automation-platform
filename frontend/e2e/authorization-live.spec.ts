import { expect, test, type APIRequestContext } from "@playwright/test";

import { identityPlans } from "../lib/e2eSeed";
import { E2E_API_URL, authenticatedHeaders, openIdentities, type Session } from "./identities";

/**
 * Real cross-tenant and object-level authorization on the live stack (issue 540).
 *
 * The mocked `authorization.spec.ts` proves the SPA renders a denial; this spec proves the *server*
 * refuses. Three identities exist: tenant A's admin, tenant B's admin and an EMPLOYEE inside tenant
 * A. Every assertion checks both the HTTP result and the absence of a state change, because a
 * 403 that still mutated something would be the worst outcome.
 */

const plans = identityPlans(process.env.E2E_SEED_SUFFIX ?? "local");
const SUFFIX = Date.now().toString(36);

interface TaskDto {
  id: string;
  status: string;
  assigneeId: string | null;
  title: string;
}

interface InstanceDto {
  id: string;
  state: string;
}

let admin: Session;
let otherTenant: Session;
let employee: Session;
let adminTask: TaskDto;
let employeeTask: TaskDto;
let instance: InstanceDto;

async function headers(session: Session): Promise<Record<string, string>> {
  return authenticatedHeaders(session.ctx, session.me.tenantId);
}

async function post(
  ctx: APIRequestContext,
  header: Record<string, string>,
  path: string,
  data: unknown,
) {
  return ctx.post(`${E2E_API_URL}${path}`, {
    headers: { ...header, "Content-Type": "application/json" },
    data,
  });
}

async function createTask(session: Session, title: string, assigneeId: string): Promise<TaskDto> {
  const response = await post(session.ctx, await headers(session), "/api/v1/tasks", {
    title,
    description: `Cross-tenant fixture ${SUFFIX}`,
    assigneeId,
  });
  expect(response.ok(), await response.text()).toBeTruthy();
  return (await response.json()) as TaskDto;
}

/** Publishes START -> TASK -> END and starts it, so tenant A owns a real instance. */
async function startInstance(session: Session): Promise<InstanceDto> {
  const definition = {
    nodes: [
      { id: "start", type: "START", name: "Start" },
      {
        id: "approve",
        type: "TASK",
        name: "Cross-tenant approval",
        config: { approvers: ["role:TENANT_ADMIN"] },
      },
      { id: "end", type: "END", name: "End" },
    ],
    transitions: [
      { from: "start", to: "approve" },
      { from: "approve", to: "end" },
    ],
  };
  const created = await post(session.ctx, await headers(session), "/api/v1/workflow-definitions", {
    name: `Authorization isolation ${SUFFIX}`,
    description: "Issue 540 cross-tenant fixture.",
    definitionJson: JSON.stringify(definition),
  });
  expect(created.ok(), await created.text()).toBeTruthy();
  const definitionId = ((await created.json()) as { id: string }).id;
  const published = await post(
    session.ctx,
    await headers(session),
    `/api/v1/workflow-definitions/${definitionId}/publish`,
    {},
  );
  expect(published.ok(), await published.text()).toBeTruthy();
  const started = await post(session.ctx, await headers(session), "/api/v1/workflow-instances", {
    workflowDefinitionId: definitionId,
    contextJson: JSON.stringify({ requestedBy: "e2e" }),
  });
  expect(started.ok(), await started.text()).toBeTruthy();
  return (await started.json()) as InstanceDto;
}

async function taskState(session: Session, taskId: string): Promise<TaskDto> {
  const list = await session.ctx.get(`${E2E_API_URL}/api/v1/tasks?scope=tenant`, {
    headers: await headers(session),
  });
  expect(list.ok(), await list.text()).toBeTruthy();
  const tasks = (await list.json()) as TaskDto[];
  const found = tasks.find((entry) => entry.id === taskId);
  expect(found, `task ${taskId} must still be visible to tenant A`).toBeTruthy();
  return found as TaskDto;
}

test.describe("cross-tenant authorization on the live stack", () => {
  test.beforeAll(async () => {
    const identities = await openIdentities(plans);
    admin = identities.tenantA;
    otherTenant = identities.tenantB;
    employee = identities.employee;
    adminTask = await createTask(admin, `Admin task ${SUFFIX}`, admin.me.id);
    employeeTask = await createTask(admin, `Employee task ${SUFFIX}`, employee.me.id);
    instance = await startInstance(admin);
  });

  test.afterAll(async () => {
    await Promise.all([admin?.ctx.dispose(), otherTenant?.ctx.dispose(), employee?.ctx.dispose()]);
  });

  test("tenant B cannot read, list or act on tenant A's tasks", { tag: "@negative" }, async () => {
    const before = (await taskState(admin, adminTask.id)).status;

    // 1. A foreign tenant must not see the row at all: its own tenant scope is empty.
    const list = await otherTenant.ctx.get(`${E2E_API_URL}/api/v1/tasks?scope=tenant`, {
      headers: await headers(otherTenant),
    });
    expect(list.ok(), await list.text()).toBeTruthy();
    expect((await list.json()) as TaskDto[]).toEqual([]);

    // 2. Reading the task's comments fails closed.
    const comments = await otherTenant.ctx.get(
      `${E2E_API_URL}/api/v1/tasks/${adminTask.id}/comments`,
      { headers: await headers(otherTenant) },
    );
    expect([403, 404]).toContain(comments.status());

    // 3. Acting on it fails closed and changes nothing. `/complete` only needs TASK_MANAGE,
    //    which tenant B's admin has, so a 403/404 here is the service refusing the row itself.
    const complete = await post(
      otherTenant.ctx,
      await headers(otherTenant),
      `/api/v1/tasks/${adminTask.id}/complete`,
      {},
    );
    expect([403, 404]).toContain(complete.status());

    // 4. Spoofing tenant A's header with tenant B's session is still refused.
    const spoofed = await otherTenant.ctx.get(
      `${E2E_API_URL}/api/v1/tasks/${adminTask.id}/comments`,
      { headers: { ...(await headers(otherTenant)), "X-Tenant-Id": admin.me.tenantId } },
    );
    expect([401, 403, 404]).toContain(spoofed.status());

    expect((await taskState(admin, adminTask.id)).status).toBe(before);
    expect(before).toBe("ASSIGNED");
  });

  test("tenant B cannot read tenant A's instances or documents", { tag: "@negative" }, async () => {
    const instanceResponse = await otherTenant.ctx.get(
      `${E2E_API_URL}/api/v1/workflow-instances/${instance.id}`,
      { headers: await headers(otherTenant) },
    );
    expect([403, 404]).toContain(instanceResponse.status());

    const logs = await otherTenant.ctx.get(
      `${E2E_API_URL}/api/v1/workflow-instances/${instance.id}/logs`,
      { headers: await headers(otherTenant) },
    );
    expect([403, 404]).toContain(logs.status());

    // Tenant B's document list is empty and an unknown id never resolves.
    const documents = await otherTenant.ctx.get(`${E2E_API_URL}/api/v1/documents`, {
      headers: await headers(otherTenant),
    });
    expect(documents.ok(), await documents.text()).toBeTruthy();
    expect((await documents.json()) as unknown[]).toEqual([]);

    const download = await otherTenant.ctx.get(
      `${E2E_API_URL}/api/v1/documents/00000000-0000-0000-0000-000000000000/download`,
      { headers: await headers(otherTenant) },
    );
    expect([403, 404]).toContain(download.status());

    // Tenant A still sees its own instance: the isolation is one-directional, not a broken stack.
    const own = await admin.ctx.get(`${E2E_API_URL}/api/v1/workflow-instances/${instance.id}`, {
      headers: await headers(admin),
    });
    expect(own.ok(), await own.text()).toBeTruthy();
  });

  test("an employee acts only on their own task", { tag: "@negative" }, async () => {
    // The tenant-wide scope is reserved for MANAGER and above.
    const tenantScope = await employee.ctx.get(`${E2E_API_URL}/api/v1/tasks?scope=tenant`, {
      headers: await headers(employee),
    });
    expect(tenantScope.status()).toBe(403);

    // The default scope is the caller's own work, so the admin's task is not in it.
    const mine = await employee.ctx.get(`${E2E_API_URL}/api/v1/tasks`, {
      headers: await headers(employee),
    });
    expect(mine.ok(), await mine.text()).toBeTruthy();
    const visible = (await mine.json()) as TaskDto[];
    const visibleIds = visible.map((entry) => entry.id);
    expect(visibleIds).toContain(employeeTask.id);
    expect(visibleIds).not.toContain(adminTask.id);

    // Object-level denial: the role may complete tasks, but not someone else's.
    const foreign = await post(
      employee.ctx,
      await headers(employee),
      `/api/v1/tasks/${adminTask.id}/complete`,
      {},
    );
    expect(foreign.status()).toBe(403);
    // AWAP-TASK-0002 (TASK_ACCESS_DENIED): the refusal names the object-level rule, not a status.
    expect(await foreign.text()).toContain("AWAP-TASK-0002");

    // Their own task still moves.
    const own = await post(
      employee.ctx,
      await headers(employee),
      `/api/v1/tasks/${employeeTask.id}/complete`,
      {},
    );
    expect(own.ok(), await own.text()).toBeTruthy();
    expect((await taskState(admin, adminTask.id)).status).toBe("ASSIGNED");
  });

  test("the Copilot cannot complete a foreign task", { tag: "@negative" }, async () => {
    const before = (await taskState(admin, adminTask.id)).status;
    const message = "complete the task";
    const preview = await post(
      otherTenant.ctx,
      await headers(otherTenant),
      "/api/v1/copilot/chat",
      {
        message,
        action: "complete_task",
        context: { taskId: adminTask.id, decision: "approve", comment: "cross-tenant copilot" },
        idempotency_key: `xt-copilot-${SUFFIX}`,
      },
    );
    expect(preview.ok(), await preview.text()).toBeTruthy();
    const previewBody = (await preview.json()) as {
      data?: { proposalId?: string; proposalHash?: string };
    };
    const proposal = previewBody.data ?? {};
    expect(proposal.proposalId, "the preview must issue a proposal").toBeTruthy();

    const confirmation = await post(
      otherTenant.ctx,
      await headers(otherTenant),
      "/api/v1/copilot/chat",
      {
        message,
        action: "complete_task",
        context: { taskId: adminTask.id, decision: "approve", comment: "cross-tenant copilot" },
        confirm_high_risk: true,
        proposal_id: proposal.proposalId,
        proposal_hash: proposal.proposalHash,
        idempotency_key: `xt-copilot-${SUFFIX}`,
      },
    );
    expect(confirmation.ok(), await confirmation.text()).toBeTruthy();
    const body = (await confirmation.json()) as {
      tool_calls: { name: string; ok: boolean }[];
      requires_human_approval: boolean;
    };

    // The tool is attempted but the backend refuses it; no state changed.
    const tool = body.tool_calls.find((call) => call.name === "complete_task");
    expect(tool, "the Copilot must have tried the tool call").toBeTruthy();
    expect(tool?.ok).toBe(false);
    expect(body.requires_human_approval).toBe(true);
    expect((await taskState(admin, adminTask.id)).status).toBe(before);
  });
});
