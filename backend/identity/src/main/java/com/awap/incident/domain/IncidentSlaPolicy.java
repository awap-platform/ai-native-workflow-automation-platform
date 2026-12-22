package com.awap.incident.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * Response and resolution deadlines by severity tier (issue 630):
 *
 * <ul>
 *   <li>Sev1: 15 minutes response, 4 hours resolution;
 *   <li>Sev2: 1 hour response, 1 business day resolution;
 *   <li>Sev3: 1 business day response, next weekly release window resolution.
 * </ul>
 */
public final class IncidentSlaPolicy {

  private static final Duration SEV1_RESPONSE = Duration.ofMinutes(15);
  private static final Duration SEV1_RESOLUTION = Duration.ofHours(4);
  private static final Duration SEV2_RESPONSE = Duration.ofHours(1);

  private IncidentSlaPolicy() {}

  public static Deadlines deadlines(
      Instant openedAt, IncidentSeverity severity, BusinessCalendar calendar) {
    if (openedAt == null) {
      throw new IllegalArgumentException("openedAt is required");
    }
    if (severity == null) {
      throw new IllegalArgumentException("severity is required");
    }
    return switch (severity) {
      case SEV1 -> new Deadlines(openedAt.plus(SEV1_RESPONSE), openedAt.plus(SEV1_RESOLUTION));
      case SEV2 ->
          new Deadlines(openedAt.plus(SEV2_RESPONSE), calendar.addBusinessDays(openedAt, 1));
      case SEV3 -> {
        Instant responseDue = calendar.addBusinessDays(openedAt, 1);
        yield new Deadlines(responseDue, calendar.nextReleaseAfter(responseDue));
      }
    };
  }

  /** Computed response and resolution due instants in UTC. */
  public record Deadlines(Instant responseDueAt, Instant resolutionDueAt) {}
}
