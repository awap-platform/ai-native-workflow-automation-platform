package com.awap.incident.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.incident.domain.BusinessCalendar;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentClassification;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSlaPolicy;
import com.awap.incident.domain.IncidentStatus;
import com.awap.incident.infrastructure.IncidentEventRepository;
import com.awap.incident.infrastructure.IncidentRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant-scoped incident lifecycle service (issue 630). Creates classified incidents with computed
 * response and resolution deadlines, enforces the transition graph with optimistic locking, writes
 * an append-only timeline and an audit row for every mutation, and never logs incident note bodies.
 */
@Service
public class IncidentService {

  public static final String AUDIT_ENTITY_TYPE = "INCIDENT";
  public static final int MAX_TITLE = 255;
  public static final int MAX_SUMMARY = 2000;
  public static final int MAX_NOTE = 1000;
  public static final int MAX_JUSTIFICATION = 1000;
  public static final int LIST_LIMIT = 100;

  private final IncidentRepository repository;
  private final IncidentEventRepository eventRepository;
  private final OrganizationAuditEventRepository auditRepository;
  private final BusinessCalendar calendar;
  private final Clock clock;

  @Autowired
  public IncidentService(
      IncidentRepository repository,
      IncidentEventRepository eventRepository,
      OrganizationAuditEventRepository auditRepository,
      @Value("${awap.incident.holidays:}") String holidayCsv) {
    this(
        repository,
        eventRepository,
        auditRepository,
        BusinessCalendar.fromCsv(holidayCsv),
        Clock.systemUTC());
  }

  public IncidentService(
      IncidentRepository repository,
      IncidentEventRepository eventRepository,
      OrganizationAuditEventRepository auditRepository,
      BusinessCalendar calendar,
      Clock clock) {
    this.repository = repository;
    this.eventRepository = eventRepository;
    this.auditRepository = auditRepository;
    this.calendar = calendar;
    this.clock = clock;
  }

  /** Opens and classifies an incident, appends the OPENED timeline row and audits the change. */
  @Transactional
  public Incident create(
      UUID tenantId,
      UUID actorId,
      String title,
      String summary,
      Collection<IncidentImpact> impacts,
      com.awap.incident.domain.IncidentSeverity override,
      String justification) {
    validateDetails(title, summary, justification);
    Instant now = clock.instant();
    Set<IncidentImpact> impactSet = copyImpacts(impacts);
    IncidentClassification.Result classification =
        IncidentClassification.classify(impactSet, override, justification);
    IncidentSlaPolicy.Deadlines deadlines =
        IncidentSlaPolicy.deadlines(now, classification.severity(), calendar);
    Incident incident =
        Incident.open(
            tenantId, title.trim(), summary, classification, impactSet, deadlines, actorId, now);
    repository.insert(incident);
    append(
        incident, IncidentEventType.OPENED, actorId, "severity=" + classification.severity(), now);
    if (classification.overrideApplied()) {
      append(
          incident,
          IncidentEventType.OVERRIDE,
          actorId,
          "baseline=" + classification.defaultSeverity() + ";severity=" + classification.severity(),
          now);
    }
    audit(tenantId, incident.id(), "INCIDENT_OPENED", null, auditSummary(incident), actorId);
    return incident;
  }

  /** Updates details and reclassifies an open or acknowledged incident. */
  @Transactional
  public Incident update(
      UUID tenantId,
      UUID id,
      UUID actorId,
      String title,
      String summary,
      Collection<IncidentImpact> impacts,
      com.awap.incident.domain.IncidentSeverity override,
      String justification) {
    Incident incident = require(tenantId, id);
    if (incident.status().isTerminal()) {
      throw AwapException.conflict("Terminal incidents cannot be updated.");
    }
    validateDetails(title, summary, justification);
    Set<IncidentImpact> impactSet = copyImpacts(impacts);
    IncidentClassification.Result classification =
        IncidentClassification.classify(impactSet, override, justification);
    IncidentSlaPolicy.Deadlines deadlines =
        IncidentSlaPolicy.deadlines(incident.openedAt(), classification.severity(), calendar);
    String oldValue = auditSummary(incident);
    Instant now = clock.instant();
    long expectedVersion = incident.version();
    incident.updateDetails(
        title.trim(), summary, classification, impactSet, deadlines, actorId, now);
    persist(incident, expectedVersion);
    append(
        incident, IncidentEventType.UPDATED, actorId, "severity=" + classification.severity(), now);
    audit(tenantId, incident.id(), "INCIDENT_UPDATED", oldValue, auditSummary(incident), actorId);
    return incident;
  }

  @Transactional(readOnly = true)
  public List<Incident> list(UUID tenantId) {
    return repository.findByTenant(tenantId, LIST_LIMIT);
  }

