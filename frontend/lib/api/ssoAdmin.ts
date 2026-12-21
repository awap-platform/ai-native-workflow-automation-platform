import { authDelete, authFetch, authPost, authPut } from "./client";
import type { SsoProviderDto, SsoProviderInput } from "./types";

/** Tenant SSO provider administration; every route requires USER_MANAGE on the backend. */
export function listSsoProviders(): Promise<SsoProviderDto[]> {
  return authFetch<SsoProviderDto[]>("/api/v1/admin/sso-providers");
}

export function createSsoProvider(payload: SsoProviderInput): Promise<SsoProviderDto> {
  return authPost<SsoProviderDto>("/api/v1/admin/sso-providers", payload);
}

export function updateSsoProvider(
  providerId: string,
  payload: SsoProviderInput,
): Promise<SsoProviderDto> {
  return authPut<SsoProviderDto>(
    `/api/v1/admin/sso-providers/${encodeURIComponent(providerId)}`,
    payload,
  );
}

export function deleteSsoProvider(providerId: string): Promise<void> {
  return authDelete<void>(`/api/v1/admin/sso-providers/${encodeURIComponent(providerId)}`);
}
