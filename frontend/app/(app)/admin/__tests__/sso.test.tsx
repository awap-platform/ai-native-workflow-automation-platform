import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { ReactNode } from "react";
import * as api from "../../../../lib/api";
import type { SsoProviderDto, SsoProviderInput } from "../../../../lib/api";
import AdminSsoPage from "../sso/page";

jest.mock("../../../../lib/api", () => {
  const actual = jest.requireActual("../../../../lib/api");
  return {
    ...actual,
    listSsoProviders: jest.fn(),
    createSsoProvider: jest.fn(),
    updateSsoProvider: jest.fn(),
    deleteSsoProvider: jest.fn(),
  };
});

const listSsoProviders = api.listSsoProviders as jest.MockedFunction<typeof api.listSsoProviders>;
const createSsoProvider = api.createSsoProvider as jest.MockedFunction<
  typeof api.createSsoProvider
>;
const updateSsoProvider = api.updateSsoProvider as jest.MockedFunction<
  typeof api.updateSsoProvider
>;
const deleteSsoProvider = api.deleteSsoProvider as jest.MockedFunction<
  typeof api.deleteSsoProvider
>;

const PROVIDER: SsoProviderDto = {
  id: "sso-1",
  protocol: "OIDC",
  displayName: "Acme SSO",
  enabled: true,
  issuer: "https://idp.example.com",
  authorizationEndpoint: "https://idp.example.com/authorize",
  tokenEndpoint: "https://idp.example.com/token",
  jwksUri: "https://idp.example.com/.well-known/jwks.json",
  endSessionEndpoint: "",
  clientId: "awap-client",
  clientSecretRef: "IDP_CLIENT_SECRET",
  roleClaim: "roles",
  roleMappings: { "idp-admins": "TENANT_ADMIN" },
  defaultRole: "EMPLOYEE",
  samlSsoUrl: "",
  samlEntityId: "",
  samlCertificatePem: "",
  createdAt: "2026-11-01T10:00:00Z",
  updatedAt: "2026-11-02T10:00:00Z",
};

const SAML_PROVIDER: SsoProviderDto = {
  ...PROVIDER,
  id: "sso-2",
  protocol: "SAML",
  displayName: "Partner SAML",
  enabled: false,
  issuer: "",
  authorizationEndpoint: "",
  tokenEndpoint: "",
  jwksUri: "",
  clientId: "",
  clientSecretRef: "",
  roleMappings: {},
  samlSsoUrl: "https://idp.example.com/saml/sso",
  samlEntityId: "https://idp.example.com/saml/metadata",
  samlCertificatePem: "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----",
};

function renderPage(): void {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  function Wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }
  render(<AdminSsoPage />, { wrapper: Wrapper });
}

function asRole(role: string): void {
  document.cookie = `awap_role=${role}; path=/`;
}

async function fillOidcForm(): Promise<void> {
  fireEvent.change(screen.getByLabelText("Display name"), { target: { value: "New SSO" } });
  fireEvent.change(screen.getByLabelText("Issuer"), {
    target: { value: "https://idp.example.com" },
  });
  fireEvent.change(screen.getByLabelText("Authorization endpoint"), {
    target: { value: "https://idp.example.com/authorize" },
  });
  fireEvent.change(screen.getByLabelText("Token endpoint"), {
    target: { value: "https://idp.example.com/token" },
  });
  fireEvent.change(screen.getByLabelText("JWKS URI"), {
    target: { value: "https://idp.example.com/.well-known/jwks.json" },
  });
  fireEvent.change(screen.getByLabelText("Client ID"), { target: { value: "awap-client" } });
  fireEvent.change(screen.getByLabelText("Client secret reference"), {
    target: { value: "IDP_CLIENT_SECRET" },
  });
}

