import {
  createSsoProvider,
  deleteSsoProvider,
  listSsoProviders,
  updateSsoProvider,
} from "../api";
import type { SsoProviderInput } from "../api";

const fetchMock = jest.fn();

function response(status: number, body: unknown = {}): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    headers: new Headers(),
  } as unknown as Response;
}

const PAYLOAD: SsoProviderInput = {
  protocol: "OIDC",
  displayName: "Acme SSO",
  enabled: true,
  issuer: "https://idp.example.com",
  authorizationEndpoint: "https://idp.example.com/authorize",
  tokenEndpoint: "https://idp.example.com/token",
  jwksUri: "https://idp.example.com/.well-known/jwks.json",
  clientId: "awap-client",
  clientSecretRef: "IDP_CLIENT_SECRET",
  roleClaim: "roles",
  roleMappings: { "idp-admins": "TENANT_ADMIN" },
  defaultRole: "EMPLOYEE",
};

describe("SSO admin API helpers", () => {
  beforeEach(() => {
    fetchMock.mockReset();
    global.fetch = fetchMock as unknown as typeof fetch;
    document.cookie = "XSRF-TOKEN=csrf-token; path=/";
  });

  it("lists providers from the admin endpoint", async () => {
    fetchMock.mockResolvedValue(response(200, [{ id: "sso-1", displayName: "Acme SSO" }]));

    const providers = await listSsoProviders();

    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringMatching(/\/api\/v1\/admin\/sso-providers$/),
      expect.objectContaining({ method: "GET", credentials: "include" }),
    );
    expect(providers).toEqual([{ id: "sso-1", displayName: "Acme SSO" }]);
  });

  it("creates a provider with the CSRF header and JSON body", async () => {
    fetchMock.mockResolvedValue(response(201, { id: "sso-1", ...PAYLOAD }));

    const created = await createSsoProvider(PAYLOAD);

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toMatch(/\/api\/v1\/admin\/sso-providers$/);
    expect(init.method).toBe("POST");
    expect((init.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("csrf-token");
    expect(JSON.parse(String(init.body))).toEqual(PAYLOAD);
    expect(created.id).toBe("sso-1");
  });

  it("updates a provider by id with a PUT of the full document", async () => {
    fetchMock.mockResolvedValue(response(200, { id: "sso 1", ...PAYLOAD, enabled: false }));

    const updated = await updateSsoProvider("sso 1", { ...PAYLOAD, enabled: false });

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toMatch(/\/api\/v1\/admin\/sso-providers\/sso%201$/);
    expect(init.method).toBe("PUT");
    expect(JSON.parse(String(init.body))).toMatchObject({ enabled: false });
    expect(updated.enabled).toBe(false);
  });

  it("deletes a provider and treats 204 as success", async () => {
    fetchMock.mockResolvedValue(response(204));

    await expect(deleteSsoProvider("sso-1")).resolves.toBeUndefined();

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toMatch(/\/api\/v1\/admin\/sso-providers\/sso-1$/);
    expect(init.method).toBe("DELETE");
  });

  it("surfaces the RFC 7807 detail of a failed mutation as an ApiError", async () => {
    fetchMock.mockResolvedValue(
      response(400, { detail: "samlCertificatePem is not a valid X.509 certificate." }),
    );

    await expect(createSsoProvider(PAYLOAD)).rejects.toMatchObject({
      name: "ApiError",
      status: 400,
      message: "samlCertificatePem is not a valid X.509 certificate.",
    });
  });
});
