import { expect, test, type Page } from "@playwright/test";

/**
 * Federated sign-out (mock mode). The backend logout endpoint and the IdP end-session page are
 * stubbed at the network layer, so the browser flow is proven without a backend or identity
 * provider.
 */
const API = "**/api/v1/**";
const IDP_LOGOUT = "https://idp.example.com/logout**";

async function seedSession(page: Page): Promise<void> {
  await page.context().addCookies([
    { name: "awap_session", value: "1", url: "http://localhost:3000", sameSite: "Lax" },
    { name: "awap_tenant", value: "tenant-a", url: "http://localhost:3000", sameSite: "Lax" },
    { name: "awap_role", value: "TENANT_ADMIN", url: "http://localhost:3000", sameSite: "Lax" },
    { name: "XSRF-TOKEN", value: "csrf-token", url: "http://localhost:3000", sameSite: "Lax" },
  ]);
}

async function mockShell(page: Page): Promise<void> {
  await page.route(`${API}auth/me`, (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        id: "user-1",
        tenantId: "tenant-a",
        email: "ada@acme.com",
        fullName: "Ada Lovelace",
        role: "TENANT_ADMIN",
      }),
    }),
  );
  await page.route(`${API}auth/tenants`, (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify([{ tenantId: "tenant-a", role: "TENANT_ADMIN" }]),
    }),
  );
  await page.route(`${API}tasks`, (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: "[]" }),
  );
  await page.route(`${API}workflow-instances`, (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: "[]" }),
  );
  await page.route(`${API}notifications/unread-count`, (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: '{"count":0}' }),
  );
  await page.route(`${API}analytics/overview**`, (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ dashboard: { dailyTotals: [] }, eventTotals: [], totalEvents: 0 }),
    }),
  );
}

test.describe("sso logout", () => {
  test("signs out an SSO session and reaches the configured end-session URL", async ({ page }) => {
    await seedSession(page);
    await mockShell(page);
    const logoutRequests: { method: string; body: string }[] = [];
    const endSessionUrl =
      "https://idp.example.com/logout?client_id=awap-client&post_logout_redirect_uri=http%3A%2F%2Flocalhost%3A3000%2F";
    await page.route(`${API}auth/sso/logout`, async (route) => {
      logoutRequests.push({
        method: route.request().method(),
        body: route.request().postData() ?? "",
      });
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({ redirectUrl: endSessionUrl }),
      });
    });
    await page.route(IDP_LOGOUT, (route) =>
      route.fulfill({
        status: 200,
        contentType: "text/html",
        body: "<html><body><h1>Signed out at the identity provider</h1></body></html>",
      }),
    );

    await page.goto("/dashboard");
    await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

    await page.getByRole("button", { name: "Log out" }).click();

    await expect(page).toHaveURL(endSessionUrl);
    await expect(
      page.getByRole("heading", { name: "Signed out at the identity provider" }),
    ).toBeVisible();
    expect(logoutRequests).toHaveLength(1);
    expect(logoutRequests[0]).toMatchObject({ method: "POST", body: "{}" });
    const cookies = await page.context().cookies("http://localhost:3000");
    expect(cookies.find((cookie) => cookie.name === "awap_session")).toBeUndefined();
  });

  test("a password session with no redirect URL lands on the sign-in page", async ({ page }) => {
    await seedSession(page);
    await mockShell(page);
    await page.route(`${API}auth/sso/logout`, (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({ redirectUrl: "" }),
      }),
    );

    await page.goto("/dashboard");
    await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

    await page.getByRole("button", { name: "Log out" }).click();

    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
  });
});
