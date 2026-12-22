package com.awap.incident.application;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.infrastructure.IncidentEventRepository;
import com.awap.incident.infrastructure.IncidentRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Evaluates incident response and resolution timers (issue 630). Each deadline has one warning and
 * one breach marker on the incident row; a marker is claimed with the optimistic version update
 * before any notification, timeline or audit row is written, so concurrent schedulers cannot emit a
 * duplicate warning or breach. Resolved and closed incidents emit nothing.
 */
@Service
public class IncidentTimerService {

  public static final String BREACH_METRIC = "awap.incident.breaches";
  public static final Duration RESPONSE_WARNING_LEAD = Duration.ofMinutes(5);
  public static final Duration RESOLUTION_WARNING_LEAD = Duration.ofHours(1);
  public static final int BATCH_SIZE = 50;

  private final IncidentRepository repository;
  private final IncidentEventRepository eventRepository;
  private final OrganizationAuditEventRepository auditRepository;
  private final OutboxEventPublisher outboxEventPublisher;
  private final UserRepository userRepository;
  private final MeterRegistry meterRegistry;
  private final ObjectMapper objectMapper;
  private final Clock clock;

  @Autowired
  public IncidentTimerService(
      IncidentRepository repository,
      IncidentEventRepository eventRepository,
      OrganizationAuditEventRepository auditRepository,
      OutboxEventPublisher outboxEventPublisher,
      UserRepository userRepository,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper) {
    this(
        repository,
        eventRepository,
        auditRepository,
        outboxEventPublisher,
        userRepository,
        meterRegistry,
        objectMapper,
        Clock.systemUTC());
  }

  public IncidentTimerService(
      IncidentRepository repository,
      IncidentEventRepository eventRepository,
      OrganizationAuditEventRepository auditRepository,
      OutboxEventPublisher outboxEventPublisher,
      UserRepository userRepository,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      Clock clock) {
    this.repository = repository;
    this.eventRepository = eventRepository;
    this.auditRepository = auditRepository;
    this.outboxEventPublisher = outboxEventPublisher;
    this.userRepository = userRepository;
    this.meterRegistry = meterRegistry;
    this.objectMapper = objectMapper;
    this.clock = clock;
  }

  /** Checks every open incident for due warnings and breaches; returns notifications emitted. */
  @Scheduled(fixedDelayString = "${awap.incident.timer-interval-ms:30000}")
  @Transactional
  public int processDueTimers() {
    Instant now = clock.instant();
    List<Incident> candidates = repository.claimOpenForTimers(BATCH_SIZE);
    int emitted = 0;
    for (Incident incident : candidates) {
      if (incident == null || incident.status().isTerminal()) {
        continue;
      }
      if (incident.responseWarningSentAt() == null
          && now.isBefore(incident.responseDueAt())
          && !now.isBefore(incident.responseDueAt().minus(RESPONSE_WARNING_LEAD))) {
        if (claim(incident, () -> incident.recordResponseWarning(now))) {
          emit(
              incident,
              IncidentEventType.RESPONSE_WARNING,
              "incident-warning",
              "RESPONSE",
              incident.responseDueAt(),
              now);
          emitted++;
        }
      }
      if (incident.responseBreachedAt() == null && !now.isBefore(incident.responseDueAt())) {
        if (claim(incident, () -> incident.markResponseBreach(now))) {
          emit(
              incident,
              IncidentEventType.RESPONSE_BREACH,
              "incident-breach",
              "RESPONSE",
              incident.responseDueAt(),
              now);
          emitted++;
        }
      }
      if (incident.resolutionWarningSentAt() == null
          && now.isBefore(incident.resolutionDueAt())
          && !now.isBefore(incident.resolutionDueAt().minus(RESOLUTION_WARNING_LEAD))) {
        if (claim(incident, () -> incident.recordResolutionWarning(now))) {
          emit(
              incident,
              IncidentEventType.RESOLUTION_WARNING,
              "incident-warning",
              "RESOLUTION",
              incident.resolutionDueAt(),
              now);
          emitted++;
        }
      }
      if (incident.resolutionBreachedAt() == null && !now.isBefore(incident.resolutionDueAt())) {
        if (claim(incident, () -> incident.markResolutionBreach(now))) {
          emit(
              incident,
              IncidentEventType.RESOLUTION_BREACH,
              "incident-breach",
              "RESOLUTION",
              incident.resolutionDueAt(),
              now);
          emitted++;
        }
      }
    }
    return emitted;
  }

  /** Applies the marker mutation and claims it with the optimistic version update. */
  private boolean claim(Incident incident, Runnable mutation) {
    long expectedVersion = incident.version();
    mutation.run();
    if (!repository.update(incident, expectedVersion)) {
      return false;
    }
    incident.bumpVersion();
    return true;
  }

  private void emit(
      Incident incident,
      IncidentEventType type,
      String templateKey,
      String scope,
      Instant dueAt,
      Instant now) {
    eventRepository.append(
        IncidentEvent.of(
            incident.tenantId(),
            incident.id(),
            type,
            null,
            "scope=" + scope + ";dueAt=" + dueAt,
            now));
    String action =
        type.name().endsWith("_BREACH") ? "INCIDENT_BREACH_DETECTED" : "INCIDENT_WARNING_SENT";
    auditRepository.save(
        new OrganizationAuditEvent(
            incident.tenantId(),
            IncidentService.AUDIT_ENTITY_TYPE,
            incident.id(),
            action,
            null,
            "scope=" + scope + ",severity=" + incident.severity() + ",dueAt=" + dueAt,
            null));
    if (type.name().endsWith("_BREACH")) {
      meterRegistry
          .counter(BREACH_METRIC, "scope", scope, "severity", incident.severity().name())
          .increment();
    }
    notifyAdmins(incident, templateKey, type.name(), scope, dueAt);
  }

  private void notifyAdmins(
      Incident incident, String templateKey, String eventType, String scope, Instant dueAt) {
    List<User> admins =
        userRepository
            .findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(
                incident.tenantId(), Role.TENANT_ADMIN)
            .stream()
            .filter(user -> user.getEmail() != null && !user.getEmail().isBlank())
            .toList();
    if (admins.isEmpty()) {
      return;
    }
    String variablesJson = variablesJson(incident, dueAt);
    String businessKey = eventType + ":" + incident.id() + ":" + scope;
    for (User admin : admins) {
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("tenantId", incident.tenantId().toString());
      payload.put("recipient", admin.getEmail());
      payload.put("channel", "EMAIL");
      payload.put("templateKey", templateKey);
      payload.put("locale", "en");
      payload.put("variablesJson", variablesJson);
      payload.put("businessKey", businessKey);
      payload.put("eventType", eventType);
      outboxEventPublisher.publish(
          incident.tenantId(), "NOTIFICATION", incident.id(), "NOTIFICATION_REQUESTED", payload);
    }
  }

  private String variablesJson(Incident incident, Instant dueAt) {
    Map<String, String> variables = new LinkedHashMap<>();
    variables.put("incidentId", incident.id().toString());
    variables.put("title", incident.title() == null ? "" : incident.title());
    variables.put("severity", incident.severity().name());
    variables.put("dueAt", dueAt.toString());
    variables.put("link", "/admin/incidents/" + incident.id());
    try {
      return objectMapper.writeValueAsString(variables);
    } catch (JsonProcessingException ex) {
      return "{}";
    }
  }
}
