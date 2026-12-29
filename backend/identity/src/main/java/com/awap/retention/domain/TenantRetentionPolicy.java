package com.awap.retention.domain;

import java.time.Instant;
import java.util.UUID;

/** One stored tenant override of a data class retention window (issue 654). */
public record TenantRetentionPolicy(
    UUID tenantId,
    RetentionDataClass dataClass,
    int retentionDays,
    UUID updatedBy,
    Instant updatedAt) {}
