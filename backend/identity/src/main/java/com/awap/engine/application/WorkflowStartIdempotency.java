package com.awap.engine.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.WorkflowInstance;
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
 * <p>The insert is delegated to {@link WorkflowStartInserter}, which commits in its own
 * transaction. When a concurrent start with the same {@code Idempotency-Key} already committed, the
 * insert throws a {@link DataIntegrityViolationException} that is caught here without poisoning the
 * caller's transaction: the winner is re-read and replayed when the payload matches, or rejected
 * with a {@code 409} when it does not.
 */
@Service
public class WorkflowStartIdempotency {

  private final WorkflowStartInserter inserter;
  private final WorkflowInstanceRepository instanceRepository;
  private final EngineMapper engineMapper;
  private final IdempotencyRaceMetrics metrics;

  public WorkflowStartIdempotency(
      WorkflowStartInserter inserter,
      WorkflowInstanceRepository instanceRepository,
      EngineMapper engineMapper,
      IdempotencyRaceMetrics metrics) {
    this.inserter = inserter;
    this.instanceRepository = instanceRepository;
    this.engineMapper = engineMapper;
    this.metrics = metrics;
  }

  /**
   * Persists the new instance and returns it, or replays the committed winner when a concurrent
   * start inserted the same {@code (tenant_id, idempotency_key)} first.
   */
  public WorkflowStartResult insertOrReplay(
      UUID tenantId, StartWorkflowRequest request, WorkflowDefinition definition) {
    WorkflowInstance saved;
    try {
      saved = inserter.insert(tenantId, request, definition);
    } catch (DataIntegrityViolationException ex) {
      return resolveCollision(tenantId, request);
    }
    return WorkflowStartResult.created(engineMapper.toResponse(saved));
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

  private WorkflowStartResult resolveCollision(UUID tenantId, StartWorkflowRequest request) {
    if (request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
      metrics.recordError();
      throw conflict();
    }
    Optional<WorkflowInstance> existing =
        instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, request.idempotencyKey());
    if (existing.isEmpty()) {
      metrics.recordError();
      throw conflict();
    }
    if (!payloadMatches(existing.get(), request)) {
      metrics.recordConflict();
      throw conflict();
    }
    metrics.recordReplayed();
    return WorkflowStartResult.replayed(engineMapper.toResponse(existing.get()));
  }

  private static boolean payloadMatches(WorkflowInstance instance, StartWorkflowRequest request) {
    boolean sameDefinition =
        instance.getWorkflowDefinitionId().equals(request.workflowDefinitionId());
    boolean sameContext =
        normalizeContext(instance.getContextJson()).equals(normalizeContext(request.contextJson()));
    return sameDefinition && sameContext;
  }

  private static String normalizeContext(String context) {
    return context == null || context.isBlank() ? "{}" : context.trim();
  }

  private static AwapException conflict() {
    return new AwapException(
        ErrorCode.RESOURCE_CONFLICT,
        HttpStatus.CONFLICT,
        "Idempotency-Key was reused with a different workflow start payload.");
  }
}
