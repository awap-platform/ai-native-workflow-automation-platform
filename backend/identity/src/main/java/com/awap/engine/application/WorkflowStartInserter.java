package com.awap.engine.application;

import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.workflow.domain.WorkflowDefinition;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Inserts a new workflow instance in its own transaction (issue #411).
 *
 * <p>Running the insert in a {@code REQUIRES_NEW} transaction keeps the caller's transaction clean:
 * when a concurrent start with the same {@code Idempotency-Key} committed first, the unique
 * constraint rejects this insert and only this transaction rolls back. The caller then re-reads the
 * winner and replays it.
 */
@Service
public class WorkflowStartInserter {

  private final WorkflowInstanceRepository instanceRepository;

  public WorkflowStartInserter(WorkflowInstanceRepository instanceRepository) {
    this.instanceRepository = instanceRepository;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public WorkflowInstance insert(
      UUID tenantId, StartWorkflowRequest request, WorkflowDefinition definition) {
    return instanceRepository.saveAndFlush(
        new WorkflowInstance(
            tenantId,
            definition.getId(),
            definition.getCurrentVersion(),
            WorkflowState.CREATED,
            request.idempotencyKey(),
            request.contextJson()));
  }
}
