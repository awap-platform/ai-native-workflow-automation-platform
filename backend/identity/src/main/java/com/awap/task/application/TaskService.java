package com.awap.task.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.NodeCompletedEvent;
import com.awap.engine.application.NodeRejectedEvent;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.task.domain.Task;
import com.awap.task.domain.TaskAccessDeniedException;
import com.awap.task.domain.TaskAccessPolicy;
import com.awap.task.domain.TaskSla;
import com.awap.task.domain.TaskType;
import com.awap.task.infrastructure.TaskRepository;
import com.awap.task.interfaces.dto.TaskAssignRequest;
import com.awap.task.interfaces.dto.TaskMapper;
import com.awap.task.interfaces.dto.TaskRequest;
import com.awap.task.interfaces.dto.TaskResponse;
import com.awap.usage.application.UsageMeteringService;
import com.awap.usage.domain.UsageEventKeys;
import com.awap.usage.domain.UsageMetric;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Task lifecycle use cases: create, assign, reassign, claim, decide, complete and escalate. */
@Service
public class TaskService {

  private static final Logger log = LoggerFactory.getLogger(TaskService.class);

  private final TaskRepository taskRepository;
  private final OutboxEventPublisher outboxEventPublisher;
  private final MeterRegistry meterRegistry;
  private final TaskMapper taskMapper;
  private final UsageMeteringService usageMeteringService;
  private final TaskAccessPolicy accessPolicy;
  private final boolean strictAuthorization;

  /**
   * Spring constructor. {@code awap.task.strict-authz} defaults to {@code true}; a deployment may
   * disable it for one release to collect log-only denials before enforcing (ADR-0011).
   */
  @Autowired
  public TaskService(
      TaskRepository taskRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      TaskMapper taskMapper,
      UsageMeteringService usageMeteringService,
      @Value("${awap.task.strict-authz:true}") boolean strictAuthorization) {
    this(
        taskRepository,
        outboxEventPublisher,
        meterRegistry,
        taskMapper,
        usageMeteringService,
        TaskAccessPolicy.INSTANCE,
        strictAuthorization);
  }

  /** Unit-test constructor: strict authorization with the shared domain policy. */
  public TaskService(
      TaskRepository taskRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      TaskMapper taskMapper,
      UsageMeteringService usageMeteringService) {
    this(
        taskRepository,
        outboxEventPublisher,
        meterRegistry,
        taskMapper,
        usageMeteringService,
        TaskAccessPolicy.INSTANCE,
        true);
  }

  TaskService(
      TaskRepository taskRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      TaskMapper taskMapper,
      UsageMeteringService usageMeteringService,
      TaskAccessPolicy accessPolicy,
      boolean strictAuthorization) {
    this.taskRepository = taskRepository;
    this.outboxEventPublisher = outboxEventPublisher;
    this.meterRegistry = meterRegistry;
    this.taskMapper = taskMapper;
    this.usageMeteringService = usageMeteringService;
    this.accessPolicy = accessPolicy;
    this.strictAuthorization = strictAuthorization;
  }

