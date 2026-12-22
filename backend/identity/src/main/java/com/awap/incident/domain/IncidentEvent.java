package com.awap.incident.domain;

import java.time.Instant;
import java.util.UUID;

/** One immutable timeline row; updates and deletes are rejected in the database (issue 630). */
public record IncidentEvent(
    UUID id,
    UUID tenantId,
    UUID incidentId,
    IncidentEventType eventType,
    UUID actorId,
    String detail,
    Instant occurredAt) {

  public static IncidentEvent of(
      UUID tenantId,
      UUID incidentId,
      IncidentEventType eventType,
      UUID actorId,
      String detail,
      Instant occurredAt) {
    return new IncidentEvent(
        UUID.randomUUID(), tenantId, incidentId, eventType, actorId, detail, occurredAt);
  }
}
