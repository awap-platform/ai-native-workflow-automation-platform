package com.awap.notification.domain;

import java.time.Instant;
import java.util.UUID;

/** One tenant (or optional user) channel preference row. */
public record NotificationPreference(
    UUID id,
    UUID tenantId,
    UUID userId,
    NotificationCategory category,
    NotificationChannel channel,
    boolean enabled,
    Instant updatedAt) {

  public NotificationPreference(
      UUID tenantId,
      UUID userId,
      NotificationCategory category,
      NotificationChannel channel,
      boolean enabled,
      Instant updatedAt) {
    this(UUID.randomUUID(), tenantId, userId, category, channel, enabled, updatedAt);
  }
}
