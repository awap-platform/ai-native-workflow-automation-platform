import type { SsoProviderDto } from "../api";
import {
  buildSsoProviderPayload,
  emptySsoProviderForm,
  isCertificatePem,
  isHttpsUrl,
  isPrivilegedRole,
  isSecretReference,
  ssoProviderFormValues,
  togglePayload,
  validateSsoProviderForm,
  withRoleMapping,
  withSsoProtocol,
  type SsoProviderFormValues,
} from "../ssoProviderForm";

const PEM_BODY = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA".repeat(3);
const VALID_PEM = `-----BEGIN CERTIFICATE-----\n${PEM_BODY}\n-----END CERTIFICATE-----`;

function validOidc(): SsoProviderFormValues {
  return {
    ...emptySsoProviderForm(),
    displayName: "Acme SSO",
    issuer: "https://idp.example.com",
    authorizationEndpoint: "https://idp.example.com/authorize",
    tokenEndpoint: "https://idp.example.com/token",
    jwksUri: "https://idp.example.com/.well-known/jwks.json",
    endSessionEndpoint: "https://idp.example.com/logout",
    clientId: "awap-client",
    clientSecretRef: "IDP_CLIENT_SECRET",
    roleMappings: [{ key: "idp-admins", value: "TENANT_ADMIN" }],
  };
}

function validSaml(): SsoProviderFormValues {
  return {
    ...emptySsoProviderForm(),
    protocol: "SAML",
    displayName: "Partner SAML",
    samlSsoUrl: "https://idp.example.com/saml/sso",
    samlEntityId: "https://idp.example.com/saml/metadata",
    samlCertificatePem: VALID_PEM,
  };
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
  endSessionEndpoint: "https://idp.example.com/logout",
  clientId: "awap-client",
  clientSecretRef: "IDP_CLIENT_SECRET",
  roleClaim: "roles",
  roleMappings: { "idp-admins": "TENANT_ADMIN", "idp-staff": "EMPLOYEE" },
  defaultRole: "EMPLOYEE",
  samlSsoUrl: "",
  samlEntityId: "",
  samlCertificatePem: "",
  createdAt: "2026-11-01T10:00:00Z",
  updatedAt: "2026-11-02T10:00:00Z",
};

