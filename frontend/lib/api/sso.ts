import { apiBase, buildApiError } from "./client";

/** Public sign-in option rendered on the login page; carries no tenant configuration. */
export interface SsoProviderOption {
  id: string;
  protocol: "OIDC" | "SAML";
  displayName: string;
}

const PROTOCOLS = new Set(["OIDC", "SAML"]);

function toProviderOption(value: unknown): SsoProviderOption | null {
  if (typeof value !== "object" || value === null) {
    return null;
  }
  const candidate = value as Record<string, unknown>;
  const { id, protocol, displayName } = candidate;
  if (
    typeof id !== "string" ||
    id === "" ||
    typeof displayName !== "string" ||
    displayName.trim() === "" ||
    typeof protocol !== "string" ||
    !PROTOCOLS.has(protocol)
  ) {
    return null;
  }
  return { id, protocol: protocol as SsoProviderOption["protocol"], displayName };
}

/**
 * Lists the enabled SSO providers for a tenant sign-in page.
 *
 * <p>The discovery endpoint is public and answers `[]` for an unknown tenant, so a `404` is also
 * treated as an empty list. Malformed bodies never throw: the caller renders the same neutral
 * state it shows for a tenant without SSO.
 */
export async function getSsoProviders(
  tenantSlug: string,
  signal?: AbortSignal,
): Promise<SsoProviderOption[]> {
  const response = await fetch(
    `${apiBase()}/api/v1/auth/sso/${encodeURIComponent(tenantSlug)}/providers`,
    { credentials: "include", ...(signal === undefined ? {} : { signal }) },
  );
  if (response.status === 404) {
    return [];
  }
  if (!response.ok) {
    throw await buildApiError(response, "Failed to load sign-in providers.");
  }
  let payload: unknown;
  try {
    payload = await response.json();
  } catch {
    return [];
  }
  if (!Array.isArray(payload)) {
    return [];
  }
  return payload
    .map(toProviderOption)
    .filter((entry): entry is SsoProviderOption => entry !== null);
}

/** Absolute URL that starts the IdP redirect for one tenant provider. */
export function ssoStartUrl(tenantSlug: string, providerId: string): string {
  return `${apiBase()}/api/v1/auth/sso/${encodeURIComponent(tenantSlug)}/providers/${encodeURIComponent(providerId)}/start`;
}

/** Navigation seam so component tests can observe the IdP redirect without jsdom navigation. */
export const ssoNavigation = {
  assign(url: string): void {
    window.location.assign(url);
  },
};
