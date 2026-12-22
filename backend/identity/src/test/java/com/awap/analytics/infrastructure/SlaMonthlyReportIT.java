package com.awap.analytics.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.analytics.application.SlaMonthlyReportService;
import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the V77 report schema, UTC month boundaries, idempotent storage, retention cleanup,
 * notification failure tolerance and corrupt payload detection against real PostgreSQL.
 */
@Testcontainers(disabledWithoutDocker = true)
class SlaMonthlyReportIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-07-01T01:15:00Z");
  private static final YearMonth JUNE = YearMonth.of(2026, 6);

  private static JdbcTemplate admin;
  private static SlaMonthlyReportRepository repository;
  private static ObjectMapper mapper;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    mapper = new ObjectMapper();
    mapper.findAndRegisterModules();
    repository = new SlaMonthlyReportRepository(admin, mapper);
  }

  private SlaMonthlyReportService service(
      boolean notify,
      UserRepository users,
      OutboxEventPublisher outbox,
      SimpleMeterRegistry registry) {
    return new SlaMonthlyReportService(
        repository, users, outbox, registry, mapper, notify, 24, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private SlaMonthlyReportService quietService() {
    return service(
        false,
        mock(UserRepository.class),
        mock(OutboxEventPublisher.class),
        new SimpleMeterRegistry());
  }

  private UUID tenant(boolean active, boolean deleted) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenants (id, slug, name, plan, max_users, max_workflows,"
            + " max_ai_calls_per_month, active, created_at, updated_at, deleted)"
            + " VALUES (?, ?, ?, 'FREE', 10, 10, 100, ?, ?, ?, ?)",
        id,
        "tenant-" + id,
        "Tenant " + id,
        active,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        deleted);
    return id;
  }

  private void task(
      UUID tenantId, Instant deadline, String source, boolean deleted, boolean otherTenant) {
    admin.update(
        "INSERT INTO tasks (id, tenant_id, title, status, version, created_at, updated_at,"
            + " deleted, escalate_at, sla_source, sla_target_minutes)"
            + " VALUES (?, ?, 'SLA task', 'OPEN', 0, ?, ?, ?, ?, ?, 60)",
        UUID.randomUUID(),
        otherTenant ? UUID.randomUUID() : tenantId,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        deleted,
        Timestamp.from(deadline),
        source);
  }

  private void instance(
      UUID id,
      UUID tenantId,
      UUID definitionId,
      Instant deadline,
      boolean deleted,
      boolean externalTenant) {
    admin.update(
        "INSERT INTO workflow_instances (id, tenant_id, workflow_definition_id, workflow_version,"
            + " state, context_json, version, created_at, updated_at, deleted, sla_deadline_at)"
            + " VALUES (?, ?, ?, 1, 'RUNNING', '{}', 0, ?, ?, ?, ?)",
        id,
        externalTenant ? UUID.randomUUID() : tenantId,
        definitionId,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        deleted,
        deadline == null ? null : Timestamp.from(deadline));
  }

  private void warning(
      UUID tenantId, String key, String eventType, Instant createdAt, boolean otherTenant) {
    admin.update(
        "INSERT INTO sla_notification_dedupes (tenant_id, dedupe_key, event_type, created_at)"
            + " VALUES (?, ?, ?, ?)",
        otherTenant ? UUID.randomUUID() : tenantId,
        key,
        eventType,
        Timestamp.from(createdAt));
  }

  private void breach(
      UUID tenantId,
      UUID workflowInstanceId,
      String source,
      Instant detectedAt,
      boolean otherTenant) {
    UUID taskId = UUID.randomUUID();
    admin.update(
        "INSERT INTO sla_breaches (id, tenant_id, breach_key, scope, subject_id, task_id,"
            + " workflow_instance_id, source, severity, target_seconds, deadline_at, detected_at,"
            + " overdue_ms) VALUES (?, ?, ?, 'TASK', ?, ?, ?, ?, 'MEDIUM', 300, ?, ?, 1000)",
        UUID.randomUUID(),
        otherTenant ? UUID.randomUUID() : tenantId,
        "TASK:" + taskId + ":" + detectedAt.toEpochMilli(),
        taskId,
        taskId,
        workflowInstanceId,
        source,
        Timestamp.from(detectedAt.minusSeconds(60)),
        Timestamp.from(detectedAt));
  }

  private void directReport(UUID tenantId, String month, String payload, Instant generatedAt) {
    admin.update(
        "INSERT INTO sla_monthly_reports (id, tenant_id, report_month, period_start, period_end,"
            + " generated_at, deadlines, warnings, breaches, breach_rate, payload_json)"
            + " VALUES (?, ?, ?, ?, ?, ?, 0, 0, 0, 0, ?)",
        UUID.randomUUID(),
        tenantId,
        java.sql.Date.valueOf(month + "-01"),
        Timestamp.from(Instant.parse(month + "-01T00:00:00Z")),
        Timestamp.from(Instant.parse(month + "-01T00:00:00Z").plusSeconds(31L * 86400)),
        Timestamp.from(generatedAt),
        payload);
  }

  @Test
  void migrationAddsColumnsUniqueKeyIndexAndForcedRls() {
    List<String> columns =
        admin.queryForList(
            "SELECT column_name FROM information_schema.columns"
                + " WHERE table_name = 'sla_monthly_reports'",
            String.class);
    assertThat(columns)
        .contains(
            "id",
            "tenant_id",
            "report_month",
            "period_start",
            "period_end",
            "generated_at",
            "deadlines",
            "warnings",
            "breaches",
            "breach_rate",
            "payload_json");
    Boolean uniqueKey =
        admin.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_constraint"
                + " WHERE conname = 'uq_sla_monthly_reports_tenant_month')",
            Boolean.class);
    assertThat(uniqueKey).isTrue();
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class"
                + " WHERE relname = 'sla_monthly_reports'",
            Boolean.class);
    assertThat(rls).isTrue();
    List<String> policies =
        admin.queryForList(
            "SELECT policyname FROM pg_policies WHERE tablename = 'sla_monthly_reports'",
            String.class);
    assertThat(policies).contains("sla_monthly_reports_isolation", "sla_monthly_reports_insert");
  }

  @Test
  void aggregatesBoundaryRowsAndKeepsTheStoredReportOnRerun() {
    UUID tenantId = tenant(true, false);
    UUID definitionA = UUID.randomUUID();
    UUID definitionB = UUID.randomUUID();
    UUID instanceA = UUID.randomUUID();
    UUID instanceB = UUID.randomUUID();

    task(tenantId, Instant.parse("2026-06-01T00:00:00Z"), "TASK", false, false);
    task(tenantId, Instant.parse("2026-06-15T12:00:00Z"), "APPROVAL", false, false);
    task(tenantId, Instant.parse("2026-07-01T00:00:00Z"), "TASK", false, false);
    task(tenantId, Instant.parse("2026-05-31T23:59:59Z"), "TASK", false, false);
    task(tenantId, Instant.parse("2026-06-10T00:00:00Z"), "TASK", true, false);
    task(tenantId, Instant.parse("2026-06-10T00:00:00Z"), "TASK", false, true);
    instance(instanceA, tenantId, definitionA, Instant.parse("2026-06-10T00:00:00Z"), false, false);
    instance(
        UUID.randomUUID(),
        tenantId,
        definitionA,
        Instant.parse("2026-07-01T00:00:00Z"),
        false,
        false);
    instance(
        UUID.randomUUID(),
        tenantId,
        definitionA,
        Instant.parse("2026-06-10T00:00:00Z"),
        true,
        false);
    instance(instanceB, tenantId, definitionB, null, false, false);

    warning(tenantId, "TASK:a:1", "WARNING", Instant.parse("2026-06-05T00:00:00Z"), false);
    warning(tenantId, "PROCESS:b:1", "WARNING", Instant.parse("2026-06-06T00:00:00Z"), false);
    warning(tenantId, "TASK:c:1", "BREACH", Instant.parse("2026-06-07T00:00:00Z"), false);
    warning(tenantId, "TASK:d:1", "WARNING", Instant.parse("2026-07-01T00:00:00Z"), false);
    warning(tenantId, "TASK:e:1", "WARNING", Instant.parse("2026-06-08T00:00:00Z"), true);

    breach(tenantId, instanceA, "TASK", Instant.parse("2026-06-05T00:00:00Z"), false);
    breach(tenantId, instanceA, "TASK", Instant.parse("2026-06-06T00:00:00Z"), false);
    breach(tenantId, instanceB, "APPROVAL", Instant.parse("2026-06-07T00:00:00Z"), false);
    breach(tenantId, null, "PROCESS", Instant.parse("2026-06-08T00:00:00Z"), false);
    breach(tenantId, instanceA, "TASK", Instant.parse("2026-07-01T00:00:00Z"), false);
    breach(tenantId, instanceA, "TASK", Instant.parse("2026-06-09T00:00:00Z"), true);

    SlaMonthlyReportService service = quietService();
    SlaMonthlyReport first = service.generateForTenant(tenantId, JUNE);
    SlaMonthlyReport second = service.generateForTenant(tenantId, JUNE);

    assertThat(first.totals()).isEqualTo(new SlaMonthlyReport.Totals(3, 2, 4));
    assertThat(first.breachRate()).isEqualTo(4.0 / 3.0);
    assertThat(first.bySource())
        .containsExactly(
            new SlaMonthlyReport.SourceBreakdown("APPROVAL", 1, 0, 1),
            new SlaMonthlyReport.SourceBreakdown("PROCESS", 1, 1, 1),
            new SlaMonthlyReport.SourceBreakdown("TASK", 1, 1, 2));
    assertThat(first.topProcesses())
        .containsExactly(
            new SlaMonthlyReport.TopProcess(definitionA, 2),
            new SlaMonthlyReport.TopProcess(definitionB, 1));
    assertThat(second).isEqualTo(first);
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM sla_monthly_reports WHERE tenant_id = ? AND report_month = ?",
                Integer.class,
                tenantId,
                java.sql.Date.valueOf("2026-06-01")))
        .isEqualTo(1);
  }

  @Test
  void keepsTheStoredReportWhenTheOptionalNotificationFails() {
    UUID tenantId = tenant(true, false);
    UserRepository users = mock(UserRepository.class);
    User adminUser = mock(User.class);
    when(adminUser.getEmail()).thenReturn("admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(tenantId, Role.TENANT_ADMIN))
        .thenReturn(List.of(adminUser));
    OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
    doThrow(new IllegalStateException("outbox down"))
        .when(outbox)
        .publish(any(), any(), any(), any(), any());
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    SlaMonthlyReport report =
        service(true, users, outbox, registry).generateForTenant(tenantId, JUNE);

    assertThat(report.month()).isEqualTo("2026-06");
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM sla_monthly_reports WHERE tenant_id = ?",
                Integer.class,
                tenantId))
        .isEqualTo(1);
    assertThat(
            registry
                .get(SlaMonthlyReportService.REPORTS_METRIC)
                .tag("result", "notification_failed")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void deletesOnlyReportsOutsideTheRetentionWindow() {
    UUID tenantId = tenant(true, false);
    Instant oldGenerated = Instant.parse("2024-06-01T00:00:00Z");
    Instant keptGenerated = Instant.parse("2024-08-01T00:00:00Z");
    SlaMonthlyReport old =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            tenantId,
            "2024-05",
            Instant.parse("2024-05-01T00:00:00Z"),
            Instant.parse("2024-06-01T00:00:00Z"),
            oldGenerated,
            new SlaMonthlyReport.Totals(0, 0, 0),
            0.0,
            List.of(),
            List.of());
    SlaMonthlyReport kept =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            tenantId,
            "2024-07",
            Instant.parse("2024-07-01T00:00:00Z"),
            Instant.parse("2024-08-01T00:00:00Z"),
            keptGenerated,
            new SlaMonthlyReport.Totals(0, 0, 0),
            0.0,
            List.of(),
            List.of());
    assertThat(repository.insertIfAbsent(old)).isTrue();
    assertThat(repository.insertIfAbsent(kept)).isTrue();

    int deleted = quietService().cleanupOldReports();

    assertThat(deleted).isEqualTo(1);
    assertThat(repository.findByTenantAndMonth(tenantId, YearMonth.of(2024, 5))).isEmpty();
    assertThat(repository.findByTenantAndMonth(tenantId, YearMonth.of(2024, 7))).isPresent();
  }

  @Test
  void listsOnlyActiveNonDeletedTenants() {
    UUID active = tenant(true, false);
    UUID activeDeleted = tenant(true, true);
    UUID inactive = tenant(false, false);

    List<UUID> tenants = repository.findActiveTenantIds();

    assertThat(tenants).contains(active).doesNotContain(activeDeleted, inactive);
  }

  @Test
  void failsLoudlyOnACorruptStoredPayload() {
    UUID tenantId = tenant(true, false);
    directReport(tenantId, "2026-05", "{\"broken", NOW);

    assertThatThrownBy(() -> repository.findByTenantAndMonth(tenantId, YearMonth.of(2026, 5)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Corrupt");
  }
}
