package com.awap.incident.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.awap.incident.application.IncidentService;
import com.awap.incident.domain.BusinessCalendar;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentStatus;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the V78 incident schema, optimistic locking, tenant isolation, atomic incident/timeline/
 * audit persistence and the append-only timeline trigger against real PostgreSQL (issue 630).
 */
@Testcontainers(disabledWithoutDocker = true)
class IncidentIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-06-12T10:00:00Z");

  private static JdbcTemplate admin;
  private static IncidentRepository incidents;
  private static IncidentEventRepository events;
  private static TransactionTemplate transactions;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    admin = new JdbcTemplate(dataSource);
    incidents = new IncidentRepository(admin);
    events = new IncidentEventRepository(admin);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  private IncidentService service(OrganizationAuditEventRepository audit) {
    return new IncidentService(
        incidents, events, audit, BusinessCalendar.fromCsv(""), Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private OrganizationAuditEventRepository jdbcAudit() {
    OrganizationAuditEventRepository audit = mock(OrganizationAuditEventRepository.class);
    doAnswer(
            invocation -> {
              OrganizationAuditEvent event = invocation.getArgument(0);
              admin.update(
                  "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id,"
                      + " action, old_value, new_value, actor_id, created_at)"
                      + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                  event.getId(),
                  event.getTenantId(),
                  event.getEntityType(),
                  event.getEntityId(),
                  event.getAction(),
                  event.getOldValue(),
                  event.getNewValue(),
                  event.getActorId(),
                  Timestamp.from(event.getCreatedAt()));
              return null;
            })
        .when(audit)
        .save(any());
    return audit;
  }

  private long count(String table, UUID tenantId) {
    Long total =
        admin.queryForObject(
            "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, tenantId);
    return total == null ? 0L : total;
  }

  @Test
  void migrationAddsIncidentTablesConstraintsPoliciesAndAppendOnlyTrigger() {
    List<String> columns =
        admin.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_name = 'incidents'",
            String.class);
    assertThat(columns)
        .contains(
            "tenant_id",
            "severity",
            "default_severity",
            "override_applied",
            "override_justification",
            "impact_criteria",
            "status",
            "opened_at",
            "acknowledged_at",
            "resolved_at",
            "closed_at",
            "response_due_at",
            "resolution_due_at",
            "response_warning_sent_at",
            "response_breached_at",
            "resolution_warning_sent_at",
            "resolution_breached_at",
            "version");
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE relname = 'incidents'",
            Boolean.class);
    assertThat(rls).isTrue();
    List<String> policies =
        admin.queryForList(
            "SELECT policyname FROM pg_policies WHERE tablename IN ('incidents', 'incident_events')",
            String.class);
    assertThat(policies)
        .contains(
            "incidents_isolation",
            "incidents_insert",
            "incidents_update",
            "incident_events_isolation",
            "incident_events_insert");
    Boolean trigger =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_trigger"
                + " WHERE tgname = 'trg_incident_events_append_only')",
            Boolean.class);
    assertThat(trigger).isTrue();
    assertThat(IncidentRepository.impactsToCsv(Set.of())).isBlank();
    assertThat(IncidentRepository.csvToImpacts(null)).isEmpty();
  }

  @Test
  void persistsIncidentTimelineAndAuditRowAtomically() {
    Tenant tenant = new Tenant(UUID.randomUUID(), UUID.randomUUID());
    OrganizationAuditEventRepository audit = jdbcAudit();
    String title = "Tenant outage";

    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      service(audit)
                          .create(
                              tenant.id(),
                              tenant.actor(),
                              title,
                              null,
                              List.of(IncidentImpact.TENANT_WIDE_OUTAGE),
                              null,
                              null);
                      throw new IllegalStateException("rollback the incident");
                    }))
        .isInstanceOf(IllegalStateException.class);

    assertThat(count("incidents", tenant.id())).isZero();
    assertThat(count("incident_events", tenant.id())).isZero();
    assertThat(count("organization_audit_events", tenant.id())).isZero();

    Incident created =
        transactions.execute(
            status ->
                service(audit)
                    .create(
                        tenant.id(),
                        tenant.actor(),
                        title,
                        "All workflows stopped",
                        List.of(IncidentImpact.TENANT_WIDE_OUTAGE, IncidentImpact.DATA_LOSS),
                        null,
                        null));
    assertThat(created).isNotNull();
    assertThat(count("incidents", tenant.id())).isEqualTo(1);
    assertThat(count("incident_events", tenant.id())).isEqualTo(1);
    assertThat(count("organization_audit_events", tenant.id())).isEqualTo(1);

    Incident acknowledged = service(audit).acknowledge(tenant.id(), created.id(), tenant.actor());
    assertThat(acknowledged.status()).isEqualTo(IncidentStatus.ACKNOWLEDGED);
    assertThat(acknowledged.version()).isEqualTo(1L);
    assertThat(service(audit).timeline(tenant.id(), created.id()))
        .extracting(event -> event.eventType())
        .containsExactlyInAnyOrder(IncidentEventType.OPENED, IncidentEventType.ACKNOWLEDGED);
  }

  @Test
  void rejectsTimelineUpdatesAndDeletesAtTheDatabase() {
    UUID tenant = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    Incident incident =
        service(mock(OrganizationAuditEventRepository.class))
            .create(
                tenant,
                actor,
                "Outage",
                null,
                List.of(IncidentImpact.DEGRADED_CORE_WORKFLOW),
                null,
                null);

    assertThatThrownBy(
            () ->
                admin.update(
                    "UPDATE incident_events SET detail = 'rewritten' WHERE incident_id = ?",
                    incident.id()))
        .hasMessageContaining("append-only");
    assertThatThrownBy(
            () -> admin.update("DELETE FROM incident_events WHERE incident_id = ?", incident.id()))
        .hasMessageContaining("append-only");
    assertThat(
            service(mock(OrganizationAuditEventRepository.class)).timeline(tenant, incident.id()))
        .isNotEmpty();
  }

  @Test
  void enforcesTenantIsolationAndOptimisticLocking() {
    UUID tenantA = UUID.randomUUID();
    UUID tenantB = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    IncidentService service = service(mock(OrganizationAuditEventRepository.class));
    Incident incident =
        service.create(
            tenantA, actor, "Outage", null, List.of(IncidentImpact.TENANT_WIDE_OUTAGE), null, null);

    assertThat(incidents.findByIdAndTenant(tenantB, incident.id())).isEmpty();
    assertThat(incidents.findByTenant(tenantB, 100)).isEmpty();
    assertThat(events.listByIncident(tenantB, incident.id())).isEmpty();
    assertThat(service.list(tenantA)).hasSize(1);

    Incident stale = incidents.findByIdAndTenant(tenantA, incident.id()).orElseThrow();
    service.acknowledge(tenantA, incident.id(), actor);
    assertThat(incidents.update(stale, stale.version())).isFalse();

    List<Incident> claimed = incidents.claimOpenForTimers(50);
    assertThat(claimed).extracting(Incident::id).contains(incident.id());
  }

  @Test
  void roundTripsNullOptionalFieldsAndEmptyImpacts() {
    UUID tenant = UUID.randomUUID();
    Incident incident =
        new Incident(
            UUID.randomUUID(),
            tenant,
            "Minimal incident",
            null,
            IncidentSeverity.SEV3,
            IncidentSeverity.SEV3,
            false,
            null,
            Set.of(),
            IncidentStatus.OPEN,
            NOW,
            null,
            null,
            null,
            NOW.plusSeconds(3600),
            NOW.plusSeconds(7200),
            null,
            null,
            null,
            null,
            0L,
            null,
            null,
            NOW,
            NOW);
    incidents.insert(incident);

    Incident loaded = incidents.findByIdAndTenant(tenant, incident.id()).orElseThrow();

    assertThat(loaded.summary()).isNull();
    assertThat(loaded.impacts()).isEmpty();
    assertThat(loaded.createdBy()).isNull();
    assertThat(loaded.responseDueAt()).isEqualTo(Instant.parse("2026-06-12T11:00:00Z"));
    assertThat(loaded.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-12T12:00:00Z"));
  }

  private record Tenant(UUID id, UUID actor) {}
}
