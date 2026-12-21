import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { expect, request, type Page } from "@playwright/test";
import { identityPlans, type SeedPlan } from "../lib/e2eSeed";
import { E2E_API_URL, signIn, type Session } from "./identities";

/**
 * Helpers for the live SSO journeys (issue 623).
 *
 * The tenant providers are inserted directly into the Compose PostgreSQL because the admin API
 * enforces https endpoints while the stub IdP speaks plain http on the Compose network. The
 * browser resolves `stub-idp` to the published port through --host-resolver-rules and the
 * backend reaches it through Compose extra_hosts, so both sides see one issuer URL.
 */
export const STUB_URL = process.env.STUB_IDP_URL ?? "http://localhost:9095";
const COMPOSE_FILE = process.env.E2E_COMPOSE_FILE ?? "../infra/docker-compose.yml";
export const OIDC_PROVIDER = "E2E OIDC";
export const SAML_PROVIDER = "E2E SAML";
export const DISABLED_PROVIDER = "E2E Disabled";
// Both the browser (via --host-resolver-rules) and the backend (via Compose extra_hosts) reach
// `stub-idp`; the overrides let a local run point at the host-published stub instead.
export const ISSUER_URL = process.env.STUB_IDP_ISSUER_URL ?? "http://stub-idp:9095/oidc";
export const LOGOUT_URL = process.env.STUB_LOGOUT_URL ?? "https://localhost:9096/oidc/logout";
export const SAML_ENTITY = process.env.STUB_IDP_SAML_ENTITY ?? "http://stub-idp:9095/saml";

export interface SsoFixture {
  plan: SeedPlan;
  tenantId: string;
  oidcId: string;
  samlId: string;
  disabledId: string;
  session: Session;
}

export async function stubControl(path: string, body: Record<string, unknown>): Promise<void> {
  const response = await fetch(`${STUB_URL}${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  expect(response.ok, `stub control ${path} failed`).toBe(true);
}

export async function resetStub(): Promise<void> {
  await stubControl("/control/reset", {});
}

export async function setStubClaims(claims: Record<string, unknown>): Promise<void> {
  await stubControl("/control/claims", claims);
}

export async function setStubFlags(flags: Record<string, unknown>): Promise<void> {
  await stubControl("/control/flags", flags);
}

function sqlQuote(value: string): string {
  return `'${value.replace(/'/g, "''")}'`;
}

function runSql(statement: string): string {
  return execFileSync(
    "docker",
    [
      "compose",
      "-f",
      COMPOSE_FILE,
      "exec",
      "-T",
      "postgres",
      "psql",
      "-U",
      process.env.POSTGRES_USER ?? "awap",
      "-d",
      process.env.POSTGRES_DB ?? "awap",
      "-v",
      "ON_ERROR_STOP=1",
      "-tA",
      "-c",
      statement,
    ],
    { encoding: "utf8" },
  );
}

