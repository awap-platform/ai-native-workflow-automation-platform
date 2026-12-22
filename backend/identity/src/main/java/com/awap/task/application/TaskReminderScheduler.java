package com.awap.task.application;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskSla;
import com.awap.task.domain.TaskStatus;
import com.awap.task.infrastructure.TaskReminderMarkerStore;
import com.awap.task.infrastructure.TaskRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes durable task SLA reminders before the deadline (issue 626).
 *
 * <p>Every tick claims due rows with {@code FOR UPDATE SKIP LOCKED}, re-checks terminal state and
 * paused workflows, claims the durable {@code (task, offset)} marker and writes the {@code
 * TASK_REMINDER} outbox event in the same transaction, then advances the task's next reminder
 * instant. The marker insert and the outbox write commit or roll back together, so a crash between
 * them cannot double-send or lose the reminder.
 */
@Service
public class TaskReminderScheduler {

  static final String SENT_METRIC = "awap.task.reminder.sent";
  static final String SKIPPED_METRIC = "awap.task.reminder.skipped";
  static final String FAILED_METRIC = "awap.task.reminder.failed";

  static final int BATCH_SIZE = 50;

  private static final List<String> OPEN_STATUSES = List.of("OPEN", "ASSIGNED", "IN_PROGRESS");

  private static final Logger log = LoggerFactory.getLogger(TaskReminderScheduler.class);

  private final TaskRepository taskRepository;
  private final TaskReminderMarkerStore markerStore;
  private final OutboxEventPublisher outboxEventPublisher;
  private final WorkflowInstanceRepository workflowInstanceRepository;
  private final MeterRegistry meterRegistry;
  private final ApplicationEventPublisher applicationEventPublisher;
  private final Clock clock;

  @Autowired
  public TaskReminderScheduler(
      TaskRepository taskRepository,
      TaskReminderMarkerStore markerStore,
      OutboxEventPublisher outboxEventPublisher,
      WorkflowInstanceRepository workflowInstanceRepository,
      MeterRegistry meterRegistry,
      ApplicationEventPublisher applicationEventPublisher) {
    this(
        taskRepository,
        markerStore,
        outboxEventPublisher,
        workflowInstanceRepository,
        meterRegistry,
        applicationEventPublisher,
        Clock.systemUTC());
  }

  public TaskReminderScheduler(
      TaskRepository taskRepository,
      TaskReminderMarkerStore markerStore,
      OutboxEventPublisher outboxEventPublisher,
      WorkflowInstanceRepository workflowInstanceRepository,
      MeterRegistry meterRegistry,
      ApplicationEventPublisher applicationEventPublisher,
      Clock clock) {
    this.taskRepository = taskRepository;
    this.markerStore = markerStore;
    this.outboxEventPublisher = outboxEventPublisher;
    this.workflowInstanceRepository = workflowInstanceRepository;
    this.meterRegistry = meterRegistry;
    this.applicationEventPublisher = applicationEventPublisher;
    this.clock = clock;
  }

  @Scheduled(fixedDelayString = "${awap.task.reminder-interval-ms:30000}")
  @Transactional
  public void sendDueReminders() {
    Instant now = clock.instant();
    List<Task> due = taskRepository.claimDueReminders(now, OPEN_STATUSES, BATCH_SIZE);
    for (Task task : due) {
      try {
        process(task, now);
      } catch (RuntimeException ex) {
        // The marker insert and the outbox write share this transaction; rethrowing rolls both
        // back so a failed tick retries without a lost or duplicated reminder.
        counter(FAILED_METRIC, sourceTag(task)).increment();
        log.warn("Task reminder failed for task {}: {}", task.getId(), ex.getMessage());
        throw ex;
      }
    }
  }

  private void process(Task task, Instant now) {
    if (isTerminal(task)) {
      skip("terminal");
      return;
    }
    if (isPaused(task)) {
      skip("paused");
      return;
    }
    List<Integer> offsets = task.getReminderOffsetsMinutes();
    Set<Integer> sent = markerStore.sentOffsets(task.getId());
    Integer offset = TaskSla.dueOffset(task.getEscalateAt(), offsets, sent, now);
    if (offset == null) {
      skip("not_due");
      return;
    }
    if (!markerStore.markSent(task.getTenantId(), task.getId(), offset, now)) {
      skip("duplicate");
      return;
    }
    publishReminder(task, offset);
    publishCustomerWarning(task, offset);
    Set<Integer> sentAfter = new HashSet<>(sent);
    sentAfter.add(offset);
    task.rescheduleReminder(TaskSla.nextReminderInstant(task.getEscalateAt(), offsets, sentAfter));
    counter(SENT_METRIC, sourceTag(task)).increment();
  }

  /**
   * Emits the customer SLA warning trigger (issue 628). The notification producer deduplicates it
   * per deadline and event type, so several reminder offsets still produce one warning.
   */
  private void publishCustomerWarning(Task task, int offsetMinutes) {
    Instant deadline = task.getEscalateAt();
    String source = task.getSlaSource() == null ? "UNKNOWN" : task.getSlaSource().name();
    applicationEventPublisher.publishEvent(
        new SlaNotificationEvent(
            task.getTenantId(),
            SlaNotificationEvent.WARNING,
            "TASK",
            task.getId(),
            task.getId(),
            task.getWorkflowInstanceId(),
            source,
            null,
            deadline,
            task.getTitle(),
            "TASK:" + task.getId() + ":" + deadline.toEpochMilli(),
            offsetMinutes * 60L));
  }

  private void publishReminder(Task task, int offsetMinutes) {
    outboxEventPublisher.publish(
        task.getTenantId(),
        "TASK",
        task.getId(),
        "TASK_REMINDER",
        new TaskLifecycleEvent(
            task.getTenantId(),
            task.getId(),
            "TASK_REMINDER",
            task.getTitle(),
            task.getAssigneeId(),
            task.getCreatedBy(),
            null,
            task.getWorkflowInstanceId(),
            task.getSlaSource() == null ? null : task.getSlaSource().name(),
            "offset:" + offsetMinutes,
            task.getEscalateAt()));
  }

  private boolean isTerminal(Task task) {
    TaskStatus status = task.getStatus();
    return status == TaskStatus.COMPLETED
        || status == TaskStatus.APPROVED
        || status == TaskStatus.REJECTED
        || status == TaskStatus.CANCELLED;
  }

  private boolean isPaused(Task task) {
    if (task.getWorkflowInstanceId() == null) {
      return false;
    }
    return workflowInstanceRepository
        .findByIdAndTenantIdAndDeletedFalse(task.getWorkflowInstanceId(), task.getTenantId())
        .map(instance -> instance.getState() == WorkflowState.PAUSED)
        .orElse(false);
  }

  private void skip(String reason) {
    meterRegistry.counter(SKIPPED_METRIC, "reason", reason).increment();
  }

  private static String sourceTag(Task task) {
    return task.getSlaSource() == null ? "UNKNOWN" : task.getSlaSource().name();
  }

  private Counter counter(String name, String source) {
    return meterRegistry.counter(name, "source", source);
  }
}
