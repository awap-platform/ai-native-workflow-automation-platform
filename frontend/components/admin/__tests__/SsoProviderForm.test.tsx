import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { ApiError, type SsoProviderDto, type SsoProviderInput } from "../../../lib/api";
import SsoProviderForm from "../SsoProviderForm";

const PEM_BODY = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA".repeat(3);
const VALID_PEM = `-----BEGIN CERTIFICATE-----\n${PEM_BODY}\n-----END CERTIFICATE-----`;

function fillOidc() {
  fireEvent.change(screen.getByLabelText("Display name"), { target: { value: "Acme SSO" } });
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
  fireEvent.change(screen.getByLabelText("End-session endpoint (optional)"), {
    target: { value: "https://idp.example.com/logout" },
  });
  fireEvent.change(screen.getByLabelText("Client ID"), {
    target: { value: "awap-client" },
  });
  fireEvent.change(screen.getByLabelText("Client secret reference"), {
    target: { value: "IDP_CLIENT_SECRET" },
  });
}

function fillSaml() {
  fireEvent.change(screen.getByLabelText("Display name"), { target: { value: "Partner SAML" } });
  fireEvent.change(screen.getByLabelText("SAML SSO URL"), {
    target: { value: "https://idp.example.com/saml/sso" },
  });
  fireEvent.change(screen.getByLabelText("SAML entity ID"), {
    target: { value: "https://idp.example.com/saml/metadata" },
  });
  fireEvent.change(screen.getByLabelText("SAML certificate PEM"), {
    target: { value: VALID_PEM },
  });
}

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

