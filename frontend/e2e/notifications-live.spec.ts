import { expect, test, type APIRequestContext, type APIResponse } from "@playwright/test";

import { identityPlans } from "../lib/e2eSeed";
import {
  E2E_API_URL,
  authenticatedHeaders,
  openIdentities,
  type Session,
} from "./identities";

/**
 * Live-stack notification configuration and chat delivery wiring (issue #635).
 *
 * The stack profile allows `fake-webhook` through the documented test-only seam; production
 * keeps the strict provider allowlist. The receiver is the local Compose fake webhook.
 */
const plans = identityPlans(process.env.E2E_SEED_SUFFIX ?? "local");
const WEBHOOK_URL = process.env.E2E_FAKE_WEBHOOK_URL ?? "http://localhost:9099";
const RECEIVER_URL = "http://fake-webhook:9099/webhook";
const SUFFIX = Date.now().toString(36);

interface DestinationDto {
  id: string;
  channel: string;
  name: string;
  webhookMasked: string;
  enabled: boolean;
}

interface TestResultDto {
  ok: boolean;
  detail: string;
}

interface WebhookRequestDto {
  body: string;
  status: number;
}

let admin: Session;
let employee: Session;

async function headers(session: Session): Promise<Record<string, string>> {
  return authenticatedHeaders(session.ctx, session.me.tenantId);
}

async function post(
  ctx: APIRequestContext,
  header: Record<string, string>,
  path: string,
  data: unknown,
): Promise<APIResponse> {
  return ctx.post(`${E2E_API_URL}${path}`, {
    headers: { ...header, "Content-Type": "application/json" },
    data,
  });
}

async function controlWebhook(
  ctx: APIRequestContext,
  overrides: { failureRate?: number; failureStatus?: number; forceFailure?: boolean },
): Promise<void> {
  const response = await ctx.post(`${WEBHOOK_URL}/control`, { data: overrides });
  expect(response.ok(), await response.text()).toBeTruthy();
  const reset = await ctx.post(`${WEBHOOK_URL}/reset`);
  expect(reset.ok(), await reset.text()).toBeTruthy();
}

test.describe("live notification configuration and delivery", () => {
  test.beforeAll(async () => {
    const identities = await openIdentities(plans);
    admin = identities.tenantA;
    employee = identities.employee;
  });

  test.afterAll(async () => {
    await Promise.all([admin?.ctx.dispose(), employee?.ctx.dispose()]);
  });

  test("configures a Teams destination and probes the local receiver", async () => {
    await controlWebhook(admin.ctx, { failureRate: 0, failureStatus: 500, forceFailure: false });
    const created = await post(
      admin.ctx,
      await headers(admin),
      "/api/v1/admin/chat-destinations",
      { channel: "TEAMS", name: `Live ${SUFFIX}`, webhookUrl: RECEIVER_URL },
    );
    expect(created.ok(), await created.text()).toBeTruthy();
    const destination = (await created.json()) as DestinationDto;
    expect(destination.webhookMasked).toBe("http://fake-webhook/***");
    expect(destination.webhookMasked).not.toContain("/webhook");

    const probe = await post(
      admin.ctx,
      await headers(admin),
      `/api/v1/admin/chat-destinations/${destination.id}/test`,
      {},
    );
    expect(probe.ok(), await probe.text()).toBeTruthy();
    expect(((await probe.json()) as TestResultDto).ok).toBe(true);

    const received = await admin.ctx.get(`${WEBHOOK_URL}/requests`);
    expect(received.ok()).toBeTruthy();
    const requests = (await received.json()) as WebhookRequestDto[];
    expect(requests.some((entry) => entry.status === 200 && entry.body.includes("connection test")))
      .toBe(true);

    const inbox = await admin.ctx.get(`${E2E_API_URL}/api/v1/notifications`, {
      headers: await headers(admin),
    });
    expect(inbox.ok(), await inbox.text()).toBeTruthy();
    expect(Array.isArray(await inbox.json())).toBe(true);
  });

  test("observes 500 then 200, rejects disallowed hosts without saving and rate limits probes", async () => {
    const list = await admin.ctx.get(`${E2E_API_URL}/api/v1/admin/chat-destinations`, {
      headers: await headers(admin),
    });
    expect(list.ok()).toBeTruthy();
    const before = ((await list.json()) as DestinationDto[]).length;

    const rejected = await post(admin.ctx, await headers(admin), "/api/v1/admin/chat-destinations", {
      channel: "SLACK",
      name: `Bad ${SUFFIX}`,
      webhookUrl: "https://evil.example/hook",
    });
    expect(rejected.status()).toBe(400);
    const after = await admin.ctx.get(`${E2E_API_URL}/api/v1/admin/chat-destinations`, {
      headers: await headers(admin),
    });
    expect(((await after.json()) as DestinationDto[]).length).toBe(before);

    await controlWebhook(admin.ctx, { forceFailure: true, failureStatus: 500 });
    const failing = await post(admin.ctx, await headers(admin), "/api/v1/admin/chat-destinations/test", {
      channel: "TEAMS",
      webhookUrl: RECEIVER_URL,
    });
    expect(failing.ok()).toBeTruthy();
    const failure = (await failing.json()) as TestResultDto;
    expect(failure.ok).toBe(false);
    expect(failure.detail).toContain("HTTP 500");

    await controlWebhook(admin.ctx, { forceFailure: false });
    const recovered = await post(admin.ctx, await headers(admin), "/api/v1/admin/chat-destinations/test", {
      channel: "TEAMS",
      webhookUrl: RECEIVER_URL,
    });
    expect(((await recovered.json()) as TestResultDto).ok).toBe(true);

    let limited = false;
    for (let attempt = 0; attempt < 8 && !limited; attempt += 1) {
      const response = await post(admin.ctx, await headers(admin), "/api/v1/admin/chat-destinations/test", {
        channel: "TEAMS",
        webhookUrl: RECEIVER_URL,
      });
      limited = response.status() === 429;
    }
    expect(limited).toBe(true);
  });

  test("persists preference fallback configuration and hides admin controls for non-admins", async () => {
    const update = await admin.ctx.put(`${E2E_API_URL}/api/v1/admin/notification-preferences`, {
      headers: { ...(await headers(admin)), "Content-Type": "application/json" },
      data: {
        preferences: [
          { category: "TASK", channel: "EMAIL", enabled: false },
          { category: "TASK", channel: "WEB", enabled: true },
        ],
      },
    });
    expect(update.ok(), await update.text()).toBeTruthy();
    const saved = (await update.json()) as {
      preferences: { category: string; channel: string; enabled: boolean }[];
    };
    expect(saved.preferences).toContainEqual({ category: "TASK", channel: "EMAIL", enabled: false });
    expect(saved.preferences).toContainEqual({ category: "TASK", channel: "WEB", enabled: true });

    const employeeList = await employee.ctx.get(`${E2E_API_URL}/api/v1/admin/chat-destinations`, {
      headers: await headers(employee),
    });
    expect(employeeList.status()).toBe(403);
    const employeePreferences = await employee.ctx.get(
      `${E2E_API_URL}/api/v1/admin/notification-preferences`,
      { headers: await headers(employee) },
    );
    expect(employeePreferences.status()).toBe(403);
  });
});
