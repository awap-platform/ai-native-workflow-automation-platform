package com.awap.incident.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Incident aggregate (issue 630). Mutations go through explicit transition and timer methods so an
 * invalid state change is rejected locally; persistence uses optimistic locking on {@code version}.
 */
public class Incident {

  private final UUID id;
  private final UUID tenantId;
  private final Instant openedAt;
  private Instant responseDueAt;
  private Instant resolutionDueAt;
  private final Instant createdAt;
  private final UUID createdBy;
  private String title;
  private String summary;
  private IncidentSeverity severity;
  private IncidentSeverity defaultSeverity;
  private boolean overrideApplied;
  private String overrideJustification;
  private Set<IncidentImpact> impacts;
  private IncidentStatus status;
  private Instant acknowledgedAt;
  private Instant resolvedAt;
  private Instant closedAt;
  private Instant responseWarningSentAt;
  private Instant responseBreachedAt;
  private Instant resolutionWarningSentAt;
  private Instant resolutionBreachedAt;
  private long version;
  private UUID updatedBy;
  private Instant updatedAt;

  public Incident(
      UUID id,
      UUID tenantId,
      String title,
      String summary,
      IncidentSeverity severity,
      IncidentSeverity defaultSeverity,
      boolean overrideApplied,
      String overrideJustification,
      Set<IncidentImpact> impacts,
      IncidentStatus status,
      Instant openedAt,
      Instant acknowledgedAt,
      Instant resolvedAt,
      Instant closedAt,
      Instant responseDueAt,
      Instant resolutionDueAt,
      Instant responseWarningSentAt,
      Instant responseBreachedAt,
      Instant resolutionWarningSentAt,
      Instant resolutionBreachedAt,
      long version,
      UUID createdBy,
      UUID updatedBy,
      Instant createdAt,
      Instant updatedAt) {
    this.id = id;
    this.tenantId = tenantId;
    this.title = title;
    this.summary = summary;
    this.severity = severity;
    this.defaultSeverity = defaultSeverity;
    this.overrideApplied = overrideApplied;
    this.overrideJustification = overrideJustification;
    this.impacts = copyImpacts(impacts);
    this.status = status;
    this.openedAt = openedAt;
    this.acknowledgedAt = acknowledgedAt;
    this.resolvedAt = resolvedAt;
    this.closedAt = closedAt;
    this.responseDueAt = responseDueAt;
    this.resolutionDueAt = resolutionDueAt;
    this.responseWarningSentAt = responseWarningSentAt;
    this.responseBreachedAt = responseBreachedAt;
    this.resolutionWarningSentAt = resolutionWarningSentAt;
    this.resolutionBreachedAt = resolutionBreachedAt;
    this.version = version;
    this.createdBy = createdBy;
    this.updatedBy = updatedBy;
    this.createdAt = createdAt;
    this.updatedAt = updatedAt;
  }

  /** Creates a new OPEN incident with its computed deadlines and classification evidence. */
  public static Incident open(
      UUID tenantId,
      String title,
      String summary,
      IncidentClassification.Result classification,
      Set<IncidentImpact> impacts,
      IncidentSlaPolicy.Deadlines deadlines,
      UUID actorId,
      Instant now) {
    return new Incident(
        UUID.randomUUID(),
        tenantId,
        title,
        summary,
        classification.severity(),
        classification.defaultSeverity(),
        classification.overrideApplied(),
        classification.justification(),
        impacts,
        IncidentStatus.OPEN,
        now,
        null,
        null,
        null,
        deadlines.responseDueAt(),
        deadlines.resolutionDueAt(),
        null,
        null,
        null,
        null,
        0L,
        actorId,
        actorId,
        now,
        now);
  }

  public void acknowledge(UUID actorId, Instant now) {
    status.requireTransitionTo(IncidentStatus.ACKNOWLEDGED);
    status = IncidentStatus.ACKNOWLEDGED;
    acknowledgedAt = now;
    touch(actorId, now);
  }

