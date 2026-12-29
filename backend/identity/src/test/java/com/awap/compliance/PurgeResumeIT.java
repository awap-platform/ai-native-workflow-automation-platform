package com.awap.compliance;

import static com.awap.compliance.ComplianceTestSupport.count;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.awap.engine.application.ExecutionLogArchiveException;
import com.awap.engine.application.ExecutionLogArchiver;
import com.awap.engine.application.ExecutionLogBatchPurger;
import com.awap.engine.application.ExecutionLogRetentionScheduler;
import com.awap.engine.application.RetentionTransaction;
import com.awap.engine.domain.ExecutionLogRetentionPolicy;
import com.awap.engine.infrastructure.ExecutionLogRetentionRepository;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.application.RetentionArchiveException;
import com.awap.retention.application.RetentionArchiver;
import com.awap.retention.application.RetentionBatchPurger;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.application.WorkflowDataRetentionScheduler;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Resumable failure paths for the purge workers (issue 658): a failed archive releases the claim
 * and deletes nothing, the next pass claims and deletes the same rows once, and the archived and
 * deleted totals are never double counted.
 */
@Testcontainers(disabledWithoutDocker = true)
class PurgeResumeIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final Duration WINDOW = Duration.ofDays(7);

  private static JdbcTemplate admin;

  @BeforeAll
  static void migrate() {
    admin = ComplianceTestSupport.migrate(POSTGRES);
  }

  private static RetentionTransaction directTransaction() {
    return new RetentionTransaction() {
      @Override
      public <T> T execute(Supplier<T> work) {
        return work.get();
      }
    };
  }

  @Test
  void resumesAFailedWorkflowDataPurgeWithoutDoubleCounting() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "resume-workflow", NOW);
    Instant expired = NOW.minus(Duration.ofDays(365)).minus(Duration.ofDays(2));
    UUID workflow = workflow(tenant, expired);
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger archivedRows = new AtomicInteger();
    RetentionArchiver flaky =
        (tenantId, dataClass, records) -> {
          if (attempts.incrementAndGet() == 1) {
            throw new RetentionArchiveException(
                "archive unavailable", new IllegalStateException("archive down"));
          }
          assertThat(dataClass).isEqualTo(RetentionDataClass.WORKFLOW_INSTANCE);
          archivedRows.addAndGet(records.size());
        };
    RetentionPurgeRepository repository = new RetentionPurgeRepository(admin);
    RetentionPolicyService policies =
        new RetentionPolicyService(
            new RetentionPolicyRepository(admin),
            repository,
            mock(OrganizationAuditEventRepository.class),
            Clock.fixed(NOW, ZoneOffset.UTC));
    RetentionBatchPurger purger = new RetentionBatchPurger(repository, flaky, directTransaction());
    WorkflowDataRetentionScheduler scheduler =
        new WorkflowDataRetentionScheduler(
            repository,
            purger,
            policies,
            true,
            10,
            true,
            Duration.ZERO,
            Clock.fixed(NOW, ZoneOffset.UTC),
            new SimpleMeterRegistry());

    WorkflowDataRetentionScheduler.PurgeResult failed = scheduler.purgeExpired();
    assertThat(failed.deleted()).isZero();
    assertThat(failed.archived()).isZero();
    assertThat(failed.archiveFailures()).isEqualTo(1);
    assertThat(attempts.get()).isEqualTo(1);
    assertThat(archivedRows.get()).isZero();
    assertThat(count(admin, "workflow_instances", "id = ?", workflow)).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT retention_claim_token FROM workflow_instances WHERE id = ?",
                UUID.class,
                workflow))
        .isNull();

    WorkflowDataRetentionScheduler.PurgeResult resumed = scheduler.purgeExpired();
    assertThat(resumed.deleted()).isEqualTo(1);
    assertThat(resumed.archived()).isEqualTo(1);
    assertThat(resumed.archiveFailures()).isZero();
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(archivedRows.get()).isEqualTo(1);
    assertThat(count(admin, "workflow_instances", "id = ?", workflow)).isZero();
    assertThat(count(admin, "form_submissions", "tenant_id = ?", tenant)).isZero();
  }

  @Test
  void resumesAFailedExecutionLogPurgeWithoutDoubleCounting() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "resume-exec", NOW);
    Instant expired = NOW.minus(WINDOW).minusSeconds(60);
    UUID expiredId = executionLog(tenant, expired, false);
    UUID boundary = executionLog(tenant, NOW.minus(WINDOW), false);
    UUID held = executionLog(tenant, expired.minusSeconds(60), true);
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger archivedRows = new AtomicInteger();
    ExecutionLogArchiver flaky =
        (tenantId, records) -> {
          if (attempts.incrementAndGet() == 1) {
            throw new ExecutionLogArchiveException(
                "archive unavailable", new IllegalStateException("archive down"));
          }
          archivedRows.addAndGet(records.size());
        };
    ExecutionLogRetentionRepository repository = new ExecutionLogRetentionRepository(admin);
    ExecutionLogRetentionPolicy policy = new ExecutionLogRetentionPolicy(WINDOW, 10, true);
    ExecutionLogBatchPurger purger =
        new ExecutionLogBatchPurger(repository, flaky, directTransaction());
    ExecutionLogRetentionScheduler scheduler =
        new ExecutionLogRetentionScheduler(
            repository,
            purger,
            policy,
            true,
            Duration.ZERO,
            Clock.fixed(NOW, ZoneOffset.UTC),
            new SimpleMeterRegistry());

    ExecutionLogRetentionScheduler.PurgeResult failed = scheduler.purgeExpired();
    assertThat(failed.deleted()).isZero();
    assertThat(failed.archiveFailures()).isEqualTo(1);
    assertThat(attempts.get()).isEqualTo(1);
    assertThat(count(admin, "execution_logs", "id = ?", expiredId)).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT retention_claim_token FROM execution_logs WHERE id = ?",
                UUID.class,
                expiredId))
        .isNull();

    ExecutionLogRetentionScheduler.PurgeResult resumed = scheduler.purgeExpired();
    assertThat(resumed.deleted()).isEqualTo(1);
    assertThat(resumed.archiveFailures()).isZero();
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(archivedRows.get()).isEqualTo(1);
    assertThat(count(admin, "execution_logs", "id = ?", expiredId)).isZero();
    assertThat(count(admin, "execution_logs", "id = ?", boundary)).isEqualTo(1);
    assertThat(count(admin, "execution_logs", "id = ?", held)).isEqualTo(1);
  }

  private static UUID workflow(UUID tenant, Instant updatedAt) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO workflow_instances (id, tenant_id, workflow_definition_id, workflow_version,"
            + " state, version, created_at, updated_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, 1, 'COMPLETED', 0, ?, ?, true, false)",
        id,
        tenant,
        UUID.randomUUID(),
        Timestamp.from(updatedAt),
        Timestamp.from(updatedAt));
    return id;
  }

  private static UUID executionLog(UUID tenant, Instant createdAt, boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO execution_logs (id, tenant_id, workflow_instance_id, node_id, node_type,"
            + " action, payload, created_at, legal_hold)"
            + " VALUES (?, ?, ?, 'n1', 'TASK', 'EXECUTED', 'payload', ?, ?)",
        id,
        tenant,
        UUID.randomUUID(),
        Timestamp.from(createdAt),
        hold);
    return id;
  }
}
