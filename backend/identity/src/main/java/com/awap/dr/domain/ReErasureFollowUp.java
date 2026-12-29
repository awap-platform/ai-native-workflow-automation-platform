package com.awap.dr.domain;

import java.time.Instant;
import java.util.UUID;

/** Mandatory re-erasure follow-up created by a restore window override (issue 655). */
public record ReErasureFollowUp(
    UUID id,
    UUID overrideId,
    UUID tenantId,
    String status,
    Instant createdAt,
    Instant completedAt) {}
