package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.domain.ExecutionContext;
import com.awap.engine.domain.NodeExecution;
import com.awap.engine.domain.WorkflowInstance;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.ExecutionContextRepository;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.EngineMapperImpl;
import com.awap.usage.application.UsageMeteringService;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.awap.workflow.domain.WorkflowStatus;
import com.awap.workflow.domain.WorkflowVersion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Sub-process validation and context-pinning edge paths of the start service. */
class WorkflowStartServiceCoverageTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final ExecutionContextRepository contexts = mock(ExecutionContextRepository.class);
  private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
  private final UsageMeteringService usage = mock(UsageMeteringService.class);
  private final NodeExecutor executor = mock(NodeExecutor.class);
  private final WorkflowEnginePort port = mock(WorkflowEnginePort.class);

  private final UUID tenantId = UUID.randomUUID();

  private WorkflowStartService service(ObjectMapper mapper) {
    return new WorkflowStartService(
        instances,
        contexts,
        definitions,
        usage,
        new EngineMapperImpl(),
        new NodeConfigReader(mapper),
        mapper,
        new WorkflowStartIdempotency(
            new WorkflowStartInserter(instances),
            instances,
            new EngineMapperImpl(),
            new IdempotencyRaceMetrics(new SimpleMeterRegistry())));
  }

  private WorkflowInstance parent(String contextJson) {
    return new WorkflowInstance(
        tenantId, UUID.randomUUID(), 1, WorkflowState.WAITING, null, contextJson);
  }

  private NodeExecution execution(WorkflowInstance parent) {
    return new NodeExecution(tenantId, parent.getId(), "sub", "SUB_PROCESS");
  }

  private NodeDefinition node(UUID childDefinitionId, String version) {
    String config =
        version == null
            ? "{\"workflowDefinitionId\":\"" + childDefinitionId + "\"}"
            : "{\"workflowDefinitionId\":\""
                + childDefinitionId
                + "\",\"version\":"
                + version
                + "}";
    return new NodeDefinition(
        tenantId, UUID.randomUUID(), "sub", NodeType.SUB_PROCESS, "sub", config, 0);
  }

  @Test
  void missingDefinitionIdIsRejected() {
    WorkflowInstance parent = parent("{}");
    NodeDefinition node =
        new NodeDefinition(
            tenantId, UUID.randomUUID(), "sub", NodeType.SUB_PROCESS, "sub", "{}", 0);

    assertThatThrownBy(
            () ->
                service(new ObjectMapper())
                    .startSubProcess(port, executor, parent, node, execution(parent)))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION));
  }

  @Test
  void aNonUuidDefinitionIdIsRejected() {
    WorkflowInstance parent = parent("{}");
    NodeDefinition node =
        new NodeDefinition(
            tenantId,
            UUID.randomUUID(),
            "sub",
            NodeType.SUB_PROCESS,
            "sub",
            "{\"workflowDefinitionId\":\"not-a-uuid\"}",
            0);

    assertThatThrownBy(
            () ->
                service(new ObjectMapper())
                    .startSubProcess(port, executor, parent, node, execution(parent)))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.WORKFLOW_INVALID_DEFINITION);
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            });
  }

  @Test
  void malformedContextsAreToleratedWhilePinningTheChildVersion() {
    UUID childDefinitionId = UUID.randomUUID();
    WorkflowVersion pinned =
        new WorkflowVersion(tenantId, childDefinitionId, 2, "{}", WorkflowStatus.PUBLISHED);
    when(definitions.getPublishedVersion(tenantId, childDefinitionId, 2)).thenReturn(pinned);
    WorkflowInstance parent = parent("not-json");
    ExecutionContext stored = new ExecutionContext(tenantId, parent.getId(), "not-json");
    when(contexts.findByWorkflowInstanceId(parent.getId())).thenReturn(Optional.of(stored));
    when(instances.save(any(WorkflowInstance.class))).thenAnswer(inv -> inv.getArgument(0));

    service(new ObjectMapper())
        .startSubProcess(port, executor, parent, node(childDefinitionId, "2"), execution(parent));

    assertThat(parent.getContextJson()).contains("\"childDefinitionVersion\":2");
    verify(contexts).save(stored);
    verify(executor).executeStartNode(any(WorkflowInstance.class));
  }

  @Test
  void aSerializationFailureIsReportedAsAnInternalError() throws Exception {
    UUID childDefinitionId = UUID.randomUUID();
    WorkflowVersion pinned =
        new WorkflowVersion(tenantId, childDefinitionId, 1, "{}", WorkflowStatus.PUBLISHED);
    when(definitions.getPublishedVersion(tenantId, childDefinitionId, 1)).thenReturn(pinned);
    ObjectMapper mapper = spy(new ObjectMapper());
    doThrow(new JsonProcessingException("boom") {}).when(mapper).writeValueAsString(any());
    WorkflowInstance parent = parent("{}");

    assertThatThrownBy(
            () ->
                service(mapper)
                    .startSubProcess(
                        port, executor, parent, node(childDefinitionId, "1"), execution(parent)))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.GENERIC_INTERNAL_ERROR);
              assertThat(ex.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            });
  }
}
