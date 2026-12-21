package com.awap.task.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.infrastructure.TaskRepository;
import com.awap.task.interfaces.dto.TaskAssignRequest;
import com.awap.task.interfaces.dto.TaskMapperImpl;
import com.awap.task.interfaces.dto.TaskRequest;
import com.awap.task.interfaces.dto.TaskResponse;
import com.awap.usage.application.UsageMeteringService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** Task-level SLA creation, precedence, reassignment and manual escalation (issue 625). */
class TaskServiceSlaTest {

  private final TaskRepository taskRepository = mock(TaskRepository.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final TaskService service =
      new TaskService(
          taskRepository,
          outbox,
          new SimpleMeterRegistry(),
          new TaskMapperImpl(),
          mock(UsageMeteringService.class));
  private final UUID tenantId = UUID.randomUUID();

  private Task captureSaved() {
    ArgumentCaptor<Task> captor = ArgumentCaptor.forClass(Task.class);
    verify(taskRepository).save(captor.capture());
    return captor.getValue();
  }

  @Test
  void createSetsEscalateAtSourceAndTargetForATaskSla() {
    Instant before = Instant.now();
    TaskResponse response =
        service.create(tenantId, new TaskRequest("Review", null, null, null, null, 30));
    Instant after = Instant.now();

    Task saved = captureSaved();
    assertThat(saved.getSlaSource()).isEqualTo(TaskSlaSource.TASK);
    assertThat(saved.getSlaTargetMinutes()).isEqualTo(30);
    assertThat(saved.getEscalateAt()).isBetween(before.plusSeconds(1800), after.plusSeconds(1800));
    assertThat(response.slaSource()).isEqualTo("TASK");
    assertThat(response.slaTargetMinutes()).isEqualTo(30);
    assertThat(response.escalateAt()).isEqualTo(saved.getEscalateAt());
  }

  @Test
  void createLeavesTheDeadlineNullWithoutATaskSla() {
    TaskResponse response =
        service.create(tenantId, new TaskRequest("Plain", null, null, null, null));

    Task saved = captureSaved();
    assertThat(saved.getEscalateAt()).isNull();
    assertThat(saved.getSlaSource()).isNull();
    assertThat(saved.getSlaTargetMinutes()).isNull();
    assertThat(response.escalateAt()).isNull();
  }

  @Test
  void createRejectsZeroNegativeAndOverLimitTaskSlas() {
    for (int minutes : List.of(0, -10, 10_081)) {
      assertThatThrownBy(
              () ->
                  service.create(tenantId, new TaskRequest("Bad", null, null, null, null, minutes)))
          .isInstanceOfSatisfying(
              AwapException.class,
              ex -> {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.getMessage()).contains("taskSlaMinutes");
              });
    }
  }

  @Test
  void createApprovalForNodeKeepsTheApprovalSlaPrecedenceAndTarget() {
    Instant approvalDeadline = Instant.parse("2026-06-01T09:00:00Z");
    ApprovalTaskRequest request =
        new ApprovalTaskRequest(
            "Approve",
            null,
            UUID.randomUUID(),
            null,
            null,
            List.of("role:TENANT_ADMIN"),
            approvalDeadline,
            60);
    assertThat(request.source()).isEqualTo(TaskSlaSource.APPROVAL);
    TaskResponse response = service.createApprovalForNode(tenantId, request);

    Task saved = captureSaved();
    assertThat(saved.getEscalateAt()).isEqualTo(approvalDeadline);
    assertThat(saved.getSlaSource()).isEqualTo(TaskSlaSource.APPROVAL);
    assertThat(saved.getSlaTargetMinutes()).isEqualTo(60);
    assertThat(response.slaSource()).isEqualTo("APPROVAL");
    assertThat(response.slaTargetMinutes()).isEqualTo(60);
  }

