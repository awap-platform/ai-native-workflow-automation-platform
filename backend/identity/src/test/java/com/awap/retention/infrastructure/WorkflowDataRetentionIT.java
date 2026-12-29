package com.awap.retention.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.awap.engine.application.RetentionTransaction;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.application.JsonlRetentionArchiver;
import com.awap.retention.application.RetentionArchiver;
import com.awap.retention.application.RetentionBatchPurger;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.application.WorkflowDataRetentionScheduler;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionDryRun;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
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
 * PostgreSQL integration proof for workflow data retention eligibility and dry-run parity (issue
 * 654): expired rows are deleted in bounded batches, active workflows, open tasks, boundary rows,
 * held rows, other tenants and deleting tenants are kept, and dry-run counts match the purge.
 */
@Testcontainers(disabledWithoutDocker = true)
class WorkflowDataRetentionIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final Instant CUTOFF = NOW.minus(Duration.ofDays(365));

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
            "execution_logs",
            "tenant_retention_policies")) {
      admin.update("DELETE FROM " + table);
    }
  }

  private static RetentionTransaction noTransaction() {
    return new RetentionTransaction() {
      @Override
      public <T> T execute(Supplier<T> work) {
        return work.get();
      }
    };
  }

  private RetentionPolicyService policyService() {
    return new RetentionPolicyService(
        new RetentionPolicyRepository(admin),
        new RetentionPurgeRepository(admin),
        mock(OrganizationAuditEventRepository.class),
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private WorkflowDataRetentionScheduler scheduler(RetentionArchiver archiver) {
    RetentionPurgeRepository repository = new RetentionPurgeRepository(admin);
    RetentionBatchPurger purger = new RetentionBatchPurger(repository, archiver, noTransaction());
    return new WorkflowDataRetentionScheduler(
        repository,
        purger,
        policyService(),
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

  private static UUID workflow(
      UUID tenant, String state, boolean deleted, Instant updatedAt, boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO workflow_instances (id, tenant_id, workflow_definition_id, workflow_version,"
            + " state, version, created_at, updated_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, 1, ?, 0, ?, ?, ?, ?)",
        id,
        tenant,
        UUID.randomUUID(),
        state,
        Timestamp.from(updatedAt),
        Timestamp.from(updatedAt),
        deleted,
        hold);
    return id;
  }

  private static UUID submission(
      UUID tenant, UUID workflowId, boolean deleted, Instant createdAt, boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO form_submissions (id, tenant_id, form_id, workflow_instance_id, data_json,"
            + " submitted_by, created_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, ?, '{}', ?, ?, ?, ?)",
        id,
        tenant,
        UUID.randomUUID(),
        workflowId,
        UUID.randomUUID(),
        Timestamp.from(createdAt),
        deleted,
        hold);
    return id;
  }

  private static UUID task(
      UUID tenant,
      UUID workflowId,
      String status,
      Instant completedAt,
      Instant updatedAt,
      boolean deleted,
      boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tasks (id, tenant_id, workflow_instance_id, title, status, version,"
            + " created_at, updated_at, deleted, completed_at, retention_hold)"
            + " VALUES (?, ?, ?, 'Task', ?, 0, ?, ?, ?, ?, ?)",
        id,
        tenant,
        workflowId,
        status,
        Timestamp.from(updatedAt),
        Timestamp.from(updatedAt),
        deleted,
        completedAt == null ? null : Timestamp.from(completedAt),
        hold);
    return id;
  }

  private static UUID comment(
      UUID tenant, UUID taskId, boolean deleted, Instant updatedAt, boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO task_comments (id, tenant_id, task_id, author_id, body, created_at,"
            + " updated_at, deleted, retention_hold) VALUES (?, ?, ?, ?, 'note', ?, ?, ?, ?)",
        id,
        tenant,
        taskId,
        UUID.randomUUID(),
        Timestamp.from(updatedAt),
        Timestamp.from(updatedAt),
        deleted,
        hold);
    return id;
  }

  private static UUID attachment(
      UUID tenant, UUID taskId, boolean deleted, Instant createdAt, boolean hold) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO task_attachments (id, tenant_id, task_id, file_id, file_name, scan_status,"
            + " created_by, created_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, ?, 'f.txt', 'CLEAN', ?, ?, ?, ?)",
        id,
        tenant,
        taskId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        Timestamp.from(createdAt),
        deleted,
        hold);
    return id;
  }

  private static boolean exists(String table, UUID id) {
    Integer total =
        admin.queryForObject("SELECT count(*) FROM " + table + " WHERE id = ?", Integer.class, id);
    return total != null && total > 0;
  }

  @Test
  void deletesExpiredRowsInBatchesKeepsActiveRowsAndMatchesDryRunCounts() throws Exception {
    UUID tenant = createTenant("retention");
    UUID other = createTenant("other");
    UUID pending = createTenant("pending");
    admin.update(
        "UPDATE tenants SET deletion_state = 'PENDING_DELETION', active = FALSE WHERE id = ?",
        pending);

    UUID wExpired = workflow(tenant, "COMPLETED", true, CUTOFF.minusSeconds(3600), false);
    UUID wBoundary = workflow(tenant, "COMPLETED", true, CUTOFF, false);
    UUID wRunning = workflow(tenant, "RUNNING", false, CUTOFF.minus(Duration.ofDays(10)), false);
    UUID wOpenTask = workflow(tenant, "COMPLETED", true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID openTask =
        task(tenant, wOpenTask, "OPEN", null, CUTOFF.minus(Duration.ofDays(2)), false, false);
    UUID closedTaskOfExpired =
        task(
            tenant,
            wExpired,
            "COMPLETED",
            CUTOFF.minus(Duration.ofDays(3)),
            CUTOFF.minus(Duration.ofDays(3)),
            true,
            false);
    UUID sExpired = submission(tenant, null, true, CUTOFF.minusSeconds(3600), false);
    UUID sBoundary = submission(tenant, null, true, CUTOFF, false);
    UUID sNotDeleted = submission(tenant, null, false, CUTOFF.minusSeconds(3600), false);
    UUID sActiveWorkflow = submission(tenant, wRunning, true, CUTOFF.minusSeconds(3600), false);
    UUID closedTask =
        task(
            tenant,
            null,
            "APPROVED",
            CUTOFF.minus(Duration.ofDays(1)),
            CUTOFF.minus(Duration.ofDays(1)),
            true,
            false);
    UUID boundaryTask = task(tenant, null, "CANCELLED", CUTOFF, CUTOFF, false, false);
    UUID openOldTask =
        task(tenant, null, "ASSIGNED", null, CUTOFF.minus(Duration.ofDays(10)), false, false);
    UUID commentClosed = comment(tenant, closedTask, true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID commentOpen = comment(tenant, openOldTask, true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID attachmentClosed =
        attachment(tenant, closedTask, true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID attachmentOpen =
        attachment(tenant, openOldTask, true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID otherTask =
        task(
            other,
            null,
            "COMPLETED",
            CUTOFF.minus(Duration.ofDays(2)),
            CUTOFF.minus(Duration.ofDays(2)),
            true,
            false);
    UUID pendingTask =
        task(
            pending,
            null,
            "COMPLETED",
            CUTOFF.minus(Duration.ofDays(2)),
            CUTOFF.minus(Duration.ofDays(2)),
            true,
            false);

    RetentionPurgeRepository purge = new RetentionPurgeRepository(admin);
    RetentionDryRun dryRun = policyService().dryRun(tenant, tenant, "TENANT_ADMIN");
    Map<RetentionDataClass, Integer> previews = new java.util.EnumMap<>(RetentionDataClass.class);
    dryRun.classes().forEach(preview -> previews.put(preview.dataClass(), preview.eligibleCount()));
    assertThat(previews)
        .containsEntry(RetentionDataClass.WORKFLOW_INSTANCE, 1)
        .containsEntry(RetentionDataClass.FORM_SUBMISSION, 1)
        .containsEntry(RetentionDataClass.TASK, 2)
        .containsEntry(RetentionDataClass.TASK_COMMENT, 1)
        .containsEntry(RetentionDataClass.ATTACHMENT, 1)
        .containsEntry(RetentionDataClass.EXECUTION_LOG, 0);
    List<RetentionDataClass> scheduled =
        List.of(
            RetentionDataClass.WORKFLOW_INSTANCE,
            RetentionDataClass.FORM_SUBMISSION,
            RetentionDataClass.TASK,
            RetentionDataClass.TASK_COMMENT,
            RetentionDataClass.ATTACHMENT);
    for (RetentionDataClass dataClass : scheduled) {
      assertThat(purge.countEligible(dataClass, tenant, CUTOFF))
          .as(dataClass.name())
          .isEqualTo(previews.get(dataClass));
    }

    JsonlRetentionArchiver archiver = new JsonlRetentionArchiver(archiveDir.toString());
    RetentionBatchPurger purger = new RetentionBatchPurger(purge, archiver, noTransaction());
    int deleted = 0;
    int archived = 0;
    for (RetentionDataClass dataClass : scheduled) {
      while (true) {
        RetentionBatchPurger.BatchOutcome outcome =
            purger.purgeBatch(tenant, dataClass, CUTOFF, 2, true);
        if (outcome.claimed() == 0) {
          break;
        }
        deleted += outcome.deleted();
        archived += outcome.archived();
      }
    }

    assertThat(deleted).isEqualTo(6);
    assertThat(archived).isEqualTo(6);
    assertThat(exists("workflow_instances", wExpired)).isFalse();
    assertThat(exists("workflow_instances", wBoundary)).isTrue();
    assertThat(exists("workflow_instances", wRunning)).isTrue();
    assertThat(exists("workflow_instances", wOpenTask)).isTrue();
    assertThat(exists("tasks", closedTaskOfExpired)).isFalse();
    assertThat(exists("tasks", openTask)).isTrue();
    assertThat(exists("form_submissions", sExpired)).isFalse();
    assertThat(exists("form_submissions", sBoundary)).isTrue();
    assertThat(exists("form_submissions", sNotDeleted)).isTrue();
    assertThat(exists("form_submissions", sActiveWorkflow)).isTrue();
    assertThat(exists("tasks", closedTask)).isFalse();
    assertThat(exists("tasks", boundaryTask)).isTrue();
    assertThat(exists("tasks", openOldTask)).isTrue();
    assertThat(exists("task_comments", commentClosed)).isFalse();
    assertThat(exists("task_comments", commentOpen)).isTrue();
    assertThat(exists("task_attachments", attachmentClosed)).isFalse();
    assertThat(exists("task_attachments", attachmentOpen)).isTrue();
    assertThat(exists("tasks", otherTask)).isTrue();
    assertThat(exists("tasks", pendingTask)).isTrue();
    for (RetentionDataClass dataClass : scheduled) {
      assertThat(purge.countEligible(dataClass, tenant, CUTOFF)).as(dataClass.name()).isZero();
    }

    Path tenantDir = archiveDir.resolve(tenant.toString());
    assertThat(Files.readAllLines(tenantDir.resolve("workflow_instance.jsonl"))).hasSize(1);
    assertThat(Files.readString(tenantDir.resolve("workflow_instance.jsonl")))
        .contains(wExpired.toString());
    assertThat(Files.readAllLines(tenantDir.resolve("task.jsonl"))).hasSize(2);
    assertThat(Files.readString(tenantDir.resolve("task.jsonl"))).contains(closedTask.toString());
    assertThat(Files.readAllLines(tenantDir.resolve("form_submission.jsonl"))).hasSize(1);
    assertThat(Files.readAllLines(tenantDir.resolve("task_comment.jsonl"))).hasSize(1);
    assertThat(Files.readAllLines(tenantDir.resolve("attachment.jsonl"))).hasSize(1);
    assertThat(archiveDir.resolve(other.toString())).doesNotExist();
  }

  @Test
  void keepsHeldRowsUntilTheHoldIsRemoved() {
    UUID tenant = createTenant("hold");
    UUID heldTask =
        task(
            tenant,
            null,
            "COMPLETED",
            CUTOFF.minus(Duration.ofDays(1)),
            CUTOFF.minus(Duration.ofDays(1)),
            false,
            true);
    UUID heldWorkflow = workflow(tenant, "COMPLETED", true, CUTOFF.minus(Duration.ofDays(1)), true);
    JsonlRetentionArchiver archiver = new JsonlRetentionArchiver(archiveDir.toString());
    WorkflowDataRetentionScheduler scheduler = scheduler(archiver);

    RetentionDryRun before = policyService().dryRun(tenant, tenant, "TENANT_ADMIN");
    assertThat(before.classes())
        .filteredOn(preview -> preview.dataClass() == RetentionDataClass.TASK)
        .singleElement()
        .satisfies(preview -> assertThat(preview.eligibleCount()).isZero());
    assertThat(scheduler.purgeExpired().deleted()).isZero();
    assertThat(exists("tasks", heldTask)).isTrue();
    assertThat(exists("workflow_instances", heldWorkflow)).isTrue();

    admin.update("UPDATE tasks SET retention_hold = FALSE WHERE id = ?", heldTask);
    admin.update("UPDATE workflow_instances SET retention_hold = FALSE WHERE id = ?", heldWorkflow);
    WorkflowDataRetentionScheduler.PurgeResult after = scheduler.purgeExpired();

    assertThat(after.deleted()).isEqualTo(2);
    assertThat(exists("tasks", heldTask)).isFalse();
    assertThat(exists("workflow_instances", heldWorkflow)).isFalse();
  }
}
