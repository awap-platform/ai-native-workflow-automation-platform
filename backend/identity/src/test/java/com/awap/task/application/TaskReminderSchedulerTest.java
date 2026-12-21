package com.awap.task.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSlaSource;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskReminderMarkerStore;
import com.awap.task.infrastructure.TaskRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/** Scheduler branches for durable task SLA reminders (issue 626). */
class TaskReminderSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-06-01T09:46:00Z");
  private static final Instant DEADLINE = Instant.parse("2026-06-01T10:00:00Z");

  private final TaskRepository taskRepository = mock(TaskRepository.class);
  private final TaskReminderMarkerStore markerStore = mock(TaskReminderMarkerStore.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final WorkflowInstanceRepository workflowInstances =
      mock(WorkflowInstanceRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final UUID tenantId = UUID.randomUUID();

  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private TaskReminderScheduler scheduler() {
    return scheduler(clock);
  }

  private TaskReminderScheduler scheduler(Clock source) {
    return new TaskReminderScheduler(
        taskRepository, markerStore, outbox, workflowInstances, registry, events, source);
  }

  private Task task() {
    Task task =
        new Task(
            tenantId,
            null,
            null,
            "Review invoice",
            null,
            UUID.randomUUID(),
            TaskType.GENERIC,
            DEADLINE,
            TaskSlaSource.TASK,
            60);
    task.scheduleReminders(List.of(5, 15));
    return task;
  }

  private void claimReturns(Task... tasks) {
    when(taskRepository.claimDueReminders(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of(tasks));
  }

  @BeforeEach
  void openStatusesAreClaimed() {
    claimReturns();
  }

  @Test
  void publishesOneReminderWhenTheInstantPassesAndAdvancesTheNextOne() {
    Task task = task();
    claimReturns(task);
    when(markerStore.sentOffsets(task.getId())).thenReturn(Set.of());
    when(markerStore.markSent(tenantId, task.getId(), 15, NOW)).thenReturn(true);

    scheduler().sendDueReminders();

    ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
    verify(outbox)
        .publish(
            eq(tenantId), eq("TASK"), eq(task.getId()), eq("TASK_REMINDER"), payload.capture());
    TaskLifecycleEvent event = (TaskLifecycleEvent) payload.getValue();
    assertThat(event.eventType()).isEqualTo("TASK_REMINDER");
    assertThat(event.title()).isEqualTo("Review invoice");
    assertThat(event.businessKeySuffix()).isEqualTo("offset:15");
    assertThat(event.deadlineAt()).isEqualTo(DEADLINE);
    assertThat(event.slaSource()).isEqualTo("TASK");
    assertThat(event.assigneeId()).isEqualTo(task.getAssigneeId());

    // The durable marker is written in the same call sequence as the outbox publish.
    verify(markerStore).markSent(tenantId, task.getId(), 15, NOW);
    assertThat(task.getSlaReminderDueAt()).isEqualTo(Instant.parse("2026-06-01T09:55:00Z"));
    assertThat(registry.find("awap.task.reminder.sent").tag("source", "TASK").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void secondTickSendsTheRemainingOffsetAndThenStops() {
    Task task = task();
    claimReturns(task);
    Set<Integer> sent = new LinkedHashSet<>();
    when(markerStore.sentOffsets(task.getId())).thenAnswer(inv -> Set.copyOf(sent));
    when(markerStore.markSent(any(), any(), anyInt(), any()))
        .thenAnswer(
            inv -> {
              Integer offset = inv.getArgument(2);
              if (sent.contains(offset)) {
                return false;
              }
              sent.add(offset);
              return true;
            });

    scheduler(clock).sendDueReminders();
    assertThat(task.getSlaReminderDueAt()).isEqualTo(Instant.parse("2026-06-01T09:55:00Z"));

    Clock later = Clock.fixed(Instant.parse("2026-06-01T09:56:00Z"), ZoneOffset.UTC);
    scheduler(later).sendDueReminders();
    assertThat(task.getSlaReminderDueAt()).isNull();
    verify(outbox, times(2))
        .publish(eq(tenantId), eq("TASK"), eq(task.getId()), eq("TASK_REMINDER"), any());
  }

  @Test
  void skipsATerminalTaskWithoutPublishing() {
    Task completed = task();
    completed.assign(UUID.randomUUID());
    completed.complete();
    Task rejected = task();
    rejected.assign(UUID.randomUUID());
    rejected.reject("no");
    Task cancelled = task();
    cancelled.cancel();
    Task approved = task();
    approved.assign(UUID.randomUUID());
    approved.approve("ok");
    claimReturns(completed, rejected, cancelled, approved);

    scheduler().sendDueReminders();

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry.find("awap.task.reminder.skipped").tag("reason", "terminal").counter().count())
        .isEqualTo(4.0);
  }

  @Test
  void skipsAPausedWorkflowTask() {
    UUID instanceId = UUID.randomUUID();
    Task task =
        new Task(
            tenantId,
            instanceId,
            null,
            "Review invoice",
            null,
            UUID.randomUUID(),
            TaskType.GENERIC,
            DEADLINE,
            TaskSlaSource.TASK,
            60);
    task.scheduleReminders(List.of(5, 15));
    claimReturns(task);
    when(workflowInstances.findByIdAndTenantIdAndDeletedFalse(instanceId, tenantId))
        .thenReturn(
            Optional.of(
                new WorkflowInstance(
                    tenantId, UUID.randomUUID(), 1, WorkflowState.PAUSED, null, "{}")));

    scheduler().sendDueReminders();

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    verify(markerStore, never()).markSent(any(), any(), anyInt(), any());
    assertThat(
            registry.find("awap.task.reminder.skipped").tag("reason", "paused").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void doesNotPublishAgainWhenTheMarkerAlreadyExists() {
    Task task = task();
    claimReturns(task);
    when(markerStore.sentOffsets(task.getId())).thenReturn(Set.of());
    when(markerStore.markSent(tenantId, task.getId(), 15, NOW)).thenReturn(false);

    scheduler().sendDueReminders();

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(task.getSlaReminderDueAt()).isEqualTo(Instant.parse("2026-06-01T09:45:00Z"));
    assertThat(
            registry
                .find("awap.task.reminder.skipped")
                .tag("reason", "duplicate")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void publishesNothingWhenTheReminderInstantIsInTheFuture() {
    Task task = task();
    claimReturns(task);
    Clock early = Clock.fixed(Instant.parse("2026-06-01T09:00:00Z"), ZoneOffset.UTC);

    scheduler(early).sendDueReminders();

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry.find("awap.task.reminder.skipped").tag("reason", "not_due").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void twoConcurrentSchedulerInstancesDoNotDoubleSend() {
    Task first = task();
    Task second = task();
    when(taskRepository.claimDueReminders(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of(first))
        .thenReturn(List.of(second));
    when(markerStore.sentOffsets(any())).thenReturn(Set.of());
    when(markerStore.markSent(tenantId, first.getId(), 15, NOW)).thenReturn(true);
    when(markerStore.markSent(tenantId, second.getId(), 15, NOW)).thenReturn(false);

    scheduler().sendDueReminders();
    scheduler().sendDueReminders();

    verify(outbox, times(1))
        .publish(eq(tenantId), eq("TASK"), eq(first.getId()), eq("TASK_REMINDER"), any());
    verify(outbox, never())
        .publish(eq(tenantId), eq("TASK"), eq(second.getId()), eq("TASK_REMINDER"), any());
    assertThat(
            registry
                .find("awap.task.reminder.skipped")
                .tag("reason", "duplicate")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void countsAndRethrowsAPublishFailure() {
    Task task = task();
    claimReturns(task);
    when(markerStore.sentOffsets(task.getId())).thenReturn(Set.of());
    when(markerStore.markSent(tenantId, task.getId(), 15, NOW)).thenReturn(true);
    org.mockito.Mockito.doThrow(new IllegalStateException("outbox down"))
        .when(outbox)
        .publish(any(), any(), any(), any(), any());

    assertThatThrownBy(() -> scheduler().sendDueReminders())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("outbox down");
    assertThat(registry.find("awap.task.reminder.failed").tag("source", "TASK").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void taskWithoutReminderOffsetsIsSkipped() {
    Task task =
        new Task(
            tenantId,
            null,
            null,
            "No reminders",
            null,
            null,
            TaskType.GENERIC,
            DEADLINE,
            TaskSlaSource.TASK,
            60);
    claimReturns(task);

    scheduler().sendDueReminders();

    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry.find("awap.task.reminder.skipped").tag("reason", "not_due").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void springConstructorUsesTheSystemClockAndEmptyClaimsAreANoOp() {
    when(taskRepository.claimDueReminders(any(Instant.class), any(), anyInt()))
        .thenReturn(List.of());
    TaskReminderScheduler spring =
        new TaskReminderScheduler(
            taskRepository, markerStore, outbox, workflowInstances, registry, events);

    spring.sendDueReminders();

    verify(taskRepository)
        .claimDueReminders(
            any(Instant.class), eq(List.of("OPEN", "ASSIGNED", "IN_PROGRESS")), eq(50));
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void rejectsInvalidOffsetConfigurationAtStartup() throws Exception {
    // Offsets are validated by the same rule when a definition is saved or a task is created, so
    // an invalid configuration is refused before any task can carry it into the scheduler.
    com.fasterxml.jackson.databind.ObjectMapper mapper =
        new com.fasterxml.jackson.databind.ObjectMapper();
    assertThat(
            com.awap.task.domain.TaskSla.validateReminderOffsetsConfig(
                "TASK", mapper.readTree("{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[0]}")))
        .isNotNull();
    assertThat(
            com.awap.task.domain.TaskSla.validateReminderOffsetsConfig(
                "TASK",
                mapper.readTree("{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[15,5]}")))
        .isNotNull();
    assertThat(com.awap.task.domain.TaskSla.validateReminderOffsets(60, java.util.List.of(5, 5)))
        .isNotNull();
  }

  @Test
  void emitsTheCustomerSlaWarningTriggerWithTheDeadlineId() {
    Task task = task();
    claimReturns(task);
    when(markerStore.sentOffsets(task.getId())).thenReturn(Set.of());
    when(markerStore.markSent(tenantId, task.getId(), 15, NOW)).thenReturn(true);

    scheduler().sendDueReminders();

    ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
    verify(events).publishEvent(published.capture());
    com.awap.engine.application.SlaNotificationEvent event =
        (com.awap.engine.application.SlaNotificationEvent) published.getValue();
    assertThat(event.eventType()).isEqualTo("SLA_WARNING");
    assertThat(event.scope()).isEqualTo("TASK");
    assertThat(event.taskId()).isEqualTo(task.getId());
    assertThat(event.deadlineId())
        .isEqualTo("TASK:" + task.getId() + ":" + task.getEscalateAt().toEpochMilli());
    assertThat(event.offsetSeconds()).isEqualTo(15L * 60L);
    assertThat(event.title()).isEqualTo("Review invoice");
  }
}
