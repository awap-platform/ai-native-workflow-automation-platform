package com.awap.identity.domain;

/**
 * Immutable configuration of one tenant identity provider. Absent protocol fields are the empty
 * string, never {@code null}; validation happens before a provider is persisted.
 */
public record SsoProviderConfig(
    SsoProtocol protocol,
    String displayName,
    boolean enabled,
    String issuer,
    String authorizationEndpoint,
    String tokenEndpoint,
    String jwksUri,
    String endSessionEndpoint,
    String clientId,
    String clientSecretRef,
    String roleClaim,
    String roleMappingsJson,
    Role defaultRole,
    String samlSsoUrl,
    String samlEntityId,
    String samlCertificatePem) {

  public SsoProviderConfig {
    if (protocol == null) {
      throw new IllegalArgumentException("SSO protocol is required.");
    }
    if (displayName == null || displayName.isBlank()) {
      throw new IllegalArgumentException("SSO display name is required.");
    }
    if (defaultRole == null) {
      throw new IllegalArgumentException("SSO default role is required.");
    }
    issuer = nonNull(issuer);
    authorizationEndpoint = nonNull(authorizationEndpoint);
    tokenEndpoint = nonNull(tokenEndpoint);
    jwksUri = nonNull(jwksUri);
    endSessionEndpoint = nonNull(endSessionEndpoint);
    clientId = nonNull(clientId);
    clientSecretRef = nonNull(clientSecretRef);
    roleClaim = nonNull(roleClaim);
    roleMappingsJson =
        roleMappingsJson == null || roleMappingsJson.isBlank() ? "{}" : roleMappingsJson;
    samlSsoUrl = nonNull(samlSsoUrl);
    samlEntityId = nonNull(samlEntityId);
    samlCertificatePem = nonNull(samlCertificatePem);
  }

  private static String nonNull(String value) {
    return value == null ? "" : value.trim();
  }
}
