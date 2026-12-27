package com.awap.tenancy.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One tenant deletion request.
 *
 * @param id request id
 * @param tenantId the tenant to delete
 * @param requestedBy the platform admin that opened the request
 * @param requestedAt when the request was opened
 * @param executeAfter end of the cooling-off window
 * @param status lifecycle status
 * @param completedAt when the purge completed, null otherwise
 * @param failureReason the step and message of the last failure, null when none
 */
public record TenantDeletionRequest(
    UUID id,
    UUID tenantId,
    UUID requestedBy,
    Instant requestedAt,
    Instant executeAfter,
    TenantDeletionStatus status,
    Instant completedAt,
    String failureReason) {}
