package com.awap.incident.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentStatus;
import com.awap.incident.infrastructure.IncidentEventRepository;
import com.awap.incident.infrastructure.IncidentRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Incident warning/breach timers, idempotency, concurrency and notification fan-out (issue 630).
 */
class IncidentTimerServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final Instant OPENED = Instant.parse("2026-06-12T10:00:00Z");
  private static final Instant RESPONSE_DUE = Instant.parse("2026-06-12T10:15:00Z");
  private static final Instant RESOLUTION_DUE = Instant.parse("2026-06-12T14:00:00Z");

  private final IncidentRepository repository = mock(IncidentRepository.class);
  private final IncidentEventRepository events = mock(IncidentEventRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final UserRepository users = mock(UserRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @BeforeEach
  void defaults() {
    User admin = admin("admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(TENANT, Role.TENANT_ADMIN))
        .thenReturn(List.of(admin));
  }

  private static User admin(String email) {
    User user = mock(User.class);
    when(user.getEmail()).thenReturn(email);
    return user;
  }

  private Incident openIncident() {
    return new Incident(
        UUID.randomUUID(),
        TENANT,
        "Tenant outage",
        null,
        IncidentSeverity.SEV1,
        IncidentSeverity.SEV1,
        false,
        null,
        Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
        IncidentStatus.OPEN,
        OPENED,
        null,
        null,
        null,
        RESPONSE_DUE,
        RESOLUTION_DUE,
        null,
        null,
        null,
        null,
        0L,
        UUID.randomUUID(),
        UUID.randomUUID(),
        OPENED,
        OPENED);
  }

  private IncidentTimerService service(Instant now) {
    return service(now, new ObjectMapper());
  }

  private IncidentTimerService service(Instant now, ObjectMapper mapper) {
    return new IncidentTimerService(
        repository,
        events,
        audit,
        outbox,
        users,
        registry,
        mapper,
        Clock.fixed(now, ZoneOffset.UTC));
  }

  private void claim(Incident... incidents) {
    when(repository.claimOpenForTimers(IncidentTimerService.BATCH_SIZE))
        .thenReturn(List.of(incidents));
  }

  @Test
  void emitsResponseWarningThenResponseBreachExactlyOnceAndThenResolutionTimers() {
    Incident incident = openIncident();
    when(repository.update(eq(incident), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    claim(incident);

    assertThat(service(Instant.parse("2026-06-12T10:10:00Z")).processDueTimers()).isEqualTo(1);
    assertThat(incident.responseWarningSentAt()).isEqualTo(Instant.parse("2026-06-12T10:10:00Z"));
    assertThat(service(Instant.parse("2026-06-12T10:15:00Z")).processDueTimers()).isEqualTo(1);
    assertThat(incident.responseBreachedAt()).isEqualTo(Instant.parse("2026-06-12T10:15:00Z"));
    assertThat(service(Instant.parse("2026-06-12T10:20:00Z")).processDueTimers()).isZero();

    assertThat(service(Instant.parse("2026-06-12T13:05:00Z")).processDueTimers()).isEqualTo(1);
    assertThat(incident.resolutionWarningSentAt()).isEqualTo(Instant.parse("2026-06-12T13:05:00Z"));
    assertThat(service(Instant.parse("2026-06-12T14:00:00Z")).processDueTimers()).isEqualTo(1);
    assertThat(incident.resolutionBreachedAt()).isEqualTo(Instant.parse("2026-06-12T14:00:00Z"));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(outbox, times(4))
        .publish(
            eq(TENANT),
            eq("NOTIFICATION"),
            eq(incident.id()),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    assertThat(payload.getAllValues())
        .extracting(value -> value.get("templateKey"))
        .containsExactly(
            "incident-warning", "incident-breach", "incident-warning", "incident-breach");
    assertThat(payload.getAllValues().getFirst().get("variablesJson").toString())
        .contains(incident.id().toString())
        .contains("Tenant outage")
        .contains("SEV1");
    assertThat(payload.getAllValues().get(1))
        .containsEntry("businessKey", "RESPONSE_BREACH:" + incident.id() + ":RESPONSE")
        .containsEntry("eventType", "RESPONSE_BREACH");

    ArgumentCaptor<IncidentEvent> eventCaptor = ArgumentCaptor.forClass(IncidentEvent.class);
    verify(events, times(4)).append(eventCaptor.capture());
    assertThat(eventCaptor.getAllValues())
        .extracting(IncidentEvent::eventType)
        .containsExactly(
            IncidentEventType.RESPONSE_WARNING,
            IncidentEventType.RESPONSE_BREACH,
            IncidentEventType.RESOLUTION_WARNING,
            IncidentEventType.RESOLUTION_BREACH);
    ArgumentCaptor<OrganizationAuditEvent> auditCaptor =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit, times(4)).save(auditCaptor.capture());
    assertThat(auditCaptor.getAllValues())
        .extracting(OrganizationAuditEvent::getAction)
        .containsExactly(
            "INCIDENT_WARNING_SENT",
            "INCIDENT_BREACH_DETECTED",
            "INCIDENT_WARNING_SENT",
            "INCIDENT_BREACH_DETECTED");
    assertThat(
            registry
                .get(IncidentTimerService.BREACH_METRIC)
                .tag("scope", "RESPONSE")
                .tag("severity", "SEV1")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(
            registry
                .get(IncidentTimerService.BREACH_METRIC)
                .tag("scope", "RESOLUTION")
                .tag("severity", "SEV1")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void doesNotFireABreachForAResolvedBeforeDueIncident() {
    Incident resolved =
        new Incident(
            UUID.randomUUID(),
            TENANT,
            "Resolved",
            null,
            IncidentSeverity.SEV1,
            IncidentSeverity.SEV1,
            false,
            null,
            Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
            IncidentStatus.RESOLVED,
            OPENED,
            OPENED,
            Instant.parse("2026-06-12T10:05:00Z"),
            null,
            RESPONSE_DUE,
            RESOLUTION_DUE,
            null,
            null,
            null,
            null,
            1L,
            UUID.randomUUID(),
            UUID.randomUUID(),
            OPENED,
            OPENED);
    when(repository.claimOpenForTimers(IncidentTimerService.BATCH_SIZE))
        .thenReturn(java.util.Arrays.asList(null, resolved));

    assertThat(service(Instant.parse("2026-06-12T10:20:00Z")).processDueTimers()).isZero();

    verify(repository, never()).update(any(), org.mockito.ArgumentMatchers.anyLong());
    verify(events, never()).append(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    verify(audit, never()).save(any());
  }

  @Test
  void skipsEmissionWhenAnotherSchedulerWinsTheMarkerClaim() {
    Incident incident = openIncident();
    when(repository.update(eq(incident), eq(0L))).thenReturn(false);
    claim(incident);

    assertThat(service(Instant.parse("2026-06-12T10:10:00Z")).processDueTimers()).isZero();

    verify(events, never()).append(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    verify(audit, never()).save(any());
  }

  @Test
  void recordsTheBreachWithoutNotificationWhenNoAdminRecipientExists() {
    Incident incident = openIncident();
    when(repository.update(eq(incident), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    User blank = admin("  ");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(TENANT, Role.TENANT_ADMIN))
        .thenReturn(List.of(blank));
    claim(incident);

    assertThat(service(Instant.parse("2026-06-12T10:15:00Z")).processDueTimers()).isEqualTo(1);

    verify(events).append(any());
    verify(audit).save(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void fallsBackToEmptyVariablesWhenSerializationFails() {
    Incident incident = openIncident();
    when(repository.update(eq(incident), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    claim(incident);
    ObjectMapper failing =
        new ObjectMapper() {
          @Override
          public String writeValueAsString(Object value) throws JsonProcessingException {
            throw new JsonProcessingException("boom") {};
          }
        };

    assertThat(service(Instant.parse("2026-06-12T10:15:00Z"), failing).processDueTimers())
        .isEqualTo(1);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(outbox)
        .publish(
            eq(TENANT),
            eq("NOTIFICATION"),
            eq(incident.id()),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    assertThat(payload.getValue())
        .containsEntry("variablesJson", "{}")
        .containsEntry("templateKey", "incident-breach");
  }
}
