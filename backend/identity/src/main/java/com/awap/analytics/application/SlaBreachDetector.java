package com.awap.analytics.application;

import com.awap.analytics.domain.SlaBreachRecord;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.engine.application.SlaNotificationEvent;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskStatus;
import com.awap.task.infrastructure.TaskRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Detects missed task and process deadlines once each and publishes {@code SLA_BREACHED} analytics
 * events (issue 627).
 *
 * <p>Every tick claims due rows with {@code FOR UPDATE SKIP LOCKED}, re-checks terminal state and
 * paused workflows inside the transaction, inserts the durable breach marker and writes the
 * analytics outbox event in the same transaction, then increments {@code awap.sla.breaches} with
 * bounded {@code source} and {@code severity} tags. The unique {@code (tenant_id, breach_key)}
 * constraint makes a duplicate tick or a re-detected deadline a no-op.
 */
@Service
public class SlaBreachDetector {

  static final String BREACH_METRIC = "awap.sla.breaches";
  static final String UNKNOWN_TAG = "UNKNOWN";
  static final String PROCESS_SOURCE = "PROCESS";

  static final int BATCH_SIZE = 50;
  static final long MAX_PROCESS_WARNING_SECONDS = 604_800L;

  private static final Set<String> KNOWN_SOURCES =
      Set.of("TASK", "APPROVAL", "MANUAL", PROCESS_SOURCE);

  private static final List<String> OPEN_TASK_STATUSES = List.of("OPEN", "ASSIGNED", "IN_PROGRESS");
  private static final List<String> OPEN_INSTANCE_STATES =
      List.of("CREATED", "STARTED", "RUNNING", "WAITING");

  private static final Logger log = LoggerFactory.getLogger(SlaBreachDetector.class);

  private final TaskRepository taskRepository;
  private final WorkflowInstanceRepository workflowInstanceRepository;
  private final SlaBreachRepository breachRepository;
  private final OutboxEventPublisher outboxEventPublisher;
  private final MeterRegistry meterRegistry;
  private final ApplicationEventPublisher applicationEventPublisher;
  private final Clock clock;

  @Autowired
  public SlaBreachDetector(
      TaskRepository taskRepository,
      WorkflowInstanceRepository workflowInstanceRepository,
      SlaBreachRepository breachRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      ApplicationEventPublisher applicationEventPublisher) {
    this(
        taskRepository,
        workflowInstanceRepository,
        breachRepository,
        outboxEventPublisher,
        meterRegistry,
        applicationEventPublisher,
        Clock.systemUTC());
  }

  public SlaBreachDetector(
      TaskRepository taskRepository,
      WorkflowInstanceRepository workflowInstanceRepository,
      SlaBreachRepository breachRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      ApplicationEventPublisher applicationEventPublisher,
      Clock clock) {
    this.taskRepository = taskRepository;
    this.workflowInstanceRepository = workflowInstanceRepository;
    this.breachRepository = breachRepository;
    this.outboxEventPublisher = outboxEventPublisher;
    this.meterRegistry = meterRegistry;
    this.applicationEventPublisher = applicationEventPublisher;
    this.clock = clock;
  }

  @Scheduled(fixedDelayString = "${awap.sla.breach-interval-ms:30000}")
  @Transactional
  public void detectBreaches() {
    Instant now = clock.instant();
    List<Task> tasks = taskRepository.claimBreachedTasks(now, OPEN_TASK_STATUSES, BATCH_SIZE);
    for (Task task : tasks) {
      try {
        processTask(task, now);
      } catch (RuntimeException ex) {
        log.warn("SLA breach detection failed for task {}: {}", task.getId(), ex.getMessage());
        throw ex;
      }
    }
    List<WorkflowInstance> instances =
        workflowInstanceRepository.claimBreachedInstances(now, OPEN_INSTANCE_STATES, BATCH_SIZE);
    for (WorkflowInstance instance : instances) {
      try {
        processInstance(instance, now);
      } catch (RuntimeException ex) {
        log.warn(
            "SLA breach detection failed for workflow instance {}: {}",
            instance.getId(),
            ex.getMessage());
        throw ex;
      }
    }
    List<WorkflowInstance> warnable =
        workflowInstanceRepository.claimWarningInstances(
            now, now.plusSeconds(MAX_PROCESS_WARNING_SECONDS), OPEN_INSTANCE_STATES, BATCH_SIZE);
    for (WorkflowInstance instance : warnable) {
      processWarning(instance, now);
    }
  }

  /** Emits one SLA warning trigger per process deadline when a configured warning offset is due. */
  private void processWarning(WorkflowInstance instance, Instant now) {
    if (instance.getState() == WorkflowState.PAUSED || isTerminal(instance.getState())) {
      return;
    }
    Instant deadline = instance.getSlaDeadlineAt();
    if (deadline == null || !deadline.isAfter(now)) {
      return;
    }
    long dueOffset = -1L;
    for (Long offset : instance.getSlaWarningOffsetsSeconds()) {
      if (offset != null && offset > 0 && !deadline.minusSeconds(offset).isAfter(now)) {
        dueOffset = Math.max(dueOffset, offset);
      }
    }
    if (dueOffset < 0) {
      return;
    }
    applicationEventPublisher.publishEvent(
        new SlaNotificationEvent(
            instance.getTenantId(),
            SlaNotificationEvent.WARNING,
            "PROCESS",
            instance.getId(),
            null,
            instance.getId(),
            PROCESS_SOURCE,
            null,
            deadline,
            "Workflow " + instance.getWorkflowDefinitionId(),
            "PROCESS:" + instance.getId() + ":" + deadline.toEpochMilli(),
            dueOffset));
  }

