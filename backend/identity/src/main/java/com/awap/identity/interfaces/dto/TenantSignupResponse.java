package com.awap.identity.interfaces.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Result of {@code POST /api/v1/tenants} (issue #424).
 *
 * <p>{@code status} is {@code PENDING_VERIFICATION} unless verification is disabled for the
 * environment; {@code verificationExpiresAt} is {@code null} once the tenant is active.
 */
public record TenantSignupResponse(
    UUID id,
    String slug,
    String name,
    String plan,
    boolean active,
    String status,
    int maxUsers,
    int maxWorkflows,
    long maxAiCallsPerMonth,
    Instant verificationExpiresAt) {}
