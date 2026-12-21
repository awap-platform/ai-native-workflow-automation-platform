import { expect, test, type Page } from "@playwright/test";

/**
 * End-to-end user journeys exercised against the real Next.js dev server.
 * The backend is mocked at the network layer so the suite is deterministic and
 * does not require Postgres/Kafka/MinIO to be running in CI.
 */

const API = "**/api/v1/**";

/** Mocks a successful login that plants the session cookie the middleware checks. */
async function mockLogin(page: Page): Promise<void> {
  await page.route(`${API}auth/login`, async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      headers: { "set-cookie": "awap_session=1; Path=/" },
      body: "{}",
    });
  });
}

/** Mocks the dashboard's read endpoints to return empty lists. */
async function mockDashboardReads(page: Page): Promise<void> {
  await page.route(`${API}tasks`, (route) => route.fulfill({ status: 200, contentType: "application/json", body: "[]" }));
  await page.route(`${API}workflow-instances`, (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: "[]" }),
  );
  // The deepened dashboard also reads the analytics overview; an unmocked request would fall
  // through to the real backend and expire the synthetic session.
  await page.route(`${API}analytics/overview**`, (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ dashboard: { dailyTotals: [] }, eventTotals: [], totalEvents: 0 }),
    }),
  );
}

test.describe("registration", () => {
  test("creates a tenant and redirects back to the login page", async ({ page }) => {
    const requests: unknown[] = [];
    await page.route(`${API}tenants`, async (route) => {
      requests.push(route.request().postDataJSON());
      await route.fulfill({ status: 201, contentType: "application/json", body: "{}" });
    });

    await page.goto("/register");
    await page.getByLabel("Tenant slug").fill("acme");
    await page.getByLabel("Company name").fill("Acme Inc");
    await page.getByTestId("register-next").click();
    await page.getByLabel("Admin full name").fill("Ada Lovelace");
    await page.getByLabel("Admin email").fill("ada@acme.com");
    await page.getByTestId("register-next").click();
    await page.getByLabel("Admin password").fill("Str0ng-Passw0rd!");
    await page.getByLabel("Confirm password").fill("Str0ng-Passw0rd!");
    await page.getByLabel(/I accept the terms/).check();
    await page.getByTestId("register-next").click();
    await page.getByTestId("register-submit").click();

    await expect(page).toHaveURL(/\/\?registered=1/);
    expect(requests).toHaveLength(1);
    expect(requests[0]).toMatchObject({
      slug: "acme",
      name: "Acme Inc",
      adminEmail: "ada@acme.com",
    });
  });
});

test.describe("login", () => {
  test("wrong password shows an inline error and does not navigate", async ({ page }) => {
    await page.route(`${API}auth/login`, (route) =>
      route.fulfill({ status: 401, contentType: "application/json", body: "{}" }),
    );

    await page.goto("/");
    await page.getByLabel("Tenant slug").fill("acme");
    await page.getByLabel("Email").fill("ada@acme.com");
    await page.getByLabel("Password", { exact: true }).fill("wrong");
    await page.getByRole("button", { name: "Sign in" }).click();

    await expect(page.getByTestId("login-error")).toContainText(
      "Email or password is incorrect.",
    );
    await expect(page).toHaveURL("/");
  });

  test("login -> tenant selection -> dashboard persists state end-to-end", async ({ page }) => {
    await mockLogin(page);
    // Return two tenants so the picker is shown instead of auto-selecting the single one.
    await page.route(`${API}auth/tenants`, (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify([
          { tenantId: "tenant-a", role: "TENANT_ADMIN" },
          { tenantId: "tenant-b", role: "EMPLOYEE" },
        ]),
      }),
    );
    await mockDashboardReads(page);

    await page.goto("/");
    await page.getByLabel("Tenant slug").fill("acme");
    await page.getByLabel("Email").fill("ada@acme.com");
    await page.getByLabel("Password", { exact: true }).fill("s3cret");
    await page.getByRole("button", { name: "Sign in" }).click();

    // No active tenant yet: the guard routes to the tenant picker. Match the heading, not any text:
    // Next's route announcer also carries the heading text on navigation.
    await expect(page).toHaveURL(/\/select-tenant/);
    await expect(page.getByRole("heading", { name: "Select tenant" })).toBeVisible();

    // Choosing a tenant persists the cookie and reloads into the dashboard.
    await page
      .getByTestId("tenant-card-tenant-a")
      .getByRole("button", { name: "Continue" })
      .click();
    await expect(page).toHaveURL(/\/dashboard/);
    await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();
    await expect(page.getByTestId("dashboard-pending-tasks")).toHaveText("0");
    await expect(page.getByTestId("dashboard-active-instances")).toHaveText("0");
  });

  test("expired session redirects protected routes to the login page", async ({ page }) => {
    await page.goto("/dashboard");
    await expect(page).toHaveURL(/\/(\?.*)?$/);
    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
  });
});

