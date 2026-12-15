package com.awap.identity.interfaces.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Admin projection of a tenant SSO provider. Never includes a client secret value. */
public record SsoProviderResponse(
    UUID id,
    String protocol,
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
    Map<String, String> roleMappings,
    String defaultRole,
    String samlSsoUrl,
    String samlEntityId,
    String samlCertificatePem,
    Instant createdAt,
    Instant updatedAt) {}
