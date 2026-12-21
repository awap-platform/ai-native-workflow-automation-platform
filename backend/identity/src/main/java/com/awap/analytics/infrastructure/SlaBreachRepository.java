package com.awap.analytics.infrastructure;

import com.awap.analytics.domain.SlaBreachRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Durable SLA breach store and tenant-scoped report queries (issue 627). */
@Repository
public class SlaBreachRepository {

  private static final String INSERT_SQL =
      "INSERT INTO sla_breaches (id, tenant_id, breach_key, scope, subject_id, task_id,"
          + " workflow_instance_id, source, severity, target_seconds, deadline_at, detected_at,"
          + " overdue_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
          + " ON CONFLICT (tenant_id, breach_key) DO NOTHING";

  private static final String SELECT_SQL =
      "SELECT id, tenant_id, breach_key, scope, subject_id, task_id, workflow_instance_id, source,"
          + " severity, target_seconds, deadline_at, detected_at, overdue_ms FROM sla_breaches"
          + " WHERE tenant_id = ? AND detected_at >= ? AND detected_at < ?"
          + " ORDER BY detected_at ASC, id ASC LIMIT ?";

  private static final String COUNT_SQL =
      "SELECT count(*) FROM sla_breaches"
          + " WHERE tenant_id = ? AND detected_at >= ? AND detected_at < ?";

  private final JdbcTemplate jdbcTemplate;

  public SlaBreachRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /**
   * Records the breach unless the same deadline was already recorded; {@code true} only for the
   * caller whose insert won the unique key.
   */
  public boolean record(SlaBreachRecord breach) {
    int rows =
        jdbcTemplate.update(
            INSERT_SQL,
            breach.id(),
            breach.tenantId(),
            breach.breachKey(),
            breach.scope(),
            breach.subjectId(),
            breach.taskId(),
            breach.workflowInstanceId(),
            breach.source(),
            breach.severity(),
            breach.targetSeconds(),
            Timestamp.from(breach.deadlineAt()),
            Timestamp.from(breach.detectedAt()),
            breach.overdueMs());
    return rows == 1;
  }

  /** Breaches detected in the UTC half-open range {@code [from, to)}, oldest first. */
  public List<SlaBreachRecord> findReport(UUID tenantId, Instant from, Instant to, int limit) {
    return jdbcTemplate.query(
        SELECT_SQL,
        (rs, rowNum) -> map(rs),
        tenantId,
        Timestamp.from(from),
        Timestamp.from(to),
        limit);
  }

  /** Total breaches in the range, independent of the row limit. */
  public long countReport(UUID tenantId, Instant from, Instant to) {
    Long total =
        jdbcTemplate.queryForObject(
            COUNT_SQL, Long.class, tenantId, Timestamp.from(from), Timestamp.from(to));
    return total == null ? 0L : total;
  }

  /** Streams the bounded range row by row so a large CSV export never buffers every row. */
  public void streamReport(
      UUID tenantId, Instant from, Instant to, int limit, Consumer<SlaBreachRecord> consumer) {
    org.springframework.jdbc.core.RowCallbackHandler handler = rs -> consumer.accept(map(rs));
    jdbcTemplate.query(
        connection -> {
          var statement = connection.prepareStatement(SELECT_SQL);
          statement.setFetchSize(100);
          statement.setObject(1, tenantId);
          statement.setTimestamp(2, Timestamp.from(from));
          statement.setTimestamp(3, Timestamp.from(to));
          statement.setInt(4, limit);
          return statement;
        },
        handler);
  }

  private static SlaBreachRecord map(ResultSet rs) throws SQLException {
    long targetSeconds = rs.getLong("target_seconds");
    Long target = rs.wasNull() ? null : targetSeconds;
    return new SlaBreachRecord(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("breach_key"),
        rs.getString("scope"),
        rs.getObject("subject_id", UUID.class),
        rs.getObject("task_id", UUID.class),
        rs.getObject("workflow_instance_id", UUID.class),
        rs.getString("source"),
        rs.getString("severity"),
        target,
        toInstant(rs.getTimestamp("deadline_at")),
        toInstant(rs.getTimestamp("detected_at")),
        rs.getLong("overdue_ms"));
  }

  private static Instant toInstant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }
}
