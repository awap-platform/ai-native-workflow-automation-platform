package com.awap.notification.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Durable per-deadline SLA notification marker (issue 628). The unique {@code (tenant_id,
 * dedupe_key)} constraint makes duplicate ticks, concurrent detectors and replays collapse onto one
 * notification request per deadline and event type.
 */
@Repository
public class SlaNotificationDedupeStore {

  private final JdbcTemplate jdbcTemplate;

  public SlaNotificationDedupeStore(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Claims the key; {@code true} only for the caller that inserted the marker row. */
  public boolean claim(UUID tenantId, String dedupeKey, String eventType, Instant now) {
    int rows =
        jdbcTemplate.update(
            "INSERT INTO sla_notification_dedupes (tenant_id, dedupe_key, event_type, created_at)"
                + " VALUES (?, ?, ?, ?) ON CONFLICT (tenant_id, dedupe_key) DO NOTHING",
            tenantId,
            dedupeKey,
            eventType,
            Timestamp.from(now));
    return rows == 1;
  }
}