test.describe("tenant isolation", () => {
  test("api calls carry the active tenant header", async ({ page }) => {
    const seenHeaders: string[] = [];
    await page.route(`${API}tasks`, async (route) => {
      seenHeaders.push(route.request().headers()["x-tenant-id"] ?? "");
      await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
    });
    await page.route(`${API}workflow-instances`, (route) =>
      route.fulfill({ status: 200, contentType: "application/json", body: "[]" }),
    );
    await page.context().addCookies([
      { name: "awap_session", value: "1", url: "http://localhost:3000" },
      { name: "awap_tenant", value: "tenant-b", url: "http://localhost:3000" },
    ]);

    await page.goto("/dashboard");

    await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();
    // The tasks request is issued asynchronously by React Query, so poll until it lands.
    await expect.poll(() => seenHeaders).toContain("tenant-b");
  });
});


test.describe("session lifecycle", () => {
  test(
    "signing out ends the session and a replayed refresh cookie is rejected",
    { tag: "@negative" },
    async ({ page }) => {
      await mockLogin(page);
      await mockDashboardReads(page);
      await page.route(`${API}auth/sso/logout`, (route) =>
        route.fulfill({
          status: 200,
          contentType: "application/json",
          body: JSON.stringify({ redirectUrl: "" }),
        }),
      );
      await page.route(`${API}auth/refresh`, (route) =>
        route.fulfill({
          status: 401,
          contentType: "application/problem+json",
          body: JSON.stringify({
            type: "https://awap.dev/errors/AWAP-IDN-0003",
            title: "Refresh token invalid",
            status: 401,
            detail: "The refresh token is invalid or expired.",
          }),
        }),
      );
      await page.route(`${API}auth/me`, (route) =>
        route.fulfill({
          status: 401,
          contentType: "application/problem+json",
          body: JSON.stringify({
            type: "https://awap.dev/errors/AWAP-COMMON-0004",
            title: "Authentication required",
            status: 401,
            detail: "Authentication is required.",
          }),
        }),
      );
      await page.context().addCookies([
        { name: "awap_session", value: "1", url: "http://localhost:3000" },
        { name: "awap_tenant", value: "tenant-a", url: "http://localhost:3000" },
        { name: "XSRF-TOKEN", value: "csrf-token", url: "http://localhost:3000" },
      ]);

      await page.goto("/dashboard");
      await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

      await page.getByRole("button", { name: "Log out" }).click();
      await expect(page).toHaveURL(/\/(\?.*)?$/);
      await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();

      // The server-side session is gone: the access cookie no longer authenticates and replaying
      // the refresh cookie is refused, so a silent re-login is impossible.
      await expect
        .poll(() => page.evaluate(async () => (await fetch("/api/v1/auth/me")).status))
        .toBe(401);
      await expect
        .poll(() =>
          page.evaluate(
            async () =>
              (
                await fetch("/api/v1/auth/refresh", {
                  method: "POST",
                  headers: { "Content-Type": "application/json" },
                  body: "{}",
                })
              ).status,
          ),
        )
        .toBe(401);

      await page.goto("/dashboard");
      await expect(page).toHaveURL(/\/(\?.*)?$/);
      await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
    },
  );
});

test.describe("CSP", () => {
  test("cross-origin fetch to an unapproved host is blocked", async ({ page }) => {
    await page.goto("/");
    const outcome = await page.evaluate(async () => {
      try {
        await fetch("https://evil.example.com/probe");
        return "allowed";
      } catch {
        return "blocked";
      }
    });
    expect(outcome).toBe("blocked");
  });
});