  @Test
  void createApprovalForNodeRejectsAnOutOfRangeTarget() {
    assertThatThrownBy(
            () ->
                service.createApprovalForNode(
                    tenantId,
                    new ApprovalTaskRequest(
                        "Approve",
                        null,
                        UUID.randomUUID(),
                        null,
                        null,
                        List.of("approver"),
                        Instant.parse("2026-06-01T09:00:00Z"),
                        10_081)))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void reassignmentPreservesTheDeadlineAndSourceBeforeAndAfterTheDeadline() {
    Task task =
        new Task(
            tenantId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "Review",
            null,
            UUID.randomUUID(),
            com.awap.task.domain.TaskType.GENERIC,
            Instant.parse("2026-06-01T09:00:00Z"),
            TaskSlaSource.TASK,
            30);
    when(taskRepository.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));

    service.reassign(
        tenantId,
        task.getId(),
        new TaskAssignRequest(UUID.randomUUID()),
        UUID.randomUUID(),
        "TENANT_ADMIN");
    assertThat(task.getEscalateAt()).isEqualTo(Instant.parse("2026-06-01T09:00:00Z"));
    assertThat(task.getSlaSource()).isEqualTo(TaskSlaSource.TASK);
    assertThat(task.getSlaTargetMinutes()).isEqualTo(30);

    service.reassign(
        tenantId,
        task.getId(),
        new TaskAssignRequest(UUID.randomUUID()),
        UUID.randomUUID(),
        "TENANT_ADMIN");
    assertThat(task.getEscalateAt()).isEqualTo(Instant.parse("2026-06-01T09:00:00Z"));
    assertThat(task.getSlaSource()).isEqualTo(TaskSlaSource.TASK);
  }

  @Test
  void manualEscalationRestartsWithAManualSource() {
    Task task =
        new Task(
            tenantId,
            null,
            null,
            "Review",
            null,
            UUID.randomUUID(),
            com.awap.task.domain.TaskType.GENERIC,
            Instant.parse("2026-06-01T09:00:00Z"),
            TaskSlaSource.TASK,
            30);
    when(taskRepository.findByIdAndTenantIdAndDeletedFalse(task.getId(), tenantId))
        .thenReturn(Optional.of(task));

    Instant before = Instant.now();
    TaskResponse response =
        service.escalate(
            tenantId,
            task.getId(),
            new TaskAssignRequest(UUID.randomUUID()),
            UUID.randomUUID(),
            "TENANT_ADMIN");
    Instant after = Instant.now();

    assertThat(task.getSlaSource()).isEqualTo(TaskSlaSource.MANUAL);
    assertThat(task.getSlaTargetMinutes()).isEqualTo(60);
    assertThat(task.getEscalateAt()).isBetween(before.plusSeconds(3600), after.plusSeconds(3600));
    assertThat(response.slaSource()).isEqualTo("MANUAL");
    assertThat(response.slaTargetMinutes()).isEqualTo(60);
    assertThat(task.isEscalated()).isTrue();
  }

  @Test
  void lifecycleEventCarriesTheSlaSource() {
    service.create(tenantId, new TaskRequest("Review", null, null, null, UUID.randomUUID(), 30));

    ArgumentCaptor<TaskLifecycleEvent> captor = ArgumentCaptor.forClass(TaskLifecycleEvent.class);
    verify(outbox).publish(eq(tenantId), eq("TASK"), any(), eq("TASK_ASSIGNED"), captor.capture());
    assertThat(captor.getValue().slaSource()).isEqualTo("TASK");
  }

  @Test
  void createSchedulesRemindersFromTheOffsets() {
    Instant before = Instant.now();
    service.create(tenantId, new TaskRequest("Review", null, null, null, null, 60, List.of(5, 15)));

    Task saved = captureSaved();
    assertThat(saved.getReminderOffsetsMinutes()).containsExactly(5, 15);
    assertThat(saved.getSlaReminderDueAt())
        .isBetween(before.plusSeconds(2700), Instant.now().plusSeconds(2700));
    assertThat(saved.getSlaReminderDueAt()).isEqualTo(saved.getEscalateAt().minusSeconds(15 * 60L));
  }

