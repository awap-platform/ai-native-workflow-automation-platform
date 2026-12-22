package com.awap.incident.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.incident.domain.BusinessCalendar;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentClassification;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentSlaPolicy;
import com.awap.incident.domain.IncidentStatus;
import com.awap.incident.infrastructure.IncidentEventRepository;
import com.awap.incident.infrastructure.IncidentRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** Incident lifecycle, concurrency, notes privacy and audit branches (issue 630). */
class IncidentServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-12T10:00:00Z");

  private final IncidentRepository repository = mock(IncidentRepository.class);
  private final IncidentEventRepository events = mock(IncidentEventRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final BusinessCalendar calendar = BusinessCalendar.fromCsv("");
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private IncidentService service() {
    return new IncidentService(repository, events, audit, calendar, clock);
  }

  private Incident openIncident() {
    return Incident.open(
        TENANT,
        "Tenant outage",
        "Workflow stopped for all tenants",
        new IncidentClassification.Result(
            IncidentSeverity.SEV1, IncidentSeverity.SEV1, false, null),
        Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
        new IncidentSlaPolicy.Deadlines(NOW.plusSeconds(900), NOW.plusSeconds(14400)),
        ACTOR,
        NOW);
  }

  private Incident incidentWithStatus(IncidentStatus status) {
    return new Incident(
        UUID.randomUUID(),
        TENANT,
        "Closed incident",
        null,
        IncidentSeverity.SEV2,
        IncidentSeverity.SEV2,
        false,
        null,
        Set.of(IncidentImpact.DEGRADED_CORE_WORKFLOW),
        status,
        NOW,
        null,
        null,
        null,
        NOW.plusSeconds(3600),
        NOW.plusSeconds(86400),
        null,
        null,
        null,
        null,
        0L,
        ACTOR,
        ACTOR,
        NOW,
        NOW);
  }

  @Test
  void opensAnIncidentWithComputedDeadlinesTimelineAndAudit() {
    Incident incident =
        service()
            .create(
                TENANT,
                ACTOR,
                "  Tenant outage  ",
                "Workflow stopped for all tenants",
                List.of(IncidentImpact.TENANT_WIDE_OUTAGE),
                null,
                null);

    assertThat(incident.title()).isEqualTo("Tenant outage");
    assertThat(incident.severity()).isEqualTo(IncidentSeverity.SEV1);
    assertThat(incident.status()).isEqualTo(IncidentStatus.OPEN);
    assertThat(incident.responseDueAt()).isEqualTo(Instant.parse("2026-06-12T10:15:00Z"));
    assertThat(incident.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-12T14:00:00Z"));
    verify(repository).insert(incident);
    ArgumentCaptor<IncidentEvent> event = ArgumentCaptor.forClass(IncidentEvent.class);
    verify(events).append(event.capture());
    assertThat(event.getValue().eventType()).isEqualTo(IncidentEventType.OPENED);
    assertThat(event.getValue().detail()).isEqualTo("severity=SEV1");
    ArgumentCaptor<OrganizationAuditEvent> auditEvent =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(auditEvent.capture());
    assertThat(auditEvent.getValue().getAction()).isEqualTo("INCIDENT_OPENED");
    assertThat(auditEvent.getValue().getNewValue()).contains("severity=SEV1");
  }

  @Test
  void recordsAnOverrideTimelineEventWhenTheSeverityIsOverridden() {
    Incident incident =
        service()
            .create(
                TENANT,
                ACTOR,
                "Regional issue",
                null,
                List.of(IncidentImpact.TENANT_WIDE_OUTAGE),
                IncidentSeverity.SEV2,
                "limited to one region");

    assertThat(incident.severity()).isEqualTo(IncidentSeverity.SEV2);
    assertThat(incident.overrideApplied()).isTrue();
    assertThat(incident.overrideJustification()).isEqualTo("limited to one region");
    ArgumentCaptor<IncidentEvent> captor = ArgumentCaptor.forClass(IncidentEvent.class);
    verify(events, times(2)).append(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(IncidentEvent::eventType)
        .containsExactly(IncidentEventType.OPENED, IncidentEventType.OVERRIDE);
  }

  @Test
  void validatesIncidentDetailsAndRejectsAnEmptyImpact() {
    IncidentService service = service();
    assertBadRequest(() -> service.create(TENANT, ACTOR, " ", null, List.of(), null, null));
    assertBadRequest(
        () ->
            service.create(
                TENANT,
                ACTOR,
                "x".repeat(IncidentService.MAX_TITLE + 1),
                null,
                List.of(IncidentImpact.DATA_LOSS),
                null,
                null));
    assertBadRequest(
        () ->
            service.create(
                TENANT,
                ACTOR,
                "Outage",
                "x".repeat(IncidentService.MAX_SUMMARY + 1),
                List.of(IncidentImpact.DATA_LOSS),
                null,
                null));
    assertBadRequest(
        () ->
            service.create(
                TENANT,
                ACTOR,
                "Outage",
                null,
                List.of(IncidentImpact.DATA_LOSS),
                null,
                "x".repeat(IncidentService.MAX_JUSTIFICATION + 1)));
    assertBadRequest(() -> service.create(TENANT, ACTOR, "Outage", null, List.of(), null, null));
    assertBadRequest(() -> service.create(TENANT, ACTOR, "Outage", null, null, null, null));
  }

  @Test
  void updatesDetailsReclassifiesAndResetsTimerMarkersWhenDeadlinesChange() {
    Incident incident = incidentWithStatus(IncidentStatus.OPEN);
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    when(repository.update(eq(incident), eq(0L))).thenReturn(true);

    Incident updated =
        service()
            .update(
                TENANT,
                incident.id(),
                ACTOR,
                "Updated title",
                "Updated summary",
                List.of(IncidentImpact.DEGRADED_CORE_WORKFLOW),
                null,
                null);

    assertThat(updated.title()).isEqualTo("Updated title");
    assertThat(updated.severity()).isEqualTo(IncidentSeverity.SEV2);
    assertThat(updated.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-15T10:00:00Z"));
    assertThat(updated.version()).isEqualTo(1L);
    ArgumentCaptor<OrganizationAuditEvent> auditEvent =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(auditEvent.capture());
    assertThat(auditEvent.getValue().getAction()).isEqualTo("INCIDENT_UPDATED");
  }

  @Test
  void rejectsUpdatingATerminalIncident() {
    Incident incident = incidentWithStatus(IncidentStatus.RESOLVED);
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));

    assertThatThrownBy(
            () ->
                service()
                    .update(
                        TENANT,
                        incident.id(),
                        ACTOR,
                        "Updated",
                        null,
                        List.of(IncidentImpact.DATA_LOSS),
                        null,
                        null))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.CONFLICT));
    verify(repository, never()).update(any(), org.mockito.ArgumentMatchers.anyLong());
  }

  @Test
  void acknowledgesResolvesAndClosesWithTimelineAndAuditRows() {
    Incident incident = openIncident();
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    when(repository.update(eq(incident), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    IncidentService service = service();

    service.acknowledge(TENANT, incident.id(), ACTOR);
    assertThat(incident.status()).isEqualTo(IncidentStatus.ACKNOWLEDGED);
    assertThat(incident.acknowledgedAt()).isEqualTo(NOW);
    service.resolve(TENANT, incident.id(), ACTOR);
    assertThat(incident.status()).isEqualTo(IncidentStatus.RESOLVED);
    assertThat(incident.resolvedAt()).isEqualTo(NOW);
    service.close(TENANT, incident.id(), ACTOR);
    assertThat(incident.status()).isEqualTo(IncidentStatus.CLOSED);
    assertThat(incident.closedAt()).isEqualTo(NOW);
    assertThat(incident.version()).isEqualTo(3L);

    ArgumentCaptor<IncidentEvent> captor = ArgumentCaptor.forClass(IncidentEvent.class);
    verify(events, times(3)).append(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(IncidentEvent::eventType)
        .containsExactly(
            IncidentEventType.ACKNOWLEDGED, IncidentEventType.RESOLVED, IncidentEventType.CLOSED);
    ArgumentCaptor<OrganizationAuditEvent> auditCaptor =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit, times(3)).save(auditCaptor.capture());
    assertThat(auditCaptor.getAllValues())
        .extracting(OrganizationAuditEvent::getAction)
        .containsExactly("INCIDENT_ACKNOWLEDGED", "INCIDENT_RESOLVED", "INCIDENT_CLOSED");
  }

  @Test
  void rejectsAnInvalidTransitionSuchAsResolvingAClosedIncident() {
    Incident incident = incidentWithStatus(IncidentStatus.CLOSED);
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));

    assertThatThrownBy(() -> service().resolve(TENANT, incident.id(), ACTOR))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> {
              AwapException ex = (AwapException) error;
              assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
            });
    verify(repository, never()).update(any(), org.mockito.ArgumentMatchers.anyLong());
    verify(events, never()).append(any());
  }

  @Test
  void concurrentTransitionsDoNotBothWinOrDuplicateTheTimelineEvent() {
    Incident incident = openIncident();
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    when(repository.update(eq(incident), eq(0L))).thenReturn(false);

    assertThatThrownBy(() -> service().acknowledge(TENANT, incident.id(), ACTOR))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.CONFLICT));
    verify(events, never()).append(any());
    verify(audit, never()).save(any());
  }

  @Test
  void appendsANoteWithoutLoggingOrAuditingItsContent() {
    Incident incident = openIncident();
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    String secret = "SECRET-CUSTOMER-TOKEN-12345";
    Logger logger = (Logger) LoggerFactory.getLogger(IncidentService.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      service().appendNote(TENANT, incident.id(), ACTOR, "  " + secret + "  ");
    } finally {
      logger.detachAppender(appender);
    }

    ArgumentCaptor<IncidentEvent> captor = ArgumentCaptor.forClass(IncidentEvent.class);
    verify(events).append(captor.capture());
    assertThat(captor.getValue().eventType()).isEqualTo(IncidentEventType.NOTE);
    assertThat(captor.getValue().detail()).isEqualTo(secret);
    ArgumentCaptor<OrganizationAuditEvent> auditCaptor =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(auditCaptor.capture());
    assertThat(auditCaptor.getValue().getNewValue())
        .isEqualTo("noteLength=" + secret.length())
        .doesNotContain(secret);
    assertThat(appender.list)
        .allSatisfy(entry -> assertThat(entry.getFormattedMessage()).doesNotContain(secret));
  }

  @Test
  void rejectsBlankOversizedOrClosedNotes() {
    Incident incident = openIncident();
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    IncidentService service = service();
    assertBadRequest(() -> service.appendNote(TENANT, incident.id(), ACTOR, " "));
    assertBadRequest(
        () ->
            service.appendNote(
                TENANT, incident.id(), ACTOR, "x".repeat(IncidentService.MAX_NOTE + 1)));
    assertBadRequest(() -> service.appendNote(TENANT, incident.id(), ACTOR, null));

    Incident closed = incidentWithStatus(IncidentStatus.CLOSED);
    when(repository.findByIdAndTenant(TENANT, closed.id())).thenReturn(Optional.of(closed));
    assertThatThrownBy(() -> service.appendNote(TENANT, closed.id(), ACTOR, "note"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void readsListsAndRequiresTenantScopedIncidents() {
    Incident incident = openIncident();
    when(repository.findByTenant(TENANT, IncidentService.LIST_LIMIT)).thenReturn(List.of(incident));
    when(repository.findByIdAndTenant(TENANT, incident.id())).thenReturn(Optional.of(incident));
    when(events.listByIncident(TENANT, incident.id()))
        .thenReturn(
            List.of(
                IncidentEvent.of(
                    TENANT, incident.id(), IncidentEventType.OPENED, ACTOR, "severity=SEV1", NOW)));

    assertThat(service().list(TENANT)).containsExactly(incident);
    assertThat(service().require(TENANT, incident.id())).isSameAs(incident);
    assertThat(service().timeline(TENANT, incident.id()))
        .extracting(IncidentEvent::eventType)
        .containsExactly(IncidentEventType.OPENED);

    UUID missing = UUID.randomUUID();
    when(repository.findByIdAndTenant(TENANT, missing)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service().require(TENANT, missing))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> {
              AwapException ex = (AwapException) error;
              assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
            });
  }

  private static void assertBadRequest(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }
}
