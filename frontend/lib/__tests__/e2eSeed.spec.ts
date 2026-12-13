import {
  employeeEmail,
  identityPlans,
  seedEmployee,
  seedPlan,
  seedTenant,
  waitForReady,
  type FetchLike,
  type RequestInitLike,
  type ResponseLike,
} from "../e2eSeed";

function stubResponse(status: number, body = ""): ResponseLike {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => body,
  };
}

describe("seedPlan", () => {
  it("builds deterministic, collision-free fixtures from the run suffix", () => {
    const plan = seedPlan("1234-1");

    expect(plan.slug).toBe("e2e-1234-1");
    expect(plan.adminEmail).toBe("admin+1234-1@e2e.awap.dev");
    expect(seedPlan("1234-1")).toEqual(plan);
    expect(seedPlan("1234-2").slug).not.toBe(plan.slug);
  });

  it("sanitizes the suffix and falls back to a local marker", () => {
    expect(seedPlan("Run 42/abc").slug).toBe("e2e-run-42-abc");
    expect(seedPlan("   ").slug).toBe("e2e-local");
  });
});

describe("waitForReady", () => {
  it("retries until the endpoint answers 2xx", async () => {
    const sleep = jest.fn(async () => {});
    const responses = [stubResponse(503), stubResponse(200)];
    const fetchImpl = jest.fn(async () => responses.shift() as ResponseLike);

    await waitForReady(fetchImpl as unknown as FetchLike, "http://api/actuator/health", {
      attempts: 3,
      delayMs: 1,
      sleep,
    });

    expect(fetchImpl).toHaveBeenCalledTimes(2);
    expect(sleep).toHaveBeenCalledTimes(1);
  });

  it("fails after the attempt budget with the last status", async () => {
    const fetchImpl = jest.fn(async () => stubResponse(500));

    await expect(
      waitForReady(fetchImpl as unknown as FetchLike, "http://api/health", {
        attempts: 2,
        delayMs: 1,
        sleep: async () => {},
      }),
    ).rejects.toThrow(/Timed out waiting for http:\/\/api\/health .*500/);
    expect(fetchImpl).toHaveBeenCalledTimes(2);
  });

  it("reports connection errors in the failure message", async () => {
    const fetchImpl = jest.fn(async () => {
      throw new Error("ECONNREFUSED");
    });

    await expect(
      waitForReady(fetchImpl as unknown as FetchLike, "http://api/health", {
        attempts: 1,
        delayMs: 1,
        sleep: async () => {},
      }),
    ).rejects.toThrow(/ECONNREFUSED/);
  });
});

describe("seedTenant", () => {
  const plan = seedPlan("9");

  it("posts the registration payload and reports a created tenant", async () => {
    const fetchImpl = jest.fn(async () => stubResponse(201));

    const result = await seedTenant(fetchImpl as unknown as FetchLike, "http://api", plan);

    expect(result).toEqual({ slug: "e2e-9", created: true });
    const [url, init] = fetchImpl.mock.calls[0] as unknown as [string, RequestInitLike];
    expect(url).toBe("http://api/api/v1/tenants");
    expect(JSON.parse(String(init.data))).toMatchObject({
      slug: "e2e-9",
      adminEmail: "admin+9@e2e.awap.dev",
    });
  });

  it("treats a duplicate tenant as an idempotent re-run", async () => {
    const fetchImpl = jest.fn(async () => stubResponse(409));

    await expect(
      seedTenant(fetchImpl as unknown as FetchLike, "http://api", plan),
    ).resolves.toEqual({
      slug: "e2e-9",
      created: false,
    });
  });

  it("throws with the response detail on failure", async () => {
    const fetchImpl = jest.fn(async () => stubResponse(500, "database unavailable"));

    await expect(seedTenant(fetchImpl as unknown as FetchLike, "http://api", plan)).rejects.toThrow(
      /status 500. database unavailable/,
    );
  });
});