  @Test
  void createWithoutReminderOffsetsLeavesNoPendingReminder() {
    service.create(tenantId, new TaskRequest("Review", null, null, null, null, 60));

    Task saved = captureSaved();
    assertThat(saved.getReminderOffsetsMinutes()).isEmpty();
    assertThat(saved.getSlaReminderDueAt()).isNull();
  }

  @Test
  void createRejectsInvalidReminderOffsets() {
    for (List<Integer> offsets :
        List.of(List.of(0), List.of(60), List.of(15, 5), List.of(1, 2, 3, 4, 5, 6))) {
      assertThatThrownBy(
              () ->
                  service.create(
                      tenantId, new TaskRequest("Bad", null, null, null, null, 60, offsets)))
          .isInstanceOfSatisfying(
              AwapException.class,
              ex -> {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.getMessage()).contains("reminderOffsetsMinutes");
              });
    }
  }

  @Test
  void reminderOffsetsWithoutATaskSlaAreRejected() {
    assertThatThrownBy(
            () ->
                service.create(
                    tenantId, new TaskRequest("Bad", null, null, null, null, null, List.of(5))))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.getMessage()).contains("require an SLA target"));
  }

  @Test
  void approvalTasksScheduleConfiguredReminders() {
    Instant deadline = Instant.parse("2026-06-01T09:00:00Z");
    service.createApprovalForNode(
        tenantId,
        new ApprovalTaskRequest(
            "Approve",
            null,
            UUID.randomUUID(),
            null,
            null,
            List.of("role:TENANT_ADMIN"),
            deadline,
            60,
            List.of(10, 20)));

    Task saved = captureSaved();
    assertThat(saved.getReminderOffsetsMinutes()).containsExactly(10, 20);
    assertThat(saved.getSlaReminderDueAt()).isEqualTo(deadline.minusSeconds(20 * 60L));
  }

  @Test
  void approvalTaskRejectsReminderOffsetsWithoutAnApprovalTarget() {
    assertThatThrownBy(
            () ->
                service.createApprovalForNode(
                    tenantId,
                    new ApprovalTaskRequest(
                        "Approve",
                        null,
                        UUID.randomUUID(),
                        null,
                        null,
                        List.of("approver"),
                        Instant.parse("2026-06-01T09:00:00Z"),
                        null,
                        List.of(10))))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.getMessage()).contains("require an SLA target"));
  }

  @Test
  void completingCancellingApprovingOrRejectingClearsPendingReminders() {
    UUID completedAssignee = UUID.randomUUID();
    Task completed =
        new Task(
            tenantId,
            null,
            null,
            "T",
            null,
            completedAssignee,
            com.awap.task.domain.TaskType.GENERIC,
            Instant.parse("2026-06-01T09:00:00Z"),
            TaskSlaSource.TASK,
            60);
    completed.scheduleReminders(List.of(5, 15));
    completed.claim(completedAssignee);
    completed.complete();
    assertThat(completed.getSlaReminderDueAt()).isNull();

    Task cancelled =
        new Task(
            tenantId,
            null,
            null,
            "T",
            null,
            UUID.randomUUID(),
            com.awap.task.domain.TaskType.GENERIC,
            Instant.parse("2026-06-01T09:00:00Z"),
            TaskSlaSource.TASK,
            60);
    cancelled.scheduleReminders(List.of(5));
    cancelled.cancel();
    assertThat(cancelled.getSlaReminderDueAt()).isNull();

    UUID approvedAssignee = UUID.randomUUID();
    Task approved =
        new Task(
            tenantId,
            null,
            null,
            "T",
            null,
            approvedAssignee,
            com.awap.task.domain.TaskType.GENERIC,
            Instant.parse("2026-06-01T09:00:00Z"),
            TaskSlaSource.TASK,
            60);
    approved.scheduleReminders(List.of(5));
    approved.claim(approvedAssignee);
    approved.approve("ok");
    assertThat(approved.getSlaReminderDueAt()).isNull();
  }
}
