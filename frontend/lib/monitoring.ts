/**
 * Real-user monitoring hooks (UI/UX phase 10).
 *
 * `next/web-vitals` produces browser metrics through
 * [`WebVitalsReporter`](../components/providers/WebVitalsReporter.tsx). This
 * module shapes them into a stable, redacted envelope and sends it to the
 * same-origin `/api/rum` ingest route with `sendBeacon` (falling back to
 * `fetch` with `keepalive`). Ingest logs one structured JSON line per event, so
 * the existing log pipeline is the integration point for Prometheus/Grafana or
 * any external RUM backend; no third-party script is loaded.
 *
 * Sending is opt-in through the `rum_vitals` feature flag, so the PR E2E stack
 * and the default configuration never emit beacons.
 */

export const RUM_SCHEMA_VERSION = 1 as const;

export interface WebVitalSample {
  id: string;
  name: string;
  value: number;
  rating: string;
  delta?: number | undefined;
  navigationType?: string | undefined;
}

export interface RumVitalEvent {
  schemaVersion: typeof RUM_SCHEMA_VERSION;
  metric: {
    id: string;
    name: string;
    value: number;
    rating: string;
    delta: number | null;
    navigationType: string | null;
  };
  route: string;
  release: string;
  recordedAt: string;
}

export interface RumSenderOptions {
  enabled: boolean;
  endpoint: string;
  release: string;
  now?: () => Date;
  send?: (url: string, body: string) => void;
}

/** True when the object carries the fields `useReportWebVitals` provides. */
export function isWebVitalSample(value: unknown): value is WebVitalSample {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const candidate = value as Record<string, unknown>;
  return (
    typeof candidate.id === "string" &&
    typeof candidate.name === "string" &&
    typeof candidate.value === "number" &&
    Number.isFinite(candidate.value) &&
    typeof candidate.rating === "string"
  );
}

/**
 * Removes query strings, fragments and identifier-shaped path segments so a
 * beacon cannot leak a tenant id, task id or search term.
 */
export function sanitizeRoute(input: string): string {
  const withoutQuery = input.split("?")[0]?.split("#")[0] ?? "/";
  const segments = withoutQuery.split("/").map((segment) => {
    if (!segment) {
      return segment;
    }
    if (/^[0-9a-f]{8}-[0-9a-f-]{20,}$/i.test(segment)) {
      return ":id";
    }
    if (/^\d+$/.test(segment)) {
      return ":n";
    }
    return segment;
  });
  return segments.join("/") || "/";
}

/** Builds the canonical envelope for one Web Vital sample. */
export function buildRumVitalEvent(input: {
  metric: WebVitalSample;
  route: string;
  release: string;
  now?: Date;
}): RumVitalEvent {
  const recordedAt = (input.now ?? new Date()).toISOString();
  return {
    schemaVersion: RUM_SCHEMA_VERSION,
    metric: {
      id: input.metric.id,
      name: input.metric.name,
      value: input.metric.value,
      rating: input.metric.rating,
      delta: input.metric.delta ?? null,
      navigationType: input.metric.navigationType ?? null,
    },
    route: sanitizeRoute(input.route),
    release: input.release,
    recordedAt,
  };
}

/** Validates an ingest payload coming from the browser. */
export function isRumVitalEvent(value: unknown): value is RumVitalEvent {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const candidate = value as Record<string, unknown>;
  if (candidate.schemaVersion !== RUM_SCHEMA_VERSION) {
    return false;
  }
  if (typeof candidate.route !== "string" || !candidate.route.startsWith("/")) {
    return false;
  }
  if (typeof candidate.release !== "string" || typeof candidate.recordedAt !== "string") {
    return false;
  }
  const metric = candidate.metric;
  return (
    typeof metric === "object" &&
    metric !== null &&
    typeof (metric as Record<string, unknown>).name === "string" &&
    typeof (metric as Record<string, unknown>).value === "number" &&
    Number.isFinite((metric as Record<string, unknown>).value)
  );
}

function defaultSend(url: string, body: string): void {
  if (typeof navigator !== "undefined" && typeof navigator.sendBeacon === "function") {
    navigator.sendBeacon(url, new Blob([body], { type: "application/json" }));
    return;
  }
  void fetch(url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body,
    keepalive: true,
  });
}

/**
 * Creates the reporter passed to `useReportWebVitals`. When disabled, invalid
 * or absent metrics are ignored; a send failure never throws into React.
 */
export function createVitalSender(
  options: RumSenderOptions,
): (metric: unknown, route: string) => boolean {
  const send = options.send ?? defaultSend;
  const now = options.now ?? (() => new Date());

  return (metric, route) => {
    if (!options.enabled || !isWebVitalSample(metric)) {
      return false;
    }
    const event = buildRumVitalEvent({ metric, route, release: options.release, now: now() });
    try {
      send(options.endpoint, JSON.stringify(event));
      return true;
    } catch {
      return false;
    }
  };
}

/* -------------------------------------------------------------------------- */
/* API call telemetry                                                          */
/* -------------------------------------------------------------------------- */

