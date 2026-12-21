package com.awap.notification.infrastructure;

import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.SlaContactPolicy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tenant-scoped SLA contact policy store (issue 628). */
@Repository
public class SlaContactPolicyRepository {

  private final JdbcTemplate jdbcTemplate;

  public SlaContactPolicyRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Returns the tenant's stored policy, or empty when the tenant uses the admin default. */
  public Optional<SlaContactPolicy> findByTenantId(UUID tenantId) {
    List<SlaContactPolicy> rows =
        jdbcTemplate.query(
            "SELECT tenant_id, recipient_user_ids, channel, updated_by, updated_at"
                + " FROM sla_contact_policies WHERE tenant_id = ?",
            (rs, rowNum) -> {
              Timestamp updatedAt = rs.getTimestamp("updated_at");
              String channel = rs.getString("channel");
              return new SlaContactPolicy(
                  rs.getObject("tenant_id", UUID.class),
                  parseIds(rs.getString("recipient_user_ids")),
                  channel == null ? null : NotificationChannel.valueOf(channel),
                  rs.getObject("updated_by", UUID.class),
                  updatedAt == null ? null : updatedAt.toInstant());
            },
            tenantId);
    return rows.stream().findFirst();
  }

  /** Inserts or replaces the tenant's policy row. */
  public void upsert(SlaContactPolicy policy) {
    Instant now = policy.updatedAt() == null ? Instant.now() : policy.updatedAt();
    jdbcTemplate.update(
        "INSERT INTO sla_contact_policies (tenant_id, recipient_user_ids, channel, updated_by,"
            + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)"
            + " ON CONFLICT (tenant_id) DO UPDATE SET"
            + " recipient_user_ids = EXCLUDED.recipient_user_ids,"
            + " channel = EXCLUDED.channel,"
            + " updated_by = EXCLUDED.updated_by,"
            + " updated_at = EXCLUDED.updated_at",
        policy.tenantId(),
        formatIds(policy.recipientUserIds()),
        policy.channel() == null ? null : policy.channel().name(),
        policy.updatedBy(),
        Timestamp.from(now),
        Timestamp.from(now));
  }

  static String formatIds(List<UUID> ids) {
    if (ids == null || ids.isEmpty()) {
      return null;
    }
    return String.join(",", ids.stream().map(UUID::toString).toList());
  }

  static List<UUID> parseIds(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    return Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .map(UUID::fromString)
        .toList();
  }
}
