import { expect, request, type APIRequestContext } from "@playwright/test";
import {
  seedEmployee,
  type EmployeeSeedResult,
  type IdentityPlans,
  type SeedPlan,
} from "../lib/e2eSeed";

/**
 * Login and seeding helpers for the multi-identity, live-stack journeys (issue 540).
 *
 * Every identity gets its own `APIRequestContext`, so the session cookie of tenant A's admin can
 * never leak into a request made as tenant B's admin or as the employee. The specs assert the
 * server's answer, never a cookie: a spoofed header must still fail.
 */
export const E2E_API_URL = process.env.E2E_API_URL ?? "http://localhost:8080";

export interface Me {
  id: string;
  tenantId: string;
}

export interface Session {
  ctx: APIRequestContext;
  me: Me;
}

/** The readable XSRF cookie, bootstrapped through the CSRF-exempt endpoint when absent. */
export async function xsrfHeaders(ctx: APIRequestContext): Promise<Record<string, string>> {
  let cookie = (await ctx.storageState()).cookies.find((entry) => entry.name === "XSRF-TOKEN");
  if (!cookie?.value) {
    await ctx.get(`${E2E_API_URL}/api/v1/auth/csrf`);
    cookie = (await ctx.storageState()).cookies.find((entry) => entry.name === "XSRF-TOKEN");
  }
  expect(cookie?.value, "the backend must issue an XSRF token").toBeTruthy();
  return { "X-XSRF-TOKEN": decodeURIComponent(cookie?.value ?? "") };
}

/** Tenant + CSRF headers a tenant-scoped mutation needs. */
export async function authenticatedHeaders(
  ctx: APIRequestContext,
  tenantId: string,
): Promise<Record<string, string>> {
  return { "X-Tenant-Id": tenantId, ...(await xsrfHeaders(ctx)) };
}

/** Logs in and returns the isolated context plus the server's view of the caller. */
export async function signIn(
  plan: SeedPlan,
  email: string = plan.adminEmail,
  password: string = plan.adminPassword,
): Promise<Session> {
  const ctx = await request.newContext();
  const response = await ctx.post(`${E2E_API_URL}/api/v1/auth/login`, {
    headers: { "Content-Type": "application/json" },
    data: { tenantSlug: plan.slug, email, password },
  });
  expect(response.ok(), await response.text()).toBeTruthy();
  const me = await ctx.get(`${E2E_API_URL}/api/v1/auth/me`);
  expect(me.ok(), await me.text()).toBeTruthy();
  return { ctx, me: (await me.json()) as Me };
}

/**
 * Creates the employee inside tenant A. The invitation is tenant-scoped and CSRF-protected, so the
 * admin session is established first and reused for the invitation.
 */
export async function seedEmployeeIdentity(plans: IdentityPlans): Promise<EmployeeSeedResult> {
  const admin = await signIn(plans.tenantA);
  try {
    const headers = await authenticatedHeaders(admin.ctx, admin.me.tenantId);
    return await seedEmployee(
      async (url, init) => {
        const response = await admin.ctx.fetch(url, init);
        return { ok: response.ok(), status: response.status(), text: () => response.text() };
      },
      E2E_API_URL,
      admin.me.tenantId,
      headers,
      plans.employee,
    );
  } finally {
    await admin.ctx.dispose();
  }
}

/** Opens every identity the cross-tenant journeys need. The caller owns disposal. */
export async function openIdentities(plans: IdentityPlans): Promise<{
  tenantA: Session;
  tenantB: Session;
  employee: Session;
}> {
  const tenantA = await signIn(plans.tenantA);
  const tenantB = await signIn(plans.tenantB);
  const employee = await signIn(
    plans.tenantA,
    plans.employee.email,
    plans.employee.employeePassword,
  );
  return { tenantA, tenantB, employee };
}
