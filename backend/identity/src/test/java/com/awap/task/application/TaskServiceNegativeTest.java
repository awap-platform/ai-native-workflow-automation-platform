package com.awap.task.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskAccessPolicy;
import com.awap.task.domain.TaskStatus;
import com.awap.task.infrastructure.TaskRepository;
import com.awap.task.interfaces.dto.TaskAssignRequest;
import com.awap.task.interfaces.dto.TaskMapperImpl;
import com.awap.task.interfaces.dto.TaskResponse;
import com.awap.usage.application.UsageMeteringService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

/** Task negative paths: terminal-state guards and unauthorized decision rights. */
@ExtendWith(MockitoExtension.class)
class TaskServiceNegativeTest {

  @Mock private TaskRepository taskRepository;
  @Mock private OutboxEventPublisher outboxEventPublisher;
  @Mock private MeterRegistry meterRegistry;
  @Mock private UsageMeteringService usageMeteringService;

  private TaskService service;

  @BeforeEach
  void setUp() {
    service =
        new TaskService(
            taskRepository,
            outboxEventPublisher,
            meterRegistry,
            new TaskMapperImpl(),
            usageMeteringService);
  }

  private Task completedTask(UUID tenantId, UUID assigneeId) {
    Task task = new Task(tenantId, null, null, "Review", null, assigneeId);
    task.complete();
    return task;
  }

  private void givenTask(UUID tenantId, UUID id, Task task) {
    when(taskRepository.findByIdAndTenantIdAndDeletedFalse(id, tenantId))
        .thenReturn(Optional.of(task));
  }

  @Test
  void rejectByNonAssigneeEmployeeIsForbidden() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, assignee));

    assertThatThrownBy(() -> service.reject(tenantId, id, other, "EMPLOYEE", "nope"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  @Test
  void approveByNonAssigneeEmployeeIsForbidden() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, assignee));

    assertThatThrownBy(() -> service.approve(tenantId, id, other, "EMPLOYEE", "ok"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  @Test
  void approveOnCompletedTaskIsConflict() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    givenTask(tenantId, id, completedTask(tenantId, actor));

    assertThatThrownBy(() -> service.approve(tenantId, id, actor, "EMPLOYEE", "late"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void reassignOnCompletedTaskIsConflict() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    givenTask(tenantId, id, completedTask(tenantId, actor));

    assertThatThrownBy(
            () ->
                service.reassign(
                    tenantId, id, new TaskAssignRequest(UUID.randomUUID()), actor, "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void claimByWrongUserIsConflict() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, assignee));

    assertThatThrownBy(() -> service.claim(tenantId, id, other))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void escalateOnCompletedTaskIsConflict() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    givenTask(tenantId, id, completedTask(tenantId, actor));

    assertThatThrownBy(
            () ->
                service.escalate(
                    tenantId, id, new TaskAssignRequest(UUID.randomUUID()), actor, "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void assignOnApprovedTaskIsConflict() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    Task task = new Task(tenantId, null, null, "Review", null, assignee);
    task.approve("ok");
    givenTask(tenantId, id, task);

    assertThatThrownBy(
            () ->
                service.assign(
                    tenantId,
                    id,
                    new TaskAssignRequest(UUID.randomUUID()),
                    assignee,
                    "TENANT_ADMIN"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void missingTaskReturnsNotFound() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    when(taskRepository.findByIdAndTenantIdAndDeletedFalse(id, tenantId))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.complete(tenantId, id, UUID.randomUUID(), "EMPLOYEE"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
  }

  @Test
  void completeByNonAssigneeEmployeeIsForbidden() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, assignee));

    assertThatThrownBy(() -> service.complete(tenantId, id, UUID.randomUUID(), "EMPLOYEE"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.TASK_ACCESS_DENIED);
            });
  }

  @Test
  void completeOnAnUnassignedTaskByEmployeeIsForbidden() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, null));

    assertThatThrownBy(() -> service.complete(tenantId, id, UUID.randomUUID(), "OPERATIONS"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(ex.getMessage()).contains("must be claimed");
            });
  }

  @Test
  void assignByNonAssigneeEmployeeIsForbidden() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    givenTask(tenantId, id, new Task(tenantId, null, null, "Review", null, assignee));

    assertThatThrownBy(
            () ->
                service.assign(
                    tenantId,
                    id,
                    new TaskAssignRequest(UUID.randomUUID()),
                    UUID.randomUUID(),
                    "EMPLOYEE"))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  @Test
  void employeeListReturnsTheUnionOfAssignedAndCreatedTasks() {
    UUID tenantId = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    Task assigned = new Task(tenantId, null, null, "Assigned", null, actor);
    Task created = new Task(tenantId, null, null, "Created", null, UUID.randomUUID());
    when(taskRepository.findByTenantIdAndAssigneeIdAndDeletedFalse(tenantId, actor))
        .thenReturn(List.of(assigned));
    when(taskRepository.findByTenantIdAndCreatedByIdAndDeletedFalse(tenantId, actor))
        .thenReturn(List.of(assigned, created));

    List<TaskResponse> tasks = service.list(tenantId, actor, "EMPLOYEE");

    assertThat(tasks)
        .extracting(TaskResponse::id)
        .containsExactlyInAnyOrder(assigned.getId(), created.getId());
  }

  @Test
  void managerListReturnsTheWholeTenant() {
    UUID tenantId = UUID.randomUUID();
    Task first = new Task(tenantId, null, null, "One", null, null);
    Task second = new Task(tenantId, null, null, "Two", null, null);
    when(taskRepository.findByTenantIdAndDeletedFalse(tenantId)).thenReturn(List.of(first, second));

    List<TaskResponse> tasks = service.list(tenantId, UUID.randomUUID(), "MANAGER");

    assertThat(tasks).hasSize(2);
  }

  @Test
  void listWithoutAnActorIsForbiddenForANonManager() {
    UUID tenantId = UUID.randomUUID();

    assertThatThrownBy(() -> service.list(tenantId, null, "EMPLOYEE"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.TASK_ACCESS_DENIED);
            });
  }

  @Test
  void logOnlyModeReturnsTheTenantListAndLogsInsteadOfDenying() {
    UUID tenantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    UUID assignee = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    Task task = new Task(tenantId, null, null, "Review", null, assignee);
    when(taskRepository.findByIdAndTenantIdAndDeletedFalse(id, tenantId))
        .thenReturn(Optional.of(task));
    when(taskRepository.findByTenantIdAndDeletedFalse(tenantId)).thenReturn(List.of(task));
    TaskService logOnly =
        new TaskService(
            taskRepository,
            outboxEventPublisher,
            meterRegistry,
            new TaskMapperImpl(),
            usageMeteringService,
            TaskAccessPolicy.INSTANCE,
            false);

    assertThat(logOnly.list(tenantId, other, "EMPLOYEE")).hasSize(1);
    TaskResponse response = logOnly.complete(tenantId, id, other, "EMPLOYEE");
    assertThat(response.status()).isEqualTo(TaskStatus.COMPLETED.name());
  }
}
