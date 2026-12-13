import { clearSessionExpiry, setSessionExpiry } from "../auth";
import { recordApiCall } from "../monitoring";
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
    logApi("GET", "/api/v1/auth/csrf", response.status, started, correlationHeader(response));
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

/**
 * Records one API call. A console line is printed only in development or with
 * `NEXT_PUBLIC_API_DEBUG=1`; a production build emits redacted telemetry through
 * `lib/monitoring.ts`, so the endpoint map never reaches devtools (issue 429).
 */
export function logApi(
  method: string,
  path: string,
  status: number,
  started: number,
  correlationId?: string,
): void {
  recordApiCall({
    method,
    path,
    status,
    durationMs: performance.now() - started,
    correlationId,
  });
}

/** One field-level validation failure returned in an RFC 7807 problem document. */
export interface ApiFieldError {
  field: string;
  message: string;
  code?: string;
}

/** The parts of a problem document the UI consumes. */
export interface ApiProblem {
  detail?: string;
  title?: string;
  errors?: ApiFieldError[];
}

const MAX_FIELD_ERRORS = 50;

function toFieldError(value: unknown): ApiFieldError | null {
  if (typeof value !== "object" || value === null) {
    return null;
  }
  const candidate = value as Record<string, unknown>;
  if (typeof candidate.field !== "string" || typeof candidate.message !== "string") {
    return null;
  }
  return {
    field: candidate.field,
    message: candidate.message,
    ...(typeof candidate.code === "string" ? { code: candidate.code } : {}),
  };
}

/**
 * Reads an RFC 7807 problem document once and returns both the human-readable detail and the
 * field-level errors, so a form can put each message under the field that failed (issue #428).
 */
export async function readProblem(
  response: Response,
  fallback: string,
): Promise<{ detail: string; fieldErrors: ApiFieldError[] }> {
  try {
    const body = (await response.json()) as ApiProblem;
    const detail =
      typeof body.detail === "string"
        ? body.detail
        : typeof body.title === "string"
          ? body.title
          : `${fallback} (HTTP ${response.status})`;
    const fieldErrors = Array.isArray(body.errors)
      ? body.errors
          .map(toFieldError)
          .filter((entry): entry is ApiFieldError => entry !== null)
          .slice(0, MAX_FIELD_ERRORS)
      : [];
    return { detail, fieldErrors };
  } catch {
    // Response was not JSON; fall through to the generic message.
    return { detail: `${fallback} (HTTP ${response.status})`, fieldErrors: [] };
  }
}

export async function readErrorDetail(response: Response, fallback: string): Promise<string> {
  return (await readProblem(response, fallback)).detail;
}

/** Field-level errors from a problem response, for call sites that do not throw `ApiError`. */
export async function readFieldErrors(
  response: Response,
  fallback: string,
): Promise<ApiFieldError[]> {
  return (await readProblem(response, fallback)).fieldErrors;
}

/** Field-level errors of an `ApiError`, or an empty list for any other error. */
export function fieldErrorsOf(error: unknown): ApiFieldError[] {
  return error instanceof ApiError ? error.fieldErrors : [];
}

/**
 * Messages for one field. A server path such as `addComment.comment` matches the `comment` field
 * as well as the exact path, so both bean and method-level validation land in the same place.
 */
export function fieldErrorMessages(error: unknown, field: string): string[] {
  return fieldErrorsOf(error)
    .filter((entry) => entry.field === field || entry.field.endsWith(`.${field}`))
    .map((entry) => entry.message);
}

/** Joined message for one field, ready for a `FormField` error prop. */
export function fieldErrorText(error: unknown, field: string): string | undefined {
  const messages = fieldErrorMessages(error, field);
  return messages.length === 0 ? undefined : messages.join(" ");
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
 * The correlation ID echoed by the backend, or `undefined` when the response carries none.
 *
 * `Headers.get` is case-insensitive but joins repeated values with a comma, so a proxy that appends
 * its own value must not turn the ID into an unreadable blob: the first usable token wins
 * deterministically. The value is rendered in the UI, so control characters are stripped and the
 * length is capped — a hostile or accidental 4 KB header never reaches the DOM.
 */
export function correlationHeader(response: Response): string | undefined {
  const raw = response.headers?.get?.("x-correlation-id");
  if (!raw) {
    return undefined;
  }
  const first = raw.split(",")[0]?.trim() ?? "";
  // Control characters must never reach the DOM, whatever a proxy added to the header.
  const cleaned = first.replace(CONTROL_CHARACTERS, "");
  return cleaned === "" ? undefined : cleaned.slice(0, MAX_CORRELATION_ID_LENGTH);
}

/** Longest correlation ID rendered in the UI; anything longer is a junk header, not an ID. */
export const MAX_CORRELATION_ID_LENGTH = 128;

const CONTROL_CHARACTERS = /[\u0000-\u001f\u007f]/g;

/**
 * The one place that turns a failed response into an `ApiError` (issue 537).
 *
 * The transport metadata is read *before* the body is consumed, and every response-backed error
 * path goes through here, so no call site can drop the correlation ID or `Retry-After` that a user
 * needs to quote to support. Field errors come from the same parsed problem document.
 */
export async function buildApiError(response: Response, fallback: string): Promise<ApiError> {
  const correlationId = correlationHeader(response);
  const retryAfterSeconds = parseRetryAfter(response);
  const problem = await readProblem(response, fallback);
  return new ApiError(
    response.status,
    problem.detail,
    correlationId,
    retryAfterSeconds,
    problem.fieldErrors,
  );
}

/**
 * An `ApiError` for a call site that already knows the user-facing copy (login enumeration, rate
 * limits, stream setup). The transport metadata is still attached from the same helpers.
 */
export function apiError(response: Response, message: string): ApiError {
  return new ApiError(
    response.status,
    message,
    correlationHeader(response),
    parseRetryAfter(response),
  );
}

/** Error thrown by every API call; `status` lets the query layer classify retries. */
export class ApiError extends Error {
  readonly status: number;
  /** Correlation ID echoed by the backend, surfaced in error states for support. */
  readonly correlationId: string | undefined;
  /** Seconds until a rate-limited request may be retried. */
  readonly retryAfterSeconds: number | undefined;
  /** Field-level validation failures; empty for every non-validation error (issue #428). */
  readonly fieldErrors: ApiFieldError[];

  constructor(
    status: number,
    message: string,
    correlationId?: string,
    retryAfterSeconds?: number,
    fieldErrors: ApiFieldError[] = [],
  ) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.correlationId = correlationId;
    this.retryAfterSeconds = retryAfterSeconds;
    this.fieldErrors = fieldErrors;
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

function redirectToLogin(correlationId?: string): never {
  navigation.redirectToLogin();
  // The redirect tears the page down, but the thrown error still carries the ID so a caller that
  // handles it (a query retry, an error boundary) can render it.
  throw new ApiError(401, "Unauthorized", correlationId);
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
  logApi(method, path, response.status, started, correlationHeader(response));
  recordServerClock(response);

  if (response.status === 401 && !retried && (await refreshSession())) {
    return apiRequest<T>(method, path, body, true, extraHeaders, signal);
  }
  if (response.status === 401) {
    redirectToLogin(correlationHeader(response));
  }
  if (!response.ok) {
    throw await buildApiError(response, `${method} ${path.split("?")[0]} failed`);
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
