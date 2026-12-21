import { expect, test } from "@playwright/test";
import { E2E_API_URL } from "./identities";
import {
  DISABLED_PROVIDER,
  LOGOUT_URL,
  OIDC_PROVIDER,
  SAML_PROVIDER,
  hasSessionCookie,
  provisionSsoProviders,
  releaseSsoProviders,
  resetStub,
  sessionRole,
  setStubClaims,
  setStubFlags,
  signInWithProvider,
  type SsoFixture,
} from "./ssoLiveFixtures";

/**
 * Live SSO journeys against the Compose stack (issue 623).
 *
 * The backend, PostgreSQL and the stub IdP run for real; the providers are provisioned into the
 * tenant seeded by the global setup. Only the stack job (E2E_LIVE_STACK=1) runs this spec.
 */
test.describe.configure({ mode: "serial", timeout: 120_000 });
test.use({
  ignoreHTTPSErrors: true,
  launchOptions: { args: ["--host-resolver-rules=MAP stub-idp 127.0.0.1"] },
});

let fixture: SsoFixture;

test.beforeAll(async () => {
  fixture = await provisionSsoProviders();
});

test.afterAll(async () => {
  if (fixture) {
    await releaseSsoProviders(fixture);
  }
});

test.beforeEach(async () => {
  await resetStub();
});

