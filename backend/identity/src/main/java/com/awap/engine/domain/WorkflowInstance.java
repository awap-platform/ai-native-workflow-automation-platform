package com.awap.engine.domain;

import com.awap.workflow.domain.ProcessSlaPolicy;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.Filter;

/** A running instance of a published workflow version. */
@Entity
@Table(name = "workflow_instances")
@Filter(name = "tenantFilter", condition = "tenant_id = :tenantId")
public class WorkflowInstance {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "workflow_definition_id", nullable = false)
  private UUID workflowDefinitionId;

  @Column(name = "workflow_version", nullable = false)
  private int workflowVersion;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private WorkflowState state;

  @Column(name = "context_json", columnDefinition = "TEXT")
  private String contextJson;

  @Column(name = "idempotency_key")
  private String idempotencyKey;

  @Column(name = "parent_instance_id")
  private UUID parentInstanceId;

  @Column(name = "parent_node_id")
  private String parentNodeId;

  @Version
  @Column(nullable = false)
  private long version;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @Column(nullable = false)
  private boolean deleted;

  @Column(name = "sla_deadline_at")
  private Instant slaDeadlineAt;

  @Column(name = "sla_target_seconds")
  private Long slaTargetSeconds;

  @Column(name = "sla_warning_offsets", columnDefinition = "TEXT")
  private String slaWarningOffsets;

  @Column(name = "sla_paused_at")
  private Instant slaPausedAt;

  protected WorkflowInstance() {}

  public WorkflowInstance(
      UUID tenantId,
      UUID workflowDefinitionId,
      int workflowVersion,
      WorkflowState state,
      String idempotencyKey,
      String contextJson) {
    this(
        tenantId,
        workflowDefinitionId,
        workflowVersion,
        state,
        idempotencyKey,
        contextJson,
        null,
        null);
  }

  public WorkflowInstance(
      UUID tenantId,
      UUID workflowDefinitionId,
      int workflowVersion,
      WorkflowState state,
      String idempotencyKey,
      String contextJson,
      UUID parentInstanceId,
      String parentNodeId) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.workflowDefinitionId = workflowDefinitionId;
    this.workflowVersion = workflowVersion;
    this.state = state;
    this.idempotencyKey = idempotencyKey;
    this.contextJson = contextJson;
    this.parentInstanceId = parentInstanceId;
    this.parentNodeId = parentNodeId;
    this.createdAt = Instant.now();
    this.updatedAt = Instant.now();
    this.deleted = false;
  }

  public void transitionTo(WorkflowState target) {
    if (state == WorkflowState.COMPLETED || state == WorkflowState.CANCELLED) {
      throw new IllegalStateException("Terminal state " + state + " cannot transition.");
    }
    if (state == WorkflowState.FAILED && target != WorkflowState.RUNNING) {
      throw new IllegalStateException("Failed workflow can only transition to RUNNING (retry).");
    }
    this.state = target;
    this.updatedAt = Instant.now();
  }

  /**
   * Snapshots the definition's process SLA policy at start (issue 624). The deadline is computed in
   * UTC from {@code startUtc}; {@code null} leaves the instance without an SLA.
   */
  public void applyProcessSla(ProcessSlaPolicy policy, Instant startUtc) {
    if (policy == null) {
      this.slaTargetSeconds = null;
      this.slaWarningOffsets = null;
      this.slaDeadlineAt = null;
      this.slaPausedAt = null;
      return;
    }
    this.slaTargetSeconds = policy.targetSeconds();
    this.slaWarningOffsets = policy.offsetsCsv();
    this.slaDeadlineAt = policy.deadlineFrom(startUtc);
    this.slaPausedAt = null;
  }

  public void pause() {
    pause(Instant.now());
  }

  /**
   * Pauses the instance and freezes the SLA clock: the pause instant is stored so the resume can
   * extend the deadline by exactly the paused duration.
   */
  public void pause(Instant now) {
    if (state != WorkflowState.RUNNING && state != WorkflowState.WAITING) {
      throw new IllegalStateException("Only RUNNING or WAITING workflows can be paused.");
    }
    this.state = WorkflowState.PAUSED;
    if (slaDeadlineAt != null && slaPausedAt == null) {
      this.slaPausedAt = now;
    }
    this.updatedAt = Instant.now();
  }

  public void resume() {
    resume(Instant.now());
  }

  /**
   * Resumes the instance and moves the SLA deadline forward by the paused duration, so a paused
   * instance never advances its timers while it is paused.
   */
  public void resume(Instant now) {
    if (state != WorkflowState.PAUSED) {
      throw new IllegalStateException("Only PAUSED workflows can be resumed.");
    }
    this.state = WorkflowState.RUNNING;
    if (slaDeadlineAt != null && slaPausedAt != null) {
      long pausedSeconds = Math.max(0L, Duration.between(slaPausedAt, now).getSeconds());
      this.slaDeadlineAt = this.slaDeadlineAt.plusSeconds(pausedSeconds);
      this.slaPausedAt = null;
    }
    this.updatedAt = Instant.now();
  }

  /** Records the latest context snapshot, e.g. the pinned child definition version. */
  public void updateContextJson(String contextJson) {
    this.contextJson = contextJson;
    this.updatedAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getWorkflowDefinitionId() {
    return workflowDefinitionId;
  }

  public int getWorkflowVersion() {
    return workflowVersion;
  }

  public WorkflowState getState() {
    return state;
  }

  public String getContextJson() {
    return contextJson;
  }

  public String getIdempotencyKey() {
    return idempotencyKey;
  }

  public UUID getParentInstanceId() {
    return parentInstanceId;
  }

  public String getParentNodeId() {
    return parentNodeId;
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

  public Instant getSlaDeadlineAt() {
    return slaDeadlineAt;
  }

  public Long getSlaTargetSeconds() {
    return slaTargetSeconds;
  }

  /** Warning offsets in canonical ascending seconds order; empty when no SLA is snapshotted. */
  public List<Long> getSlaWarningOffsetsSeconds() {
    return ProcessSlaPolicy.parseOffsetsCsv(slaWarningOffsets);
  }

  public Instant getSlaPausedAt() {
    return slaPausedAt;
  }
}
