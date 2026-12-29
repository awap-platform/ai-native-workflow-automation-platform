package com.awap.dr.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Latest completed erasure timestamp for a tenant (issue 655). A backup or PITR target before
 * {@code minimumRestorePoint} would resurrect erased data and is refused unless audited override.
 */
public record ErasureWindow(UUID tenantId, Instant minimumRestorePoint) {}
