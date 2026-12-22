package com.awap.incident.infrastructure;

import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Append-only incident timeline store (issue 630). Only INSERT and SELECT exist here; the database
 * trigger additionally rejects UPDATE and DELETE so a timeline row cannot be rewritten.
 */
@Repository
public class IncidentEventRepository {

  private static final String INSERT_SQL =
      "INSERT INTO incident_events (id, tenant_id, incident_id, event_type, actor_id, detail,"
          + " occurred_at) VALUES (?, ?, ?, ?, ?, ?, ?)";

  private static final String LIST_SQL =
      "SELECT id, tenant_id, incident_id, event_type, actor_id, detail, occurred_at"
          + " FROM incident_events WHERE tenant_id = ? AND incident_id = ?"
          + " ORDER BY occurred_at ASC, id ASC";

  private final JdbcTemplate jdbcTemplate;

  public IncidentEventRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public void append(IncidentEvent event) {
    jdbcTemplate.update(
        INSERT_SQL,
        event.id(),
        event.tenantId(),
        event.incidentId(),
        event.eventType().name(),
        event.actorId(),
        event.detail(),
        Timestamp.from(event.occurredAt()));
  }

  public List<IncidentEvent> listByIncident(UUID tenantId, UUID incidentId) {
    return jdbcTemplate.query(
        LIST_SQL,
        (rs, rowNum) ->
            new IncidentEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("incident_id", UUID.class),
                IncidentEventType.valueOf(rs.getString("event_type")),
                rs.getObject("actor_id", UUID.class),
                rs.getString("detail"),
                rs.getTimestamp("occurred_at").toInstant()),
        tenantId,
        incidentId);
  }
}