  @Transactional(readOnly = true)
  public Incident require(UUID tenantId, UUID id) {
    return repository
        .findByIdAndTenant(tenantId, id)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, "Incident not found."));
  }

  @Transactional(readOnly = true)
  public List<IncidentEvent> timeline(UUID tenantId, UUID id) {
    require(tenantId, id);
    return eventRepository.listByIncident(tenantId, id);
  }

  @Transactional
  public Incident acknowledge(UUID tenantId, UUID id, UUID actorId) {
    Incident incident = require(tenantId, id);
    Instant now = clock.instant();
    long expectedVersion = incident.version();
    incident.acknowledge(actorId, now);
    persist(incident, expectedVersion);
    append(incident, IncidentEventType.ACKNOWLEDGED, actorId, "status=ACKNOWLEDGED", now);
    audit(
        tenantId, incident.id(), "INCIDENT_ACKNOWLEDGED", "OPEN", auditSummary(incident), actorId);
    return incident;
  }

  @Transactional
  public Incident resolve(UUID tenantId, UUID id, UUID actorId) {
    Incident incident = require(tenantId, id);
    Instant now = clock.instant();
    long expectedVersion = incident.version();
    incident.resolve(actorId, now);
    persist(incident, expectedVersion);
    append(incident, IncidentEventType.RESOLVED, actorId, "status=RESOLVED", now);
    audit(
        tenantId,
        incident.id(),
        "INCIDENT_RESOLVED",
        "status=" + IncidentStatus.ACKNOWLEDGED,
        auditSummary(incident),
        actorId);
    return incident;
  }

  @Transactional
  public Incident close(UUID tenantId, UUID id, UUID actorId) {
    Incident incident = require(tenantId, id);
    Instant now = clock.instant();
    long expectedVersion = incident.version();
    incident.close(actorId, now);
    persist(incident, expectedVersion);
    append(incident, IncidentEventType.CLOSED, actorId, "status=CLOSED", now);
    audit(
        tenantId,
        incident.id(),
        "INCIDENT_CLOSED",
        "status=RESOLVED",
        auditSummary(incident),
        actorId);
    return incident;
  }

  /** Appends a length-bounded note to the timeline without logging or auditing its content. */
  @Transactional
  public Incident appendNote(UUID tenantId, UUID id, UUID actorId, String note) {
    Incident incident = require(tenantId, id);
    if (note == null || note.isBlank()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "Note must not be blank.");
    }
    String trimmed = note.trim();
    if (trimmed.length() > MAX_NOTE) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Note must not exceed " + MAX_NOTE + " characters.");
    }
    if (incident.status() == IncidentStatus.CLOSED) {
      throw new AwapException(
          ErrorCode.RESOURCE_CONFLICT,
          HttpStatus.CONFLICT,
          "Closed incidents do not accept notes.");
    }
    Instant now = clock.instant();
    append(incident, IncidentEventType.NOTE, actorId, trimmed, now);
    audit(
        tenantId,
        incident.id(),
        "INCIDENT_NOTE_ADDED",
        null,
        "noteLength=" + trimmed.length(),
        actorId);
    return incident;
  }

  private void persist(Incident incident, long expectedVersion) {
    if (!repository.update(incident, expectedVersion)) {
      throw new AwapException(
          ErrorCode.RESOURCE_CONFLICT,
          HttpStatus.CONFLICT,
          "Incident was modified by another request.");
    }
    incident.bumpVersion();
  }

  private void append(
      Incident incident, IncidentEventType type, UUID actorId, String detail, Instant now) {
    eventRepository.append(
        IncidentEvent.of(incident.tenantId(), incident.id(), type, actorId, detail, now));
  }

  private void audit(
      UUID tenantId,
      UUID incidentId,
      String action,
      String oldValue,
      String newValue,
      UUID actorId) {
    auditRepository.save(
        new OrganizationAuditEvent(
            tenantId, AUDIT_ENTITY_TYPE, incidentId, action, oldValue, newValue, actorId));
  }

  private static String auditSummary(Incident incident) {
    return "severity="
        + incident.severity()
        + ",status="
        + incident.status()
        + ",override="
        + incident.overrideApplied()
        + ",version="
        + incident.version();
  }

  private static void validateDetails(String title, String summary, String justification) {
    if (title == null || title.isBlank()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "Title must not be blank.");
    }
    if (title.trim().length() > MAX_TITLE) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Title must not exceed " + MAX_TITLE + " characters.");
    }
    if (summary != null && summary.length() > MAX_SUMMARY) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Summary must not exceed " + MAX_SUMMARY + " characters.");
    }
    if (justification != null && justification.length() > MAX_JUSTIFICATION) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Justification must not exceed " + MAX_JUSTIFICATION + " characters.");
    }
  }

  private static Set<IncidentImpact> copyImpacts(Collection<IncidentImpact> impacts) {
    if (impacts == null || impacts.isEmpty()) {
      return Set.of();
    }
    Set<IncidentImpact> set = EnumSet.noneOf(IncidentImpact.class);
    for (IncidentImpact impact : impacts) {
      if (impact != null) {
        set.add(impact);
      }
    }
    return set;
  }
}
