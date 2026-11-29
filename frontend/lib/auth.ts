export const SESSION_EXPIRY_COOKIE = "awap_session_expires_at";

/** Stores the absolute expiry instant derived from the token response. */
export function setSessionExpiry(expiresInSeconds: number): void {
  if (typeof document === "undefined") {
    return;
  }
  if (!Number.isFinite(expiresInSeconds) || expiresInSeconds <= 0) {
    clearSessionExpiry();
    return;
  }
  const expiresAt = Date.now() + expiresInSeconds * 1000;
  document.cookie = `${SESSION_EXPIRY_COOKIE}=${expiresAt}; path=/; max-age=${Math.floor(
    expiresInSeconds,
  )}; SameSite=Lax`;
  window.dispatchEvent(new Event("awap-session-change"));
}

export function getSessionExpiry(): number | null {
  if (typeof document === "undefined") {
    return null;
  }
  const match = document.cookie.match(new RegExp(`(?:^|;\\s*)${SESSION_EXPIRY_COOKIE}=([^;]*)`));
  const raw = match?.[1];
  if (!raw) {
    return null;
  }
  const value = Number(raw);
  return Number.isFinite(value) && value > 0 ? value : null;
}

export function clearSessionExpiry(): void {
  if (typeof document === "undefined") {
    return;
  }
  document.cookie = `${SESSION_EXPIRY_COOKIE}=; path=/; max-age=0`;
  window.dispatchEvent(new Event("awap-session-change"));
}

export function isAuthenticated(): boolean {
  if (typeof document === "undefined") {
    return false;
  }
  return document.cookie.includes("awap_session=1");
}

export function getActiveTenant(): string | null {
  if (typeof document === "undefined") {
    return null;
  }
  const match = document.cookie.match(/(?:^|;\s*)awap_tenant=([^;]*)/);
  const value = match?.[1];
  return value ? decodeURIComponent(value) : null;
}

export function setActiveTenant(tenantId: string): void {
  document.cookie = `awap_tenant=${encodeURIComponent(tenantId)}; path=/; max-age=604800; SameSite=Lax`;
}

export function clearActiveTenant(): void {
  document.cookie = "awap_tenant=; path=/; max-age=0";
}

/** Clears the non-HttpOnly UI hint cookie; the server-side tokens are HttpOnly. */
export function clearClientSessionCookie(): void {
  document.cookie = "awap_session=; path=/; max-age=0";
}

export class LogoutError extends Error {
  readonly status: number | undefined;

  constructor(message: string, status?: number) {
    super(message);
    this.name = "LogoutError";
    this.status = status;
  }
}

function apiBase(): string {
  return process.env.NEXT_PUBLIC_API_BASE ?? "http://localhost:8080";
}

function readCookie(name: string): string | null {
  const match = document.cookie.match(new RegExp(`(?:^|;\\s*)${name}=([^;]*)`));
  return match?.[1] ? decodeURIComponent(match[1]) : null;
}

/** Navigation seam so tests can observe a successful sign-out without jsdom navigation. */
export const authNavigation = {
  go(path: string): void {
    window.location.href = path;
  },
};

let csrfBootstrap: Promise<void> | null = null;

async function csrfHeaders(): Promise<Record<string, string>> {
  if (!readCookie("XSRF-TOKEN")) {
    csrfBootstrap ??= fetch(`${apiBase()}/api/v1/auth/csrf`, { credentials: "include" })
      .then(() => undefined)
      .finally(() => {
        csrfBootstrap = null;
      });
    await csrfBootstrap;
  }
  const token = readCookie("XSRF-TOKEN");
  return token ? { "X-XSRF-TOKEN": token } : {};
}

async function readErrorDetail(response: Response, fallback: string): Promise<string> {
  try {
    const body = (await response.json()) as { detail?: string; title?: string };
    return body.detail ?? body.title ?? fallback;
  } catch {
    return fallback;
  }
}

/**
 * Revokes the server session and clears every client cookie. A failed request throws instead of
 * pretending the user signed out; callers must surface the failure (issue #402).
 */
export async function logout(): Promise<void> {
  const headers = await csrfHeaders();
  let response: Response;
  try {
    response = await fetch(`${apiBase()}/api/v1/auth/logout`, {
      method: "POST",
      headers: { "Content-Type": "application/json", ...headers },
      credentials: "include",
      body: "{}",
    });
  } catch {
    // The server could not be reached: clear the local UI state but say so honestly.
    clearActiveTenant();
    clearSessionExpiry();
    clearClientSessionCookie();
    throw new LogoutError("Signed out locally; the server session may still be active.");
  }
  if (!response.ok) {
    throw new LogoutError(await readErrorDetail(response, "Sign out failed."), response.status);
  }
  clearActiveTenant();
  clearSessionExpiry();
  clearClientSessionCookie();
  authNavigation.go("/");
}

/** UI helper: a failed sign-out is visible and never navigates as if it succeeded. */
export function logoutSafely(): void {
  void logout().catch((error: unknown) => {
    const message = error instanceof Error ? error.message : "Sign out failed.";
    window.alert(message);
  });
}
