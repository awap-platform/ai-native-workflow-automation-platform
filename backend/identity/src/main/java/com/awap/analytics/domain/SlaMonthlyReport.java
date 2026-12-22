package com.awap.analytics.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Immutable monthly SLA report artifact for one tenant and one UTC calendar month (issue 629).
 * Totals cover deadlines, warnings and breaches; {@code breachRate} is breaches divided by
 * deadlines (0 when there are no deadlines). {@code month} is a {@code YYYY-MM} string.
 */
public record SlaMonthlyReport(
    UUID id,
    UUID tenantId,
    String month,
    Instant periodStart,
    Instant periodEnd,
    Instant generatedAt,
    Totals totals,
    double breachRate,
    List<SourceBreakdown> bySource,
    List<TopProcess> topProcesses) {

  /** Aggregate counts for the whole month. */
  public record Totals(long deadlines, long warnings, long breaches) {}

  /** Counts per deadline/breach source (TASK, APPROVAL, MANUAL, PROCESS, UNKNOWN). */
  public record SourceBreakdown(String source, long deadlines, long warnings, long breaches) {}

  /** A workflow process ranked by breach count, highest first. */
  public record TopProcess(UUID workflowDefinitionId, long breaches) {}
}
