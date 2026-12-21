package com.awap.analytics.application;

import com.awap.analytics.domain.SlaBreachRecord;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Tenant-scoped SLA breach report (issue 627). The range is a UTC half-open interval {@code [from,
 * to)} capped at 366 days; rows are bounded and the CSV representation streams row by row.
 */
@Service
public class SlaBreachReportService {

  static final Duration MAX_RANGE = Duration.ofDays(366);
  static final int MAX_ROWS = 10_000;

  private static final String CSV_HEADER =
      "detected_at,scope,subject_id,task_id,workflow_instance_id,source,severity,"
          + "target_seconds,deadline_at,overdue_ms";

  private final SlaBreachRepository repository;

  public SlaBreachReportService(SlaBreachRepository repository) {
    this.repository = repository;
  }

  /** Rejects an inverted or oversized range with a 400 validation error. */
  public void validate(Instant from, Instant to) {
    if (from == null || to == null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "from and to are required.");
    }
    if (!from.isBefore(to)) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "from must be before to.");
    }
    if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "The report range must not exceed 366 days.");
    }
  }

  /** JSON representation: bounded rows plus the total count for the range. */
  public SlaBreachReport report(UUID tenantId, Instant from, Instant to) {
    validate(from, to);
    List<SlaBreachReport.Row> rows =
        repository.findReport(tenantId, from, to, MAX_ROWS).stream()
            .map(SlaBreachReportService::toRow)
            .toList();
    long total = repository.countReport(tenantId, from, to);
    return new SlaBreachReport(from, to, total, rows);
  }

  /** CSV representation: header then one line per breach, streamed from the store. */
  public void writeCsv(UUID tenantId, Instant from, Instant to, OutputStream output)
      throws IOException {
    validate(from, to);
    output.write((CSV_HEADER + "\n").getBytes(StandardCharsets.UTF_8));
    repository.streamReport(
        tenantId,
        from,
        to,
        MAX_ROWS,
        breach -> {
          try {
            output.write((csvLine(breach) + "\n").getBytes(StandardCharsets.UTF_8));
          } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
          }
        });
    output.flush();
  }

  private static SlaBreachReport.Row toRow(SlaBreachRecord breach) {
    return new SlaBreachReport.Row(
        breach.id(),
        breach.scope(),
        breach.subjectId(),
        breach.taskId(),
        breach.workflowInstanceId(),
        breach.source(),
        breach.severity(),
        breach.targetSeconds(),
        breach.deadlineAt(),
        breach.detectedAt(),
        breach.overdueMs());
  }

  private static String csvLine(SlaBreachRecord breach) {
    return String.join(
        ",",
        String.valueOf(breach.detectedAt()),
        breach.scope(),
        String.valueOf(breach.subjectId()),
        breach.taskId() == null ? "" : breach.taskId().toString(),
        breach.workflowInstanceId() == null ? "" : breach.workflowInstanceId().toString(),
        breach.source(),
        breach.severity(),
        breach.targetSeconds() == null ? "" : breach.targetSeconds().toString(),
        String.valueOf(breach.deadlineAt()),
        Long.toString(breach.overdueMs()));
  }
}
