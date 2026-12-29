package com.awap.retention.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Dry-run eligible counts per data class for one tenant (issue 654). */
public record RetentionDryRun(UUID tenantId, Instant generatedAt, List<ClassPreview> classes) {

  /** Eligible count, effective window and cutoff for one class. */
  public record ClassPreview(
      RetentionDataClass dataClass,
      int retentionDays,
      int defaultRetentionDays,
      Instant cutoff,
      int eligibleCount) {}
}