  public void resolve(UUID actorId, Instant now) {
    status.requireTransitionTo(IncidentStatus.RESOLVED);
    status = IncidentStatus.RESOLVED;
    resolvedAt = now;
    touch(actorId, now);
  }

  public void close(UUID actorId, Instant now) {
    status.requireTransitionTo(IncidentStatus.CLOSED);
    status = IncidentStatus.CLOSED;
    closedAt = now;
    touch(actorId, now);
  }

  /**
   * Updates mutable details and reclassifies; changed deadlines reset the durable timer markers.
   */
  public void updateDetails(
      String title,
      String summary,
      IncidentClassification.Result classification,
      Set<IncidentImpact> impacts,
      IncidentSlaPolicy.Deadlines deadlines,
      UUID actorId,
      Instant now) {
    boolean deadlinesChanged =
        !responseDueAt.equals(deadlines.responseDueAt())
            || !resolutionDueAt.equals(deadlines.resolutionDueAt());
    this.responseDueAt = deadlines.responseDueAt();
    this.resolutionDueAt = deadlines.resolutionDueAt();
    this.title = title;
    this.summary = summary;
    this.severity = classification.severity();
    this.defaultSeverity = classification.defaultSeverity();
    this.overrideApplied = classification.overrideApplied();
    this.overrideJustification = classification.justification();
    this.impacts = copyImpacts(impacts);
    if (deadlinesChanged) {
      responseWarningSentAt = null;
      responseBreachedAt = null;
      resolutionWarningSentAt = null;
      resolutionBreachedAt = null;
    }
    touch(actorId, now);
  }

  public void recordResponseWarning(Instant now) {
    responseWarningSentAt = now;
    touchMarker(now);
  }

  public void markResponseBreach(Instant now) {
    responseBreachedAt = now;
    touchMarker(now);
  }

  public void recordResolutionWarning(Instant now) {
    resolutionWarningSentAt = now;
    touchMarker(now);
  }

  public void markResolutionBreach(Instant now) {
    resolutionBreachedAt = now;
    touchMarker(now);
  }

  private static Set<IncidentImpact> copyImpacts(Set<IncidentImpact> impacts) {
    if (impacts == null || impacts.isEmpty()) {
      return Set.of();
    }
    return Collections.unmodifiableSet(EnumSet.copyOf(impacts));
  }

  private void touch(UUID actorId, Instant now) {
    updatedBy = actorId;
    updatedAt = now;
  }

  private void touchMarker(Instant now) {
    updatedAt = now;
  }

  public void bumpVersion() {
    version++;
  }

  public UUID id() {
    return id;
  }

  public UUID tenantId() {
    return tenantId;
  }

  public String title() {
    return title;
  }

  public String summary() {
    return summary;
  }

  public IncidentSeverity severity() {
    return severity;
  }

  public IncidentSeverity defaultSeverity() {
    return defaultSeverity;
  }

  public boolean overrideApplied() {
    return overrideApplied;
  }

  public String overrideJustification() {
    return overrideJustification;
  }

  public Set<IncidentImpact> impacts() {
    return impacts;
  }

  public IncidentStatus status() {
    return status;
  }

  public Instant openedAt() {
    return openedAt;
  }

  public Instant acknowledgedAt() {
    return acknowledgedAt;
  }

  public Instant resolvedAt() {
    return resolvedAt;
  }

  public Instant closedAt() {
    return closedAt;
  }

  public Instant responseDueAt() {
    return responseDueAt;
  }

  public Instant resolutionDueAt() {
    return resolutionDueAt;
  }

  public Instant responseWarningSentAt() {
    return responseWarningSentAt;
  }

  public Instant responseBreachedAt() {
    return responseBreachedAt;
  }

  public Instant resolutionWarningSentAt() {
    return resolutionWarningSentAt;
  }

  public Instant resolutionBreachedAt() {
    return resolutionBreachedAt;
  }

  public long version() {
    return version;
  }

  public UUID createdBy() {
    return createdBy;
  }

  public UUID updatedBy() {
    return updatedBy;
  }

  public Instant createdAt() {
    return createdAt;
  }

  public Instant updatedAt() {
    return updatedAt;
  }
}
