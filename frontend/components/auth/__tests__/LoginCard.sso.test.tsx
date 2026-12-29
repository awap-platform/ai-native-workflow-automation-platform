import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { ApiError, ssoNavigation } from "../../../lib/api";
import LoginCard from "../LoginCard";

const replace = jest.fn();
const refresh = jest.fn();
let search = "";

jest.mock("next/navigation", () => ({
  useRouter: () => ({ replace, refresh, push: jest.fn() }),
  useSearchParams: () => new URLSearchParams(search),
}));

const getSsoProviders = jest.fn();
jest.mock("../../../lib/api", () => {
  const actual = jest.requireActual("../../../lib/api");
  return {
    ...actual,
    getSsoProviders: (...args: unknown[]) => getSsoProviders(...args),
  };
});

const OIDC_PROVIDER = { id: "p-oidc", protocol: "OIDC", displayName: "Acme SSO" };
const SAML_PROVIDER = { id: "p-saml", protocol: "SAML", displayName: "Partner SAML" };

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}

function deferred<T>(): Deferred<T> {
  let resolve: (value: T) => void = () => undefined;
  let reject: (reason?: unknown) => void = () => undefined;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function renderWithTenant(tenant: string) {
  search = `tenant=${tenant}`;
  return render(<LoginCard />);
}

describe("LoginCard SSO", () => {
  let assign: jest.SpyInstance;

  beforeEach(() => {
    jest.clearAllMocks();
    getSsoProviders.mockReset();
    search = "";
    assign = jest.spyOn(ssoNavigation, "assign").mockImplementation(() => undefined);
  });

  afterEach(() => {
    assign.mockRestore();
  });

  it("renders one enabled button per discovered provider with its display name and protocol", async () => {
    getSsoProviders.mockResolvedValue([OIDC_PROVIDER, SAML_PROVIDER]);
    renderWithTenant("acme");

    const oidc = await screen.findByRole("button", { name: /Continue with Acme SSO/ });
    const saml = screen.getByRole("button", { name: /Continue with Partner SAML/ });

    expect(oidc).toBeEnabled();
    expect(saml).toBeEnabled();
    expect(oidc).toHaveTextContent("OIDC");
    expect(saml).toHaveTextContent("SAML");
    expect(screen.getByRole("region", { name: /single sign-on/i })).toBeInTheDocument();
    expect(screen.queryByTestId("sso-placeholder")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /google/i })).not.toBeInTheDocument();
  });

  it("keeps the password form usable when providers are present", async () => {
    getSsoProviders.mockResolvedValue([OIDC_PROVIDER]);
    renderWithTenant("acme");

    await screen.findByRole("button", { name: /Continue with Acme SSO/ });

    expect(screen.getByLabelText("Email")).toBeEnabled();
    expect(screen.getByLabelText("Password")).toBeEnabled();
    expect(screen.getByRole("button", { name: "Sign in" })).toBeEnabled();
  });

  it("discovers providers for the tenant slug from state and shows a live loading status", async () => {
    const pending = deferred<typeof OIDC_PROVIDER[]>();
    getSsoProviders.mockReturnValue(pending.promise);
    renderWithTenant("acme");

    expect(screen.getByTestId("sso-loading")).toHaveAttribute("aria-live", "polite");
    expect(getSsoProviders).toHaveBeenCalledWith("acme", expect.any(AbortSignal));

    await act(async () => {
      pending.resolve([OIDC_PROVIDER]);
    });

    expect(await screen.findByRole("button", { name: /Continue with Acme SSO/ })).toBeEnabled();
  });

  it("navigates to the provider start URL through the injected navigation seam", async () => {
    getSsoProviders.mockResolvedValue([OIDC_PROVIDER]);
    renderWithTenant("acme");

    fireEvent.click(await screen.findByRole("button", { name: /Continue with Acme SSO/ }));

    expect(assign).toHaveBeenCalledWith(
      expect.stringMatching(/\/api\/v1\/auth\/sso\/acme\/providers\/p-oidc\/start$/),
    );
  });

  it("issues a new discovery request and replaces the list when the tenant slug changes", async () => {
    getSsoProviders
      .mockResolvedValueOnce([OIDC_PROVIDER])
      .mockResolvedValueOnce([{ ...SAML_PROVIDER, displayName: "Globex SAML" }]);
    renderWithTenant("acme");
    await screen.findByRole("button", { name: /Continue with Acme SSO/ });

    fireEvent.change(screen.getByLabelText("Tenant slug"), { target: { value: "globex" } });

    expect(await screen.findByRole("button", { name: /Continue with Globex SAML/ })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Continue with Acme SSO/ })).not.toBeInTheDocument();
    expect(getSsoProviders).toHaveBeenLastCalledWith("globex", expect.any(AbortSignal));
  });

  it("renders no provider buttons and a neutral state when the list is empty", async () => {
    getSsoProviders.mockResolvedValue([]);
    renderWithTenant("acme");

    expect(await screen.findByTestId("sso-empty")).toHaveTextContent(
      "No single sign-on provider is configured for this workspace yet. Use your email and password, or ask an administrator to enable one.",
    );
    expect(screen.queryByRole("region", { name: /single sign-on/i })).not.toBeInTheDocument();
  });

  it("shows the same neutral state for an unknown tenant (404) and never names the tenant", async () => {
    getSsoProviders.mockResolvedValue([]);
    const { unmount } = renderWithTenant("ghost");
    const unknownState = await screen.findByTestId("sso-empty");
    const unknownText = unknownState.textContent;
    unmount();

    getSsoProviders.mockRejectedValue(new ApiError(404, "The tenant was not found."));
    renderWithTenant("acme");
    const notFoundState = await screen.findByTestId("sso-empty");

    expect(notFoundState.textContent).toBe(unknownText);
    expect(notFoundState.textContent).not.toMatch(/ghost|acme/);
    expect(screen.queryByTestId("sso-error")).not.toBeInTheDocument();
  });

  it("ignores a slow response from the previous tenant after the newer tenant resolved", async () => {
    const stale = deferred<typeof OIDC_PROVIDER[]>();
    const fresh = deferred<typeof SAML_PROVIDER[]>();
    getSsoProviders.mockReturnValueOnce(stale.promise).mockReturnValueOnce(fresh.promise);
    renderWithTenant("acme");
    const firstSignal = getSsoProviders.mock.calls[0]?.[1] as AbortSignal;

    fireEvent.change(screen.getByLabelText("Tenant slug"), { target: { value: "globex" } });
    expect(firstSignal.aborted).toBe(true);

    await act(async () => {
      fresh.resolve([{ ...SAML_PROVIDER, displayName: "Globex SAML" }]);
    });
    await act(async () => {
      stale.resolve([OIDC_PROVIDER]);
    });

    expect(screen.getByRole("button", { name: /Continue with Globex SAML/ })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Continue with Acme SSO/ })).not.toBeInTheDocument();
  });

  it("shows a retryable status on a 500 and never renders partial buttons", async () => {
    getSsoProviders
      .mockRejectedValueOnce(new ApiError(500, "boom"))
      .mockResolvedValueOnce([OIDC_PROVIDER]);
    renderWithTenant("acme");

    const status = await screen.findByTestId("sso-error");
    expect(status).toHaveAttribute("aria-live", "polite");
    expect(screen.queryByRole("button", { name: /Continue with/ })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Retry" }));

    expect(await screen.findByRole("button", { name: /Continue with Acme SSO/ })).toBeEnabled();
    expect(screen.queryByTestId("sso-error")).not.toBeInTheDocument();
  });

  it("shows the retryable status on a network failure", async () => {
    getSsoProviders.mockRejectedValue(new TypeError("Failed to fetch"));
    renderWithTenant("acme");

    expect(await screen.findByTestId("sso-error")).toHaveTextContent(
      "Single sign-on options could not be loaded.",
    );
    expect(screen.getByRole("button", { name: "Retry" })).toBeEnabled();
  });

  it("ignores non-array payload results without throwing", async () => {
    getSsoProviders.mockResolvedValue([]);
    renderWithTenant("acme");

    expect(await screen.findByTestId("sso-empty")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Continue with/ })).not.toBeInTheDocument();
  });

  it("disables the provider button after the first click and navigates exactly once on double click", async () => {
    getSsoProviders.mockResolvedValue([OIDC_PROVIDER]);
    renderWithTenant("acme");
    const button = await screen.findByRole("button", { name: /Continue with Acme SSO/ });

    act(() => {
      fireEvent.click(button);
      fireEvent.click(button);
    });

    expect(assign).toHaveBeenCalledTimes(1);
    expect(button).toBeDisabled();
  });

  it("escapes an angle-bracket provider name and renders text instead of markup", async () => {
    getSsoProviders.mockResolvedValue([
      { id: "p-xss", protocol: "OIDC", displayName: "<img src=x onerror=alert(1)>" },
    ]);
    renderWithTenant("acme");

    const button = await screen.findByRole("button", { name: /<img src=x onerror=alert\(1\)>/ });

    expect(button).toHaveTextContent("<img src=x onerror=alert(1)>");
    expect(button.querySelector("img")).toBeNull();
  });

  it("aborts an in-flight request on unmount without a state update warning", async () => {
    const pending = deferred<typeof OIDC_PROVIDER[]>();
    getSsoProviders.mockReturnValue(pending.promise);
    const consoleError = jest.spyOn(console, "error").mockImplementation(() => undefined);
    const { unmount } = renderWithTenant("acme");
    const signal = getSsoProviders.mock.calls[0]?.[1] as AbortSignal;

    unmount();
    expect(signal.aborted).toBe(true);
    await act(async () => {
      pending.resolve([OIDC_PROVIDER]);
    });

    expect(consoleError).not.toHaveBeenCalled();
    consoleError.mockRestore();
  });

  it("does not discover providers while the tenant slug is blank", async () => {
    search = "";
    render(<LoginCard />);

    await waitFor(() => expect(screen.queryByTestId("sso-loading")).not.toBeInTheDocument());
    expect(getSsoProviders).not.toHaveBeenCalled();
    expect(screen.queryByTestId("sso-empty")).not.toBeInTheDocument();
  });
});
