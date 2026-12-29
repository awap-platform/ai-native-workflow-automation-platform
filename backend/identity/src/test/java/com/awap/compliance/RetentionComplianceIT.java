package com.awap.compliance;

import static com.awap.compliance.ComplianceTestSupport.count;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.awap.engine.application.RetentionTransaction;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.application.RetentionArchiver;
import com.awap.retention.application.RetentionBatchPurger;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.application.WorkflowDataRetentionScheduler;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * KVKK/GDPR retention compliance matrix on real PostgreSQL (issue 658): expired rows are purged in
 * bounded batches, rows inside the active window and exactly at the fixed-clock cutoff are kept,
 * active workflows/open tasks and legal-hold rows are untouched, and deleting tenants are left to
 * the tenant purge worker.
 */
@Testcontainers(disabledWithoutDocker = true)
class RetentionComplianceIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final Instant CUTOFF = NOW.minus(Duration.ofDays(365));

  private static JdbcTemplate admin;

  private static final class RecordingArchiver implements RetentionArchiver {
    private final List<RetentionDataClass> classes = new ArrayList<>();
    private int rows;

    @Override
    public void archive(
        UUID tenantId, RetentionDataClass dataClass, List<RetentionRecord> records) {
      classes.add(dataClass);
      rows += records.size();
    }
  }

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

  private static WorkflowDataRetentionScheduler scheduler(RetentionArchiver archiver) {
    RetentionPurgeRepository repository = new RetentionPurgeRepository(admin);
    RetentionPolicyService policies =
        new RetentionPolicyService(
            new RetentionPolicyRepository(admin),
            repository,
            mock(OrganizationAuditEventRepository.class),
            Clock.fixed(NOW, ZoneOffset.UTC));
    RetentionBatchPurger purger =
        new RetentionBatchPurger(repository, archiver, directTransaction());
    return new WorkflowDataRetentionScheduler(
        repository,
        purger,
        policies,
        true,
        10,
        true,
        Duration.ZERO,
        Clock.fixed(NOW, ZoneOffset.UTC),
        new SimpleMeterRegistry());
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
    return count(admin, table, "id = ?", id) > 0;
  }

  @Test
  void purgesExpiredRowsAndKeepsRowsInsideTheActiveWindowAndAtTheFixedBoundary() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "retention-boundary", NOW);
    UUID wExpired = workflow(tenant, "COMPLETED", true, CUTOFF.minusSeconds(1), false);
    UUID wBoundary = workflow(tenant, "COMPLETED", true, CUTOFF, false);
    UUID wInside = workflow(tenant, "COMPLETED", true, CUTOFF.plusSeconds(1), false);
    UUID sExpired = submission(tenant, null, true, CUTOFF.minusSeconds(1), false);
    UUID sBoundary = submission(tenant, null, true, CUTOFF, false);
    UUID sNotDeleted = submission(tenant, null, false, CUTOFF.minusSeconds(3600), false);
    UUID closedTask = task(tenant, wBoundary, "COMPLETED", CUTOFF, CUTOFF, true, false);
    UUID tExpired =
        task(tenant, wBoundary, "COMPLETED", CUTOFF.minusSeconds(1), CUTOFF, true, false);
    UUID tBoundary = task(tenant, wBoundary, "COMPLETED", CUTOFF, CUTOFF, true, false);
    UUID tOpen =
        task(tenant, wBoundary, "OPEN", null, CUTOFF.minus(Duration.ofDays(2)), false, false);
    UUID cExpired = comment(tenant, closedTask, true, CUTOFF.minusSeconds(1), false);
    UUID cBoundary = comment(tenant, closedTask, true, CUTOFF, false);
    UUID cOpenParent = comment(tenant, tOpen, true, CUTOFF.minus(Duration.ofDays(2)), false);
    UUID aExpired = attachment(tenant, closedTask, true, CUTOFF.minusSeconds(1), false);
    UUID aBoundary = attachment(tenant, closedTask, true, CUTOFF, false);
    UUID aOpenParent = attachment(tenant, tOpen, true, CUTOFF.minus(Duration.ofDays(2)), false);
    RecordingArchiver archiver = new RecordingArchiver();

    WorkflowDataRetentionScheduler.PurgeResult result = scheduler(archiver).purgeExpired();

    assertThat(result.deleted()).isEqualTo(5);
    assertThat(result.archived()).isEqualTo(5);
    assertThat(result.archiveFailures()).isZero();
    assertThat(archiver.rows).isEqualTo(5);
    assertThat(archiver.classes)
        .containsExactlyInAnyOrder(
            RetentionDataClass.WORKFLOW_INSTANCE,
            RetentionDataClass.FORM_SUBMISSION,
            RetentionDataClass.TASK,
            RetentionDataClass.TASK_COMMENT,
            RetentionDataClass.ATTACHMENT);
    assertThat(exists("workflow_instances", wExpired)).isFalse();
    assertThat(exists("form_submissions", sExpired)).isFalse();
    assertThat(exists("tasks", tExpired)).isFalse();
    assertThat(exists("task_comments", cExpired)).isFalse();
    assertThat(exists("task_attachments", aExpired)).isFalse();

    // Inside the window, exactly at the fixed-clock cutoff, not soft deleted or held open tasks.
    assertThat(exists("workflow_instances", wBoundary)).isTrue();
    assertThat(exists("workflow_instances", wInside)).isTrue();
    assertThat(exists("form_submissions", sBoundary)).isTrue();
    assertThat(exists("form_submissions", sNotDeleted)).isTrue();
    assertThat(exists("tasks", tBoundary)).isTrue();
    assertThat(exists("tasks", tOpen)).isTrue();
    assertThat(exists("task_comments", cBoundary)).isTrue();
    assertThat(exists("task_comments", cOpenParent)).isTrue();
    assertThat(exists("task_attachments", aBoundary)).isTrue();
    assertThat(exists("task_attachments", aOpenParent)).isTrue();
  }

  @Test
  void leavesActiveWorkflowsLegalHoldRowsOtherTenantsAndDeletingTenantsUntouched() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "retention-protected", NOW);
    UUID other = ComplianceTestSupport.createTenant(admin, "retention-other", NOW);
    UUID deleting = ComplianceTestSupport.createTenant(admin, "retention-deleting", NOW);
    admin.update(
        "UPDATE tenants SET deletion_state = 'PENDING_DELETION', active = FALSE WHERE id = ?",
        deleting);
    Instant expired = CUTOFF.minus(Duration.ofDays(5));
    UUID runningWorkflow = workflow(tenant, "RUNNING", false, expired, false);
    UUID workflowWithOpenTask = workflow(tenant, "COMPLETED", true, expired, false);
    UUID openTask = task(tenant, workflowWithOpenTask, "ASSIGNED", null, expired, false, false);
    UUID heldWorkflow = workflow(tenant, "COMPLETED", true, expired, true);
    UUID heldTask = task(tenant, heldWorkflow, "COMPLETED", expired, expired, true, true);
    UUID heldSubmission = submission(tenant, null, true, expired, true);
    UUID heldComment = comment(tenant, heldTask, true, expired, true);
    UUID heldAttachment = attachment(tenant, heldTask, true, expired, true);
    UUID activeWorkflowSubmission = submission(tenant, runningWorkflow, true, expired, false);
    UUID otherWorkflow = workflow(other, "COMPLETED", true, expired, false);
    UUID deletingWorkflow = workflow(deleting, "COMPLETED", true, expired, false);
    RecordingArchiver archiver = new RecordingArchiver();

    WorkflowDataRetentionScheduler.PurgeResult result = scheduler(archiver).purgeExpired();

    assertThat(result.archiveFailures()).isZero();
    assertThat(result.deleted()).isEqualTo(1);
    assertThat(result.archived()).isEqualTo(1);
    assertThat(archiver.rows).isEqualTo(1);
    assertThat(exists("workflow_instances", runningWorkflow)).isTrue();
    assertThat(exists("workflow_instances", workflowWithOpenTask)).isTrue();
    assertThat(exists("tasks", openTask)).isTrue();
    assertThat(exists("form_submissions", activeWorkflowSubmission)).isTrue();
    assertThat(exists("workflow_instances", heldWorkflow)).isTrue();
    assertThat(exists("tasks", heldTask)).isTrue();
    assertThat(exists("form_submissions", heldSubmission)).isTrue();
    assertThat(exists("task_comments", heldComment)).isTrue();
    assertThat(exists("task_attachments", heldAttachment)).isTrue();
    assertThat(exists("workflow_instances", otherWorkflow)).isFalse();
    assertThat(exists("workflow_instances", deletingWorkflow)).isTrue();
  }
}
