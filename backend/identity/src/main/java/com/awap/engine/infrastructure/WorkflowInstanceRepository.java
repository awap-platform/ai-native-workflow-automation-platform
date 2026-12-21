package com.awap.engine.infrastructure;

import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Data access for workflow instances. */
public interface WorkflowInstanceRepository extends JpaRepository<WorkflowInstance, UUID> {

  List<WorkflowInstance> findByTenantIdAndDeletedFalseOrderByCreatedAtDesc(UUID tenantId);

  long countByTenantIdAndDeletedFalse(UUID tenantId);

  long countByTenantIdAndStateAndDeletedFalse(UUID tenantId, WorkflowState state);

  Optional<WorkflowInstance> findByIdAndTenantIdAndDeletedFalse(UUID id, UUID tenantId);

  Optional<WorkflowInstance> findByTenantIdAndIdempotencyKey(UUID tenantId, String idempotencyKey);

  /**
   * Inserts a CREATED instance unless a row with the same non-null {@code (tenant_id,
   * idempotency_key)} already exists (issue #411).
   *
   * <p>Runs in the caller's transaction. Two concurrent starts with the same key race on the {@code
   * uq_workflow_instances_idempotency} index: the loser blocks on the winner's uncommitted insert,
   * then either inserts zero rows after the winner commits (and replays it) or inserts one row
   * after the winner rolls back (and becomes the winner). A blank key is normalized to {@code
   * NULL}, and PostgreSQL treats NULL keys as distinct, so blank keys never collide.
   *
   * @return {@code 1} when this caller inserted the row, {@code 0} when a competing row won
   */
  @Modifying(flushAutomatically = true)
  @Query(
      value =
          """
          INSERT INTO workflow_instances (
              id, tenant_id, workflow_definition_id, workflow_version, state, context_json,
              idempotency_key, parent_instance_id, parent_node_id, version, created_at, updated_at,
              deleted)
          VALUES (
              :id, :tenantId, :workflowDefinitionId, :workflowVersion, :state,
              CAST(:contextJson AS TEXT), CAST(:idempotencyKey AS VARCHAR), NULL, NULL, 0, now(),
              now(), false)
          ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
          """,
      nativeQuery = true)
  int insertIfAbsent(
      @Param("id") UUID id,
      @Param("tenantId") UUID tenantId,
      @Param("workflowDefinitionId") UUID workflowDefinitionId,
      @Param("workflowVersion") int workflowVersion,
      @Param("state") String state,
      @Param("contextJson") String contextJson,
      @Param("idempotencyKey") String idempotencyKey);

  /**
   * Claims non-terminal process instances whose process SLA deadline has passed (issue 627). Rows
   * are locked with {@code FOR UPDATE SKIP LOCKED} so concurrent detectors do not block.
   */
  @Query(
      value =
          """
          SELECT * FROM workflow_instances
          WHERE sla_deadline_at IS NOT NULL
            AND sla_deadline_at <= :now
            AND state IN (:states)
            AND deleted = FALSE
          ORDER BY sla_deadline_at
          LIMIT :batchSize
          FOR UPDATE SKIP LOCKED
          """,
      nativeQuery = true)
  List<WorkflowInstance> claimBreachedInstances(
      @Param("now") Instant now,
      @Param("states") List<String> states,
      @Param("batchSize") int batchSize);

  /**
   * Claims running process instances that carry warning offsets and whose deadline falls inside the
   * warning horizon (issue 628). The notification producer deduplicates per deadline, so a repeated
   * claim is harmless.
   */
  @Query(
      value =
          """
          SELECT * FROM workflow_instances
          WHERE sla_deadline_at IS NOT NULL
            AND sla_deadline_at > :now
            AND sla_deadline_at <= :horizon
            AND sla_warning_offsets IS NOT NULL
            AND sla_warning_offsets <> ''
            AND state IN (:states)
            AND deleted = FALSE
          ORDER BY sla_deadline_at
          LIMIT :batchSize
          FOR UPDATE SKIP LOCKED
          """,
      nativeQuery = true)
  List<WorkflowInstance> claimWarningInstances(
      @Param("now") Instant now,
      @Param("horizon") Instant horizon,
      @Param("states") List<String> states,
      @Param("batchSize") int batchSize);
}
