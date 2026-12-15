package com.awap.identity.interfaces.dto;

import java.util.UUID;

/** Public sign-in option shown on the login page; carries no tenant-sensitive configuration. */
public record PublicSsoProviderResponse(UUID id, String protocol, String displayName) {}
