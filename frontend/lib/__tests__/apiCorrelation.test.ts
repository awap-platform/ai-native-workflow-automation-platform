/**
 * Correlation IDs from the transport to `ApiError` (issue 537).
 *
 * A failed list request showed no correlation ID in a real browser even though the response carried
 * `x-correlation-id`: a cross-origin SPA can only read a header the backend exposes, and several
 * hand-built `ApiError` sites could quietly drop it. These tests pin the reader (case, duplicates,
 * junk, control characters), the single builder every response-backed error path uses, and the
 * refresh-retry path, which must surface the ID of the response that actually failed.
 */

import {
  ApiError,
  MAX_CORRELATION_ID_LENGTH,
  apiError,
  buildApiError,
  correlationHeader,
  correlationIdOf,
  errorStatus,
  parseRetryAfter,
} from "../api";

/** Minimal `Response` with case-insensitive headers, enough for the client helpers. */
function fakeResponse(
  status: number,
  options: { headers?: Record<string, string>; body?: unknown; jsonThrows?: boolean } = {},
): Response {
  const headers = new Map(
    Object.entries(options.headers ?? {}).map(([key, value]) => [key.toLowerCase(), value]),
  );
  return {
    status,
    ok: status >= 200 && status < 300,
    headers: { get: (name: string) => headers.get(name.toLowerCase()) ?? null },
    json: async () => {
      if (options.jsonThrows) {
        throw new SyntaxError("Unexpected token < in JSON");
      }
      return options.body ?? {};
    },
  } as unknown as Response;
}

describe("API correlation IDs", () => {
  it("carries a correlation ID on ApiError", () => {
    const error = new ApiError(500, "boom", "corr-123");
    expect(error.status).toBe(500);
    expect(error.correlationId).toBe("corr-123");
    expect(correlationIdOf(error)).toBe("corr-123");
    expect(errorStatus(error)).toBe(500);
  });

  it("returns undefined for non-API errors", () => {
    expect(correlationIdOf(new Error("boom"))).toBeUndefined();
    expect(correlationIdOf(null)).toBeUndefined();
  });

  it("reads the response header case-insensitively", () => {
    const response = fakeResponse(500, { headers: { "X-Correlation-Id": "corr-456" } });
    expect(correlationHeader(response)).toBe("corr-456");
  });
});

describe("correlationHeader", () => {
  it("returns undefined when the response carries no usable header", () => {
    expect(correlationHeader(fakeResponse(500))).toBeUndefined();
    expect(correlationHeader(fakeResponse(500, { headers: { "x-correlation-id": "   " } }))).toBe(
      undefined,
    );
  });

  it("picks the first value deterministically when a proxy appends its own", () => {
    const response = fakeResponse(500, { headers: { "x-correlation-id": "corr-a, corr-proxy" } });
    expect(correlationHeader(response)).toBe("corr-a");
  });

  it("strips control characters and caps the length before rendering", () => {
    const response = fakeResponse(500, { headers: { "x-correlation-id": "corr\u0000-1" } });
    expect(correlationHeader(response)).toBe("corr-1");

    const junk = fakeResponse(500, { headers: { "x-correlation-id": "c".repeat(4_096) } });
    expect(correlationHeader(junk)).toHaveLength(MAX_CORRELATION_ID_LENGTH);
  });

  it("keeps a markup payload as inert text, never as HTML", () => {
    const response = fakeResponse(500, { headers: { "x-correlation-id": "<script>x</script>" } });
    expect(correlationHeader(response)).toBe("<script>x</script>");
  });
});

describe("buildApiError", () => {
  it("attaches status, detail, correlation ID and field errors", async () => {
    const response = fakeResponse(422, {
      headers: { "x-correlation-id": "corr-422" },
      body: {
        detail: "Validation failed.",
        errors: [{ field: "title", message: "must not be blank" }],
      },
    });

    const error = await buildApiError(response, "fallback");

    expect(error).toBeInstanceOf(ApiError);
    expect(error.status).toBe(422);
    expect(error.message).toBe("Validation failed.");
    expect(error.correlationId).toBe("corr-422");
    expect(error.fieldErrors).toEqual([{ field: "title", message: "must not be blank" }]);
  });

  it("carries the correlation ID of a 500 whose body is not JSON", async () => {
    const response = fakeResponse(500, {
      headers: { "x-correlation-id": "corr-500" },
      jsonThrows: true,
    });

    const error = await buildApiError(response, "GET /api/v1/tasks failed");

    expect(error.message).toBe("GET /api/v1/tasks failed (HTTP 500)");
    expect(error.correlationId).toBe("corr-500");
  });

  it("keeps Retry-After on a 429 next to the correlation ID", async () => {
    const response = fakeResponse(429, {
      headers: { "x-correlation-id": "corr-429", "retry-after": "30" },
      body: { detail: "Too many requests." },
    });

    const error = await buildApiError(response, "fallback");

    expect(error.retryAfterSeconds).toBe(30);
    expect(error.correlationId).toBe("corr-429");
  });

  it("never invents an ID when the response has none", async () => {
    const error = await buildApiError(fakeResponse(500, { body: { detail: "boom" } }), "fallback");

    expect(error.correlationId).toBeUndefined();
    expect(correlationIdOf(error)).toBeUndefined();
  });
});

describe("apiError", () => {
  it("keeps transport metadata for call sites with fixed copy", () => {
    const error = apiError(
      fakeResponse(429, { headers: { "x-correlation-id": "corr-login", "retry-after": "60" } }),
      "Too many attempts. Please wait before trying again.",
    );

    expect(error.message).toContain("Too many attempts");
    expect(error.correlationId).toBe("corr-login");
    expect(error.retryAfterSeconds).toBe(60);
  });
});

describe("parseRetryAfter", () => {
  it("accepts seconds and an HTTP date, and ignores junk", () => {
    expect(parseRetryAfter(fakeResponse(429, { headers: { "retry-after": "12" } }))).toBe(12);
    const future = new Date(Date.now() + 30_000).toUTCString();
    const fromDate = parseRetryAfter(fakeResponse(429, { headers: { "retry-after": future } }));
    expect(fromDate).toBeGreaterThanOrEqual(28);
    expect(parseRetryAfter(fakeResponse(429, { headers: { "retry-after": "soon" } }))).toBe(
      undefined,
    );
  });
});

describe("refresh-retry keeps the ID of the response that failed", () => {
  afterEach(() => {
    jest.resetModules();
  });

  it("surfaces the retried request's own correlation ID", async () => {
    document.cookie = "XSRF-TOKEN=csrf-token";
    document.cookie = "awap_tenant=tenant-1";
    const responses = [
      fakeResponse(401, { headers: { "x-correlation-id": "corr-first" } }),
      fakeResponse(200, { body: { expiresIn: 60 } }),
      fakeResponse(500, {
        headers: { "x-correlation-id": "corr-second" },
        body: { detail: "boom" },
      }),
    ];
    const calls: string[] = [];
    global.fetch = jest.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      calls.push(url);
      return responses.shift() ?? fakeResponse(500, { body: {} });
    }) as unknown as typeof fetch;
    jest.resetModules();
    const api = await import("../api");

    const failure = await api.authFetch("/api/v1/tasks").catch((error: unknown) => error);

    expect(calls.filter((url) => url.endsWith("/api/v1/auth/refresh"))).toHaveLength(1);
    expect(failure).toBeInstanceOf(api.ApiError);
    expect((failure as InstanceType<typeof api.ApiError>).correlationId).toBe("corr-second");
    expect((failure as InstanceType<typeof api.ApiError>).message).toBe("boom");
  });
});
