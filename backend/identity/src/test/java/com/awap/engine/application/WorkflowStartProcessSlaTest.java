package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapperImpl;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.usage.application.UsageMeteringService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.awap.workflow.domain.ProcessSlaPolicy;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowStatus;
import com.awap.workflow.domain.WorkflowVersion;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Deadline snapshotting on instance start and sub-process start (issue 624). */
class WorkflowStartProcessSlaTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final ExecutionContextRepository contexts = mock(ExecutionContextRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final UsageMeteringService usage = mock(UsageMeteringService.class);
  private final NodeExecutor executor = mock(NodeExecutor.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);
  private final UUID tenantId = UUID.randomUUID();

  private WorkflowStartService service() {
    return new WorkflowStartService(
        instances,
        contexts,
        definitions,
        usage,
        new EngineMapperImpl(),
        new NodeConfigReader(new ObjectMapper()),
        new ObjectMapper(),
        new WorkflowStartIdempotency(
            instances,
            new EngineMapperImpl(),
            new IdempotencyRaceMetrics(new SimpleMeterRegistry())));
  }

  @Test
  void startSnapshotsTheProcessSlaDeadlineAndExposesItOnTheResponse() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval", null);
    definition.publish(1);
    WorkflowInstance created =
        new WorkflowInstance(
            tenantId, definition.getId(), 1, WorkflowState.CREATED, "start-key", "{}");
    when(definitions.getPublished(tenantId, definition.getId())).thenReturn(definition);
    when(definitions.processSlaOfVersion(tenantId, definition.getId(), 1))
        .thenReturn(Optional.of(new ProcessSlaPolicy(3600L, List.of(300L, 900L))));
    when(instances.insertIfAbsent(
            any(), eq(tenantId), eq(definition.getId()), eq(1), eq("CREATED"), any(), any()))
        .thenReturn(1);
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.of(created));

    Instant before = Instant.now();
    WorkflowStartResult result =
        service()
            .start(
                port,
                executor,
                tenantId,
                new StartWorkflowRequest(definition.getId(), "start-key", "{}"));
    Instant after = Instant.now();

    assertThat(created.getSlaTargetSeconds()).isEqualTo(3600L);
    assertThat(created.getSlaWarningOffsetsSeconds()).containsExactly(300L, 900L);
    assertThat(created.getSlaDeadlineAt())
        .isBetween(before.plusSeconds(3600), after.plusSeconds(3600));

    WorkflowInstanceResponse response = result.instance();
    assertThat(response.slaTargetSeconds()).isEqualTo(3600L);
    assertThat(response.slaWarningOffsetsSeconds()).containsExactly(300L, 900L);
    assertThat(response.slaDeadlineAt()).isEqualTo(created.getSlaDeadlineAt());
    assertThat(response.slaPausedAt()).isNull();
    verify(executor).executeStartNode(created);
  }

  @Test
  void startWithoutAPolicyLeavesTheSlaFieldsNull() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Plain", null);
    definition.publish(1);
    WorkflowInstance created =
        new WorkflowInstance(
            tenantId, definition.getId(), 1, WorkflowState.CREATED, "plain-key", "{}");
    when(definitions.getPublished(tenantId, definition.getId())).thenReturn(definition);
    when(definitions.processSlaOfVersion(tenantId, definition.getId(), 1))
        .thenReturn(Optional.empty());
    when(instances.insertIfAbsent(
            any(), eq(tenantId), eq(definition.getId()), eq(1), eq("CREATED"), any(), any()))
        .thenReturn(1);
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.of(created));

    WorkflowStartResult result =
        service()
            .start(
                port,
                executor,
                tenantId,
                new StartWorkflowRequest(definition.getId(), "plain-key", "{}"));

    assertThat(created.getSlaDeadlineAt()).isNull();
    assertThat(result.instance().slaTargetSeconds()).isNull();
    assertThat(result.instance().slaDeadlineAt()).isNull();
  }

  @Test
  void aSubProcessChildReceivesTheSlaOfItsPinnedVersion() {
    UUID childDefinitionId = UUID.randomUUID();
    WorkflowVersion pinned =
        new WorkflowVersion(tenantId, childDefinitionId, 2, "{}", WorkflowStatus.PUBLISHED);
    pinned.updateProcessSla(new ProcessSlaPolicy(1800L, List.of(600L)));
    when(definitions.getPublishedVersion(tenantId, childDefinitionId, 2)).thenReturn(pinned);
    WorkflowInstance parent =
        new WorkflowInstance(tenantId, UUID.randomUUID(), 1, WorkflowState.WAITING, null, "{}");
    NodeDefinition node =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "sub",
            NodeType.SUB_PROCESS,
            "sub",
            "{\"workflowDefinitionId\":\"" + childDefinitionId + "\",\"version\":2}",
            0);
    when(contexts.findByWorkflowInstanceId(parent.getId())).thenReturn(Optional.empty());
    when(instances.save(any(WorkflowInstance.class))).thenAnswer(inv -> inv.getArgument(0));

    Instant before = Instant.now();
    service()
        .startSubProcess(
            port,
            executor,
            parent,
            node,
            new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS"));
    Instant after = Instant.now();

    ArgumentCaptor<WorkflowInstance> child = ArgumentCaptor.forClass(WorkflowInstance.class);
    verify(instances).save(child.capture());
    assertThat(child.getValue().getSlaTargetSeconds()).isEqualTo(1800L);
    assertThat(child.getValue().getSlaWarningOffsetsSeconds()).containsExactly(600L);
    assertThat(child.getValue().getSlaDeadlineAt())
        .isBetween(before.plusSeconds(1800), after.plusSeconds(1800));
  }
}
