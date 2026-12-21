package com.awap.workflow.interfaces.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Public representation of a workflow definition.
 *
 * <p>The catalogue needs ownership and freshness (UI/UX phase 4), so the timestamps and creator are
 * additive fields on the existing contract. {@code processSla} carries the optional process-level
 * SLA policy of the definition's latest version (issue 624); it is {@code null} when none is set.
 */
public record WorkflowDefinitionResponse(
    UUID id,
    UUID tenantId,
    String name,
    String description,
    String status,
    int currentVersion,
    Instant createdAt,
    Instant updatedAt,
    UUID createdBy,
    ProcessSlaDto processSla) {}
