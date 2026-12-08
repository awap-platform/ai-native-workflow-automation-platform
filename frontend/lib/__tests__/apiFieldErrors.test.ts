/**
 * Field-level validation errors on the API client (issue #428): one problem document drives both
 * the human-readable detail and the per-field messages a form renders under its inputs.
 */

export {};

interface FakeResponse {
  status: number;
  ok: boolean;
  json: () => Promise<unknown>;
  headers: { getSetCookie: () => string[] };
}

function fakeResponse(status: number, body: unknown = {}): FakeResponse {
  return {
    status,
    ok: status >= 200 && status < 300,
    json: async () => body,
    headers: { getSetCookie: () => [] },
  };
}

async function loadApi() {
  jest.resetModules();
  return import("../api");
}

function installFetch(handler: (url: string) => FakeResponse | Promise<FakeResponse>): jest.Mock {
  const mock = jest.fn(async (input: RequestInfo | URL) => handler(String(input)));
  global.fetch = mock as unknown as typeof fetch;
  return mock;
}

const problem = {
  type: "https://awap.dev/errors/AWAP-COMMON-0002",
  title: "Request validation failed.",
  status: 400,
  detail: "2 fields are invalid.",
  errors: [
    { field: "comment", message: "comment must be at most 2000 characters", code: "Size" },
    { field: "name", message: "name must not be blank", code: "NotBlank" },
  ],
};

beforeEach(() => {
  document.cookie = "XSRF-TOKEN=csrf-token";
});

describe("readProblem", () => {
  it("returns the detail and every field error", async () => {
    const api = await loadApi();
    const result = await api.readProblem(
      fakeResponse(400, problem) as unknown as Response,
      "POST /api/v1/tasks/1/comments failed",
    );

    expect(result.detail).toBe("2 fields are invalid.");
    expect(result.fieldErrors).toEqual(problem.errors);
  });

  it("caps the reported errors at fifty and drops malformed entries", async () => {
    const api = await loadApi();
    const errors = [
      ...Array.from({ length: 60 }, (_, index) => ({
        field: `field-${index}`,
        message: "invalid",
      })),
      { field: 42, message: "not a string" },
      null,
    ];
    const result = await api.readProblem(
      fakeResponse(400, { detail: "many", errors }) as unknown as Response,
      "failed",
    );

    expect(result.fieldErrors).toHaveLength(50);
    expect(result.fieldErrors[0]).toEqual({ field: "field-0", message: "invalid" });
  });

  it("falls back to the generic message when the body is not JSON", async () => {
    const api = await loadApi();
    const response = {
      status: 502,
      ok: false,
      json: async () => {
        throw new SyntaxError("not json");
      },
      headers: { getSetCookie: () => [] },
    } as unknown as Response;

    const result = await api.readProblem(response, "GET /tasks failed");
    expect(result.detail).toBe("GET /tasks failed (HTTP 502)");
    expect(result.fieldErrors).toEqual([]);
  });

  it("keeps readErrorDetail working for callers that only need the text", async () => {
    const api = await loadApi();
    await expect(
      api.readErrorDetail(fakeResponse(400, problem) as unknown as Response, "failed"),
    ).resolves.toBe("2 fields are invalid.");
  });
});

describe("ApiError field errors", () => {
  it("carries the parsed field errors from a failed request", async () => {
    const api = await loadApi();
    installFetch((url) => {
      if (url.includes("/api/v1/auth/csrf")) {
        return fakeResponse(200, {});
      }
      return fakeResponse(400, problem);
    });

    await expect(api.authPost("/api/v1/tasks/1/comments", { comment: "x" })).rejects.toMatchObject({
      status: 400,
      fieldErrors: problem.errors,
    });
  });

  it("matches a method-level path to the field name and escapes nothing", async () => {
    const api = await loadApi();
    const error = new api.ApiError(400, "1 field is invalid.", undefined, undefined, [
      {
        field: "addComment.comment",
        message: "comment must not contain <script>alert(1)</script>",
        code: "Size",
      },
    ]);

    expect(api.fieldErrorMessages(error, "comment")).toEqual([
      "comment must not contain <script>alert(1)</script>",
    ]);
    expect(api.fieldErrorText(error, "comment")).toContain("<script>");
    expect(api.fieldErrorText(error, "title")).toBeUndefined();
    expect(api.fieldErrorsOf(new Error("boom"))).toEqual([]);
  });
});
