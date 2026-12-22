package com.awap.incident.infrastructure;

import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped incident store (issue 630). Every query carries an explicit {@code tenant_id}
 * filter; PostgreSQL forced RLS enforces the same boundary. Updates use the optimistic version in
 * the WHERE clause so a concurrent transition cannot win twice.
 */
@Repository
public class IncidentRepository {

  private static final String COLUMNS =
      "id, tenant_id, title, summary, severity, default_severity, override_applied,"
          + " override_justification, impact_criteria, status, opened_at, acknowledged_at,"
          + " resolved_at, closed_at, response_due_at, resolution_due_at,"
          + " response_warning_sent_at, response_breached_at, resolution_warning_sent_at,"
          + " resolution_breached_at, version, created_by, updated_by, created_at, updated_at";

  private static final String INSERT_SQL =
      "INSERT INTO incidents ("
          + COLUMNS
          + ") VALUES"
          + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

  private static final String UPDATE_SQL =
      "UPDATE incidents SET title = ?, summary = ?, severity = ?, default_severity = ?,"
          + " override_applied = ?, override_justification = ?, impact_criteria = ?, status = ?,"
          + " acknowledged_at = ?, resolved_at = ?, closed_at = ?, response_due_at = ?,"
          + " resolution_due_at = ?, response_warning_sent_at = ?, response_breached_at = ?,"
          + " resolution_warning_sent_at = ?, resolution_breached_at = ?, version = version + 1,"
          + " updated_by = ?, updated_at = ?"
          + " WHERE id = ? AND tenant_id = ? AND version = ?";

  private static final String SELECT_SQL =
      "SELECT " + COLUMNS + " FROM incidents WHERE id = ? AND tenant_id = ?";

  private static final String LIST_SQL =
      "SELECT "
          + COLUMNS
          + " FROM incidents WHERE tenant_id = ?"
          + " ORDER BY opened_at DESC, id DESC LIMIT ?";

  private static final String CLAIM_TIMERS_SQL =
      "SELECT "
          + COLUMNS
          + " FROM incidents"
          + " WHERE status IN ('OPEN', 'ACKNOWLEDGED')"
          + " ORDER BY opened_at ASC, id ASC LIMIT ? FOR UPDATE SKIP LOCKED";

  private final JdbcTemplate jdbcTemplate;

  public IncidentRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public void insert(Incident incident) {
    jdbcTemplate.update(
        INSERT_SQL,
        incident.id(),
        incident.tenantId(),
        incident.title(),
        incident.summary(),
        incident.severity().name(),
        incident.defaultSeverity().name(),
        incident.overrideApplied(),
        incident.overrideJustification(),
        impactsToCsv(incident.impacts()),
        incident.status().name(),
        ts(incident.openedAt()),
        ts(incident.acknowledgedAt()),
        ts(incident.resolvedAt()),
        ts(incident.closedAt()),
        ts(incident.responseDueAt()),
        ts(incident.resolutionDueAt()),
        ts(incident.responseWarningSentAt()),
        ts(incident.responseBreachedAt()),
        ts(incident.resolutionWarningSentAt()),
        ts(incident.resolutionBreachedAt()),
        incident.version(),
        incident.createdBy(),
        incident.updatedBy(),
        ts(incident.createdAt()),
        ts(incident.updatedAt()));
  }

  /**
   * Persists the mutable incident fields when the stored version still equals {@code
   * expectedVersion}; returns false when another writer won the race.
   */
  public boolean update(Incident incident, long expectedVersion) {
    int rows =
        jdbcTemplate.update(
            UPDATE_SQL,
            incident.title(),
            incident.summary(),
            incident.severity().name(),
            incident.defaultSeverity().name(),
            incident.overrideApplied(),
            incident.overrideJustification(),
            impactsToCsv(incident.impacts()),
            incident.status().name(),
            ts(incident.acknowledgedAt()),
            ts(incident.resolvedAt()),
            ts(incident.closedAt()),
            ts(incident.responseDueAt()),
            ts(incident.resolutionDueAt()),
            ts(incident.responseWarningSentAt()),
            ts(incident.responseBreachedAt()),
            ts(incident.resolutionWarningSentAt()),
            ts(incident.resolutionBreachedAt()),
            incident.updatedBy(),
            ts(incident.updatedAt()),
            incident.id(),
            incident.tenantId(),
            expectedVersion);
    return rows == 1;
  }

  public Optional<Incident> findByIdAndTenant(UUID tenantId, UUID id) {
    return jdbcTemplate.query(SELECT_SQL, (rs, rowNum) -> map(rs), id, tenantId).stream()
        .findFirst();
  }

  public List<Incident> findByTenant(UUID tenantId, int limit) {
    return jdbcTemplate.query(LIST_SQL, (rs, rowNum) -> map(rs), tenantId, limit);
  }

  /** Locking batch of open incidents whose warning or breach timers may be due. */
  public List<Incident> claimOpenForTimers(int limit) {
    return jdbcTemplate.query(CLAIM_TIMERS_SQL, (rs, rowNum) -> map(rs), limit);
  }

  private static Incident map(ResultSet rs) throws SQLException {
    return new Incident(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        rs.getString("title"),
        rs.getString("summary"),
        IncidentSeverity.valueOf(rs.getString("severity")),
        IncidentSeverity.valueOf(rs.getString("default_severity")),
        rs.getBoolean("override_applied"),
        rs.getString("override_justification"),
        csvToImpacts(rs.getString("impact_criteria")),
        IncidentStatus.valueOf(rs.getString("status")),
        instant(rs, "opened_at"),
        instant(rs, "acknowledged_at"),
        instant(rs, "resolved_at"),
        instant(rs, "closed_at"),
        instant(rs, "response_due_at"),
        instant(rs, "resolution_due_at"),
        instant(rs, "response_warning_sent_at"),
        instant(rs, "response_breached_at"),
        instant(rs, "resolution_warning_sent_at"),
        instant(rs, "resolution_breached_at"),
        rs.getLong("version"),
        rs.getObject("created_by", UUID.class),
        rs.getObject("updated_by", UUID.class),
        instant(rs, "created_at"),
        instant(rs, "updated_at"));
  }

  static String impactsToCsv(Set<IncidentImpact> impacts) {
    return impacts.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
  }

  static Set<IncidentImpact> csvToImpacts(String csv) {
    if (csv == null || csv.isBlank()) {
      return Set.of();
    }
    return Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .map(IncidentImpact::valueOf)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private static Timestamp ts(Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
