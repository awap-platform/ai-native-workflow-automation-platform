package com.awap.notification.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Tenant-scoped SLA contact policy (issue 628). An empty recipient list means the tenant admins
 * receive SLA warnings and breaches; a non-null channel overrides the notification default channel
 * for this tenant.
 */
public record SlaContactPolicy(
    UUID tenantId,
    List<UUID> recipientUserIds,
    NotificationChannel channel,
    UUID updatedBy,
    Instant updatedAt) {

  public SlaContactPolicy {
    recipientUserIds = recipientUserIds == null ? List.of() : List.copyOf(recipientUserIds);
  }
}
