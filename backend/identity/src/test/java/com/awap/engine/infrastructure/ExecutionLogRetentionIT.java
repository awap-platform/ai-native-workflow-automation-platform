package com.awap.engine.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.engine.application.ExecutionLogArchiveException;
import com.awap.engine.application.ExecutionLogArchiver;
import com.awap.engine.application.ExecutionLogBatchPurger;
import com.awap.engine.application.ExecutionLogRetentionScheduler;
import com.awap.engine.application.JsonlExecutionLogArchiver;
import com.awap.engine.application.RetentionTransaction;
import com.awap.engine.domain.ExecutionLogRecord;
import com.awap.engine.domain.ExecutionLogRetentionPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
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

/**
 * PostgreSQL integration proof for execution-log retention (issue 653): the V84 migration, the
 * half-open boundary, bounded batch draining, tenant isolation, legal-hold exclusion, the pending
 * deletion exclusion, archive-before-delete ordering and claim release on archive failure.
 */
@Testcontainers(disabledWithoutDocker = true)
class ExecutionLogRetentionIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T03:15:00Z");
  private static final Duration RETENTION = Duration.ofDays(7);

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

  private static RetentionTransaction noTransaction() {
    return new RetentionTransaction() {
      @Override
      public <T> T execute(Supplier<T> work) {
        return work.get();
      }
    };
  }

  private ExecutionLogRetentionScheduler scheduler(int batchSize, ExecutionLogArchiver archiver) {
    ExecutionLogRetentionRepository repository = new ExecutionLogRetentionRepository(admin);
    ExecutionLogRetentionPolicy policy =
        new ExecutionLogRetentionPolicy(RETENTION, batchSize, true);
    ExecutionLogBatchPurger purger =
        new ExecutionLogBatchPurger(repository, archiver, noTransaction());
    return new ExecutionLogRetentionScheduler(
        repository,
        purger,
        policy,
        true,
        Duration.ZERO,
        Clock.fixed(NOW, ZoneOffset.UTC),
        new SimpleMeterRegistry());
  }

  @BeforeEach
  void clearExecutionLogs() {
    admin.update("DELETE FROM execution_logs");
  }

  @Test
  void migrationAddsRetentionColumnsIndexAndGuardedFunctions() {
    for (String column : List.of("legal_hold", "retention_claim_token", "retention_claimed_at")) {
      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM information_schema.columns"
                      + " WHERE table_name = 'execution_logs' AND column_name = ?",
                  Integer.class,
                  column))
          .as(column)
          .isEqualTo(1);
    }
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_execution_logs_tenant_created'",
                Integer.class))
        .isEqualTo(1);
    UUID tenant = createTenant("migration");
    UUID id = executionLog(tenant, NOW.minus(Duration.ofDays(9)), false);

    assertThatThrownBy(
            () ->
                admin.queryForList(
                    "SELECT * FROM awap_claim_execution_log_batch(?, ?, 0, ?)",
                    tenant,
                    Timestamp.from(NOW.minus(RETENTION)),
                    UUID.randomUUID()))
        .hasMessageContaining("batch limit");
    assertThatThrownBy(
            () ->
                admin.queryForList(
                    "SELECT * FROM awap_claim_execution_log_batch(?, ?, ?, CAST(NULL AS UUID))",
                    tenant,
                    Timestamp.from(NOW.minus(RETENTION)),
                    10))
        .hasMessageContaining("required");
    UUID token = UUID.randomUUID();
    List<ExecutionLogRecord> claimed =
        new ExecutionLogRetentionRepository(admin)
            .claimBatch(tenant, NOW.minus(RETENTION), 10, token);
    assertThat(claimed).extracting(ExecutionLogRecord::id).containsExactly(id);
    assertThat(
            admin.queryForObject(
                "SELECT retention_claim_token FROM execution_logs WHERE id = ?", UUID.class, id))
        .isEqualTo(token);
    new ExecutionLogRetentionRepository(admin).releaseClaim(tenant, token);
    assertThat(
            admin.queryForObject(
                "SELECT retention_claim_token FROM execution_logs WHERE id = ?", UUID.class, id))
        .isNull();
  }

  @Test
  void deletesOnlyRowsPastTheBoundaryInBoundedBatchesAndLeavesOtherTenantsUntouched()
      throws Exception {
    UUID tenant = createTenant("purged");
    UUID other = createTenant("kept");
    Instant cutoff = NOW.minus(RETENTION);
    List<UUID> expired = new java.util.ArrayList<>();
    for (int i = 0; i < 5; i++) {
      expired.add(executionLog(tenant, cutoff.minus(Duration.ofHours(i + 1)), false));
    }
    UUID atBoundary = executionLog(tenant, cutoff, false);
    UUID recent = executionLog(tenant, cutoff.plusSeconds(1), false);
    UUID held = executionLog(tenant, cutoff.minus(Duration.ofDays(2)), true);
    UUID otherExpired = executionLog(other, cutoff.minus(Duration.ofDays(3)), false);
    JsonlExecutionLogArchiver archiver =
        new JsonlExecutionLogArchiver(new ObjectMapper(), archiveDir.toString());
    ExecutionLogRetentionRepository repository = new ExecutionLogRetentionRepository(admin);
    ExecutionLogRetentionPolicy policy = new ExecutionLogRetentionPolicy(RETENTION, 2, true);
    ExecutionLogBatchPurger purger =
        new ExecutionLogBatchPurger(repository, archiver, noTransaction());

    int deleted = 0;
    int batches = 0;
    while (true) {
      ExecutionLogBatchPurger.BatchOutcome outcome = purger.purgeBatch(tenant, cutoff, policy);
      if (outcome.claimed() == 0) {
        break;
      }
      batches++;
      deleted += outcome.deleted();
    }

    assertThat(deleted).isEqualTo(5);
    assertThat(batches).isEqualTo(3);
    assertThat(countByTenant(tenant)).isEqualTo(3);
    assertThat(exists(atBoundary)).isTrue();
    assertThat(exists(recent)).isTrue();
    assertThat(exists(held)).isTrue();
    assertThat(countByTenant(other)).isEqualTo(1);
    assertThat(exists(otherExpired)).isTrue();
    Path archiveFile = archiveDir.resolve(tenant + "/execution-logs.jsonl");
    assertThat(Files.readAllLines(archiveFile)).hasSize(5);
    for (UUID id : expired) {
      assertThat(Files.readString(archiveFile)).contains(id.toString());
      assertThat(exists(id)).isFalse();
    }
    assertThat(archiveDir.resolve(other.toString())).doesNotExist();
  }

  @Test
  void recordsAnArchiveFailureDeletesNothingAndRetriesCleanly() {
    UUID tenant = createTenant("archive-failure");
    Instant cutoff = NOW.minus(RETENTION);
    UUID first = executionLog(tenant, cutoff.minus(Duration.ofHours(2)), false);
    UUID second = executionLog(tenant, cutoff.minus(Duration.ofHours(3)), false);
    ExecutionLogArchiver broken =
        (tenantId, records) -> {
          throw new ExecutionLogArchiveException("disk full", null);
        };

    ExecutionLogRetentionScheduler.PurgeResult failed = scheduler(10, broken).purgeExpired();

    assertThat(failed.deleted()).isZero();
    assertThat(failed.archiveFailures()).isEqualTo(1);
    assertThat(exists(first)).isTrue();
    assertThat(exists(second)).isTrue();
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM execution_logs WHERE tenant_id = ?"
                    + " AND retention_claim_token IS NOT NULL",
                Integer.class,
                tenant))
        .isZero();

    JsonlExecutionLogArchiver archiver =
        new JsonlExecutionLogArchiver(new ObjectMapper(), archiveDir.toString());
    ExecutionLogRetentionScheduler.PurgeResult retried = scheduler(10, archiver).purgeExpired();

    assertThat(retried.deleted()).isEqualTo(2);
    assertThat(retried.archiveFailures()).isZero();
    assertThat(exists(first)).isFalse();
    assertThat(exists(second)).isFalse();
  }

  @Test
  void skipsTenantsPendingDeletion() {
    UUID tenant = createTenant("pending");
    UUID other = createTenant("active");
    UUID tenantRow = executionLog(tenant, NOW.minus(Duration.ofDays(9)), false);
    UUID otherRow = executionLog(other, NOW.minus(Duration.ofDays(9)), false);
    admin.update(
        "UPDATE tenants SET deletion_state = 'PENDING_DELETION', active = FALSE WHERE id = ?",
        tenant);

    ExecutionLogRetentionRepository repository = new ExecutionLogRetentionRepository(admin);
    assertThat(repository.findActiveTenantIds()).contains(other).doesNotContain(tenant);

    JsonlExecutionLogArchiver archiver =
        new JsonlExecutionLogArchiver(new ObjectMapper(), archiveDir.toString());
    ExecutionLogRetentionScheduler.PurgeResult result = scheduler(10, archiver).purgeExpired();

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(exists(tenantRow)).isTrue();
    assertThat(exists(otherRow)).isFalse();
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

  private static UUID executionLog(UUID tenant, Instant createdAt, boolean legalHold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO execution_logs (id, tenant_id, workflow_instance_id, node_id, node_type,"
            + " action, payload, created_at, legal_hold) VALUES (?, ?, ?, 'node-1', 'TASK',"
            + " 'NODE_COMPLETED', '{}', ?, ?)",
        id,
        tenant,
        UUID.randomUUID(),
        Timestamp.from(createdAt),
        legalHold);
    return id;
  }

  private static int countByTenant(UUID tenant) {
    Integer total =
        admin.queryForObject(
            "SELECT count(*) FROM execution_logs WHERE tenant_id = ?", Integer.class, tenant);
    return total == null ? 0 : total;
  }

  private static boolean exists(UUID id) {
    Integer total =
        admin.queryForObject("SELECT count(*) FROM execution_logs WHERE id = ?", Integer.class, id);
    return total != null && total > 0;
  }
}