function providerId(tenantId: string, key: string): string {
  const hex = createHash("sha256").update(`${tenantId}:${key}`).digest("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20, 32)}`;
}

function deleteProviders(ids: string[]): void {
  const list = ids.map(sqlQuote).join(", ");
  runSql(`DELETE FROM sso_auth_requests WHERE provider_id IN (${list})`);
  runSql(`DELETE FROM sso_identities WHERE provider_id IN (${list})`);
  runSql(`DELETE FROM sso_providers WHERE id IN (${list})`);
}

function insertProvider(columns: string, values: string): void {
  runSql(`INSERT INTO sso_providers (${columns}) VALUES (${values})`);
}

export async function provisionSsoProviders(): Promise<SsoFixture> {
  const plan = identityPlans(process.env.E2E_SEED_SUFFIX ?? "local").tenantA;
  const session = await signIn(plan);
  const tenantId = session.me.tenantId;
  const oidcId = providerId(tenantId, "oidc");
  const samlId = providerId(tenantId, "saml");
  const disabledId = providerId(tenantId, "disabled");
  deleteProviders([oidcId, samlId, disabledId]);

  const certificateResponse = await fetch(`${STUB_URL}/saml/certificate`);
  expect(certificateResponse.ok, "stub IdP certificate").toBe(true);
  const certificate = (await certificateResponse.text()).trim();
  const common =
    "id, tenant_id, enabled, role_claim, role_mappings, default_role, created_at, updated_at, deleted";
  const commonValues = `${sqlQuote(tenantId)}, {enabled}, 'roles', '{\"idp-managers\":\"MANAGER\"}', 'EMPLOYEE', now(), now(), false`;

  insertProvider(
    `${common}, protocol, display_name, issuer, authorization_endpoint, token_endpoint, jwks_uri, end_session_endpoint, client_id, client_secret_ref`,
    `${sqlQuote(oidcId)}, ${commonValues.replace("{enabled}", "true")}, 'OIDC', ${sqlQuote(OIDC_PROVIDER)}, ${sqlQuote(ISSUER_URL)}, ${sqlQuote(`${ISSUER_URL}/authorize`)}, ${sqlQuote(`${ISSUER_URL}/token`)}, ${sqlQuote(`${ISSUER_URL}/jwks`)}, ${sqlQuote(LOGOUT_URL)}, 'awap-e2e-client', 'IDP_CLIENT_SECRET'`,
  );
  insertProvider(
    `${common}, protocol, display_name, saml_sso_url, saml_entity_id, saml_certificate_pem`,
    `${sqlQuote(samlId)}, ${commonValues.replace("{enabled}", "true")}, 'SAML', ${sqlQuote(SAML_PROVIDER)}, ${sqlQuote(`${SAML_ENTITY}/sso`)}, ${sqlQuote(SAML_ENTITY)}, ${sqlQuote(certificate)}`,
  );
  insertProvider(
    `${common}, protocol, display_name, issuer, authorization_endpoint, token_endpoint, jwks_uri, client_id, client_secret_ref`,
    `${sqlQuote(disabledId)}, ${commonValues.replace("{enabled}", "false")}, 'OIDC', ${sqlQuote(DISABLED_PROVIDER)}, ${sqlQuote(ISSUER_URL)}, ${sqlQuote(`${ISSUER_URL}/authorize`)}, ${sqlQuote(`${ISSUER_URL}/token`)}, ${sqlQuote(`${ISSUER_URL}/jwks`)}, 'awap-e2e-client', 'IDP_CLIENT_SECRET'`,
  );
  return { plan, tenantId, oidcId, samlId, disabledId, session };
}

export async function releaseSsoProviders(fixture: SsoFixture): Promise<void> {
  deleteProviders([fixture.oidcId, fixture.samlId, fixture.disabledId]);
  await fixture.session.ctx.dispose();
}

/** Starts the browser flow for one provider and waits until the backend callback lands home. */
export async function signInWithProvider(page: Page, fixture: SsoFixture, label: string): Promise<void> {
  await page.goto(`/?tenant=${fixture.plan.slug}`);
  await page.getByRole("button", { name: new RegExp(`Continue with ${label}`) }).click();
  await page.waitForURL(
    (url) => url.origin === "http://localhost:3000" && url.pathname === "/",
    { timeout: 20_000 },
  );
}

/** Reads the mapped role from the server session payload using the browser's cookies. */
export async function sessionRole(page: Page): Promise<string> {
  const cookies = await page.context().cookies();
  const ctx = await request.newContext({ storageState: { cookies, origins: [] } });
  try {
    const me = await ctx.get(`${E2E_API_URL}/api/v1/auth/me`);
    expect(me.ok(), await me.text()).toBeTruthy();
    return ((await me.json()) as { role: string }).role;
  } finally {
    await ctx.dispose();
  }
}

export async function hasSessionCookie(page: Page): Promise<boolean> {
  const cookies = await page.context().cookies("http://localhost:3000");
  return cookies.some((cookie) => cookie.name === "awap_session" && cookie.value !== "");
}
