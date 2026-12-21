import { LogoutError, authNavigation, logout, safeLogoutRedirect } from "../auth";

const fetchMock = jest.fn();

function clearCookies(): void {
  for (const name of ["XSRF-TOKEN", "awap_tenant", "awap_session", "awap_session_expires_at"]) {
    document.cookie = `${name}=; path=/; max-age=0`;
  }
}

function seedCookies(): void {
  document.cookie = "XSRF-TOKEN=csrf-token; path=/";
  document.cookie = "awap_tenant=tenant-1; path=/";
  document.cookie = "awap_session=1; path=/";
  document.cookie = "awap_session_expires_at=999; path=/";
}

function response(status: number, body: unknown = {}): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  } as unknown as Response;
}

const IDP_LOGOUT = "https://idp.example.com/logout?client_id=awap-client";

describe("logout", () => {
  let navigate: jest.SpyInstance;

  beforeEach(() => {
    clearCookies();
    fetchMock.mockReset();
    global.fetch = fetchMock as unknown as typeof fetch;
    navigate = jest.spyOn(authNavigation, "go").mockImplementation(() => undefined);
  });

  afterEach(() => {
    navigate.mockRestore();
  });

  it("posts to the federated logout endpoint with credentials and the CSRF header", async () => {
    seedCookies();
    fetchMock.mockResolvedValue(response(200, { redirectUrl: IDP_LOGOUT }));

    await logout();

    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/auth/sso/logout"),
      expect.objectContaining({
        method: "POST",
        credentials: "include",
        headers: expect.objectContaining({
          "X-XSRF-TOKEN": "csrf-token",
          "Content-Type": "application/json",
        }),
      }),
    );
    expect(fetchMock).not.toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/auth/logout"),
      expect.anything(),
    );
  });

  it("clears tenant, expiry and session cookies and navigates to the https end-session URL", async () => {
    seedCookies();
    fetchMock.mockResolvedValue(response(200, { redirectUrl: IDP_LOGOUT }));

    await logout();

    expect(document.cookie).not.toContain("awap_session=1");
    expect(document.cookie).not.toContain("awap_tenant=tenant-1");
    expect(document.cookie).not.toContain("awap_session_expires_at=999");
    expect(navigate).toHaveBeenCalledWith(IDP_LOGOUT);
  });

  it("navigates to / when redirectUrl is empty", async () => {
    seedCookies();
    fetchMock.mockResolvedValue(response(200, { redirectUrl: "" }));

    await logout();

    expect(navigate).toHaveBeenCalledWith("/");
  });

  it("treats a 204 or an empty body as an empty redirect", async () => {
    seedCookies();
    fetchMock.mockResolvedValueOnce(response(204));
    await logout();
    expect(navigate).toHaveBeenLastCalledWith("/");

    fetchMock.mockResolvedValueOnce(response(200, {}));
    await logout();
    expect(navigate).toHaveBeenLastCalledWith("/");
  });

  it("treats a malformed JSON body as an empty redirect without an unrelated error", async () => {
    seedCookies();
    fetchMock.mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => {
        throw new SyntaxError("Unexpected token <");
      },
    });

    await expect(logout()).resolves.toBeUndefined();

    expect(navigate).toHaveBeenCalledWith("/");
  });

  it("rejects on HTTP 500 with the server detail and does not navigate", async () => {
    seedCookies();
    fetchMock.mockResolvedValue(response(500, { detail: "Session store unavailable." }));

    await expect(logout()).rejects.toMatchObject({
      name: "LogoutError",
      status: 500,
      message: "Session store unavailable.",
    });
    expect(navigate).not.toHaveBeenCalled();
    expect(document.cookie).toContain("awap_session=1");
  });

  it("rejects on a network error, clears local cookies and does not navigate", async () => {
    seedCookies();
    fetchMock.mockRejectedValue(new TypeError("offline"));

    await expect(logout()).rejects.toBeInstanceOf(LogoutError);
    expect(document.cookie).not.toContain("awap_session=1");
    expect(navigate).not.toHaveBeenCalled();
  });

  it("rejects unsafe redirect values and lands on /", async () => {
    for (const unsafe of [
      "javascript:alert(1)",
      "http://idp.example.com/logout",
      "//evil.example/logout",
      "/dashboard",
      "data:text/html,hi",
      "https://user:pass@idp.example.com/logout",
    ]) {
      seedCookies();
      fetchMock.mockResolvedValue(response(200, { redirectUrl: unsafe }));
      navigate.mockClear();

      await logout();

      expect(navigate).toHaveBeenCalledWith("/");
    }
  });

  it("accepts only an absolute https redirect in the helper", () => {
    expect(safeLogoutRedirect(IDP_LOGOUT)).toBe(IDP_LOGOUT);
    expect(safeLogoutRedirect("  https://idp.example.com/logout  ")).toBe(
      "https://idp.example.com/logout",
    );
    expect(safeLogoutRedirect(undefined)).toBe("/");
    expect(safeLogoutRedirect(42)).toBe("/");
    expect(safeLogoutRedirect("")).toBe("/");
    expect(safeLogoutRedirect("http://idp.example.com/logout")).toBe("/");
    expect(safeLogoutRedirect("//evil.example")).toBe("/");
    expect(safeLogoutRedirect("javascript:alert(1)")).toBe("/");
  });

  it("rejects when the CSRF endpoint fails and leaves cookies untouched", async () => {
    document.cookie = "awap_session=1; path=/";
    document.cookie = "awap_tenant=tenant-1; path=/";
    fetchMock.mockRejectedValue(new TypeError("offline"));

    await expect(logout()).rejects.toBeInstanceOf(TypeError);

    expect(document.cookie).toContain("awap_session=1");
    expect(document.cookie).toContain("awap_tenant=tenant-1");
    expect(navigate).not.toHaveBeenCalled();
  });

  it("prevents double navigation when logout is invoked twice concurrently", async () => {
    seedCookies();
    fetchMock.mockResolvedValue(response(200, { redirectUrl: "" }));

    const first = logout();
    const second = logout();
    await Promise.all([first, second]);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(navigate).toHaveBeenCalledTimes(1);
    expect(navigate).toHaveBeenCalledWith("/");
  });

  it("bootstraps the CSRF cookie once when it is missing", async () => {
    fetchMock.mockImplementation(async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/api/v1/auth/csrf")) {
        document.cookie = "XSRF-TOKEN=token-from-csrf; path=/";
        return response(200, {});
      }
      return response(200, { redirectUrl: "" });
    });

    await logout();

    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(String(fetchMock.mock.calls[0]?.[0])).toContain("/api/v1/auth/csrf");
    expect(fetchMock.mock.calls[1]?.[1]).toEqual(
      expect.objectContaining({
        headers: expect.objectContaining({ "X-XSRF-TOKEN": "token-from-csrf" }),
      }),
    );
  });
});
