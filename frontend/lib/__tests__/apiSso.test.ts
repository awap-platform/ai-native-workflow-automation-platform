import { ApiError, getSsoProviders, ssoStartUrl, ssoNavigation } from "../api";

const fetchMock = jest.fn();

function jsonResponse(status: number, body: unknown): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    headers: new Headers(),
  } as unknown as Response;
}

describe("SSO API helpers", () => {
  beforeEach(() => {
    fetchMock.mockReset();
    global.fetch = fetchMock as unknown as typeof fetch;
  });

  it("loads only well-formed providers and forwards the abort signal", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse(200, [
        { id: "p-1", protocol: "OIDC", displayName: "Acme SSO" },
        { id: "p-2", protocol: "SAML", displayName: "Partner SAML" },
        { id: "", protocol: "OIDC", displayName: "Missing id" },
        { id: "p-3", protocol: "LDAP", displayName: "Bad protocol" },
        { id: "p-4", protocol: "OIDC", displayName: "   " },
        null,
        "not-an-object",
      ]),
    );
    const controller = new AbortController();

    const providers = await getSsoProviders("acme corp", controller.signal);

    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/auth/sso/acme%20corp/providers"),
      expect.objectContaining({ credentials: "include", signal: controller.signal }),
    );
    expect(providers).toEqual([
      { id: "p-1", protocol: "OIDC", displayName: "Acme SSO" },
      { id: "p-2", protocol: "SAML", displayName: "Partner SAML" },
    ]);
  });

  it("treats an unknown tenant (404) as an empty list", async () => {
    fetchMock.mockResolvedValue(jsonResponse(404, { detail: "not found" }));

    await expect(getSsoProviders("ghost")).resolves.toEqual([]);
  });

  it("throws a typed ApiError when the server fails", async () => {
    fetchMock.mockResolvedValue(jsonResponse(500, { detail: "boom" }));

    await expect(getSsoProviders("acme")).rejects.toMatchObject({
      name: "ApiError",
      status: 500,
      message: "boom",
    });
    await expect(getSsoProviders("acme")).rejects.toBeInstanceOf(ApiError);
  });

  it("returns an empty list for malformed JSON and non-array payloads", async () => {
    fetchMock.mockResolvedValueOnce({
      ok: true,
      status: 200,
      json: async () => {
        throw new SyntaxError("Unexpected token <");
      },
    });
    await expect(getSsoProviders("acme")).resolves.toEqual([]);

    fetchMock.mockResolvedValueOnce(jsonResponse(200, { providers: [] }));
    await expect(getSsoProviders("acme")).resolves.toEqual([]);
  });

  it("builds the encoded start URL for a tenant provider", () => {
    expect(ssoStartUrl("acme corp", "provider-1")).toBe(
      `${process.env.NEXT_PUBLIC_API_BASE ?? "http://localhost:8080"}/api/v1/auth/sso/acme%20corp/providers/provider-1/start`,
    );
  });

  it("exposes a navigation seam that assigns the browser location", () => {
    ssoNavigation.assign("#sso-test");
    expect(window.location.hash).toBe("#sso-test");
  });
});