describe("SSO provider form helpers", () => {
  it("accepts a valid OIDC form and builds the exact request body", () => {
    const values = validOidc();

    expect(validateSsoProviderForm(values)).toEqual([]);
    expect(buildSsoProviderPayload(values)).toEqual({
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

  it("accepts a valid SAML form and clears the OIDC fields on protocol switch", () => {
    const oidc = validOidc();
    const saml = withSsoProtocol(oidc, "SAML");

    expect(saml.protocol).toBe("SAML");
    expect(saml.issuer).toBe("");
    expect(saml.clientSecretRef).toBe("");
    expect(saml.displayName).toBe("Acme SSO");
    expect(withSsoProtocol(saml, "SAML")).toBe(saml);

    const values = { ...saml, ...validSaml() };
    expect(validateSsoProviderForm(values)).toEqual([]);
    const payload = buildSsoProviderPayload(values);
    expect(payload.protocol).toBe("SAML");
    expect(payload.samlCertificatePem).toBe(VALID_PEM);
    expect(payload).not.toHaveProperty("issuer");
    expect(payload).not.toHaveProperty("clientSecretRef");
  });

  it("rejects blank display name, blank issuer, non-URL endpoints and blank client id", () => {
    const blankName = validateSsoProviderForm({ ...validOidc(), displayName: "   " });
    expect(blankName).toContain("Display name is required.");

    const longName = validateSsoProviderForm({ ...validOidc(), displayName: "x".repeat(201) });
    expect(longName).toContain("Display name must be at most 200 characters.");

    const problems = validateSsoProviderForm({
      ...validOidc(),
      issuer: "",
      authorizationEndpoint: "http://idp.example.com/authorize",
      tokenEndpoint: "not a url",
      jwksUri: "ftp://idp.example.com/jwks.json",
      endSessionEndpoint: "http://idp.example.com/logout",
      clientId: " ",
    });
    expect(problems).toEqual(
      expect.arrayContaining([
        "Issuer must be an https URL.",
        "Authorization endpoint must be an https URL.",
        "Token endpoint must be an https URL.",
        "JWKS URI must be an https URL.",
        "End-session endpoint must be an https URL.",
        "Client ID is required.",
      ]),
    );
  });

  it("rejects a blank or non-env-name client secret reference", () => {
    expect(validateSsoProviderForm({ ...validOidc(), clientSecretRef: "" })).toContain(
      "Client secret reference is required.",
    );
    for (const raw of ["super-secret-value-123", "sk_live_abc", "-----BEGIN PRIVATE KEY-----"]) {
      expect(validateSsoProviderForm({ ...validOidc(), clientSecretRef: raw })).toContain(
        "Client secret reference must be an uppercase environment variable name.",
      );
      expect(isSecretReference(raw)).toBe(false);
    }
    expect(isSecretReference("IDP_CLIENT_SECRET")).toBe(true);
  });

  it("rejects duplicate role mapping keys, blank keys and unknown roles", () => {
    expect(
      validateSsoProviderForm({
        ...validOidc(),
        roleMappings: [
          { key: "idp-admins", value: "TENANT_ADMIN" },
          { key: "idp-admins", value: "MANAGER" },
        ],
      }),
    ).toContain("Role mapping keys must be unique.");

    expect(
      validateSsoProviderForm({ ...validOidc(), roleMappings: [{ key: "", value: "MANAGER" }] }),
    ).toContain("Each role mapping needs a claim value.");

    expect(
      validateSsoProviderForm({
        ...validOidc(),
        roleMappings: [{ key: "idp-x", value: "SUPERUSER" }],
      }),
    ).toContain("Each role mapping must target a known role.");

    const ignored = validateSsoProviderForm({
      ...validOidc(),
      roleClaim: "r".repeat(129),
      roleMappings: [{ key: " ", value: " " }],
    });
    expect(ignored).toEqual(["Role claim must be at most 128 characters."]);
    expect(buildSsoProviderPayload({ ...validOidc(), roleMappings: [{ key: " ", value: " " }] }))
      .toMatchObject({ roleMappings: {} });
  });

  it("rejects an invalid default role", () => {
    expect(validateSsoProviderForm({ ...validOidc(), defaultRole: "ROOT" })).toContain(
      "Select a valid default role.",
    );
    expect(buildSsoProviderPayload({ ...validOidc(), defaultRole: "ROOT" }).defaultRole).toBe(
      "EMPLOYEE",
    );
  });

  it("validates the SAML fields and the certificate PEM shape", () => {
    const problems = validateSsoProviderForm({
      ...validSaml(),
      samlSsoUrl: "http://idp.example.com/saml/sso",
      samlEntityId: "",
      samlCertificatePem: "not a certificate",
    });
    expect(problems).toEqual(
      expect.arrayContaining([
        "SAML SSO URL must be an https URL.",
        "SAML entity ID is required.",
        "SAML certificate must be a valid PEM X.509 certificate.",
      ]),
    );

    expect(isCertificatePem(VALID_PEM)).toBe(true);
    expect(isCertificatePem("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----")).toBe(
      false,
    );
    expect(isCertificatePem(`-----BEGIN CERTIFICATE-----\n${PEM_BODY.slice(0, 63)}\n-----END CERTIFICATE-----`)).toBe(
      false,
    );
    expect(isCertificatePem(`${VALID_PEM}\ntrailing`)).toBe(false);
    expect(
      validateSsoProviderForm({ ...validSaml(), samlCertificatePem: "" }),
    ).toContain("SAML certificate PEM is required.");
  });

  it("maps an existing provider to the form and back to a full payload", () => {
    const values = ssoProviderFormValues(PROVIDER);
    expect(values.roleMappings).toEqual([
      { key: "idp-admins", value: "TENANT_ADMIN" },
      { key: "idp-staff", value: "EMPLOYEE" },
    ]);
    expect(buildSsoProviderPayload(values)).toEqual({
      protocol: "OIDC",
      displayName: "Acme SSO",
      enabled: true,
      roleClaim: "roles",
      roleMappings: { "idp-admins": "TENANT_ADMIN", "idp-staff": "EMPLOYEE" },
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

  it("omits an empty end-session endpoint and defaults a blank role claim", () => {
    const payload = buildSsoProviderPayload({
      ...validOidc(),
      endSessionEndpoint: " ",
      roleClaim: "",
    });
    expect(payload).not.toHaveProperty("endSessionEndpoint");
    expect(payload.roleClaim).toBe("roles");
  });

  it("toggles the enabled flag on the full provider document", () => {
    expect(togglePayload(PROVIDER)).toMatchObject({
      protocol: "OIDC",
      displayName: "Acme SSO",
      enabled: false,
      clientSecretRef: "IDP_CLIENT_SECRET",
      roleMappings: { "idp-admins": "TENANT_ADMIN", "idp-staff": "EMPLOYEE" },
    });
    expect(togglePayload({ ...PROVIDER, enabled: false }).enabled).toBe(true);
  });

  it("reports privileged default roles and helps row replacement", () => {
    for (const role of ["SYSTEM_ADMIN", "TENANT_ADMIN", "MANAGER", "OPERATIONS"]) {
      expect(isPrivilegedRole(role)).toBe(true);
    }
    expect(isPrivilegedRole("EMPLOYEE")).toBe(false);
    expect(isPrivilegedRole("UNKNOWN")).toBe(false);
    expect(withRoleMapping([{ key: "a", value: "EMPLOYEE" }], 0, { key: "b" })).toEqual([
      { key: "b", value: "EMPLOYEE" },
    ]);
  });

  it("recognises only absolute https URLs without embedded credentials", () => {
    expect(isHttpsUrl("https://idp.example.com/path")).toBe(true);
    expect(isHttpsUrl("http://idp.example.com")).toBe(false);
    expect(isHttpsUrl("https://user:pass@idp.example.com")).toBe(false);
    expect(isHttpsUrl("https://")).toBe(false);
    expect(isHttpsUrl("relative/path")).toBe(false);
  });
});