  private void processTask(Task task, Instant now) {
    if (isTerminal(task.getStatus())) {
      return;
    }
    if (isPaused(task.getWorkflowInstanceId(), task.getTenantId())) {
      return;
    }
    Instant deadline = task.getEscalateAt();
    if (deadline == null || deadline.isAfter(now)) {
      return;
    }
    long overdueMs = Duration.between(deadline, now).toMillis();
    String source =
        normalizeSource(task.getSlaSource() == null ? null : task.getSlaSource().name());
    String severity = severityTag(overdueMs);
    Long targetSeconds =
        task.getSlaTargetMinutes() == null ? null : task.getSlaTargetMinutes() * 60L;
    SlaBreachRecord breach =
        new SlaBreachRecord(
            UUID.randomUUID(),
            task.getTenantId(),
            "TASK:" + task.getId() + ":" + deadline.toEpochMilli(),
            "TASK",
            task.getId(),
            task.getId(),
            task.getWorkflowInstanceId(),
            source,
            severity,
            targetSeconds,
            deadline,
            now,
            overdueMs);
    recordAndPublish(
        breach, "TASK", task.getId(), task.getWorkflowInstanceId(), task.getId(), task.getTitle());
  }

  private void processInstance(WorkflowInstance instance, Instant now) {
    if (instance.getState() == WorkflowState.PAUSED || isTerminal(instance.getState())) {
      return;
    }
    Instant deadline = instance.getSlaDeadlineAt();
    if (deadline == null || deadline.isAfter(now)) {
      return;
    }
    long overdueMs = Duration.between(deadline, now).toMillis();
    SlaBreachRecord breach =
        new SlaBreachRecord(
            UUID.randomUUID(),
            instance.getTenantId(),
            "PROCESS:" + instance.getId() + ":" + deadline.toEpochMilli(),
            "PROCESS",
            instance.getId(),
            null,
            instance.getId(),
            PROCESS_SOURCE,
            severityTag(overdueMs),
            instance.getSlaTargetSeconds(),
            deadline,
            now,
            overdueMs);
    recordAndPublish(
        breach,
        "WORKFLOW",
        instance.getId(),
        instance.getId(),
        null,
        "Workflow " + instance.getWorkflowDefinitionId());
  }

  private void recordAndPublish(
      SlaBreachRecord breach,
      String aggregateType,
      UUID aggregateId,
      UUID workflowInstanceId,
      UUID taskId,
      String title) {
    if (!breachRepository.record(breach)) {
      // Same deadline already recorded: no second row, event or metric.
      return;
    }
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", breach.tenantId().toString());
    payload.put("eventType", "SLA_BREACHED");
    payload.put(
        "workflowInstanceId", workflowInstanceId == null ? null : workflowInstanceId.toString());
    payload.put("taskId", taskId == null ? null : taskId.toString());
    payload.put("durationMs", breach.overdueMs());
    payload.put("source", breach.source());
    payload.put("severity", breach.severity());
    payload.put("scope", breach.scope());
    payload.put("timestamp", breach.detectedAt().toEpochMilli());
    outboxEventPublisher.publish(
        breach.tenantId(), aggregateType, aggregateId, "ANALYTICS_EVENT", payload);
    incrementBreachMetric(breach.tenantId(), breach.source(), breach.severity());
    applicationEventPublisher.publishEvent(
        new SlaNotificationEvent(
            breach.tenantId(),
            SlaNotificationEvent.BREACH,
            breach.scope(),
            breach.subjectId(),
            taskId,
            workflowInstanceId,
            breach.source(),
            breach.severity(),
            breach.deadlineAt(),
            title,
            breach.breachKey(),
            null));
  }

  /** Increments the breach counter with bounded source and severity tags. */
  void incrementBreachMetric(UUID tenantId, String source, String severity) {
    meterRegistry
        .counter(
            BREACH_METRIC,
            "tenant",
            tenantId.toString(),
            "source",
            normalizeSource(source),
            "severity",
            normalizeSeverity(severity))
        .increment();
  }

  static String normalizeSource(String raw) {
    if (raw == null) {
      return UNKNOWN_TAG;
    }
    String upper = raw.trim().toUpperCase();
    return KNOWN_SOURCES.contains(upper) ? upper : UNKNOWN_TAG;
  }

  static String normalizeSeverity(String raw) {
    return SlaBreachSeverity.normalizeTag(raw);
  }

  private static String severityTag(long overdueMs) {
    return SlaBreachSeverity.fromOverdueMs(overdueMs).name();
  }

  private boolean isTerminal(TaskStatus status) {
    return status == TaskStatus.COMPLETED
        || status == TaskStatus.APPROVED
        || status == TaskStatus.REJECTED
        || status == TaskStatus.CANCELLED;
  }

  private boolean isTerminal(WorkflowState state) {
    return state == WorkflowState.COMPLETED
        || state == WorkflowState.FAILED
        || state == WorkflowState.CANCELLED;
  }

  private boolean isPaused(UUID workflowInstanceId, UUID tenantId) {
    if (workflowInstanceId == null) {
      return false;
    }
    return workflowInstanceRepository
        .findByIdAndTenantIdAndDeletedFalse(workflowInstanceId, tenantId)
        .map(instance -> instance.getState() == WorkflowState.PAUSED)
        .orElse(false);
  }
}