describe("AdminSsoPage", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    asRole("TENANT_ADMIN");
  });

  afterEach(() => {
    document.cookie = "awap_role=; path=/; max-age=0";
  });

  it("renders the provider list with display name, protocol and enabled state", async () => {
    listSsoProviders.mockResolvedValue([PROVIDER, SAML_PROVIDER]);
    renderPage();

    const row = await screen.findByTestId("sso-provider-row-sso-1");
    expect(within(row).getByText("Acme SSO")).toBeInTheDocument();
    expect(within(row).getByText("OIDC")).toBeInTheDocument();
    expect(screen.getByTestId("sso-provider-state-sso-1")).toHaveTextContent("Enabled");
    expect(screen.getByTestId("sso-provider-state-sso-2")).toHaveTextContent("Disabled");
    expect(screen.getByTestId("sso-provider-table")).toBeInTheDocument();
  });

  it("creates a provider, refreshes the list and shows the new row", async () => {
    const created: SsoProviderDto = { ...PROVIDER, id: "sso-new", displayName: "New SSO" };
    listSsoProviders.mockResolvedValueOnce([]).mockResolvedValueOnce([created]);
    createSsoProvider.mockResolvedValue(created);
    renderPage();

    await screen.findByTestId("sso-empty");
    fireEvent.click(screen.getByTestId("sso-create-button"));
    await fillOidcForm();
    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    await waitFor(() =>
      expect(createSsoProvider).toHaveBeenCalledWith(
        expect.objectContaining({ displayName: "New SSO", clientSecretRef: "IDP_CLIENT_SECRET" }),
      ),
    );
    expect(await screen.findByTestId("sso-provider-row-sso-new")).toBeInTheDocument();
    expect(screen.getByTestId("sso-status")).toHaveTextContent("Created New SSO.");
    expect(listSsoProviders).toHaveBeenCalledTimes(2);
    expect(screen.queryByTestId("sso-provider-form")).not.toBeInTheDocument();
  });

  it("saves an edit and updates the row in place", async () => {
    const renamed: SsoProviderDto = { ...PROVIDER, displayName: "Acme SSO v2" };
    listSsoProviders.mockResolvedValueOnce([PROVIDER]).mockResolvedValueOnce([renamed]);
    updateSsoProvider.mockResolvedValue(renamed);
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-edit-sso-1"));
    expect(screen.getByLabelText("Display name")).toHaveValue("Acme SSO");
    fireEvent.change(screen.getByLabelText("Display name"), {
      target: { value: "Acme SSO v2" },
    });
    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    await waitFor(() => expect(updateSsoProvider).toHaveBeenCalledTimes(1));
    expect(updateSsoProvider.mock.calls[0]?.[0]).toBe("sso-1");
    expect((updateSsoProvider.mock.calls[0]?.[1] as SsoProviderInput).displayName).toBe(
      "Acme SSO v2",
    );
    expect(await screen.findByText("Acme SSO v2")).toBeInTheDocument();
    expect(screen.getByTestId("sso-status")).toHaveTextContent("Saved Acme SSO v2.");
  });

  it("toggles enabled state and calls PUT with the full document", async () => {
    const disabled: SsoProviderDto = { ...PROVIDER, enabled: false };
    listSsoProviders.mockResolvedValueOnce([PROVIDER]).mockResolvedValueOnce([disabled]);
    updateSsoProvider.mockResolvedValue(disabled);
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-toggle-sso-1"));

    await waitFor(() => expect(updateSsoProvider).toHaveBeenCalledTimes(1));
    expect(updateSsoProvider).toHaveBeenCalledWith("sso-1", {
      protocol: "OIDC",
      displayName: "Acme SSO",
      enabled: false,
      roleClaim: "roles",
      roleMappings: { "idp-admins": "TENANT_ADMIN" },
      defaultRole: "EMPLOYEE",
      issuer: "https://idp.example.com",
      authorizationEndpoint: "https://idp.example.com/authorize",
      tokenEndpoint: "https://idp.example.com/token",
      jwksUri: "https://idp.example.com/.well-known/jwks.json",
      clientId: "awap-client",
      clientSecretRef: "IDP_CLIENT_SECRET",
    });
    expect(await screen.findByText("Disabled")).toBeInTheDocument();
    expect(screen.getByTestId("sso-status")).toHaveTextContent("Acme SSO is now disabled.");
  });

  it("deletes only after confirmation and refreshes the list", async () => {
    listSsoProviders.mockResolvedValueOnce([PROVIDER]).mockResolvedValueOnce([]);
    deleteSsoProvider.mockResolvedValue(undefined);
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-delete-sso-1"));
    expect(screen.getByTestId("sso-delete-confirm")).toHaveTextContent("Delete Acme SSO?");
    expect(deleteSsoProvider).not.toHaveBeenCalled();

    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: "Delete provider" }));
    });

    await waitFor(() => expect(deleteSsoProvider).toHaveBeenCalledWith("sso-1"));
    expect(await screen.findByTestId("sso-empty")).toBeInTheDocument();
    expect(screen.queryByTestId("sso-provider-row-sso-1")).not.toBeInTheDocument();
    expect(screen.getByTestId("sso-status")).toHaveTextContent("Deleted Acme SSO.");
  });

  it("does not send DELETE when the confirmation is cancelled", async () => {
    listSsoProviders.mockResolvedValue([PROVIDER]);
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-delete-sso-1"));
    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(screen.queryByTestId("sso-delete-confirm")).not.toBeInTheDocument();
    expect(deleteSsoProvider).not.toHaveBeenCalled();
    expect(screen.getByTestId("sso-provider-row-sso-1")).toBeInTheDocument();
  });

  it("shows the forbidden state and no mutation controls for a non-admin session", async () => {
    asRole("EMPLOYEE");
    renderPage();

    expect(await screen.findByTestId("forbidden-state")).toHaveTextContent(
      "Only a tenant administrator can manage single sign-on providers.",
    );
    expect(screen.queryByTestId("sso-create-button")).not.toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(listSsoProviders).not.toHaveBeenCalled();
  });

  it("also forbids a session without a role cookie", async () => {
    document.cookie = "awap_role=; path=/; max-age=0";
    renderPage();

    expect(await screen.findByTestId("forbidden-state")).toBeInTheDocument();
    expect(screen.queryByTestId("sso-create-button")).not.toBeInTheDocument();
  });

  it("keeps form values and shows the RFC 7807 detail for a 400 validation error", async () => {
    listSsoProviders.mockResolvedValue([]);
    createSsoProvider.mockRejectedValue(
      new api.ApiError(400, "tokenEndpoint must be an https URL."),
    );
    renderPage();

    await screen.findByTestId("sso-empty");
    fireEvent.click(screen.getByTestId("sso-empty-create"));
    await fillOidcForm();
    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(await screen.findByTestId("sso-form-error")).toHaveTextContent(
      "tokenEndpoint must be an https URL.",
    );
    expect(screen.getByLabelText("Display name")).toHaveValue("New SSO");
    expect(screen.getByTestId("sso-provider-form")).toBeInTheDocument();
  });

  it("shows a conflict message and does not clear the form on 409", async () => {
    listSsoProviders.mockResolvedValue([]);
    createSsoProvider.mockRejectedValue(
      new api.ApiError(409, "An SSO provider with this display name already exists."),
    );
    renderPage();

    await screen.findByTestId("sso-empty");
    fireEvent.click(screen.getByTestId("sso-create-button"));
    await fillOidcForm();
    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(await screen.findByTestId("sso-form-error")).toHaveTextContent(
      "An SSO provider with this display name already exists.",
    );
    expect(screen.getByLabelText("Issuer")).toHaveValue("https://idp.example.com");
  });

  it("shows retry on a 500 and loads the list when the retry succeeds", async () => {
    listSsoProviders
      .mockRejectedValueOnce(new api.ApiError(500, "boom"))
      .mockResolvedValueOnce([PROVIDER]);
    renderPage();

    expect(await screen.findByTestId("error-state")).toHaveTextContent(
      "Failed to load SSO providers.",
    );
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    });

    expect(await screen.findByTestId("sso-provider-row-sso-1")).toBeInTheDocument();
  });

  it("shows retry on a network failure", async () => {
    listSsoProviders.mockRejectedValue(new TypeError("Failed to fetch"));
    renderPage();

    expect(await screen.findByTestId("error-state")).toHaveTextContent(
      "Failed to load SSO providers.",
    );
    expect(screen.getByRole("button", { name: "Retry" })).toBeEnabled();
  });

  it("keeps the last loaded list when a refresh fails and retries inline", async () => {
    listSsoProviders
      .mockResolvedValueOnce([PROVIDER])
      .mockRejectedValueOnce(new api.ApiError(500, "boom"))
      .mockResolvedValueOnce([PROVIDER]);
    updateSsoProvider.mockResolvedValue({ ...PROVIDER, enabled: false });
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-toggle-sso-1"));

    const banner = await screen.findByTestId("sso-refresh-error");
    expect(banner).toHaveTextContent("The last loaded list is shown.");
    expect(screen.getByTestId("sso-provider-row-sso-1")).toBeInTheDocument();
    await act(async () => {
      fireEvent.click(within(banner).getByRole("button", { name: "Retry" }));
    });
    await waitFor(() =>
      expect(screen.queryByTestId("sso-refresh-error")).not.toBeInTheDocument(),
    );
  });

  it("surfaces a toggle failure without losing the list", async () => {
    listSsoProviders.mockResolvedValue([PROVIDER]);
    updateSsoProvider.mockRejectedValue(new api.ApiError(409, "The provider changed."));
    renderPage();

    fireEvent.click(await screen.findByTestId("sso-toggle-sso-1"));

    expect(await screen.findByTestId("mutation-error")).toHaveTextContent("The provider changed.");
    expect(screen.getByTestId("sso-provider-row-sso-1")).toBeInTheDocument();
  });

  it("handles an empty provider list with a call to action and no table", async () => {
    listSsoProviders.mockResolvedValue([]);
    renderPage();

    expect(await screen.findByTestId("sso-empty")).toHaveTextContent(
      "No SSO provider is configured for this tenant.",
    );
    expect(screen.queryByTestId("sso-provider-table")).not.toBeInTheDocument();
    fireEvent.click(screen.getByTestId("sso-empty-create"));
    expect(screen.getByTestId("sso-provider-form")).toBeInTheDocument();
    expect(screen.getByTestId("sso-form-submit")).toHaveTextContent("Create provider");
  });
});
