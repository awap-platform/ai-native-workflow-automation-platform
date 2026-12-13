import { setSessionExpiry } from "../auth";
import { apiBase, csrfHeaders, logApi, buildApiError, apiError, authFetch, authPost } from "./client";
import type {
  TenantMembershipDto,
  TenantDto,
  TenantSignupDto,
  RegisterTenantPayload,
  TokenDto,
  CurrentUserDto,
  InvitationTenantDto,
  AcceptInvitationPayload,
  InvitationDto,
} from "./types";
export async function fetchTenants(): Promise<TenantMembershipDto[]> {
  const response = await fetch(`${apiBase()}/api/v1/auth/tenants`, {
    credentials: "include",
  });
  if (!response.ok) {
    throw await buildApiError(response, "Failed to load tenants");
  }
  return (await response.json()) as TenantMembershipDto[];
}

/**
 * Public signup answers `202 Accepted` with a pending tenant (issue #424); the admin can log in only
 * after the verification link has been opened.
 */
export async function registerTenant(
  payload: RegisterTenantPayload,
): Promise<TenantSignupDto | TenantDto> {
  const started = performance.now();
  const response = await fetch(`${apiBase()}/api/v1/tenants`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    credentials: "include",
    body: JSON.stringify(payload),
  });
  logApi("POST", "/api/v1/tenants", response.status, started);
  if (!response.ok) {
    throw await buildApiError(response, "Registration failed");
  }
  return (await response.json()) as TenantSignupDto | TenantDto;
}

/** Re-sends the signup verification e-mail; throttled to one per minute per address. */
export async function resendSignupVerification(
  slug: string,
  email: string,
): Promise<TenantSignupDto> {
  const response = await fetch(`${apiBase()}/api/v1/tenants/signup/resend`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    credentials: "include",
    body: JSON.stringify({ slug, email }),
  });
  if (!response.ok) {
    throw await buildApiError(response, "Could not resend the verification e-mail");
  }
  return (await response.json()) as TenantSignupDto;
}

/**
 * Opens a signup verification link (issue 424): unknown token `404`, reused `409`, expired `410`.
 *
 * <p>The raw token is never logged; only the HTTP status and the correlation id reach the caller.
 */
export async function verifyTenantSignup(token: string): Promise<TenantDto> {
  const response = await fetch(
    `${apiBase()}/api/v1/tenants/signup/verify?token=${encodeURIComponent(token)}`,
    { credentials: "include" },
  );
  if (!response.ok) {
    throw await buildApiError(response, "The verification link could not be used");
  }
  return (await response.json()) as TenantDto;
}

/** Extracts the RFC 7807 `detail` (or `title`) from a failed response, if present. */
export async function login(
  tenantSlug: string,
  email: string,
  password: string,
): Promise<TokenDto> {
  const response = await fetch(`${apiBase()}/api/v1/auth/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    credentials: "include",
    body: JSON.stringify({ tenantSlug, email, password }),
  });
  if (!response.ok) {
    // Enumeration-safe copy: invalid credentials, an unknown tenant and a forbidden account are
    // indistinguishable, while a rate limit keeps its actionable message and Retry-After.
    if (response.status === 429) {
      throw apiError(response, "Too many attempts. Please wait before trying again.");
    }
    if (response.status === 503) {
      throw apiError(response, "Sign-in is temporarily unavailable. Try again shortly.");
    }
    if (response.status === 401 || response.status === 403 || response.status === 404) {
      throw apiError(response, "Email or password is incorrect.");
    }
    throw await buildApiError(response, "Login failed");
  }
  const tokens = (await response.json()) as TokenDto;
  setSessionExpiry(tokens.expiresIn);
  return tokens;
}

/** Profile of the authenticated user, used by onboarding and the shell. */
export function fetchCurrentUser(): Promise<CurrentUserDto> {
  return authFetch<CurrentUserDto>("/api/v1/auth/me");
}

/**
 * Public invitation acceptance. Sends no auth redirect; the endpoint identifies
 * the invitee by the token. Existing users may omit the password.
 */
export async function acceptInvitation(
  token: string,
  payload: AcceptInvitationPayload = {},
): Promise<InvitationTenantDto> {
  const started = performance.now();
  const response = await fetch(
    `${apiBase()}/api/v1/tenant-invitations/${encodeURIComponent(token)}/accept`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json", ...(await csrfHeaders()) },
      credentials: "include",
      body: JSON.stringify(payload),
    },
  );
  logApi("POST", `/api/v1/tenant-invitations/${token}/accept`, response.status, started);
  if (!response.ok) {
    throw await buildApiError(response, "The invitation could not be accepted.");
  }
  return (await response.json()) as InvitationTenantDto;
}

/** Creates a tenant invitation; the response includes the one-time raw token. */
export function inviteTenantUser(
  tenantId: string,
  email: string,
  role: string,
): Promise<InvitationDto> {
  return authPost<InvitationDto>(`/api/v1/tenants/${encodeURIComponent(tenantId)}/invitations`, {
    email,
    role,
  });
}
