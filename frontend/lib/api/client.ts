import { clearSessionExpiry, setSessionExpiry } from "../auth";
import { safeReturnTo } from "../redirect";
import { recordServerClock } from "../serverClock";
import type { TokenDto } from "./types";

export function apiBase(): string {
  return process.env.NEXT_PUBLIC_API_BASE ?? "http://localhost:8080";
}

function csrfToken(): string | undefined {
  if (typeof document === "undefined") {
    return undefined;
  }
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/);
  const token = match?.[1];
  return token ? decodeURIComponent(token) : undefined;
}

/**
 * Returns the CSRF header, bootstrapping the readable cookie first when this is the SPA's first
 * state-changing request. A GET alone never makes Spring generate the token.
 */
export async function csrfHeaders(): Promise<Record<string, string>> {
  let token = csrfToken();
  if (!token) {
    const started = performance.now();
    const response = await fetch(`${apiBase()}/api/v1/auth/csrf`, {
      credentials: "include",
    });
    logApi("GET", "/api/v1/auth/csrf", response.status, started);
    token = csrfToken();
  }
  return token ? { "X-XSRF-TOKEN": token } : {};
}

/** Reads the active tenant cookie set by the tenant switcher. */
export function activeTenantId(): string | null {
  if (typeof document === "undefined") {
    return null;
  }
  const match = document.cookie.match(/(?:^|;\s*)awap_tenant=([^;]*)/);
  const value = match?.[1];
  return value ? decodeURIComponent(value) : null;
}

/** Logs an API call to the browser console for local diagnostics. */
export function logApi(method: string, path: string, status: number, started: number): void {
  console.log(
    `[api] ${method} ${path} -> ${status} (${Math.round(performance.now() - started)}ms)`,
  );
}

export async function readErrorDetail(response: Response, fallback: string): Promise<string> {
  try {
    const body = (await response.json()) as { detail?: unknown; title?: unknown };
    if (typeof body.detail === "string") {
      return body.detail;
    }
    if (typeof body.title === "string") {
      return body.title;
    }
  } catch {
    // Response was not JSON; fall through to the generic message.
  }
  return `${fallback} (HTTP ${response.status})`;
}

/** Reads `Retry-After` as seconds when the backend supplies one. */
export function parseRetryAfter(response: Response): number | undefined {
  const raw = response.headers?.get?.("retry-after");
  if (!raw) {
    return undefined;
  }
  const seconds = Number(raw);
  if (Number.isFinite(seconds) && seconds >= 0) {
    return Math.ceil(seconds);
  }
  const date = Date.parse(raw);
  if (Number.isNaN(date)) {
    return undefined;
  }
  return Math.max(0, Math.ceil((date - Date.now()) / 1000));
}

/**
 * Enumeration-safe login.
 *
 * Invalid credentials, an unknown tenant and a forbidden account all return the
 * same message to the UI. Rate-limit and temporary-unavailability responses keep
 * their actionable copy and `Retry-After`.
 */
export function correlationHeader(response: Response): string | undefined {
  const value = response.headers?.get?.("x-correlation-id");
  return value ?? undefined;
}

/** Error thrown by every API call; `status` lets the query layer classify retries. */
export class ApiError extends Error {
  readonly status: number;
  /** Correlation ID echoed by the backend, surfaced in error states for support. */
  readonly correlationId: string | undefined;
  /** Seconds until a rate-limited request may be retried. */
  readonly retryAfterSeconds: number | undefined;

