package com.awap.analytics.infrastructure;

import com.awap.analytics.domain.SlaMonthlyReport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Durable storage and tenant-scoped aggregation queries for monthly SLA reports (issue 629). Every
 * query carries an explicit {@code tenant_id} filter; PostgreSQL forced row-level security enforces
 * the same boundary. Reports are insert-only: there is no update or delete path for a month.
 */
@Repository
public class SlaMonthlyReportRepository {

  private static final String INSERT_SQL =
      "INSERT INTO sla_monthly_reports (id, tenant_id, report_month, period_start, period_end,"
          + " generated_at, deadlines, warnings, breaches, breach_rate, payload_json)"
          + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
          + " ON CONFLICT (tenant_id, report_month) DO NOTHING";

  private static final String SELECT_SQL =
      "SELECT payload_json FROM sla_monthly_reports WHERE tenant_id = ? AND report_month = ?";

  private static final String ACTIVE_TENANTS_SQL =
      "SELECT id FROM tenants WHERE active = TRUE AND deleted = FALSE ORDER BY created_at ASC, id ASC";

  private static final String DELETE_BEFORE_SQL =
      "DELETE FROM sla_monthly_reports WHERE generated_at < ?";

  private static final String TASK_DEADLINES_SQL =
      "SELECT COALESCE(sla_source, 'UNKNOWN') AS source, count(*) AS total FROM tasks"
          + " WHERE tenant_id = ? AND deleted = FALSE AND escalate_at >= ? AND escalate_at < ?"
          + " GROUP BY COALESCE(sla_source, 'UNKNOWN')";

  private static final String PROCESS_DEADLINES_SQL =
      "SELECT count(*) FROM workflow_instances WHERE tenant_id = ? AND deleted = FALSE"
          + " AND sla_deadline_at >= ? AND sla_deadline_at < ?";

  private static final String WARNINGS_SQL =
      "SELECT CASE WHEN dedupe_key LIKE 'TASK:%' THEN 'TASK'"
          + " WHEN dedupe_key LIKE 'PROCESS:%' THEN 'PROCESS' ELSE 'UNKNOWN' END AS source,"
          + " count(*) AS total FROM sla_notification_dedupes"
          + " WHERE tenant_id = ? AND event_type = 'WARNING' AND created_at >= ? AND created_at < ?"
          + " GROUP BY 1";

  private static final String BREACHES_SQL =
      "SELECT source, count(*) AS total FROM sla_breaches"
          + " WHERE tenant_id = ? AND detected_at >= ? AND detected_at < ? GROUP BY source";

  private static final String TOP_PROCESSES_SQL =
      "SELECT wi.workflow_definition_id, count(*) AS total FROM sla_breaches b"
          + " JOIN workflow_instances wi"
          + " ON wi.id = b.workflow_instance_id AND wi.tenant_id = b.tenant_id"
          + " WHERE b.tenant_id = ? AND b.detected_at >= ? AND b.detected_at < ?"
          + " GROUP BY wi.workflow_definition_id"
          + " ORDER BY total DESC, wi.workflow_definition_id ASC LIMIT ?";

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;

  public SlaMonthlyReportRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
  }

  /** Inserts the immutable report unless the tenant/month pair already exists. */
  public boolean insertIfAbsent(SlaMonthlyReport report) {
    int rows =
        jdbcTemplate.update(
            INSERT_SQL,
            report.id(),
            report.tenantId(),
            Date.valueOf(YearMonth.parse(report.month()).atDay(1)),
            Timestamp.from(report.periodStart()),
            Timestamp.from(report.periodEnd()),
            Timestamp.from(report.generatedAt()),
            report.totals().deadlines(),
            report.totals().warnings(),
            report.totals().breaches(),
            report.breachRate(),
            toJson(report));
    return rows == 1;
  }

  /** Returns the stored report for the tenant and month, if any. */
  public Optional<SlaMonthlyReport> findByTenantAndMonth(UUID tenantId, YearMonth month) {
    List<String> payloads =
        jdbcTemplate.query(
            SELECT_SQL,
            (rs, rowNum) -> rs.getString("payload_json"),
            tenantId,
            Date.valueOf(month.atDay(1)));
    return payloads.stream().findFirst().map(this::fromJson);
  }

  /** Ids of active, non-deleted tenants that receive a monthly report. */
  public List<UUID> findActiveTenantIds() {
    return jdbcTemplate.query(ACTIVE_TENANTS_SQL, (rs, rowNum) -> rs.getObject("id", UUID.class));
  }

  /** Deletes stored reports generated before the retention cutoff; returns the deleted count. */
  public int deleteGeneratedBefore(Instant cutoff) {
    return jdbcTemplate.update(DELETE_BEFORE_SQL, Timestamp.from(cutoff));
  }

  /** Task deadlines inside the UTC half-open range, grouped by SLA source. */
  public List<SourceCount> countTaskDeadlinesBySource(UUID tenantId, Instant from, Instant to) {
    return jdbcTemplate.query(
        TASK_DEADLINES_SQL,
        (rs, rowNum) -> new SourceCount(rs.getString("source"), rs.getLong("total")),
        tenantId,
        Timestamp.from(from),
        Timestamp.from(to));
  }

  /** Process deadlines inside the UTC half-open range. */
  public long countProcessDeadlines(UUID tenantId, Instant from, Instant to) {
    Long total =
        jdbcTemplate.queryForObject(
            PROCESS_DEADLINES_SQL, Long.class, tenantId, Timestamp.from(from), Timestamp.from(to));
    return total == null ? 0L : total;
  }

  /** Durably recorded SLA warnings inside the UTC half-open range, grouped by scope prefix. */
  public List<SourceCount> countWarningsBySource(UUID tenantId, Instant from, Instant to) {
    return jdbcTemplate.query(
        WARNINGS_SQL,
        (rs, rowNum) -> new SourceCount(rs.getString("source"), rs.getLong("total")),
        tenantId,
        Timestamp.from(from),
        Timestamp.from(to));
  }

  /** Recorded breaches inside the UTC half-open range, grouped by source. */
  public List<SourceCount> countBreachesBySource(UUID tenantId, Instant from, Instant to) {
    return jdbcTemplate.query(
        BREACHES_SQL,
        (rs, rowNum) -> new SourceCount(rs.getString("source"), rs.getLong("total")),
        tenantId,
        Timestamp.from(from),
        Timestamp.from(to));
  }

  /** Top breaching workflow processes in the range, ranked by breach count. */
  public List<ProcessBreachCount> topBreachingProcesses(
      UUID tenantId, Instant from, Instant to, int limit) {
    return jdbcTemplate.query(
        TOP_PROCESSES_SQL,
        (rs, rowNum) ->
            new ProcessBreachCount(
                rs.getObject("workflow_definition_id", UUID.class), rs.getLong("total")),
        tenantId,
        Timestamp.from(from),
        Timestamp.from(to),
        limit);
  }

  private String toJson(SlaMonthlyReport report) {
    try {
      return objectMapper.writeValueAsString(report);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Unable to serialize monthly SLA report.", ex);
    }
  }

  private SlaMonthlyReport fromJson(String json) {
    try {
      return objectMapper.readValue(json, SlaMonthlyReport.class);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Corrupt monthly SLA report payload.", ex);
    }
  }

  /** Aggregated row count for one source. */
  public record SourceCount(String source, long total) {}

  /** Aggregated breach count for one workflow definition. */
  public record ProcessBreachCount(UUID workflowDefinitionId, long total) {}
}
