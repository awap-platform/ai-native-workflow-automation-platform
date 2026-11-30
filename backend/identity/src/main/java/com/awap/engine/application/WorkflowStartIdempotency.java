package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapper;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.workflow.domain.WorkflowDefinition;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Resolves the idempotent workflow-start race (issue #411).
 *
 * <p>The CREATED row is inserted with {@code INSERT ... ON CONFLICT (tenant_id, idempotency_key) DO
 * NOTHING} inside the caller's transaction, so it is never committed before the rest of the start
 * succeeds. Two starts that share a key race on the unique index:
 *
 * <ul>
 *   <li>The loser blocks on the winner's speculative insert.
 *   <li>If the winner commits, the loser inserts zero rows and replays the committed STARTED row.
 *   <li>If the winner aborts, the loser inserts one row and becomes the winner.
 * </ul>
 *
 * <p>Because the insert participates in the caller's transaction, a post-insert quota or
 * persistence failure rolls the row back instead of orphaning a CREATED row that would otherwise
 * poison the key forever. A blank key is normalized to {@code NULL} so it never collides.
 */
@Service
public class WorkflowStartIdempotency {

  private final WorkflowInstanceRepository instanceRepository;
  private final EngineMapper engineMapper;
  private final IdempotencyRaceMetrics metrics;

  public WorkflowStartIdempotency(
      WorkflowInstanceRepository instanceRepository,
      EngineMapper engineMapper,
      IdempotencyRaceMetrics metrics) {
    this.instanceRepository = instanceRepository;
    this.engineMapper = engineMapper;
    this.metrics = metrics;
  }

  /**
   * Persists the new instance in the caller's transaction and returns the managed row, or replays
   * the committed winner when a concurrent start inserted the same {@code (tenant_id,
   * idempotency_key)} first.
   */
  public StartAttempt insertOrReplay(
      UUID tenantId, StartWorkflowRequest request, WorkflowDefinition definition) {
    String idempotencyKey = normalizeIdempotencyKey(request.idempotencyKey());
    UUID id = UUID.randomUUID();
    int inserted;
    try {
      inserted =
          instanceRepository.insertIfAbsent(
              id,
              tenantId,
              definition.getId(),
              definition.getCurrentVersion(),
              WorkflowState.CREATED.name(),
              request.contextJson(),
              idempotencyKey);
    } catch (DataIntegrityViolationException ex) {
      metrics.recordError();
      throw ex;
    }
    if (inserted == 1) {
      return new StartAttempt(reFetch(tenantId, id), false);
    }
    return resolveCollision(tenantId, request);
  }

  /**
   * Replays an existing instance for a sequential re-submission. A reused key with a different
   * workflow or context is a deterministic conflict, so a double click can never silently return
   * the wrong process (issue #283).
   */
  public WorkflowStartResult replayExisting(
      WorkflowInstance existing, StartWorkflowRequest request) {
    if (!payloadMatches(existing, request)) {
      throw conflict();
    }
    return WorkflowStartResult.replayed(engineMapper.toResponse(existing));
  }

  private WorkflowInstance reFetch(UUID tenantId, UUID id) {
    return instanceRepository
        .findByIdAndTenantIdAndDeletedFalse(id, tenantId)
        .orElseThrow(WorkflowStartIdempotency::notFound);
  }

  private StartAttempt resolveCollision(UUID tenantId, StartWorkflowRequest request) {
    String idempotencyKey = normalizeIdempotencyKey(request.idempotencyKey());
    if (idempotencyKey == null) {
      metrics.recordError();
      throw conflict();
    }
    Optional<WorkflowInstance> existing =
        instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, idempotencyKey);
    if (existing.isEmpty()) {
      metrics.recordError();
      throw conflict();
    }
    if (!payloadMatches(existing.get(), request)) {
      metrics.recordConflict();
      throw conflict();
    }
    metrics.recordReplayed();
    return new StartAttempt(existing.get(), true);
  }

  private static boolean payloadMatches(WorkflowInstance instance, StartWorkflowRequest request) {
    boolean sameDefinition =
        instance.getWorkflowDefinitionId().equals(request.workflowDefinitionId());
    boolean sameContext =
        normalizeContext(instance.getContextJson()).equals(normalizeContext(request.contextJson()));
    return sameDefinition && sameContext;
  }

  static String normalizeIdempotencyKey(String key) {
    return key == null || key.isBlank() ? null : key;
  }

  /**
   * The managed instance to advance ({@code replayed=false}) or the committed winner to replay
   * ({@code replayed=true}). Keeping the entity here lets the caller advance the same managed row
   * instead of fetching it twice.
   */
  public record StartAttempt(WorkflowInstance instance, boolean replayed) {}

  private static String normalizeContext(String context) {
    return context == null || context.isBlank() ? "{}" : context.trim();
  }

  private static AwapException conflict() {
    return new AwapException(
        ErrorCode.RESOURCE_CONFLICT,
        HttpStatus.CONFLICT,
        "Idempotency-Key was reused with a different workflow start payload.");
  }

  private static AwapException notFound() {
    return new AwapException(
        ErrorCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, "Workflow instance not found.");
  }
}