  constructor(status: number, message: string, correlationId?: string, retryAfterSeconds?: number) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.correlationId = correlationId;
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

/** HTTP status of an error when it came from the API layer. */
export function errorStatus(error: unknown): number | undefined {
  return error instanceof ApiError ? error.status : undefined;
}

/** Correlation ID of an error when it came from the API layer. */
export function correlationIdOf(error: unknown): string | undefined {
  return error instanceof ApiError ? error.correlationId : undefined;
}

async function refreshAccessToken(): Promise<boolean> {
  try {
    // Issue #403: the refresh endpoint is CSRF-protected. The readable XSRF cookie outlives the
    // access token, so bootstrap it via GET /auth/csrf (CSRF-exempt) before refreshing.
    const headers = { "Content-Type": "application/json", ...(await csrfHeaders()) };
    const response = await fetch(`${apiBase()}/api/v1/auth/refresh`, {
      method: "POST",
      headers,
      credentials: "include",
      body: "{}",
    });
    if (!response.ok) {
      if (response.status === 401) {
        clearSessionExpiry();
      }
      return false;
    }
    const tokens = (await response.json()) as TokenDto;
    if (tokens.expiresIn > 0) {
      setSessionExpiry(tokens.expiresIn);
    }
    return true;
  } catch {
    return false;
  }
}

let refreshInFlight: Promise<boolean> | null = null;

/**
 * Refreshes the access token at most once across concurrent 401s. Without single-flight every
 * parallel query that receives a 401 would call `/auth/refresh`, rotating the refresh cookie
 * repeatedly and racing itself. The shared promise is cleared once it settles so the next
 * expiry can refresh again.
 */
export function refreshSession(): Promise<boolean> {
  if (!refreshInFlight) {
    refreshInFlight = refreshAccessToken().finally(() => {
      refreshInFlight = null;
    });
  }
  return refreshInFlight;
}

/** Navigation seam so tests can observe the redirect without navigating jsdom. */
export const navigation = {
  redirectToLogin(): void {
    // A full navigation re-runs the middleware auth check and clears in-memory server state.
    // `returnTo` is validated so a malicious query string cannot become an open redirect.
    const current = `${window.location.pathname}${window.location.search}`;
    const returnTo = safeReturnTo(current);
    const query = new URLSearchParams({ reason: "expired", returnTo });
    // eslint-disable-next-line @next/next/no-location-assign-relative-destination -- full reload re-runs the middleware auth check
    window.location.assign(`/?${query.toString()}`);
  },
};

function redirectToLogin(): never {
  navigation.redirectToLogin();
  throw new ApiError(401, "Unauthorized");
}

/**
 * One request path for every verb: cookie credentials, tenant header, CSRF for mutations, a single
 * retry after a successful refresh, and a typed `ApiError` for the query layer.
 */
async function apiRequest<T>(
  method: "GET" | "POST" | "PUT" | "PATCH" | "DELETE",
  path: string,
  body?: unknown,
  retried = false,
  extraHeaders?: Record<string, string>,
  signal?: AbortSignal,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
  }
  if (method === "GET") {
    const token = csrfToken();
    if (token) {
      headers["X-XSRF-TOKEN"] = token;
    }
  } else {
    Object.assign(headers, await csrfHeaders());
  }
  const tenant = activeTenantId();
  if (tenant) {
    headers["X-Tenant-Id"] = tenant;
  }
  if (extraHeaders) {
    Object.assign(headers, extraHeaders);
  }
  const started = performance.now();
  const response = await fetch(`${apiBase()}${path}`, {
    method,
    headers,
    credentials: "include",
    ...(signal === undefined ? {} : { signal }),
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  logApi(method, path, response.status, started);
  recordServerClock(response);

  if (response.status === 401 && !retried && (await refreshSession())) {
    return apiRequest<T>(method, path, body, true, extraHeaders, signal);
  }
  if (response.status === 401) {
    redirectToLogin();
  }
  if (!response.ok) {
    throw new ApiError(
      response.status,
      await readErrorDetail(response, `${method} ${path.split("?")[0]} failed`),
      correlationHeader(response),
      parseRetryAfter(response),
    );
  }
  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}

export const authFetch = <T>(path: string): Promise<T> => apiRequest<T>("GET", path);
export const authPatch = <T>(path: string, body?: unknown): Promise<T> =>
  apiRequest<T>("PATCH", path, body);
export const authPut = <T>(path: string, body: unknown): Promise<T> =>
  apiRequest<T>("PUT", path, body);
export const authPost = <T>(path: string, body: unknown): Promise<T> =>
  apiRequest<T>("POST", path, body);
export const authDelete = <T>(path: string): Promise<T> => apiRequest<T>("DELETE", path);
export const authPostWithHeaders = <T>(
  path: string,
  body: unknown,
  headers?: Record<string, string>,
  signal?: AbortSignal,
): Promise<T> => apiRequest<T>("POST", path, body, false, headers, signal);
