package com.awap.dr.domain;

import java.time.Instant;
import java.util.UUID;

/** Append-only audit row for an audited restore window override (issue 655). */
public record RestoreOverrideAudit(
    UUID id,
    UUID tenantId,
    Instant restoreTimestamp,
    Instant latestErasureAt,
    UUID actorId,
    String reason,
    Instant createdAt) {}
