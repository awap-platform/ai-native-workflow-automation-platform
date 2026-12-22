package com.awap.identity.domain;

import java.util.UUID;

/** Published when a tenant user is soft-deleted so dependent modules can revoke credentials. */
public record UserDeletedEvent(UUID tenantId, UUID userId) {}