  @Transactional
  public TaskResponse create(UUID tenantId, TaskRequest request) {
    String slaError = TaskSla.validate(request.taskSlaMinutes());
    if (slaError != null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "taskSlaMinutes " + slaError + ".");
    }
    String reminderError =
        TaskSla.validateReminderOffsets(request.taskSlaMinutes(), request.reminderOffsetsMinutes());
    if (reminderError != null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "reminderOffsetsMinutes " + reminderError + ".");
    }
    TaskSla.Resolution sla = TaskSla.resolve(request.taskSlaMinutes(), null, null, Instant.now());
    Task task =
        new Task(
            tenantId,
            request.workflowInstanceId(),
            request.nodeExecutionId(),
            request.title(),
            request.description(),
            request.assigneeId(),
            TaskType.GENERIC,
            sla.escalateAt(),
            sla.source(),
            sla.targetMinutes());
    task.scheduleReminders(request.reminderOffsetsMinutes());
    taskRepository.save(task);
    if (task.getAssigneeId() != null) {
      publishLifecycle(task, "TASK_ASSIGNED", null);
    }
    return taskMapper.toResponse(task);
  }

  /**
   * Creates a real APPROVAL task for an AI HITL handover (issue #288).
   *
   * <p>The task is linked to the AI node execution, carries the configured approvers and the SLA
   * deadline, and is idempotent per execution. An empty approver list is a configuration error: the
   * instance must not hang on an approval nobody can decide.
   */
  @Transactional
  public TaskResponse createApprovalForNode(UUID tenantId, ApprovalTaskRequest request) {
    if (request.approvers() == null || request.approvers().isEmpty()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "An APPROVAL task requires at least one configured approver.");
    }
    if (request.nodeExecutionId() != null) {
      var existing =
          taskRepository.findFirstByTenantIdAndNodeExecutionIdAndDeletedFalse(
              tenantId, request.nodeExecutionId());
      if (existing.isPresent()) {
        return taskMapper.toResponse(existing.get());
      }
    }
    String slaError = TaskSla.validate(request.slaTargetMinutes());
    if (slaError != null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "slaTargetMinutes " + slaError + ".");
    }
    String reminderError =
        TaskSla.validateReminderOffsets(
            request.slaTargetMinutes(), request.reminderOffsetsMinutes());
    if (reminderError != null) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "reminderOffsetsMinutes " + reminderError + ".");
    }
    // Precedence (issue 625): an APPROVAL task always keeps its approval SLA deadline and source,
    // even when a task SLA is configured alongside it; TaskSla.resolve encodes the same rule.
    TaskSla.Resolution sla =
        TaskSla.resolve(null, request.escalateAt(), request.slaTargetMinutes(), Instant.now());
    Task task =
        new Task(
            tenantId,
            request.workflowInstanceId(),
            request.nodeExecutionId(),
            request.title(),
            request.description(),
            request.assigneeId(),
            TaskType.APPROVAL,
            sla.escalateAt(),
            sla.source(),
            sla.targetMinutes());
    task.scheduleReminders(request.reminderOffsetsMinutes());
    taskRepository.save(task);
    if (task.getAssigneeId() != null) {
      publishLifecycle(task, "TASK_ASSIGNED", null);
    }
    meterRegistry
        .counter("awap.task.approvals", "approvers", String.valueOf(request.approvers().size()))
        .increment();
    return taskMapper.toResponse(task);
  }

  /**
   * Creates the human-approval task for an AI HITL decision, reusing the existing task when the
   * same node execution is evaluated again (retry/recovery) instead of creating duplicates.
   */
  @Transactional
  public TaskResponse createIfAbsentForNode(UUID tenantId, TaskRequest request) {
    if (request.nodeExecutionId() != null) {
      var existing =
          taskRepository.findFirstByTenantIdAndNodeExecutionIdAndDeletedFalse(
              tenantId, request.nodeExecutionId());
      if (existing.isPresent()) {
        return taskMapper.toResponse(existing.get());
      }
    }
    return create(tenantId, request);
  }

  /**
   * Role-scoped task list (issue #400). Tenant-wide roles see every task of the tenant; every other
   * role sees the union of the tasks assigned to them and the tasks they created, without
   * duplicates. A non-tenant-wide caller without an authenticated identity is denied.
   */
  public List<TaskResponse> list(UUID tenantId, UUID actorId, String actorRole) {
    if (accessPolicy.isTenantWide(actorRole) || accessPolicy.isSystem(actorRole)) {
      return allTasks(tenantId);
    }
    if (!strictAuthorization) {
      log.warn(
          "awap.task.strict-authz is disabled: returning the tenant-wide task list to role {}"
              + " (actor {})",
          actorRole,
          actorId);
      return allTasks(tenantId);
    }
    if (actorId == null) {
      throw taskDenied("An authenticated actor is required.");
    }
    Map<UUID, Task> visible = new LinkedHashMap<>();
    taskRepository
        .findByTenantIdAndAssigneeIdAndDeletedFalse(tenantId, actorId)
        .forEach(task -> visible.put(task.getId(), task));
    taskRepository
        .findByTenantIdAndCreatedByIdAndDeletedFalse(tenantId, actorId)
        .forEach(task -> visible.put(task.getId(), task));
    return visible.values().stream().map(taskMapper::toResponse).toList();
  }

  private List<TaskResponse> allTasks(UUID tenantId) {
    return taskRepository.findByTenantIdAndDeletedFalse(tenantId).stream()
        .map(taskMapper::toResponse)
        .toList();
  }

  public List<TaskResponse> listMine(UUID tenantId, UUID userId) {
    return taskRepository.findByTenantIdAndAssigneeIdAndDeletedFalse(tenantId, userId).stream()
        .map(taskMapper::toResponse)
        .toList();
  }

  @Transactional
  public TaskResponse assign(
      UUID tenantId, UUID id, TaskAssignRequest request, UUID actorId, String actorRole) {
    Task task = find(tenantId, id);
    enforceAccess(() -> accessPolicy.assertCanAssign(task, actorId, actorRole));
    runGuarded(() -> task.assign(request.assigneeId()));
    publishLifecycle(task, "TASK_ASSIGNED", actorId);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse reassign(
      UUID tenantId, UUID id, TaskAssignRequest request, UUID actorId, String actorRole) {
    Task task = find(tenantId, id);
    enforceAccess(() -> accessPolicy.assertCanAssign(task, actorId, actorRole));
    runGuarded(() -> task.reassign(request.assigneeId()));
    publishLifecycle(task, "TASK_ASSIGNED", actorId);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse claim(UUID tenantId, UUID id, UUID userId) {
    Task task = find(tenantId, id);
    runGuarded(() -> task.claim(userId));
    publishLifecycle(task, "TASK_ASSIGNED", userId);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse approve(
      UUID tenantId, UUID id, UUID actorId, String actorRole, String comment) {
    Task task = find(tenantId, id);
    requireDecisionRight(task, actorId, actorRole);
    runGuarded(() -> task.approve(comment));
    publishCompleted(task, "{\"decision\":\"APPROVED\"}");
    publishAnalytics(task, "APPROVAL_COMPLETED");
    publishLifecycle(task, "TASK_APPROVED", actorId);
    recordDecision("APPROVED");
    recordUsage(task);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse reject(
      UUID tenantId, UUID id, UUID actorId, String actorRole, String comment) {
    Task task = find(tenantId, id);
    requireDecisionRight(task, actorId, actorRole);
    runGuarded(() -> task.reject(comment));
    // A rejection must never resume the linked AI node (issue #304). It publishes a dedicated
    // event that fails the node/instance deterministically instead of reusing the completion path.
    publishRejected(task, comment);
    publishAnalytics(task, "APPROVAL_COMPLETED");
    publishLifecycle(task, "TASK_REJECTED", actorId);
    recordDecision("REJECTED");
    recordUsage(task);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse complete(UUID tenantId, UUID id, UUID actorId, String actorRole) {
    Task task = find(tenantId, id);
    enforceAccess(() -> accessPolicy.assertCanComplete(task, actorId, actorRole));
    runGuarded(task::complete);
    publishCompleted(task, "{\"decision\":\"COMPLETED\"}");
    publishAnalytics(task, "TASK_COMPLETED");
    publishLifecycle(task, "TASK_COMPLETED", actorId);
    return taskMapper.toResponse(task);
  }

  @Transactional
  public TaskResponse escalate(
      UUID tenantId, UUID id, TaskAssignRequest request, UUID actorId, String actorRole) {
    Task task = find(tenantId, id);
    enforceAccess(() -> accessPolicy.assertCanEscalate(task, actorId, actorRole));
    runGuarded(
        () ->
            task.escalate(
                request.assigneeId(),
                TaskSla.deadlineFrom(Instant.now(), TaskSla.MANUAL_WINDOW_MINUTES)));
    publishLifecycle(task, "TASK_ESCALATED", actorId);
    return taskMapper.toResponse(task);
  }

  /**
   * Writes the task lifecycle fact to the outbox; in-process listeners (the notification producer)
   * run inside this transaction so the notification request commits with the task change.
   */
  private void publishLifecycle(Task task, String eventType, UUID actorId) {
    outboxEventPublisher.publish(
        task.getTenantId(),
        "TASK",
        task.getId(),
        eventType,
        new TaskLifecycleEvent(
            task.getTenantId(),
            task.getId(),
            eventType,
            task.getTitle(),
            task.getAssigneeId(),
            task.getCreatedBy(),
            actorId,
            task.getWorkflowInstanceId(),
            task.getSlaSource() == null ? null : task.getSlaSource().name()));
  }

  private void recordDecision(String decision) {
    meterRegistry.counter("awap.task.decisions", "decision", decision).increment();
  }

  private void recordUsage(Task task) {
    usageMeteringService.record(
        task.getTenantId(),
        UsageMetric.TASK_DECISION,
        1L,
        UsageEventKeys.taskDecision(task.getId()));
  }

  private void publishAnalytics(Task task, String eventType) {
    long durationMs = Math.max(0L, Duration.between(task.getCreatedAt(), Instant.now()).toMillis());
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", task.getTenantId().toString());
    payload.put("eventType", eventType);
    payload.put(
        "workflowInstanceId",
        task.getWorkflowInstanceId() == null ? null : task.getWorkflowInstanceId().toString());
    payload.put("taskId", task.getId().toString());
    payload.put("durationMs", durationMs);
    payload.put("timestamp", Instant.now().toEpochMilli());
    outboxEventPublisher.publish(
        task.getTenantId(), "TASK", task.getId(), "ANALYTICS_EVENT", payload);
  }

  private void publishRejected(Task task, String reason) {
    if (task.getWorkflowInstanceId() != null && task.getNodeExecutionId() != null) {
      outboxEventPublisher.publish(
          task.getTenantId(),
          "TASK",
          task.getId(),
          "NODE_REJECTED",
          new NodeRejectedEvent(
              task.getTenantId(),
              task.getWorkflowInstanceId(),
              task.getNodeExecutionId(),
              reason == null ? "AI HITL approval rejected" : reason));
    }
  }

  private void publishCompleted(Task task, String outputJson) {
    if (task.getWorkflowInstanceId() != null && task.getNodeExecutionId() != null) {
      outboxEventPublisher.publish(
          task.getTenantId(),
          "TASK",
          task.getId(),
          "TASK_COMPLETED",
          new NodeCompletedEvent(
              task.getTenantId(),
              task.getWorkflowInstanceId(),
              task.getNodeExecutionId(),
              outputJson));
    }
  }

  private void requireDecisionRight(Task task, UUID actorId, String actorRole) {
    if (task.getAssigneeId() != null
        && !task.getAssigneeId().equals(actorId)
        && !accessPolicy.isTenantWide(actorRole)
        && !accessPolicy.isSystem(actorRole)) {
      throw taskDenied("Task is assigned to another user.");
    }
  }

  /**
   * Runs a domain policy check and maps a denial to the public 403 error. In log-only mode the
   * denial is recorded and the transition continues, which lets a deployment measure the impact of
   * stricter rules for one release before enforcing them (ADR-0011).
   */
  private void enforceAccess(Runnable check) {
    try {
      check.run();
    } catch (TaskAccessDeniedException ex) {
      if (!strictAuthorization) {
        log.warn(
            "awap.task.strict-authz is disabled; logging a would-be denial: {}", ex.getMessage());
        return;
      }
      throw taskDenied(ex.getMessage());
    }
  }

  private static AwapException taskDenied(String detail) {
    return new AwapException(ErrorCode.TASK_ACCESS_DENIED, HttpStatus.FORBIDDEN, detail);
  }

  private Task find(UUID tenantId, UUID id) {
    return taskRepository
        .findByIdAndTenantIdAndDeletedFalse(id, tenantId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, "Task not found."));
  }

  private void runGuarded(Runnable action) {
    try {
      action.run();
    } catch (IllegalStateException ex) {
      throw new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.CONFLICT, ex.getMessage());
    }
  }
}