describe("identityPlans", () => {
  const plans = identityPlans("1234-1");

  it("derives every identity from the run suffix", () => {
    expect(plans.tenantA.slug).toBe("e2e-1234-1");
    expect(plans.tenantB.slug).toBe("e2e-b-1234-1");
    // Emails are unique per tenant, but distinct values keep the two tenants readable in logs.
    expect(plans.tenantB.adminEmail).toBe("admin+b-1234-1@e2e.awap.dev");
    expect(plans.tenantA.adminEmail).not.toBe(plans.tenantB.adminEmail);
    expect(plans.employee.email).toBe("employee+1234-1@e2e.awap.dev");
  });

  it("is stable across processes and collision-free across runs", () => {
    expect(identityPlans("1234-1")).toEqual(plans);
    expect(identityPlans("1234-2").tenantB.slug).not.toBe(plans.tenantB.slug);
    expect(identityPlans("1234-2").employee.email).not.toBe(plans.employee.email);
    expect(employeeEmail("  Run 42/abc ")).toBe("employee+run-42-abc@e2e.awap.dev");
  });

  it("never shares a password the policy would reject", () => {
    expect(plans.employee.employeePassword.length).toBeGreaterThanOrEqual(12);
    expect(plans.employee.employeePassword).toMatch(/[A-Z]/);
    expect(plans.employee.employeePassword).toMatch(/[a-z]/);
    expect(plans.employee.employeePassword).toMatch(/\d/);
    expect(plans.employee.employeePassword).toMatch(/[^A-Za-z0-9]/);
  });
});

describe("seedEmployee", () => {
  const employee = identityPlans("9").employee;
  const headers = { "X-Tenant-Id": "tenant-a", "X-XSRF-TOKEN": "csrf" };

  it("invites a low-privilege user and accepts the invitation", async () => {
    const calls: { url: string; init: RequestInitLike | undefined }[] = [];
    const responses = [
      stubResponse(201, JSON.stringify({ token: "invite-token" })),
      stubResponse(200, JSON.stringify({ id: "employee-1" })),
    ];
    const fetchImpl = jest.fn(async (url: string, init?: RequestInitLike) => {
      calls.push({ url, init });
      return responses.shift() as ResponseLike;
    });

    const result = await seedEmployee(
      fetchImpl as unknown as FetchLike,
      "http://api",
      "tenant-a",
      headers,
      employee,
    );

    expect(result).toEqual({ ...employee, created: true });
    expect(calls[0]?.url).toBe("http://api/api/v1/tenants/tenant-a/invitations");
    expect(calls[0]?.init?.headers).toMatchObject(headers);
    expect(JSON.parse(String(calls[0]?.init?.data))).toEqual({
      email: employee.email,
      role: "EMPLOYEE",
    });
    expect(calls[1]?.url).toBe(
      "http://api/api/v1/tenant-invitations/invite-token/accept",
    );
    expect(JSON.parse(String(calls[1]?.init?.data))).toEqual({
      fullName: employee.fullName,
      password: employee.employeePassword,
    });
  });

  it("treats an existing invitation as an idempotent re-run", async () => {
    const fetchImpl = jest.fn(async () => stubResponse(409, "already invited"));

    const result = await seedEmployee(
      fetchImpl as unknown as FetchLike,
      "http://api",
      "tenant-a",
      headers,
      employee,
    );

    expect(result.created).toBe(false);
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it("treats an already-used invitation token as success", async () => {
    const responses = [
      stubResponse(201, JSON.stringify({ token: "used-token" })),
      stubResponse(409, "already accepted"),
    ];
    const fetchImpl = jest.fn(async () => responses.shift() as ResponseLike);

    await expect(
      seedEmployee(fetchImpl as unknown as FetchLike, "http://api", "tenant-a", headers, employee),
    ).resolves.toEqual({ ...employee, created: false });
  });

  it("fails loudly when the invitation is rejected or carries no token", async () => {
    const rejected = jest.fn(async () => stubResponse(500, "boom"));
    await expect(
      seedEmployee(rejected as unknown as FetchLike, "http://api", "tenant-a", headers, employee),
    ).rejects.toThrow(/Inviting .* failed with status 500. boom/);

    const noToken = jest.fn(async () => stubResponse(201, JSON.stringify({ id: "x" })));
    await expect(
      seedEmployee(noToken as unknown as FetchLike, "http://api", "tenant-a", headers, employee),
    ).rejects.toThrow(/carried no token/);
  });
});
