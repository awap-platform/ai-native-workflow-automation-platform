import type { SsoProviderDto, SsoProviderInput } from "./api";

export const SSO_ROLES = ["SYSTEM_ADMIN", "TENANT_ADMIN", "MANAGER", "OPERATIONS", "EMPLOYEE"] as const;
export type SsoRole = (typeof SSO_ROLES)[number];

export const SSO_PROTOCOLS = ["OIDC", "SAML"] as const;
export type SsoProtocol = (typeof SSO_PROTOCOLS)[number];

export interface RoleMappingRow {
  key: string;
  value: string;
}

/** Editable shape of the admin SSO provider form; converted to the API payload on submit. */
export interface SsoProviderFormValues {
  protocol: SsoProtocol;
  displayName: string;
  enabled: boolean;
  roleClaim: string;
  defaultRole: string;
  roleMappings: RoleMappingRow[];
  issuer: string;
  authorizationEndpoint: string;
  tokenEndpoint: string;
  jwksUri: string;
  endSessionEndpoint: string;
  clientId: string;
  clientSecretRef: string;
  samlSsoUrl: string;
  samlEntityId: string;
  samlCertificatePem: string;
}

const PEM_BEGIN = "-----BEGIN CERTIFICATE-----";
const PEM_END = "-----END CERTIFICATE-----";
const SECRET_REF = /^[A-Z][A-Z0-9_]{1,127}$/;

export function emptySsoProviderForm(): SsoProviderFormValues {
  return {
    protocol: "OIDC",
    displayName: "",
    enabled: true,
    roleClaim: "roles",
    defaultRole: "EMPLOYEE",
    roleMappings: [],
    issuer: "",
    authorizationEndpoint: "",
    tokenEndpoint: "",
    jwksUri: "",
    endSessionEndpoint: "",
    clientId: "",
    clientSecretRef: "",
    samlSsoUrl: "",
    samlEntityId: "",
    samlCertificatePem: "",
  };
}

/** Loads an existing provider into the form without exposing any secret value. */
export function ssoProviderFormValues(provider: SsoProviderDto): SsoProviderFormValues {
  return {
    protocol: provider.protocol === "SAML" ? "SAML" : "OIDC",
    displayName: provider.displayName ?? "",
    enabled: provider.enabled ?? true,
    roleClaim: provider.roleClaim ?? "roles",
    defaultRole: provider.defaultRole || "EMPLOYEE",
    roleMappings: Object.entries(provider.roleMappings ?? {}).map(([key, value]) => ({
      key,
      value,
    })),
    issuer: provider.issuer ?? "",
    authorizationEndpoint: provider.authorizationEndpoint ?? "",
    tokenEndpoint: provider.tokenEndpoint ?? "",
    jwksUri: provider.jwksUri ?? "",
    endSessionEndpoint: provider.endSessionEndpoint ?? "",
    clientId: provider.clientId ?? "",
    clientSecretRef: provider.clientSecretRef ?? "",
    samlSsoUrl: provider.samlSsoUrl ?? "",
    samlEntityId: provider.samlEntityId ?? "",
    samlCertificatePem: provider.samlCertificatePem ?? "",
  };
}

/** Switches the protocol and clears the other protocol's fields so stale values cannot leak. */
export function withSsoProtocol(
  values: SsoProviderFormValues,
  protocol: SsoProtocol,
): SsoProviderFormValues {
  if (protocol === values.protocol) {
    return values;
  }
  const cleared = emptySsoProviderForm();
  return {
    ...values,
    protocol,
    issuer: cleared.issuer,
    authorizationEndpoint: cleared.authorizationEndpoint,
    tokenEndpoint: cleared.tokenEndpoint,
    jwksUri: cleared.jwksUri,
    endSessionEndpoint: cleared.endSessionEndpoint,
    clientId: cleared.clientId,
    clientSecretRef: cleared.clientSecretRef,
    samlSsoUrl: cleared.samlSsoUrl,
    samlEntityId: cleared.samlEntityId,
    samlCertificatePem: cleared.samlCertificatePem,
  };
}

/** Replaces one role mapping row. */
export function withRoleMapping(
  rows: RoleMappingRow[],
  index: number,
  patch: Partial<RoleMappingRow>,
): RoleMappingRow[] {
  return rows.map((row, position) => (position === index ? { ...row, ...patch } : row));
}

export function isHttpsUrl(value: string): boolean {
  try {
    const url = new URL(value);
    return url.protocol === "https:" && url.hostname.length > 0 && !url.username && !url.password;
  } catch {
    return false;
  }
}

/** Only an environment/Vault property name is accepted, never a raw secret value. */
export function isSecretReference(value: string): boolean {
  return SECRET_REF.test(value) && !value.includes("BEGIN");
}

/** Validates the PEM envelope and the base64 body shape of a SAML signing certificate. */
export function isCertificatePem(value: string): boolean {
  const trimmed = value.trim();
  if (!trimmed.startsWith(PEM_BEGIN) || !trimmed.endsWith(PEM_END)) {
    return false;
  }
  const body = trimmed
    .slice(PEM_BEGIN.length, trimmed.length - PEM_END.length)
    .replace(/\s+/g, "");
  return body.length >= 64 && body.length % 4 === 0 && /^[A-Za-z0-9+/]+={0,2}$/.test(body);
}