/**
 * Structured, redacted API telemetry (issue 429).
 *
 * Production builds no longer print every API call to the browser console: they emit one
 * structured event instead, through the same monitoring module that owns the RUM envelope.
 * Failures are always reported, slow calls are always reported, and successful calls are
 * sampled, so a release keeps a signal without leaking the endpoint map or flooding the
 * pipeline. The event carries metadata only - never a request or response body.
 */
export const API_TELEMETRY_SCHEMA_VERSION = 1 as const;

/** Successful calls are sampled at this rate; failures and slow calls are not sampled. */
export const API_SUCCESS_SAMPLE_RATE = 0.01;

/** A call at or above this duration is reported regardless of its status. */
export const API_SLOW_CALL_MS = 1_000;

/** One observed API call, before sampling and redaction. */
export interface ApiCallSample {
  method: string;
  /** Request path; the query string is dropped by `sanitizeRoute`. */
  path: string;
  status: number;
  durationMs: number;
  correlationId?: string | undefined;
}

/** The redacted, stable envelope emitted for a sampled call. */
export interface ApiCallEvent {
  schemaVersion: typeof API_TELEMETRY_SCHEMA_VERSION;
  kind: "api-call";
  method: string;
  route: string;
  status: number;
  durationMs: number;
  correlationId: string | null;
  recordedAt: string;
}

export const API_TELEMETRY_EVENT = "awap:api-telemetry";

/** Builds the canonical envelope; no body, header or identifier survives redaction. */
export function buildApiCallEvent(sample: ApiCallSample, now: Date = new Date()): ApiCallEvent {
  return {
    schemaVersion: API_TELEMETRY_SCHEMA_VERSION,
    kind: "api-call",
    method: sample.method.toUpperCase(),
    route: sanitizeRoute(sample.path),
    status: sample.status,
    durationMs: Math.max(0, Math.round(sample.durationMs)),
    correlationId: sample.correlationId ?? null,
    recordedAt: now.toISOString(),
  };
}

/** Validates an event a host or an ingest route received. */
export function isApiCallEvent(value: unknown): value is ApiCallEvent {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const candidate = value as Record<string, unknown>;
  return (
    candidate.schemaVersion === API_TELEMETRY_SCHEMA_VERSION &&
    candidate.kind === "api-call" &&
    typeof candidate.method === "string" &&
    typeof candidate.route === "string" &&
    candidate.route.startsWith("/") &&
    typeof candidate.status === "number" &&
    typeof candidate.durationMs === "number" &&
    typeof candidate.recordedAt === "string"
  );
}

export interface ApiTelemetryOptions {
  /** Rate applied to successful, fast calls. */
  sampleRate?: number;
  /** Duration at or above which a call is always reported. */
  slowMs?: number;
  /** Randomness seam for tests. */
  random?: () => number;
  now?: () => Date;
  /** Sink seam; the default dispatches a same-window DOM event. */
  sink?: (event: ApiCallEvent) => void;
}

function dispatchApiCallEvent(event: ApiCallEvent): void {
  if (typeof window === "undefined") {
    return;
  }
  window.dispatchEvent(new CustomEvent(API_TELEMETRY_EVENT, { detail: event }));
}

/**
 * Creates the sampler. A call is reported when it failed (`status >= 400`, or `0` for an
 * aborted request), when it was slow, or when the success sample draws under `sampleRate`.
 */
export function createApiTelemetry(
  options: ApiTelemetryOptions = {},
): (sample: ApiCallSample) => boolean {
  const sampleRate = options.sampleRate ?? API_SUCCESS_SAMPLE_RATE;
  const slowMs = options.slowMs ?? API_SLOW_CALL_MS;
  const random = options.random ?? Math.random;
  const now = options.now ?? (() => new Date());
  const sink = options.sink ?? dispatchApiCallEvent;

  return (sample) => {
    const failed = sample.status === 0 || sample.status >= 400;
    const slow = sample.durationMs >= slowMs;
    if (!failed && !slow && random() >= sampleRate) {
      return false;
    }
    const event = buildApiCallEvent(sample, now());
    try {
      sink(event);
      return true;
    } catch {
      return false;
    }
  };
}

/** True when the local debug console line should be printed. */
export function apiDebugEnabled(): boolean {
  if (process.env.NODE_ENV === "production") {
    return process.env.NEXT_PUBLIC_API_DEBUG === "1";
  }
  return true;
}

const recordApiCallSample = createApiTelemetry();

/**
 * Records one API call: a console line only in development (or with
 * `NEXT_PUBLIC_API_DEBUG=1`), plus the redacted telemetry event.
 */
export function recordApiCall(sample: ApiCallSample): void {
  if (apiDebugEnabled()) {
    const path = sample.path.split("?")[0] ?? sample.path;
    console.log(
      `[api] ${sample.method} ${path} -> ${sample.status} (${Math.round(sample.durationMs)}ms)`,
    );
  }
  recordApiCallSample(sample);
}
