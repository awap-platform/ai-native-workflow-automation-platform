/** Deterministic E2E fixtures and readiness polling used by the Playwright global setup. */

export interface SeedPlan {
  slug: string;
  name: string;
  adminFullName: string;
  adminEmail: string;
  adminPassword: string;
}

export interface SeedResult {
  slug: string;
  created: boolean;
}

/** Minimal response shape shared by the Playwright API response and the test stubs. */
export interface ResponseLike {
  ok: boolean;
  status: number;
  text(): Promise<string>;
}

export interface RequestInitLike {
  method?: string;
  headers?: Record<string, string>;
  /** Request body; named `data` to match the Playwright API request options. */
  data?: string;
}

export type FetchLike = (input: string, init?: RequestInitLike) => Promise<ResponseLike>;

/** Builds collision-free but reproducible fixture values from a run suffix. */
export function seedPlan(suffix: string, slugPrefix = "e2e"): SeedPlan {
  const normalized =
    suffix
      .trim()
      .replace(/[^a-zA-Z0-9-]/g, "-")
      .toLowerCase() || "local";
  const slug = `${slugPrefix}-${normalized}`;
  return {
    slug,
    name: `E2E Tenant ${normalized}`,
    adminFullName: "E2E Admin",
    adminEmail: `admin+${normalized}@e2e.awap.dev`,
    adminPassword: "Str0ng-Passw0rd!",
  };
}

/** Polls a URL until it answers 2xx or the attempt budget is exhausted. */
export async function waitForReady(
  fetchImpl: FetchLike,
  url: string,
  options: { attempts: number; delayMs: number; sleep: (ms: number) => Promise<void> },
): Promise<void> {
  let lastStatus = "no response";
  for (let attempt = 1; attempt <= options.attempts; attempt++) {
    try {
      const response = await fetchImpl(url);
      if (response.ok) {
        return;
      }
      lastStatus = String(response.status);
    } catch (error) {
      lastStatus = error instanceof Error ? error.message : "request failed";
    }
    if (attempt < options.attempts) {
      await options.sleep(options.delayMs);
    }
  }
  throw new Error(
    `Timed out waiting for ${url} after ${options.attempts} attempts (${lastStatus}).`,
  );
}

/**
 * Registers the E2E tenant. A 409 means a previous run already seeded the same slug, which keeps
 * the suite idempotent and safe to re-run.
 */
export async function seedTenant(
  fetchImpl: FetchLike,
  apiUrl: string,
  plan: SeedPlan,
): Promise<SeedResult> {
  const response = await fetchImpl(`${apiUrl}/api/v1/tenants`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    data: JSON.stringify({
      slug: plan.slug,
      name: plan.name,
      adminEmail: plan.adminEmail,
      adminPassword: plan.adminPassword,
      adminFullName: plan.adminFullName,
    }),
  });
  if (response.status === 201 || response.status === 202) {
    return { slug: plan.slug, created: true };
  }
  if (response.status === 409) {
    return { slug: plan.slug, created: false };
  }
  const detail = await response.text().catch(() => "");
  throw new Error(
    `Seeding tenant ${plan.slug} failed with status ${response.status}. ${detail}`.trim(),
  );
}

/**
 * The second tenant and the low-privilege user the cross-tenant journeys need (issue 540).
 *
 * Object-level authorization is the highest-value regression class in this product, and a mocked
 * spec cannot prove that the server rejects a foreign tenant. Every value is derived from the run
 * suffix, so global setup can create the identities and the Playwright workers can rebuild the same
 * emails without passing a fixture file between processes.
 */
export interface EmployeePlan {
  fullName: string;
  email: string;
  employeePassword: string;
}

export interface IdentityPlans {
  /** Tenant A: the tenant the product journeys already seed. */
  tenantA: SeedPlan;
  /** Tenant B: exists only to prove that its admin cannot reach tenant A. */
  tenantB: SeedPlan;
  /** An EMPLOYEE in tenant A: object-level rules without tenant-wide rights. */
  employee: EmployeePlan;
}

/** Employee e-mail for a run suffix; the specs and the seed must agree on this. */
export function employeeEmail(suffix: string): string {
  const normalized =
    suffix
      .trim()
      .replace(/[^a-zA-Z0-9-]/g, "-")
      .toLowerCase() || "local";
  return `employee+${normalized}@e2e.awap.dev`;
}

export function identityPlans(suffix: string): IdentityPlans {
  const normalized =
    suffix
      .trim()
      .replace(/[^a-zA-Z0-9-]/g, "-")
      .toLowerCase() || "local";
  return {
    tenantA: seedPlan(suffix),
    // A distinct admin e-mail keeps the two tenants readable in logs; emails are unique per tenant.
    tenantB: {
      ...seedPlan(suffix, "e2e-b"),
      name: `E2E Tenant B ${normalized}`,
      adminEmail: `admin+b-${normalized}@e2e.awap.dev`,
    },
    employee: {
      fullName: "E2E Employee",
      email: employeeEmail(suffix),
      // The password policy (issue #509) is the same one the seeded admin uses.
      employeePassword: "Str0ng-Passw0rd!",
    },
  };
}

export interface EmployeeSeedResult extends EmployeePlan {
  created: boolean;
}

/**
 * Invites an EMPLOYEE to the tenant and accepts the invitation, idempotently.
 *
 * `adminHeaders` carries the admin's tenant and CSRF headers. A 409 on the invitation means a
 * previous attempt already created the user (a retried job or a re-run), so the accept call is
 * skipped; a 409 on the accept means the token was already used. Both are success for the caller.
 */
export async function seedEmployee(
  fetchImpl: FetchLike,
  apiUrl: string,
  tenantId: string,
  adminHeaders: Record<string, string>,
  employee: EmployeePlan,
): Promise<EmployeeSeedResult> {
  const invitation = await fetchImpl(`${apiUrl}/api/v1/tenants/${tenantId}/invitations`, {
    method: "POST",
    headers: { "Content-Type": "application/json", ...adminHeaders },
    data: JSON.stringify({ email: employee.email, role: "EMPLOYEE" }),
  });
  if (invitation.status === 409) {
    return { ...employee, created: false };
  }
  if (invitation.status !== 201) {
    throw new Error(
      `Inviting ${employee.email} failed with status ${invitation.status}. ${await invitation.text()}`.trim(),
    );
  }
  const parsed = JSON.parse(await invitation.text()) as { token?: unknown };
  const token = typeof parsed.token === "string" ? parsed.token : "";
  if (!token) {
    throw new Error("The invitation response carried no token.");
  }
  const accepted = await fetchImpl(
    `${apiUrl}/api/v1/tenant-invitations/${encodeURIComponent(token)}/accept`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      data: JSON.stringify({ fullName: employee.fullName, password: employee.employeePassword }),
    },
  );
  if (!accepted.ok && accepted.status !== 409) {
    throw new Error(
      `Accepting the invitation for ${employee.email} failed with status ${accepted.status}. ${await accepted.text()}`.trim(),
    );
  }
  return { ...employee, created: accepted.ok };
}