export function isPrivilegedRole(role: string): boolean {
  return (SSO_ROLES as readonly string[]).includes(role) && role !== "EMPLOYEE";
}

function isKnownRole(value: string): value is SsoRole {
  return (SSO_ROLES as readonly string[]).includes(value);
}

function validMappings(rows: RoleMappingRow[]): RoleMappingRow[] {
  return rows
    .map((row) => ({ key: row.key.trim(), value: row.value.trim() }))
    .filter((row) => row.key !== "" || row.value !== "");
}

/** Returns every validation message; an empty list means the form may be submitted. */
export function validateSsoProviderForm(values: SsoProviderFormValues): string[] {
  const problems: string[] = [];
  const displayName = values.displayName.trim();
  if (displayName === "") {
    problems.push("Display name is required.");
  } else if (displayName.length > 200) {
    problems.push("Display name must be at most 200 characters.");
  }
  if (!isKnownRole(values.defaultRole)) {
    problems.push("Select a valid default role.");
  }
  if (values.roleClaim.trim().length > 128) {
    problems.push("Role claim must be at most 128 characters.");
  }
  const mappings = validMappings(values.roleMappings);
  const seen = new Set<string>();
  for (const row of mappings) {
    if (row.key === "") {
      problems.push("Each role mapping needs a claim value.");
    } else if (seen.has(row.key)) {
      problems.push("Role mapping keys must be unique.");
    } else {
      seen.add(row.key);
    }
    if (!isKnownRole(row.value)) {
      problems.push("Each role mapping must target a known role.");
    }
  }
  if (values.protocol === "OIDC") {
    if (!isHttpsUrl(values.issuer.trim())) {
      problems.push("Issuer must be an https URL.");
    }
    if (!isHttpsUrl(values.authorizationEndpoint.trim())) {
      problems.push("Authorization endpoint must be an https URL.");
    }
    if (!isHttpsUrl(values.tokenEndpoint.trim())) {
      problems.push("Token endpoint must be an https URL.");
    }
    if (!isHttpsUrl(values.jwksUri.trim())) {
      problems.push("JWKS URI must be an https URL.");
    }
    if (values.endSessionEndpoint.trim() !== "" && !isHttpsUrl(values.endSessionEndpoint.trim())) {
      problems.push("End-session endpoint must be an https URL.");
    }
    if (values.clientId.trim() === "") {
      problems.push("Client ID is required.");
    }
    const secretRef = values.clientSecretRef.trim();
    if (secretRef === "") {
      problems.push("Client secret reference is required.");
    } else if (!isSecretReference(secretRef)) {
      problems.push("Client secret reference must be an uppercase environment variable name.");
    }
  } else {
    if (!isHttpsUrl(values.samlSsoUrl.trim())) {
      problems.push("SAML SSO URL must be an https URL.");
    }
    if (values.samlEntityId.trim() === "") {
      problems.push("SAML entity ID is required.");
    }
    const pem = values.samlCertificatePem.trim();
    if (pem === "") {
      problems.push("SAML certificate PEM is required.");
    } else if (!isCertificatePem(pem)) {
      problems.push("SAML certificate must be a valid PEM X.509 certificate.");
    }
  }
  return problems;
}

/** Builds the request body with only the active protocol's fields. */
export function buildSsoProviderPayload(values: SsoProviderFormValues): SsoProviderInput {
  const roleMappings: Record<string, SsoRole> = {};
  for (const row of validMappings(values.roleMappings)) {
    if (row.key !== "" && isKnownRole(row.value)) {
      roleMappings[row.key] = row.value;
    }
  }
  const base: SsoProviderInput = {
    protocol: values.protocol,
    displayName: values.displayName.trim(),
    enabled: values.enabled,
    roleClaim: values.roleClaim.trim() || "roles",
    roleMappings,
    defaultRole: isKnownRole(values.defaultRole) ? values.defaultRole : "EMPLOYEE",
  };
  if (values.protocol === "OIDC") {
    const endSession = values.endSessionEndpoint.trim();
    return {
      ...base,
      issuer: values.issuer.trim(),
      authorizationEndpoint: values.authorizationEndpoint.trim(),
      tokenEndpoint: values.tokenEndpoint.trim(),
      jwksUri: values.jwksUri.trim(),
      ...(endSession === "" ? {} : { endSessionEndpoint: endSession }),
      clientId: values.clientId.trim(),
      clientSecretRef: values.clientSecretRef.trim(),
    };
  }
  return {
    ...base,
    samlSsoUrl: values.samlSsoUrl.trim(),
    samlEntityId: values.samlEntityId.trim(),
    samlCertificatePem: values.samlCertificatePem.trim(),
  };
}

/** Payload for the enable/disable toggle: the full provider document with flipped `enabled`. */
export function togglePayload(provider: SsoProviderDto): SsoProviderInput {
  const values = ssoProviderFormValues(provider);
  return buildSsoProviderPayload({ ...values, enabled: !provider.enabled });
}
