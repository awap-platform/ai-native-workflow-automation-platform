/**
 * API call telemetry (issue 429): a production build prints no `[api]` line and emits one
 * redacted event instead, failures and slow calls always, successes sampled.
 */

export {};

import {
  API_SLOW_CALL_MS,
  API_SUCCESS_SAMPLE_RATE,
  API_TELEMETRY_EVENT,
  apiDebugEnabled,
  buildApiCallEvent,
  createApiTelemetry,
  isApiCallEvent,
  recordApiCall,
  type ApiCallEvent,
  type ApiCallSample,
} from "../monitoring";

const env = process.env as Record<string, string | undefined>;

function sample(overrides: Partial<ApiCallSample> = {}): ApiCallSample {
  return {
    method: "GET",
    path: "/api/v1/tasks?status=OPEN",
    status: 200,
    durationMs: 12,
    correlationId: "corr-1",
    ...overrides,
  };
}

describe("buildApiCallEvent", () => {
  it("redacts the query string and identifiers and carries metadata only", () => {
    const event = buildApiCallEvent(
      sample({ path: "/api/v1/tasks/9f1c0b8e-2f27-4a1e-9d5f-7c3b1a2d4e6f?token=secret" }),
      new Date("2026-12-08T10:00:00Z"),
    );

    expect(event).toEqual({
      schemaVersion: 1,
      kind: "api-call",
      method: "GET",
      route: "/api/v1/tasks/:id",
      status: 200,
      durationMs: 12,
      correlationId: "corr-1",
      recordedAt: "2026-12-08T10:00:00.000Z",
    });
    expect(JSON.stringify(event)).not.toContain("secret");
    expect(isApiCallEvent(event)).toBe(true);
  });

  it("rejects an envelope that lost its shape", () => {
    expect(isApiCallEvent(null)).toBe(false);
    expect(isApiCallEvent({ kind: "api-call" })).toBe(false);
  });
});

describe("createApiTelemetry", () => {
  it("always reports a failure, a slow call and a sampled success", () => {
    const events: ApiCallEvent[] = [];
    const slow = createApiTelemetry({ sink: (event) => events.push(event), random: () => 0.99 });
    expect(slow(sample({ status: 500 }))).toBe(true);
    expect(slow(sample({ status: 0 }))).toBe(true);
    expect(slow(sample({ durationMs: API_SLOW_CALL_MS }))).toBe(true);
    expect(slow(sample({ status: 200, durationMs: 1 }))).toBe(false);
    expect(events.map((event) => event.status)).toEqual([500, 0, 200]);
  });

  it("samples successes at the configured rate", () => {
    const events: ApiCallEvent[] = [];
    const sampled = createApiTelemetry({ sink: (event) => events.push(event), random: () => 0 });
    expect(sampled(sample())).toBe(true);
    expect(events).toHaveLength(1);
    expect(API_SUCCESS_SAMPLE_RATE).toBeLessThan(0.05);
  });

  it("never throws when the sink fails", () => {
    const telemetry = createApiTelemetry({
      sink: () => {
        throw new Error("sink down");
      },
    });
    expect(telemetry(sample({ status: 500 }))).toBe(false);
  });
});

describe("recordApiCall", () => {
  const originalEnv = { ...process.env };
  let logSpy: jest.SpyInstance;

  beforeEach(() => {
    logSpy = jest.spyOn(console, "log").mockImplementation(() => undefined);
  });

  afterEach(() => {
    logSpy.mockRestore();
    process.env = { ...originalEnv };
  });

  it("prints nothing in a production build without the debug flag", () => {
    env.NODE_ENV = "production";
    delete env.NEXT_PUBLIC_API_DEBUG;

    expect(apiDebugEnabled()).toBe(false);
    recordApiCall(sample());

    expect(logSpy).not.toHaveBeenCalled();
  });

  it("prints the local debug line with NEXT_PUBLIC_API_DEBUG=1", () => {
    env.NODE_ENV = "production";
    env.NEXT_PUBLIC_API_DEBUG = "1";

    recordApiCall(sample({ status: 500 }));

    expect(logSpy).toHaveBeenCalledWith(expect.stringContaining("[api] GET /api/v1/tasks"));
  });

  it("prints in development", () => {
    env.NODE_ENV = "development";
    recordApiCall(sample());
    expect(logSpy).toHaveBeenCalledTimes(1);
  });

  it("emits a structured event for a failed request without logging the body", (done) => {
    env.NODE_ENV = "production";
    delete env.NEXT_PUBLIC_API_DEBUG;

    const listener = (event: Event) => {
      const detail = (event as CustomEvent<ApiCallEvent>).detail;
      expect(detail.status).toBe(500);
      expect(detail.correlationId).toBe("corr-1");
      expect(JSON.stringify(detail)).not.toContain("@example.com");
      window.removeEventListener(API_TELEMETRY_EVENT, listener);
      done();
    };
    window.addEventListener(API_TELEMETRY_EVENT, listener);

    recordApiCall(sample({ status: 500, path: "/api/v1/users?email=user@example.com" }));
  });
});
