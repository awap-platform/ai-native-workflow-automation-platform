package com.awap.task.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.FilterDef;
import org.hibernate.annotations.ParamDef;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.LastModifiedBy;

/** A tenant-scoped task with optimistic locking, escalation and a guarded state machine. */
@Entity
@Table(name = "tasks")
@FilterDef(name = "tenantFilter", parameters = @ParamDef(name = "tenantId", type = UUID.class))
@Filter(name = "tenantFilter", condition = "tenant_id = :tenantId")
public class Task {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "workflow_instance_id")
  private UUID workflowInstanceId;

  @Column(name = "node_execution_id")
  private UUID nodeExecutionId;

  @Enumerated(EnumType.STRING)
  @Column(name = "task_type", nullable = false)
  private TaskType taskType;

  @Column(nullable = false)
  private String title;

  private String description;

  @Column(name = "assignee_id")
  private UUID assigneeId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private TaskStatus status;

  @Column(nullable = false)
  private boolean escalated;

  @Column(name = "escalate_at")
  private Instant escalateAt;

  /** Origin of the deadline (issue 625); null for legacy rows created before the column existed. */
  @Enumerated(EnumType.STRING)
  @Column(name = "sla_source")
  private TaskSlaSource slaSource;

  @Column(name = "sla_target_minutes")
  private Integer slaTargetMinutes;

  /**
   * Reminder offsets in ascending minutes, CSV (issue 626); null when no reminder is configured.
   */
  @Column(name = "sla_reminder_offsets_minutes", columnDefinition = "TEXT")
  private String slaReminderOffsetsMinutes;

  /** Next unsent reminder instant in UTC; null when nothing is pending. */
  @Column(name = "sla_reminder_due_at")
  private Instant slaReminderDueAt;

  /** Set by the escalation consumer once the reassignment and its notification are committed. */
  @Column(name = "escalation_applied_at")
  private Instant escalationAppliedAt;

  @Column(name = "completed_at")
  private Instant completedAt;

  @Column(name = "decision_comment")
  private String decisionComment;

  @Version
  @Column(nullable = false)
  private long version;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @CreatedBy
  @Column(name = "created_by")
  private UUID createdBy;

  @LastModifiedBy
  @Column(name = "updated_by")
  private UUID updatedBy;

  @Column(nullable = false)
  private boolean deleted;

  protected Task() {}

  public Task(
      UUID tenantId,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      String title,
      String description,
      UUID assigneeId) {
    this(
        tenantId,
        workflowInstanceId,
        nodeExecutionId,
        title,
        description,
        assigneeId,
        TaskType.GENERIC,
        null);
  }

  public Task(
      UUID tenantId,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      String title,
      String description,
      UUID assigneeId,
      TaskType taskType,
      Instant escalateAt) {
    this(
        tenantId,
        workflowInstanceId,
        nodeExecutionId,
        title,
        description,
        assigneeId,
        taskType,
        escalateAt,
        null,
        null);
  }

  public Task(
      UUID tenantId,
      UUID workflowInstanceId,
      UUID nodeExecutionId,
      String title,
      String description,
      UUID assigneeId,
      TaskType taskType,
      Instant escalateAt,
      TaskSlaSource slaSource,
      Integer slaTargetMinutes) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.workflowInstanceId = workflowInstanceId;
    this.nodeExecutionId = nodeExecutionId;
    this.taskType = taskType == null ? TaskType.GENERIC : taskType;
    this.title = title;
    this.description = description;
    this.assigneeId = assigneeId;
    this.status = assigneeId == null ? TaskStatus.OPEN : TaskStatus.ASSIGNED;
    this.escalated = false;
    this.escalateAt = escalateAt;
    this.slaSource = slaSource;
    this.slaTargetMinutes = slaTargetMinutes;
    this.createdAt = Instant.now();
    this.updatedAt = Instant.now();
    this.deleted = false;
  }

  public void assign(UUID assignee) {
    if (status != TaskStatus.OPEN && status != TaskStatus.ASSIGNED) {
      throw new IllegalStateException("Task cannot be assigned in status " + status);
    }
    this.assigneeId = assignee;
    this.status = TaskStatus.ASSIGNED;
    this.updatedAt = Instant.now();
  }

  public void reassign(UUID assignee) {
    if (status == TaskStatus.COMPLETED
        || status == TaskStatus.APPROVED
        || status == TaskStatus.CANCELLED) {
      throw new IllegalStateException("Task cannot be reassigned in status " + status);
    }
    this.assigneeId = assignee;
    this.status = TaskStatus.ASSIGNED;
    this.updatedAt = Instant.now();
  }

  public void claim(UUID user) {
    if (status == TaskStatus.ASSIGNED && assigneeId != null && !assigneeId.equals(user)) {
      throw new IllegalStateException("Task is already assigned to another user.");
    }
    if (status != TaskStatus.OPEN && status != TaskStatus.ASSIGNED) {
      throw new IllegalStateException("Task cannot be claimed in status " + status);
    }
    this.assigneeId = user;
    this.status = TaskStatus.IN_PROGRESS;
    this.updatedAt = Instant.now();
  }

  public void approve() {
    approve(null);
  }

  public void approve(String comment) {
    requireOpenForDecision();
    this.status = TaskStatus.APPROVED;
    this.decisionComment = comment;
    this.completedAt = Instant.now();
    clearPendingReminders();
    this.updatedAt = Instant.now();
  }

  public void reject() {
    reject(null);
  }

  public void reject(String comment) {
    requireOpenForDecision();
    this.status = TaskStatus.REJECTED;
    this.decisionComment = comment;
    this.completedAt = Instant.now();
    clearPendingReminders();
    this.updatedAt = Instant.now();
  }

  public void complete() {
    if (status != TaskStatus.IN_PROGRESS && status != TaskStatus.ASSIGNED) {
      throw new IllegalStateException("Task cannot be completed in status " + status);
    }
    this.status = TaskStatus.COMPLETED;
    this.completedAt = Instant.now();
    clearPendingReminders();
    this.updatedAt = Instant.now();
  }

  public void cancel() {
    this.status = TaskStatus.CANCELLED;
    this.completedAt = Instant.now();
    clearPendingReminders();
    this.updatedAt = Instant.now();
  }

  public void escalate(UUID assignee, Instant deadline) {
    escalate(assignee, deadline, TaskSlaSource.MANUAL, TaskSla.MANUAL_WINDOW_MINUTES);
  }

  /** Manual escalation restarts the window and records {@link TaskSlaSource#MANUAL}. */
  public void escalate(
      UUID assignee, Instant deadline, TaskSlaSource source, Integer targetMinutes) {
    if (status == TaskStatus.COMPLETED || status == TaskStatus.CANCELLED) {
      throw new IllegalStateException("Task cannot be escalated in status " + status);
    }
    this.escalated = true;
    this.escalateAt = deadline;
    this.slaSource = source;
    this.slaTargetMinutes = targetMinutes;
    // A manual restart starts a fresh window with no configured offsets (issue 626).
    this.slaReminderOffsetsMinutes = null;
    this.slaReminderDueAt = null;
    this.assigneeId = assignee;
    this.status = TaskStatus.ASSIGNED;
    this.updatedAt = Instant.now();
  }

  public void markEscalationDue() {
    this.escalated = true;
    this.updatedAt = Instant.now();
  }

  /**
   * Records that the escalation event was applied (reassignment + notification request committed).
   * The durable timestamp is the idempotency guard against duplicate Kafka records.
   */
  public void markEscalationApplied(Instant appliedAt) {
    this.escalationAppliedAt = appliedAt;
    this.updatedAt = Instant.now();
  }

  public boolean isEscalationApplied() {
    return escalationAppliedAt != null;
  }

  private void requireOpenForDecision() {
    if (status != TaskStatus.IN_PROGRESS && status != TaskStatus.ASSIGNED) {
      throw new IllegalStateException("Task cannot be decided in status " + status);
    }
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getWorkflowInstanceId() {
    return workflowInstanceId;
  }

  public UUID getNodeExecutionId() {
    return nodeExecutionId;
  }

  public TaskType getTaskType() {
    return taskType;
  }

  public String getTitle() {
    return title;
  }

  public String getDescription() {
    return description;
  }

  /** Creator from JPA auditing, used as the notification recipient fallback. */
  public UUID getCreatedBy() {
    return createdBy;
  }

  public UUID getAssigneeId() {
    return assigneeId;
  }

  public TaskStatus getStatus() {
    return status;
  }

  public boolean isEscalated() {
    return escalated;
  }

  public Instant getEscalateAt() {
    return escalateAt;
  }

  public Instant getEscalationAppliedAt() {
    return escalationAppliedAt;
  }

  public Instant getCompletedAt() {
    return completedAt;
  }

  public String getDecisionComment() {
    return decisionComment;
  }

  public long getVersion() {
    return version;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public boolean isDeleted() {
    return deleted;
  }

  /**
   * Schedules reminders for the current deadline (issue 626). Offsets are minutes before the
   * deadline and must already be validated; an empty list or a missing deadline clears them.
   */
  public void scheduleReminders(List<Integer> offsetsMinutes) {
    if (escalateAt == null || offsetsMinutes == null || offsetsMinutes.isEmpty()) {
      this.slaReminderOffsetsMinutes = null;
      this.slaReminderDueAt = null;
      return;
    }
    this.slaReminderOffsetsMinutes = TaskSla.offsetsCsv(offsetsMinutes);
    this.slaReminderDueAt =
        TaskSla.nextReminderInstant(escalateAt, offsetsMinutes, java.util.Set.of());
  }

  /** Clears pending reminders when the task reaches a terminal state. */
  public void clearPendingReminders() {
    this.slaReminderDueAt = null;
  }

  /** Advances the next reminder instant after a reminder fired; {@code null} means none left. */
  public void rescheduleReminder(Instant nextDueAt) {
    this.slaReminderDueAt = nextDueAt;
    this.updatedAt = Instant.now();
  }

  public List<Integer> getReminderOffsetsMinutes() {
    return TaskSla.parseOffsetsCsv(slaReminderOffsetsMinutes);
  }

  public Instant getSlaReminderDueAt() {
    return slaReminderDueAt;
  }

  public TaskSlaSource getSlaSource() {
    return slaSource;
  }

  public Integer getSlaTargetMinutes() {
    return slaTargetMinutes;
  }
}
