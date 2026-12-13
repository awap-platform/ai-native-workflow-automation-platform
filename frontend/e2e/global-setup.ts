import { request } from "@playwright/test";
import { identityPlans, seedTenant, waitForReady, type FetchLike } from "../lib/e2eSeed";
import { seedEmployeeIdentity } from "./identities";

const SLEEP = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/**
 * Waits for the stack and seeds the E2E identities when E2E_LIVE_STACK=1 (the CI e2e job).
 *
 * Issue 540: the suite used to seed exactly one tenant and one admin, so cross-tenant and
 * low-permission journeys could only be mocked. Three identities are created here, idempotently:
 * tenant A's admin (the product journeys), tenant B's admin (only ever used to attempt access to
 * tenant A) and an EMPLOYEE inside tenant A (object-level rules without tenant-wide rights).
 *
 * The default local run keeps the mocked specs fast and dependency-free.
 */
export default async function globalSetup(): Promise<void> {
  if (process.env.E2E_LIVE_STACK !== "1") {
    return;
  }
  const baseUrl = process.env.E2E_BASE_URL ?? "http://localhost:3000";
  const apiUrl = process.env.E2E_API_URL ?? "http://localhost:8080";
  const plans = identityPlans(process.env.E2E_SEED_SUFFIX ?? "local");
  const context = await request.newContext();
  const fetchImpl: FetchLike = async (url, init) => {
    const response = await context.fetch(url, init);
    return {
      ok: response.ok(),
      status: response.status(),
      text: () => response.text(),
    };
  };
  try {
    await waitForReady(fetchImpl, `${apiUrl}/actuator/health`, {
      attempts: 60,
      delayMs: 5000,
      sleep: SLEEP,
    });
    await waitForReady(fetchImpl, baseUrl, { attempts: 60, delayMs: 5000, sleep: SLEEP });
    const seededA = await seedTenant(fetchImpl, apiUrl, plans.tenantA);
    const seededB = await seedTenant(fetchImpl, apiUrl, plans.tenantB);
    console.log(
      `E2E seed ${seededA.created ? "created" : "reused"} tenant ${seededA.slug}; ` +
        `${seededB.created ? "created" : "reused"} tenant ${seededB.slug}.`,
    );
    const employee = await seedEmployeeIdentity(plans);
    console.log(
      `E2E seed ${employee.created ? "created" : "reused"} employee ${employee.email} in tenant A.`,
    );
  } finally {
    await context.dispose();
  }
}
