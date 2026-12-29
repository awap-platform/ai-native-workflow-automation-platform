package com.awap.retention.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.awap.engine.application.RetentionTransaction;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.application.JsonlRetentionArchiver;
import com.awap.retention.application.RetentionArchiveException;
import com.awap.retention.application.RetentionArchiver;
import com.awap.retention.application.RetentionBatchPurger;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.application.WorkflowDataRetentionScheduler;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.TenantRetentionPolicy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL proof for the issue 654 schema, RLS, guarded functions and archive failure retry. */
@Testcontainers(disabledWithoutDocker = true)
class WorkflowDataRetentionFunctionsIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final Instant CUTOFF = NOW.minus(Duration.ofDays(365));
  private static final UUID ACTOR = UUID.randomUUID();

  private static JdbcTemplate admin;

  @TempDir Path archiveDir;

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
  }

  @BeforeEach
  void clearData() {
    for (String table :
        List.of(
            "task_attachments",
            "task_comments",
            "tasks",
            "form_submissions",
            "workflow_instances",
            "tenant_retention_policies")) {
      admin.update("DELETE FROM " + table);
    }
  }

  @Test
  void migrationAddsRetentionColumnsPoliciesAndGuardedFunctions() {
    for (String table :
        List.of(
            "workflow_instances",
            "form_submissions",
            "tasks",
            "task_comments",
            "task_attachments")) {
      for (String column :
          List.of("retention_hold", "retention_claim_token", "retention_claimed_at")) {
        assertThat(
                admin.queryForObject(
                    "SELECT count(*) FROM information_schema.columns"
                        + " WHERE table_name = ? AND column_name = ?",
                    Integer.class,
                    table,
                    column))
            .as(table + "." + column)
            .isEqualTo(1);
      }
    }
    assertThat(
            admin.queryForObject(
                "SELECT relrowsecurity AND relforcerowsecurity FROM pg_class"
                    + " WHERE relname = 'tenant_retention_policies'",
                Boolean.class))
        .isTrue();
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM pg_policies WHERE tablename = 'tenant_retention_policies'",
                Integer.class))
        .isEqualTo(3);

    RetentionPolicyRepository policies = new RetentionPolicyRepository(admin);
    UUID tenant = createTenant("policy");
    policies.upsert(new TenantRetentionPolicy(tenant, RetentionDataClass.TASK, 30, ACTOR, NOW));
    assertThat(policies.find(tenant, RetentionDataClass.TASK))
        .get()
        .satisfies(
            stored -> {
              assertThat(stored.retentionDays()).isEqualTo(30);
              assertThat(stored.updatedBy()).isEqualTo(ACTOR);
            });
    policies.upsert(new TenantRetentionPolicy(tenant, RetentionDataClass.TASK, 45, ACTOR, NOW));
    assertThat(policies.find(tenant, RetentionDataClass.TASK))
        .get()
        .satisfies(stored -> assertThat(stored.retentionDays()).isEqualTo(45));
    assertThat(policies.findByTenant(tenant)).hasSize(1);
    assertThat(policies.findOverrides(tenant)).containsEntry(RetentionDataClass.TASK, 45);
    assertThat(policies.findOverrideDays(tenant, RetentionDataClass.TASK)).isEqualTo(45);
    assertThat(policies.findOverrideDays(tenant, RetentionDataClass.ATTACHMENT)).isNull();

    RetentionPurgeRepository purge = new RetentionPurgeRepository(admin);
    for (RetentionDataClass dataClass : RetentionDataClass.values()) {
      assertThat(purge.countEligible(dataClass, tenant, NOW)).isZero();
    }
    assertThatThrownBy(
            () ->
                admin.queryForObject(
                    "SELECT awap_count_retention_eligible('BOGUS', ?, ?)",
                    Integer.class,
                    tenant,
                    Timestamp.from(NOW)))
        .hasMessageContaining("unknown retention class");
    assertThatThrownBy(
            () ->
                admin.queryForObject(
                    "SELECT awap_count_retention_eligible(NULL, ?, ?)",
                    Integer.class,
                    tenant,
                    Timestamp.from(NOW)))
        .hasMessageContaining("required");
    assertThatThrownBy(
            () ->
                admin.queryForList(
                    "SELECT * FROM awap_claim_retention_batch('TASK', ?, ?, 0, ?)",
                    tenant,
                    Timestamp.from(NOW),
                    UUID.randomUUID()))
        .hasMessageContaining("batch limit");
    assertThatThrownBy(
            () ->
                admin.queryForList(
                    "SELECT * FROM awap_claim_retention_batch('BOGUS', ?, ?, 10, ?)",
                    tenant,
                    Timestamp.from(NOW),
                    UUID.randomUUID()))
        .hasMessageContaining("unknown retention class");
    assertThatThrownBy(
            () ->
                admin.queryForObject(
                    "SELECT awap_delete_retention_claim('BOGUS', ?, ?, ?)",
                    Integer.class,
                    tenant,
                    UUID.randomUUID(),
                    Timestamp.from(NOW)))
        .hasMessageContaining("unknown retention class");
    assertThatThrownBy(
            () ->
                admin.queryForObject(
                    "SELECT awap_release_retention_claim('BOGUS', ?, ?)",
                    Integer.class,
                    tenant,
                    UUID.randomUUID()))
        .hasMessageContaining("unknown retention class");
    assertThatThrownBy(
            () ->
                admin.queryForObject(
                    "SELECT awap_release_retention_claim(NULL, ?, ?)",
                    Integer.class,
                    tenant,
                    UUID.randomUUID()))
        .hasMessageContaining("required");
  }

  @Test
  void recordsAnArchiveFailureDeletesNothingAndRetriesCleanly() {
    UUID tenant = createTenant("failure");
    UUID task =
        task(
            tenant,
            "COMPLETED",
            CUTOFF.minus(Duration.ofDays(1)),
            CUTOFF.minus(Duration.ofDays(1)));
    RetentionPurgeRepository repository = new RetentionPurgeRepository(admin);
    RetentionPolicyService policyService =
        new RetentionPolicyService(
            new RetentionPolicyRepository(admin),
            repository,
            mock(OrganizationAuditEventRepository.class),
            Clock.fixed(NOW, ZoneOffset.UTC));
    RetentionArchiver broken =
        (tenantId, dataClass, records) -> {
          throw new RetentionArchiveException("disk full", null);
        };
    WorkflowDataRetentionScheduler failing = scheduler(repository, policyService, broken);

    WorkflowDataRetentionScheduler.PurgeResult failed = failing.purgeExpired();

    assertThat(failed.deleted()).isZero();
    assertThat(failed.archiveFailures()).isEqualTo(1);
    assertThat(exists(task)).isTrue();
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM tasks WHERE tenant_id = ? AND retention_claim_token IS NOT NULL",
                Integer.class,
                tenant))
        .isZero();

    JsonlRetentionArchiver archiver = new JsonlRetentionArchiver(archiveDir.toString());
    WorkflowDataRetentionScheduler.PurgeResult retried =
        scheduler(repository, policyService, archiver).purgeExpired();
    assertThat(retried.deleted()).isEqualTo(1);
    assertThat(retried.archiveFailures()).isZero();
    assertThat(exists(task)).isFalse();
  }

  private WorkflowDataRetentionScheduler scheduler(
      RetentionPurgeRepository repository,
      RetentionPolicyService policyService,
      RetentionArchiver archiver) {
    RetentionTransaction noTransaction =
        new RetentionTransaction() {
          @Override
          public <T> T execute(Supplier<T> work) {
            return work.get();
          }
        };
    RetentionBatchPurger purger = new RetentionBatchPurger(repository, archiver, noTransaction);
    return new WorkflowDataRetentionScheduler(
        repository,
        purger,
        policyService,
        true,
        10,
        true,
        Duration.ZERO,
        Clock.fixed(NOW, ZoneOffset.UTC),
        new SimpleMeterRegistry());
  }

  private static UUID createTenant(String slug) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenants (id, slug, name, plan, max_users, max_workflows,"
            + " max_ai_calls_per_month, active, created_at, updated_at, deleted)"
            + " VALUES (?, ?, 'Tenant', 'FREE', 10, 10, 1000, true, ?, ?, false)",
        id,
        slug + "-" + id.toString().substring(0, 8),
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    return id;
  }

  private static UUID task(UUID tenant, String status, Instant completedAt, Instant updatedAt) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tasks (id, tenant_id, title, status, version, created_at, updated_at,"
            + " deleted, completed_at) VALUES (?, ?, 'Task', ?, 0, ?, ?, false, ?)",
        id,
        tenant,
        status,
        Timestamp.from(updatedAt),
        Timestamp.from(updatedAt),
        Timestamp.from(completedAt));
    return id;
  }

  private static boolean exists(UUID id) {
    Integer total =
        admin.queryForObject("SELECT count(*) FROM tasks WHERE id = ?", Integer.class, id);
    return total != null && total > 0;
  }
}
