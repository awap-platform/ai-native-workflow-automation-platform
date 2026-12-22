package com.awap.notification.domain;

import java.time.Instant;
import java.util.UUID;

/** Tenant-scoped Slack or Teams webhook destination. The raw URL stays server-side. */
public record ChatDestination(
    UUID id,
    UUID tenantId,
    NotificationChannel channel,
    String name,
    String webhookUrl,
    boolean enabled,
    Instant createdAt,
    Instant updatedAt,
    Instant deletedAt) {

  public boolean deleted() {
    return deletedAt != null;
  }
}
