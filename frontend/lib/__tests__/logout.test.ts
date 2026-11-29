import { LogoutError, authNavigation, logout } from "../auth";

const fetchMock = jest.fn();

function clearCookies(): void {
  for (const name of ["XSRF-TOKEN", "awap_tenant", "awap_session", "awap_session_expires_at"]) {
    document.cookie = `${name}=; path=/; max-age=0`;
  }
}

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

  it("sends the CSRF header and clears all session cookies", async () => {
    document.cookie = "XSRF-TOKEN=csrf-token; path=/";
    document.cookie = "awap_tenant=tenant-1; path=/";
    document.cookie = "awap_session=1; path=/";
    document.cookie = "awap_session_expires_at=999; path=/";
    fetchMock.mockResolvedValue({ ok: true, status: 200, json: async () => ({}) });

    await logout();

    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/auth/logout"),
      expect.objectContaining({
        method: "POST",
        headers: expect.objectContaining({ "X-XSRF-TOKEN": "csrf-token" }),
      }),
    );
    expect(document.cookie).not.toContain("awap_session=1");
    expect(document.cookie).not.toContain("awap_tenant=tenant-1");
    expect(document.cookie).not.toContain("awap_session_expires_at=999");
    expect(navigate).toHaveBeenCalledWith("/");
  });

  it("bootstraps the CSRF cookie once when it is missing", async () => {
    fetchMock.mockImplementation(async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/api/v1/auth/csrf")) {
        document.cookie = "XSRF-TOKEN=token-from-csrf; path=/";
        return { ok: true, status: 200, json: async () => ({}) };
      }
      return { ok: true, status: 200, json: async () => ({}) };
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

  it("throws on a 403 and never pretends the sign-out succeeded", async () => {
    document.cookie = "XSRF-TOKEN=csrf-token; path=/";
    document.cookie = "awap_session=1; path=/";
    document.cookie = "awap_session_expires_at=999; path=/";
    fetchMock.mockResolvedValue({
      ok: false,
      status: 403,
      json: async () => ({ detail: "Invalid CSRF token" }),
    });

    await expect(logout()).rejects.toBeInstanceOf(LogoutError);
    expect(document.cookie).toContain("awap_session=1");
    expect(navigate).not.toHaveBeenCalled();
  });

  it("clears local state and reports the offline case", async () => {
    document.cookie = "XSRF-TOKEN=csrf-token; path=/";
    document.cookie = "awap_session=1; path=/";
    fetchMock.mockRejectedValue(new TypeError("offline"));

    await expect(logout()).rejects.toThrow("Signed out locally");
    expect(document.cookie).not.toContain("awap_session=1");
    expect(navigate).not.toHaveBeenCalled();
  });
});