function tenantKey(): string {
  return fixture.tenantId.slice(0, 8);
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

test("OIDC login maps an IdP role claim to MANAGER and signs out to the IdP end-session URL", async ({
  page,
}) => {
  await setStubClaims({
    subject: `oidc-manager-${tenantKey()}`,
    email: `oidc.manager.${tenantKey()}@stub-idp.test`,
    name: "OIDC Manager",
    roles: ["idp-managers"],
  });

  await signInWithProvider(page, fixture, OIDC_PROVIDER);
  expect(await sessionRole(page)).toBe("MANAGER");

  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  await page.getByRole("button", { name: "Log out" }).click();
  await expect(page).toHaveURL(new RegExp(`${escapeRegExp(LOGOUT_URL)}\\?`));
  await expect(
    page.getByRole("heading", { name: "Signed out at the stub identity provider" }),
  ).toBeVisible();
  expect(await hasSessionCookie(page)).toBe(false);
});

test("SAML POST binding completes a login with a mapped role", async ({ page }) => {
  await setStubClaims({
    subject: `saml-manager-${tenantKey()}`,
    email: `saml.manager.${tenantKey()}@stub-idp.test`,
    name: "SAML Manager",
    roles: ["idp-managers"],
  });

  await signInWithProvider(page, fixture, SAML_PROVIDER);
  expect(await sessionRole(page)).toBe("MANAGER");

  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();
});

test("OIDC login with an unmapped role claim falls back to EMPLOYEE", async ({ page }) => {
  await setStubClaims({
    subject: `oidc-employee-${tenantKey()}`,
    email: `oidc.employee.${tenantKey()}@stub-idp.test`,
    name: "OIDC Employee",
    roles: ["not-a-mapped-group"],
  });

  await signInWithProvider(page, fixture, OIDC_PROVIDER);
  expect(await sessionRole(page)).toBe("EMPLOYEE");
});

test("rejects a SAML assertion with an invalid signature and sets no session", async ({ page }) => {
  await setStubClaims({
    subject: `saml-tampered-${tenantKey()}`,
    email: `saml.tampered.${tenantKey()}@stub-idp.test`,
    name: "Tampered User",
    roles: ["idp-managers"],
  });
  await setStubFlags({ samlInvalidSignature: true });

  const acsResponse = page.waitForResponse((response) => response.url().includes("/saml/acs"));
  await page.goto(`/?tenant=${fixture.plan.slug}`);
  await page.getByRole("button", { name: /Continue with E2E SAML/ }).click();

  const response = await acsResponse;
  expect(response.status()).toBe(401);
  expect(await response.text()).toContain("AWAP-IDN-0023");
  expect(await hasSessionCookie(page)).toBe(false);
});

test("rejects a replayed SAML assertion id", async ({ page, browser }) => {
  await setStubClaims({
    subject: `saml-replay-${tenantKey()}`,
    email: `saml.replay.${tenantKey()}@stub-idp.test`,
    name: "Replay User",
    roles: ["idp-managers"],
  });
  await signInWithProvider(page, fixture, SAML_PROVIDER);
  expect(await hasSessionCookie(page)).toBe(true);

  await setStubFlags({ samlReplay: true });
  const secondContext = await browser.newContext();
  const secondPage = await secondContext.newPage();
  try {
    const acsResponse = secondPage.waitForResponse((response) =>
      response.url().includes("/saml/acs"),
    );
    await secondPage.goto(`/?tenant=${fixture.plan.slug}`);
    await secondPage.getByRole("button", { name: /Continue with E2E SAML/ }).click();
    const response = await acsResponse;
    expect(response.status()).toBe(401);
    expect(await response.text()).toContain("AWAP-IDN-0024");
    expect(await hasSessionCookie(secondPage)).toBe(false);
  } finally {
    await secondContext.close();
  }
});

test("rejects an expired SAML assertion outside the clock-skew window", async ({ page }) => {
  await setStubClaims({
    subject: `saml-expired-${tenantKey()}`,
    email: `saml.expired.${tenantKey()}@stub-idp.test`,
    name: "Expired User",
    roles: ["idp-managers"],
  });
  await setStubFlags({ samlExpired: true });

  const acsResponse = page.waitForResponse((response) => response.url().includes("/saml/acs"));
  await page.goto(`/?tenant=${fixture.plan.slug}`);
  await page.getByRole("button", { name: /Continue with E2E SAML/ }).click();

  const response = await acsResponse;
  expect(response.status()).toBe(401);
  expect(await response.text()).toContain("AWAP-IDN-0023");
  expect(await hasSessionCookie(page)).toBe(false);
});

test("sets no session when the IdP token endpoint returns 503", async ({ page }) => {
  await setStubClaims({
    subject: `oidc-outage-${tenantKey()}`,
    email: `oidc.outage.${tenantKey()}@stub-idp.test`,
    name: "Outage User",
    roles: ["idp-managers"],
  });
  await setStubFlags({ tokenStatus: 503 });

  const callbackResponse = page.waitForResponse((response) =>
    response.url().includes("/api/v1/auth/sso/oidc/callback"),
  );
  await page.goto(`/?tenant=${fixture.plan.slug}`);
  await page.getByRole("button", { name: /Continue with E2E OIDC/ }).click();

  const response = await callbackResponse;
  expect(response.status()).toBe(502);
  expect(await response.text()).toContain("AWAP-IDN-0025");
  expect(await hasSessionCookie(page)).toBe(false);
});

test("hides a disabled provider from discovery and rejects a direct start", async ({ page }) => {
  const discovery = await page.request.get(
    `${E2E_API_URL}/api/v1/auth/sso/${fixture.plan.slug}/providers`,
  );
  expect(discovery.ok()).toBe(true);
  const providers = (await discovery.json()) as { displayName: string }[];
  const names = providers.map((provider) => provider.displayName);
  expect(names).toEqual(expect.arrayContaining([OIDC_PROVIDER, SAML_PROVIDER]));
  expect(names).not.toContain(DISABLED_PROVIDER);

  const start = await page.request.get(
    `${E2E_API_URL}/api/v1/auth/sso/${fixture.plan.slug}/providers/${fixture.disabledId}/start`,
    { maxRedirects: 0 },
  );
  expect(start.status()).toBe(404);

  await page.goto(`/?tenant=${fixture.plan.slug}`);
  await expect(page.getByRole("button", { name: /Continue with E2E OIDC/ })).toBeVisible();
  await expect(page.getByRole("button", { name: /Continue with E2E Disabled/ })).toHaveCount(0);
});

test("cancels the flow when the callback state is tampered", async ({ page }) => {
  const response = await page.goto(
    `${E2E_API_URL}/api/v1/auth/sso/oidc/callback?code=forged&state=tampered-state`,
  );
  expect(response?.status()).toBe(400);
  expect(await response?.text()).toContain("AWAP-IDN-0021");
  expect(await hasSessionCookie(page)).toBe(false);
});
