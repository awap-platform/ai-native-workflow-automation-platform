package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapperImpl;
import com.awap.webhook.application.WebhookDeliveryService;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Recovery-service branches: cancel cleanup and paused/waiting replay preparation. */
class WorkflowRecoveryServiceCoverageTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final WebhookDeliveryService webhooks = mock(WebhookDeliveryService.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);
  private final NodeExecutor executor = mock(NodeExecutor.class);

  private final UUID tenantId = UUID.randomUUID();

  private WorkflowRecoveryService service() {
    return new WorkflowRecoveryService(instances, new EngineMapperImpl(), webhooks);
  }

  private WorkflowInstance instance(WorkflowState state) {
    WorkflowInstance instance =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, state, null, "{}");
    when(instances.findByIdAndTenantIdAndDeletedFalse(instance.getId(), tenantId))
        .thenReturn(Optional.of(instance));
    return instance;
  }

  @Test
  void cancelAlsoCancelsPendingWebhookDeliveries() {
    WorkflowInstance instance = instance(WorkflowState.RUNNING);

    service().cancel(port, tenantId, instance.getId());

    verify(webhooks).cancelForInstance(eq(tenantId), eq(instance.getId()), any());
  }

  @Test
  void replayResumesAPausedInstanceBeforeReplaying() {
    WorkflowInstance instance = instance(WorkflowState.PAUSED);

    service().replay(port, executor, tenantId, instance.getId());

    verify(executor).replayFromRecordedState(instance);
    verify(port).log(any(), any(), any(), eq("WORKFLOW_REPLAYED"), any());
  }

  @Test
  void recoverMovesAWaitingInstanceToRunning() {
    WorkflowInstance instance = instance(WorkflowState.WAITING);

    service().recover(port, executor, tenantId, instance.getId());

    verify(executor).resumeFailedNodes(instance);
    verify(port).log(any(), any(), any(), eq("WORKFLOW_RECOVERED"), any());
  }

  @Test
  void replayOfAFailedInstanceTransitionsToRunning() {
    WorkflowInstance instance = instance(WorkflowState.FAILED);

    service().replay(port, executor, tenantId, instance.getId());

    verify(port).transition(instance, WorkflowState.RUNNING, "WORKFLOW_REPLAYED");
  }

  @Test
  void retryFailsForAnUnknownInstance() {
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service().retry(port, executor, tenantId, UUID.randomUUID()))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex ->
                org.assertj.core.api.Assertions.assertThat(ex.errorCode())
                    .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }
}
