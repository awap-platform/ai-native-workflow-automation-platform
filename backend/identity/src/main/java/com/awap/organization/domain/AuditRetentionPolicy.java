package com.awap.organization.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * Retention window for platform audit rows (issue #534).
 *
 * <p>Tenant rows are kept by each tenant's own policy, so this policy deliberately covers only
 * {@link AuditScope#PLATFORM} rows: signup rejections that belong to no tenant. Four hundred days
 * is longer than a tenant-year plus a quarter, which keeps a full seasonal comparison possible
 * while still bounding an append-only table.
 */
public record AuditRetentionPolicy(Duration platformRetention) {

  public AuditRetentionPolicy {
    if (platformRetention == null) {
      throw new IllegalArgumentException("The platform retention window is mandatory.");
    }
    if (platformRetention.isZero() || platformRetention.isNegative()) {
      throw new IllegalArgumentException("The platform retention window must be positive.");
    }
  }

  /** Cutoff below which platform rows may be purged; strictly before it, never at it. */
  public Instant platformCutoff(Instant now) {
    return now.minus(platformRetention);
  }

  /** Whether a platform row created at {@code createdAt} may be purged at {@code now}. */
  public boolean mayPurge(Instant createdAt, Instant now) {
    return createdAt.isBefore(platformCutoff(now));
  }
}
