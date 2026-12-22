package com.awap.notification.infrastructure;

import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationPreference;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tenant-scoped notification preference store (issue 633). */
@Repository
public class NotificationPreferenceRepository {

  private final JdbcTemplate jdbcTemplate;

  public NotificationPreferenceRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public List<NotificationPreference> findByTenantId(UUID tenantId) {
    return jdbcTemplate.query(
        "SELECT id, tenant_id, user_id, event_category, channel, enabled, updated_at"
            + " FROM notification_preferences WHERE tenant_id = ? AND user_id IS NULL"
            + " ORDER BY event_category, channel",
        (rs, rowNum) ->
            new NotificationPreference(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("user_id", UUID.class),
                NotificationCategory.valueOf(rs.getString("event_category")),
                NotificationChannel.valueOf(rs.getString("channel")),
                rs.getBoolean("enabled"),
                rs.getTimestamp("updated_at").toInstant()),
        tenantId);
  }

  /** Replaces all tenant default rows atomically; per-user overrides are untouched. */
  public void replaceForTenant(
      UUID tenantId, List<NotificationPreference> preferences, Instant now) {
    jdbcTemplate.update(
        "DELETE FROM notification_preferences WHERE tenant_id = ? AND user_id IS NULL", tenantId);
    for (NotificationPreference preference : preferences) {
      jdbcTemplate.update(
          "INSERT INTO notification_preferences"
              + " (id, tenant_id, user_id, event_category, channel, enabled, updated_at)"
              + " VALUES (?, ?, NULL, ?, ?, ?, ?)",
          preference.id() == null ? UUID.randomUUID() : preference.id(),
          tenantId,
          preference.category().name(),
          preference.channel().name(),
          preference.enabled(),
          Timestamp.from(now));
    }
  }
}