describe("SsoProviderForm", () => {
  it("renders OIDC fields and builds the exact request body on submit", async () => {
    const onSubmit = jest.fn(async (_payload: SsoProviderInput) => undefined);
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fillOidc();
    fireEvent.click(screen.getByTestId("sso-add-mapping"));
    fireEvent.change(screen.getByLabelText("Mapping claim value 1"), {
      target: { value: "idp-admins" },
    });
    fireEvent.change(screen.getByLabelText("Mapping role 1"), {
      target: { value: "TENANT_ADMIN" },
    });

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit).toHaveBeenCalledWith({
      protocol: "OIDC",
      displayName: "Acme SSO",
      enabled: true,
      roleClaim: "roles",
      roleMappings: { "idp-admins": "TENANT_ADMIN" },
      defaultRole: "EMPLOYEE",
      issuer: "https://idp.example.com",
      authorizationEndpoint: "https://idp.example.com/authorize",
      tokenEndpoint: "https://idp.example.com/token",
      jwksUri: "https://idp.example.com/.well-known/jwks.json",
      endSessionEndpoint: "https://idp.example.com/logout",
      clientId: "awap-client",
      clientSecretRef: "IDP_CLIENT_SECRET",
    });
  });

  it("renders SAML fields and switches protocol without leaking stale fields", async () => {
    const onSubmit = jest.fn(async (_payload: SsoProviderInput) => undefined);
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fillOidc();
    fireEvent.change(screen.getByLabelText("Protocol"), { target: { value: "SAML" } });

    expect(screen.queryByLabelText("Issuer")).not.toBeInTheDocument();
    expect(screen.getByLabelText("SAML SSO URL")).toBeInTheDocument();
    expect(screen.getByLabelText("Display name")).toHaveValue("Acme SSO");
    fillSaml();
    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    const payload = onSubmit.mock.calls[0]?.[0] as unknown as Record<string, unknown>;
    expect(payload).toMatchObject({
      protocol: "SAML",
      displayName: "Partner SAML",
      samlSsoUrl: "https://idp.example.com/saml/sso",
      samlEntityId: "https://idp.example.com/saml/metadata",
      samlCertificatePem: VALID_PEM,
    });
    expect(payload).not.toHaveProperty("issuer");
    expect(payload).not.toHaveProperty("clientSecretRef");
  });

  it("rejects blank names, non-https endpoints and invalid secrets before calling the API", async () => {
    const onSubmit = jest.fn();
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fireEvent.change(screen.getByLabelText("Issuer"), {
      target: { value: "http://idp.example.com" },
    });
    fireEvent.change(screen.getByLabelText("Authorization endpoint"), {
      target: { value: "not-a-url" },
    });
    fireEvent.change(screen.getByLabelText("Client secret reference"), {
      target: { value: "raw-secret-value" },
    });

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    const error = screen.getByTestId("sso-form-error");
    expect(error).toHaveTextContent("Display name is required.");
    expect(error).toHaveTextContent("Issuer must be an https URL.");
    expect(error).toHaveTextContent("Authorization endpoint must be an https URL.");
    expect(error).toHaveTextContent(
      "Client secret reference must be an uppercase environment variable name.",
    );
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it("rejects duplicate role mapping keys before calling the API", async () => {
    const onSubmit = jest.fn();
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fillOidc();
    fireEvent.click(screen.getByTestId("sso-add-mapping"));
    fireEvent.click(screen.getByTestId("sso-add-mapping"));
    fireEvent.change(screen.getByLabelText("Mapping claim value 1"), { target: { value: "dup" } });
    fireEvent.change(screen.getByLabelText("Mapping claim value 2"), { target: { value: "dup" } });

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(screen.getByTestId("sso-form-error")).toHaveTextContent(
      "Role mapping keys must be unique.",
    );
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it("rejects a garbage SAML certificate PEM", async () => {
    const onSubmit = jest.fn();
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fireEvent.change(screen.getByLabelText("Protocol"), { target: { value: "SAML" } });
    fillSaml();
    fireEvent.change(screen.getByLabelText("SAML certificate PEM"), {
      target: { value: "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----" },
    });

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(screen.getByTestId("sso-form-error")).toHaveTextContent(
      "SAML certificate must be a valid PEM X.509 certificate.",
    );
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it("shows a visible warning for every privileged default role", () => {
    render(<SsoProviderForm provider={null} onSubmit={jest.fn()} onCancel={jest.fn()} />);
    expect(screen.queryByTestId("sso-role-warning")).not.toBeInTheDocument();

    for (const role of ["SYSTEM_ADMIN", "TENANT_ADMIN", "MANAGER", "OPERATIONS"]) {
      fireEvent.change(screen.getByLabelText("Default role"), { target: { value: role } });
      expect(screen.getByTestId("sso-role-warning")).toHaveTextContent(
        `The ${role} default role grants elevated permissions`,
      );
    }
    fireEvent.change(screen.getByLabelText("Default role"), { target: { value: "EMPLOYEE" } });
    expect(screen.queryByTestId("sso-role-warning")).not.toBeInTheDocument();
  });

  it("prevents a second submit while the first request is pending", async () => {
    let resolveSubmit: () => void = () => undefined;
    const onSubmit = jest.fn(
      () =>
        new Promise<void>((resolve) => {
          resolveSubmit = resolve;
        }),
    );
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fillOidc();

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId("sso-form-submit")).toBeDisabled();
    expect(screen.getByTestId("sso-form-submit")).toHaveTextContent("Saving…");
    await act(async () => {
      resolveSubmit();
    });
  });

  it("keeps the form values and shows the RFC 7807 detail when the server refuses", async () => {
    const onSubmit = jest.fn(async () => {
      throw new ApiError(409, "An SSO provider with this display name already exists.");
    });
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={jest.fn()} />);
    fillOidc();

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });

    expect(screen.getByTestId("sso-form-error")).toHaveTextContent(
      "An SSO provider with this display name already exists.",
    );
    expect(screen.getByLabelText("Display name")).toHaveValue("Acme SSO");
    expect(screen.getByLabelText("Issuer")).toHaveValue("https://idp.example.com");
  });

  it("shows a generic error for a non-API failure and calls onCancel", async () => {
    const onSubmit = jest.fn(async () => {
      throw new TypeError("Failed to fetch");
    });
    const onCancel = jest.fn();
    render(<SsoProviderForm provider={null} onSubmit={onSubmit} onCancel={onCancel} />);
    fillOidc();

    await act(async () => {
      fireEvent.click(screen.getByTestId("sso-form-submit"));
    });
    expect(screen.getByTestId("sso-form-error")).toHaveTextContent(
      "The provider could not be saved.",
    );

    fireEvent.click(screen.getByTestId("sso-form-cancel"));
    expect(onCancel).toHaveBeenCalledTimes(1);
  });

  it("prefills the form and labels the submit for an existing provider", () => {
    render(<SsoProviderForm provider={PROVIDER} onSubmit={jest.fn()} onCancel={jest.fn()} />);

    expect(screen.getByLabelText("Display name")).toHaveValue("Acme SSO");
    expect(screen.getByLabelText("Client secret reference")).toHaveValue("IDP_CLIENT_SECRET");
    expect(screen.getByLabelText("Mapping claim value 1")).toHaveValue("idp-admins");
    expect(screen.getByTestId("sso-form-submit")).toHaveTextContent("Save changes");
  });
});
