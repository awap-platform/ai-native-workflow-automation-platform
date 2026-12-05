import {
  DEFAULT_PASSWORD_POLICY,
  fetchPasswordPolicy,
  resetPasswordPolicyCache,
} from "../api/passwordPolicy";

describe("password policy api", () => {
  const originalFetch = global.fetch;

  beforeEach(() => {
    resetPasswordPolicyCache();
  });

  afterEach(() => {
    global.fetch = originalFetch;
    jest.restoreAllMocks();
  });

  it("reads the policy from the backend", async () => {
    global.fetch = jest.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({
        minLength: 14,
        maxLength: 128,
        minClasses: 3,
        passphraseMinLength: 24,
        historyDepth: 5,
        weakPasswordCount: 10000,
        rules: [{ code: "password.too_short", message: "too short" }],
      }),
    }) as unknown as typeof fetch;

    const policy = await fetchPasswordPolicy();

    expect(policy.minLength).toBe(14);
    expect(policy.passphraseMinLength).toBe(24);
    expect(global.fetch).toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/auth/password-policy"),
      expect.objectContaining({ credentials: "include" }),
    );
  });

  it("caches the document for the rest of the session", async () => {
    const fetchMock = jest.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ ...DEFAULT_PASSWORD_POLICY, minLength: 16 }),
    });
    global.fetch = fetchMock as unknown as typeof fetch;

    await fetchPasswordPolicy();
    await fetchPasswordPolicy();

    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("falls back to the documented defaults when the endpoint fails", async () => {
    global.fetch = jest
      .fn()
      .mockResolvedValue({ ok: false, status: 503 }) as unknown as typeof fetch;

    expect(await fetchPasswordPolicy()).toEqual(DEFAULT_PASSWORD_POLICY);
  });

  it("falls back when the network is unavailable", async () => {
    global.fetch = jest.fn().mockRejectedValue(new Error("offline")) as unknown as typeof fetch;

    expect((await fetchPasswordPolicy()).minLength).toBe(DEFAULT_PASSWORD_POLICY.minLength);
  });
});
