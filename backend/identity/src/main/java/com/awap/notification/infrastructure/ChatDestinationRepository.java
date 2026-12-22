package com.awap.notification.infrastructure;

import com.awap.notification.application.DeviceTokenProtector;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tenant-scoped chat destination store; webhook URLs are encrypted at rest (issue 634). */
@Repository
public class ChatDestinationRepository {

  private final JdbcTemplate jdbcTemplate;
  private final DeviceTokenProtector protector;

  public ChatDestinationRepository(JdbcTemplate jdbcTemplate, DeviceTokenProtector protector) {
    this.jdbcTemplate = jdbcTemplate;
    this.protector = protector;
  }

  public List<ChatDestination> findByTenantId(UUID tenantId) {
    return jdbcTemplate.query(
        "SELECT id, tenant_id, channel, name, webhook_ciphertext, enabled, created_at,"
            + " updated_at, deleted_at FROM chat_destinations"
            + " WHERE tenant_id = ? AND deleted_at IS NULL ORDER BY created_at ASC, id ASC",
        (rs, rowNum) -> map(rs),
        tenantId);
  }

  public Optional<ChatDestination> findByIdAndTenantId(UUID id, UUID tenantId) {
    List<ChatDestination> rows =
        jdbcTemplate.query(
            "SELECT id, tenant_id, channel, name, webhook_ciphertext, enabled, created_at,"
                + " updated_at, deleted_at FROM chat_destinations"
                + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
            (rs, rowNum) -> map(rs),
            id,
            tenantId);
    return rows.stream().findFirst();
  }

  public Optional<String> findActiveWebhook(UUID tenantId, NotificationChannel channel) {
    List<String> rows =
        jdbcTemplate.query(
            "SELECT webhook_ciphertext FROM chat_destinations"
                + " WHERE tenant_id = ? AND channel = ? AND enabled = TRUE AND deleted_at IS NULL"
                + " ORDER BY created_at ASC, id ASC LIMIT 1",
            (rs, rowNum) -> protector.unprotect(rs.getString("webhook_ciphertext")),
            tenantId,
            channel.name());
    return rows.stream().findFirst();
  }

  public void insert(ChatDestination destination, UUID actorId) {
    jdbcTemplate.update(
        "INSERT INTO chat_destinations (id, tenant_id, channel, name, webhook_ciphertext, enabled,"
            + " created_by, updated_by, created_at, updated_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        destination.id(),
        destination.tenantId(),
        destination.channel().name(),
        destination.name(),
        protector.protect(destination.webhookUrl()),
        destination.enabled(),
        actorId,
        actorId,
        Timestamp.from(destination.createdAt()),
        Timestamp.from(destination.updatedAt()));
  }

  public void update(ChatDestination destination, UUID actorId) {
    jdbcTemplate.update(
        "UPDATE chat_destinations SET channel = ?, name = ?, webhook_ciphertext = ?, enabled = ?,"
            + " updated_by = ?, updated_at = ? WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
        destination.channel().name(),
        destination.name(),
        protector.protect(destination.webhookUrl()),
        destination.enabled(),
        actorId,
        Timestamp.from(destination.updatedAt()),
        destination.id(),
        destination.tenantId());
  }

  public void softDelete(UUID id, UUID tenantId, UUID actorId, Instant now) {
    jdbcTemplate.update(
        "UPDATE chat_destinations SET deleted_at = ?, updated_by = ?, updated_at = ?"
            + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL",
        Timestamp.from(now),
        actorId,
        Timestamp.from(now),
        id,
        tenantId);
  }

  private ChatDestination map(java.sql.ResultSet rs) throws java.sql.SQLException {
    Timestamp deletedAt = rs.getTimestamp("deleted_at");
    return new ChatDestination(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        NotificationChannel.valueOf(rs.getString("channel")),
        rs.getString("name"),
        protector.unprotect(rs.getString("webhook_ciphertext")),
        rs.getBoolean("enabled"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        deletedAt == null ? null : deletedAt.toInstant());
  }
}
