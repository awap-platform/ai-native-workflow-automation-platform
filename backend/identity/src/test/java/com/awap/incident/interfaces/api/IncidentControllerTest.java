package com.awap.incident.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.incident.application.IncidentService;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentClassification;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentSlaPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Incident endpoints: transitions, timeline, parsing, authorization and tenant isolation (issue
 * 630).
 */
class IncidentControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-12T10:00:00Z");

  private final IncidentService service = mock(IncidentService.class);
  private final IncidentController controller = new IncidentController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  private Incident incident() {
    return Incident.open(
        TENANT,
        "Tenant outage",
        "All workflows stopped",
        new IncidentClassification.Result(
            IncidentSeverity.SEV1, IncidentSeverity.SEV1, false, null),
        Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
        new IncidentSlaPolicy.Deadlines(NOW.plusSeconds(900), NOW.plusSeconds(14400)),
        ACTOR,
        NOW);
  }

  private void timeline(Incident incident) {
    when(service.timeline(TENANT, incident.id()))
        .thenReturn(
            List.of(
                IncidentEvent.of(
                    TENANT, incident.id(), IncidentEventType.OPENED, ACTOR, "severity=SEV1", NOW)));
  }

  @Test
  void createsAnIncidentAndReturnsItsTimeline() {
    Incident incident = incident();
    when(service.create(
            eq(TENANT),
            eq(ACTOR),
            eq("Tenant outage"),
            eq("All workflows stopped"),
            eq(List.of(IncidentImpact.TENANT_WIDE_OUTAGE)),
            eq(null),
            eq(null)))
        .thenReturn(incident);
    timeline(incident);

    ResponseEntity<IncidentController.IncidentDetailResponse> response =
        controller.create(
            new IncidentController.IncidentRequest(
                "Tenant outage",
                "All workflows stopped",
                List.of("tenant_wide_outage"),
                null,
                null));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().incident().id()).isEqualTo(incident.id());
    assertThat(response.getBody().incident().severity()).isEqualTo("SEV1");
    assertThat(response.getBody().incident().impact()).containsExactly("TENANT_WIDE_OUTAGE");
    assertThat(response.getBody().timeline()).hasSize(1);
    assertThat(response.getBody().timeline().getFirst().eventType()).isEqualTo("OPENED");
  }

  @Test
  void listsIncidentsAndGetsOneWithTimeline() {
    Incident incident = incident();
    when(service.list(TENANT)).thenReturn(List.of(incident));
    when(service.require(TENANT, incident.id())).thenReturn(incident);
    timeline(incident);

    List<IncidentController.IncidentSummaryResponse> list = controller.list().getBody();
    assertThat(list).isNotNull().hasSize(1);
    assertThat(list.getFirst().status()).isEqualTo("OPEN");
    assertThat(list.getFirst().responseDueAt()).isEqualTo(Instant.parse("2026-06-12T10:15:00Z"));

    IncidentController.IncidentDetailResponse detail = controller.get(incident.id()).getBody();
    assertThat(detail).isNotNull();
    assertThat(detail.timeline()).hasSize(1);
  }

  @Test
  void acknowledgesResolvesAndClosesAnIncident() {
    Incident incident = incident();
    when(service.acknowledge(TENANT, incident.id(), ACTOR)).thenReturn(incident);
    when(service.resolve(TENANT, incident.id(), ACTOR)).thenReturn(incident);
    when(service.close(TENANT, incident.id(), ACTOR)).thenReturn(incident);
    timeline(incident);

    assertThat(controller.acknowledge(incident.id()).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(controller.resolve(incident.id()).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(controller.close(incident.id()).getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(service).acknowledge(TENANT, incident.id(), ACTOR);
    verify(service).resolve(TENANT, incident.id(), ACTOR);
    verify(service).close(TENANT, incident.id(), ACTOR);
  }

  @Test
  void updatesAnIncidentAndAppendsANote() {
    Incident incident = incident();
    when(service.update(
            eq(TENANT),
            eq(incident.id()),
            eq(ACTOR),
            eq("New title"),
            eq(null),
            eq(List.of(IncidentImpact.DATA_LOSS)),
            eq(IncidentSeverity.SEV2),
            eq("limited scope")))
        .thenReturn(incident);
    when(service.appendNote(TENANT, incident.id(), ACTOR, "Investigating")).thenReturn(incident);
    timeline(incident);

    ResponseEntity<IncidentController.IncidentDetailResponse> updated =
        controller.update(
            incident.id(),
            new IncidentController.IncidentRequest(
                "New title", null, List.of("DATA_LOSS"), "sev2", "limited scope"));
    assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);

    ResponseEntity<IncidentController.IncidentDetailResponse> noted =
        controller.appendNote(
            incident.id(), new IncidentController.IncidentNoteRequest("Investigating"));
    assertThat(noted.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(service).appendNote(TENANT, incident.id(), ACTOR, "Investigating");
  }

  @Test
  void rejectsUnknownImpactAndSeverityAndAcceptsEmptyImpactForServiceValidation() {
    assertThatThrownBy(
            () ->
                controller.create(
                    new IncidentController.IncidentRequest(
                        "Outage", null, List.of("NOT_AN_IMPACT"), null, null)))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST));
    assertThatThrownBy(
            () ->
                controller.create(
                    new IncidentController.IncidentRequest(
                        "Outage", null, List.of(" "), null, null)))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(
            () ->
                controller.create(
                    new IncidentController.IncidentRequest(
                        "Outage", null, List.of("DATA_LOSS"), "SEV9", null)))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST));

    Incident incident = incident();
    when(service.create(
            eq(TENANT), eq(ACTOR), eq("Outage"), eq(null), eq(List.of()), eq(null), eq(null)))
        .thenReturn(incident);
    timeline(incident);
    controller.create(new IncidentController.IncidentRequest("Outage", null, null, " ", null));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<IncidentImpact>> impacts = ArgumentCaptor.forClass(List.class);
    verify(service)
        .create(
            eq(TENANT), eq(ACTOR), eq("Outage"), eq(null), impacts.capture(), eq(null), eq(null));
    assertThat(impacts.getValue()).isEmpty();
  }

  @Test
  void hidesAForeignTenantIncidentAsNotFound() {
    TenantContext.set(OTHER_TENANT, ACTOR, "TENANT_ADMIN");
    UUID foreignId = UUID.randomUUID();
    when(service.require(OTHER_TENANT, foreignId))
        .thenThrow(
            new AwapException(
                ErrorCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, "Incident not found."));

    assertThatThrownBy(() -> controller.get(foreignId))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.NOT_FOUND));
  }

  @Test
  void rejectsANonAdminCallerAndAMissingAuthenticationContext() {
    TenantContext.set(TENANT, ACTOR, "EMPLOYEE");
    assertThatThrownBy(() -> controller.list())
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.FORBIDDEN));
    TenantContext.set(TENANT, ACTOR, null);
    assertThatThrownBy(() -> controller.list()).isInstanceOf(AwapException.class);
    TenantContext.clear();
    assertThatThrownBy(() -> controller.list())
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.UNAUTHORIZED));
  }
}
