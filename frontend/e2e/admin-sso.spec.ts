import { expect, test, type Page, type Route } from "@playwright/test";

/**
 * Tenant SSO provider administration (mock mode). The admin API is held in memory by these routes
 * so create, edit, disable and delete journeys run without a backend or identity provider.
 */
const API = "**/api/v1";
const COLLECTION = `${API}/admin/sso-providers`;
const ITEM = `${API}/admin/sso-providers/*`;

interface ProviderBody {
  protocol: string;
  displayName: string;
  enabled: boolean;
  [key: string]: unknown;
}

interface StoredProvider extends ProviderBody {
  id: string;
  createdAt: string;
  updatedAt: string;
}

/** Field set the backend record always serialises, including empty protocol-specific fields. */
const SEMPTY = {
  issuer: "",
  authorizationEndpoint: "",
  tokenEndpoint: "",
  jwksUri: "",
  endSessionEndpoint: "",
  clientId: "",
  clientSecretRef: "",
  roleClaim: "roles",
  roleMappings: {},
  defaultRole: "EMPLOYEE",
  samlSsoUrl: "",
  samlEntityId: "",
  samlCertificatePem: "",
};

const CORS_HEADERS = {
  "access-control-allow-origin": "http://localhost:3000",
  "access-control-allow-credentials": "true",
  "access-control-allow-methods": "GET, POST, PUT, DELETE, OPTIONS",
  "access-control-allow-headers": "content-type, x-xsrf-token, x-tenant-id, accept",
};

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

test.describe("admin sso providers", () => {
  test("creates, edits, disables and deletes a provider through the admin screen", async ({
    page,
  }) => {
    await seedSession(page, "TENANT_ADMIN");
    await mockShell(page);
    let providers: StoredProvider[] = [];
    const requests: { method: string; body?: ProviderBody }[] = [];

    await page.route(COLLECTION, async (route) => {
      const method = route.request().method();
      if (method === "OPTIONS") {
        return preflight(route);
      }
      if (method === "GET") {
        return json(route, providers);
      }
      const body = route.request().postDataJSON() as ProviderBody;
      requests.push({ method, body });
      const now = "2026-11-09T10:00:00Z";
      const created: StoredProvider = {
        ...SEMPTY,
        ...body,
        id: "sso-created",
        createdAt: now,
        updatedAt: now,
      };
      providers = [...providers, created];
      return json(route, created, 201);
    });
    await page.route(ITEM, async (route) => {
      const method = route.request().method();
      if (method === "OPTIONS") {
        return preflight(route);
      }
      const id = route.request().url().split("/").pop() ?? "";
      if (method === "DELETE") {
        requests.push({ method });
        providers = providers.filter((provider) => provider.id !== id);
        return route.fulfill({ status: 204, body: "" });
      }
      const body = route.request().postDataJSON() as ProviderBody;
      requests.push({ method, body });
      const existing = providers.find((provider) => provider.id === id);
      const updated: StoredProvider = {
        ...SEMPTY,
        ...body,
        id,
        createdAt: existing?.createdAt ?? "2026-11-09T10:00:00Z",
        updatedAt: "2026-11-09T11:00:00Z",
      };
      providers = providers.map((provider) => (provider.id === id ? updated : provider));
      return json(route, updated);
    });

    await page.goto("/admin/sso");
    await expect(page.getByRole("heading", { name: "Single sign-on providers" })).toBeVisible();
    await expect(page.getByTestId("sso-empty")).toBeVisible();

    await page.getByTestId("sso-create-button").click();
    await page.getByLabel("Display name").fill("Acme SSO");
    await page.getByLabel("Issuer").fill("https://idp.example.com");
    await page.getByLabel("Authorization endpoint").fill("https://idp.example.com/authorize");
    await page.getByLabel("Token endpoint").fill("https://idp.example.com/token");
    await page.getByLabel("JWKS URI").fill("https://idp.example.com/.well-known/jwks.json");
    await page.getByLabel("Client ID").fill("awap-client");
    await page.getByLabel("Client secret reference").fill("IDP_CLIENT_SECRET");
    await page.getByTestId("sso-form-submit").click();

    const row = page.getByTestId("sso-provider-row-sso-created");
    await expect(row).toContainText("Acme SSO");
    await expect(page.getByTestId("sso-provider-state-sso-created")).toHaveText("Enabled");
    await expect(page.getByTestId("sso-status")).toContainText("Created Acme SSO.");
    const createdBody = requests.find((entry) => entry.method === "POST")?.body as Record<
      string,
      unknown
    >;
    expect(createdBody).toMatchObject({
      protocol: "OIDC",
      displayName: "Acme SSO",
      enabled: true,
      clientSecretRef: "IDP_CLIENT_SECRET",
    });
    expect(createdBody).not.toHaveProperty("samlSsoUrl");

    await page.getByTestId("sso-edit-sso-created").click();
    await page.getByLabel("Display name").fill("Acme SSO Updated");
    await page.getByTestId("sso-form-submit").click();
    await expect(row).toContainText("Acme SSO Updated");
    await expect(page.getByTestId("sso-status")).toContainText("Saved Acme SSO Updated.");

    await page.getByTestId("sso-toggle-sso-created").click();
    await expect(page.getByTestId("sso-provider-state-sso-created")).toHaveText("Disabled");
    await expect(page.getByTestId("sso-status")).toContainText("is now disabled.");
    const toggled = requests.filter((entry) => entry.method === "PUT").at(-1)?.body;
    expect(toggled).toMatchObject({ enabled: false, clientSecretRef: "IDP_CLIENT_SECRET" });

    await page.getByTestId("sso-delete-sso-created").click();
    await expect(page.getByTestId("sso-delete-confirm")).toContainText("Delete Acme SSO Updated?");
    await page.getByRole("button", { name: "Delete provider" }).click();
    await expect(page.getByTestId("sso-empty")).toBeVisible();
    await expect(page.getByTestId("sso-provider-row-sso-created")).toHaveCount(0);
    expect(requests.some((entry) => entry.method === "DELETE")).toBe(true);
  });

  test("shows the shell forbidden state and no mutation controls for a non-admin session", async ({
    page,
  }) => {
    await seedSession(page, "EMPLOYEE");
    await mockShell(page);
    let listCalls = 0;
    await page.route(COLLECTION, (route) => {
      listCalls += 1;
      return json(route, []);
    });

    await page.goto("/admin/sso");

    // The shell role gate owns the non-admin route and swaps the page for its generic forbidden
    // state once the role cookie hydrates, so the page level message is only a pre-hydration
    // paint. Wait for the shell message, the same contract shell.spec.ts asserts for admin URLs.
    await expect(page.getByTestId("forbidden-state")).toContainText(
      "You do not have permission to view this.",
    );
    await expect(page.getByTestId("sso-create-button")).toHaveCount(0);
    await expect(page.getByRole("table")).toHaveCount(0);
    expect(listCalls).toBe(0);
  });
});
