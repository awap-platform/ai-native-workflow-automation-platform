package com.awap.analytics.application;

import java.time.Instant;
import java.util.UUID;

/** Report response for the tenant-scoped SLA breach report (issue 627). */
public record SlaBreachReport(Instant from, Instant to, long total, java.util.List<Row> rows) {

  /** One breach row; timestamps are UTC instants. */
  public record Row(
      UUID id,
      String scope,
      UUID subjectId,
      UUID taskId,
      UUID workflowInstanceId,
      String source,
      String severity,
      Long targetSeconds,
      Instant deadlineAt,
      Instant detectedAt,
      long overdueMs) {}
}
