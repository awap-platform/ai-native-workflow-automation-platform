import { expect, test, type Page, type Route } from "@playwright/test";

/**
 * Mock-mode notification settings journeys (issue #635). The admin APIs are held in memory by
 * route handlers so the destination and preference screens run without a backend.
 */
const API = "**/api/v1";
const DESTINATIONS = `${API}/admin/chat-destinations`;
const PREFERENCES = `${API}/admin/notification-preferences`;

const CORS_HEADERS = {
  "access-control-allow-origin": "http://localhost:3000",
  "access-control-allow-credentials": "true",
  "access-control-allow-methods": "GET, POST, PUT, PATCH, DELETE, OPTIONS",
  "access-control-allow-headers": "content-type, x-xsrf-token, x-tenant-id, accept",
};

interface Destination {
  id: string;
  channel: string;
  name: string;
  webhookMasked: string;
  enabled: boolean;
  createdAt: string;
  updatedAt: string;
}

interface Preference {
  category: string;
  channel: string;
  enabled: boolean;
}

async function json(route: Route, body: unknown, status = 200): Promise<void> {
  await route.fulfill({
    status,
    contentType: "application/json",
    headers: CORS_HEADERS,
    body: JSON.stringify(body),
  });
}

async function preflight(route: Route): Promise<void> {
  await route.fulfill({ status: 204, headers: CORS_HEADERS });
}

async function seedSession(page: Page, role: string): Promise<void> {
  await page.context().addCookies([
    { name: "awap_session", value: "1", url: "http://localhost:3000", sameSite: "Lax" },
    { name: "awap_tenant", value: "tenant-a", url: "http://localhost:3000", sameSite: "Lax" },
    { name: "awap_role", value: role, url: "http://localhost:3000", sameSite: "Lax" },
    { name: "XSRF-TOKEN", value: "csrf-token", url: "http://localhost:3000", sameSite: "Lax" },
  ]);
}

async function mockShell(page: Page): Promise<void> {
  await page.route(`${API}/actuator/health`, (route) => json(route, { status: "UP" }));
  await page.route(`${API}/auth/me`, (route) =>
    json(route, {
      id: "user-1",
      tenantId: "tenant-a",
      email: "ada@acme.com",
      fullName: "Ada Lovelace",
      role: "TENANT_ADMIN",
    }),
  );
  await page.route(`${API}/auth/tenants`, (route) =>
    json(route, [{ tenantId: "tenant-a", role: "TENANT_ADMIN" }]),
  );
  await page.route(`${API}/notifications/unread-count`, (route) => json(route, { count: 0 }));
  await page.route(`${API}/auth/csrf`, (route) => json(route, {}));
}

const DEFAULTS: Preference[] = [
  { category: "SECURITY", channel: "EMAIL", enabled: true },
  { category: "SECURITY", channel: "WEB", enabled: true },
  { category: "TASK", channel: "EMAIL", enabled: true },
  { category: "TASK", channel: "WEB", enabled: true },
];

test.describe("notification settings", () => {
  test("saves a Slack destination and shows the masked row", async ({ page }) => {
    await seedSession(page, "TENANT_ADMIN");
    await mockShell(page);
    let destinations: Destination[] = [];
    let payload: Record<string, unknown> | null = null;

    await page.route(DESTINATIONS, async (route) => {
      const method = route.request().method();
      if (method === "OPTIONS") return preflight(route);
      if (method === "GET") return json(route, destinations);
      payload = route.request().postDataJSON() as Record<string, unknown>;
      const created: Destination = {
        id: "dest-1",
        channel: String(payload.channel),
        name: String(payload.name),
        webhookMasked: "https://hooks.slack.com/***",
        enabled: true,
        createdAt: "2026-06-01T09:00:00Z",
        updatedAt: "2026-06-01T09:00:00Z",
      };
      destinations = [created];
      return json(route, created, 201);
    });

    await page.goto("/admin/chat-destinations");
    await page.getByTestId("destination-name").fill("Ops");
    await page
      .getByTestId("destination-url")
      .fill("https://hooks.slack.com/services/T000/B000/secret");
    await page.getByTestId("destination-create").click();

    await expect(page.getByTestId("chat-destination-row-dest-1")).toContainText(
      "https://hooks.slack.com/***",
    );
    await expect(page.getByTestId("chat-destination-row-dest-1")).not.toContainText("secret");
    expect(payload).toMatchObject({ channel: "SLACK", name: "Ops" });
  });

  test("rejects a non-allowlisted webhook URL with the server message", async ({ page }) => {
    await seedSession(page, "TENANT_ADMIN");
    await mockShell(page);
    await page.route(DESTINATIONS, async (route) => {
      const method = route.request().method();
      if (method === "OPTIONS") return preflight(route);
      if (method === "GET") return json(route, []);
      const body = route.request().postDataJSON() as { channel?: string; name?: string };
      await json(
        route,
        { title: "Validation failed", detail: `webhookUrl is not allowed for ${body.channel}.` },
        400,
      );
    });

    await page.goto("/admin/chat-destinations");
    await page.getByTestId("destination-name").fill("Bad");
    await page.getByTestId("destination-url").fill("https://evil.example/hook");
    await page.getByTestId("destination-create").click();

    await expect(page.getByTestId("chat-destination-error")).toContainText(
      "webhookUrl is not allowed for SLACK.",
    );
    await expect(page.getByTestId("destination-url")).toHaveValue("https://evil.example/hook");
  });

  test("toggles a preference and shows the saved state after reload", async ({ page }) => {
    await seedSession(page, "TENANT_ADMIN");
    await mockShell(page);
    let overrides: Preference[] = [];

    await page.route(PREFERENCES, async (route) => {
      const method = route.request().method();
      if (method === "OPTIONS") return preflight(route);
      if (method === "GET") {
        return json(route, { tenantId: "tenant-a", defaults: DEFAULTS, preferences: overrides });
      }
      const body = route.request().postDataJSON() as { preferences: Preference[] };
      overrides = body.preferences.filter(
        (entry) =>
          !DEFAULTS.some(
            (def) =>
              def.category === entry.category &&
              def.channel === entry.channel &&
              def.enabled === entry.enabled,
          ),
      );
      return json(route, { tenantId: "tenant-a", defaults: DEFAULTS, preferences: overrides });
    });

    await page.goto("/admin/notification-settings");
    const sms = page.getByTestId("toggle-TASK-SMS");
    await expect(sms).not.toBeChecked();
    await sms.check();
    await page.getByRole("button", { name: "Save preferences" }).click();
    await expect.poll(async () =>
      overrides.some(
        (entry) => entry.category === "TASK" && entry.channel === "SMS" && entry.enabled,
      ),
    ).toBe(true);

    await page.reload();
    await expect(page.getByTestId("toggle-TASK-SMS")).toBeChecked();
  });
});
