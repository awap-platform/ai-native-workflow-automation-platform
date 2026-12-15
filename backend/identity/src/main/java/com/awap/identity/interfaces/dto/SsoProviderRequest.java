package com.awap.identity.interfaces.dto;

import java.util.Map;

/** Admin payload to create or update a tenant SSO provider. Secrets are referenced by name. */
public record SsoProviderRequest(
    String protocol,
    String displayName,
    Boolean enabled,
    String issuer,
    String authorizationEndpoint,
    String tokenEndpoint,
    String jwksUri,
    String endSessionEndpoint,
    String clientId,
    String clientSecretRef,
    String roleClaim,
    Map<String, String> roleMappings,
    String defaultRole,
    String samlSsoUrl,
    String samlEntityId,
    String samlCertificatePem) {}
