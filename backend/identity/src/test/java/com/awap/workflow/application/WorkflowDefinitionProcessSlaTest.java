package com.awap.workflow.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.QuotaService;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowStatus;
import com.awap.workflow.domain.WorkflowVersion;
import com.awap.workflow.infrastructure.NodeDefinitionRepository;
import com.awap.workflow.infrastructure.TransitionDefinitionRepository;
import com.awap.workflow.infrastructure.WorkflowDefinitionRepository;
import com.awap.workflow.infrastructure.WorkflowVariableRepository;
import com.awap.workflow.infrastructure.WorkflowVersionRepository;
import com.awap.workflow.interfaces.dto.ProcessSlaDto;
import com.awap.workflow.interfaces.dto.WorkflowDefinitionRequest;
import com.awap.workflow.interfaces.dto.WorkflowDefinitionResponse;
import com.awap.workflow.interfaces.dto.WorkflowDefinitionUpdateRequest;
import com.awap.workflow.interfaces.dto.WorkflowMapperImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/**
 * Process SLA validation, persistence and response exposure on the definition service (issue 624).
 */
class WorkflowDefinitionProcessSlaTest {

  private static final String GRAPH =
      "{\"nodes\":[{\"id\":\"start\",\"type\":\"START\"},{\"id\":\"end\",\"type\":\"END\"}],"
          + "\"transitions\":[{\"from\":\"start\",\"to\":\"end\"}]%s}";

  private WorkflowDefinitionService service;
  private WorkflowDefinitionRepository definitionRepository;
  private WorkflowVersionRepository versionRepository;
  private final UUID tenantId = UUID.randomUUID();

  private static com.awap.workflow.domain.ProcessSlaPolicy policy(String json) {
    try {
      return com.awap.workflow.domain.ProcessSlaPolicy.parse(new ObjectMapper().readTree(json));
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  @BeforeEach
  void setUp() {
    definitionRepository = mock(WorkflowDefinitionRepository.class);
    versionRepository = mock(WorkflowVersionRepository.class);
    service =
        new WorkflowDefinitionService(
            definitionRepository,
            versionRepository,
            mock(NodeDefinitionRepository.class),
            mock(TransitionDefinitionRepository.class),
            mock(WorkflowVariableRepository.class),
            new ObjectMapper(),
            new SpelExpressionService(),
            mock(QuotaService.class),
            new WorkflowMapperImpl());
  }

  private static String graphWith(String slaJson) {
    return String.format(GRAPH, slaJson == null ? "" : ",\"processSla\":" + slaJson);
  }

  private ArgumentCaptor<WorkflowVersion> captureSavedVersion() {
    ArgumentCaptor<WorkflowVersion> captor = ArgumentCaptor.forClass(WorkflowVersion.class);
    verify(versionRepository).save(captor.capture());
    return captor;
  }

  @Test
  void createPersistsTheCanonicalSlaOnTheVersionAndExposesIt() {
    when(definitionRepository.save(any(WorkflowDefinition.class)))
        .thenAnswer(inv -> inv.getArgument(0));
    when(versionRepository.save(any(WorkflowVersion.class))).thenAnswer(inv -> inv.getArgument(0));

    WorkflowDefinitionResponse response =
        service.create(
            tenantId,
            new WorkflowDefinitionRequest(
                "SLA workflow",
                null,
                graphWith("{\"targetMinutes\":90,\"warningOffsetsMinutes\":[15,30]}")));

    WorkflowVersion saved = captureSavedVersion().getValue();
    assertThat(saved.getProcessSlaTargetSeconds()).isEqualTo(5400L);
    assertThat(saved.getProcessSlaWarningOffsets()).isEqualTo("900,1800");
    assertThat(response.processSla()).isEqualTo(new ProcessSlaDto(5400L, List.of(900L, 1800L)));
  }

  @Test
  void legacyDefinitionsWithoutTheFieldStayValidAndHaveNoSla() {
    when(definitionRepository.save(any(WorkflowDefinition.class)))
        .thenAnswer(inv -> inv.getArgument(0));
    when(versionRepository.save(any(WorkflowVersion.class))).thenAnswer(inv -> inv.getArgument(0));

    WorkflowDefinitionResponse response =
        service.create(tenantId, new WorkflowDefinitionRequest("Legacy", null, graphWith(null)));

    WorkflowVersion saved = captureSavedVersion().getValue();
    assertThat(saved.getProcessSlaTargetSeconds()).isNull();
    assertThat(saved.getProcessSlaWarningOffsets()).isNull();
    assertThat(response.processSla()).isNull();
  }

  @Test
  void invalidSlaPoliciesAreRejectedWithA400Body() {
    for (String bad :
        List.of(
            "{\"targetSeconds\":0}",
            "{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[3600]}",
            "{\"targetSeconds\":3600,\"unknown\":1}",
            "{\"targetSeconds\":\"one hour\"}")) {
      assertThatThrownBy(
              () ->
                  service.create(
                      tenantId, new WorkflowDefinitionRequest("Bad", null, graphWith(bad))))
          .isInstanceOfSatisfying(
              AwapException.class,
              ex -> {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.getMessage()).contains("processSla");
              });
    }
  }

  @Test
  void updateDraftReplacesAndClearsTheSnapshot() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Draft", null);
    when(definitionRepository.findByIdAndTenantIdAndDeletedFalse(definition.getId(), tenantId))
        .thenReturn(Optional.of(definition));
    WorkflowVersion draft =
        new WorkflowVersion(tenantId, definition.getId(), 1, graphWith(null), WorkflowStatus.DRAFT);
    draft.updateProcessSla(policy("{\"targetSeconds\":600}"));
    when(versionRepository.findTopByWorkflowIdOrderByVersionDesc(definition.getId()))
        .thenReturn(Optional.of(draft));

    WorkflowDefinitionResponse updated =
        service.updateDraft(
            tenantId,
            definition.getId(),
            new WorkflowDefinitionUpdateRequest(
                "Draft",
                null,
                graphWith("{\"targetSeconds\":7200,\"warningOffsetsSeconds\":[600]}"),
                definition.getUpdatedAt()));
    assertThat(draft.getProcessSlaTargetSeconds()).isEqualTo(7200L);
    assertThat(updated.processSla()).isEqualTo(new ProcessSlaDto(7200L, List.of(600L)));

    WorkflowDefinitionResponse cleared =
        service.updateDraft(
            tenantId,
            definition.getId(),
            new WorkflowDefinitionUpdateRequest(
                "Draft", null, graphWith(null), definition.getUpdatedAt()));
    assertThat(draft.getProcessSlaTargetSeconds()).isNull();
    assertThat(draft.getProcessSlaWarningOffsets()).isNull();
    assertThat(cleared.processSla()).isNull();
  }

  @Test
  void readAndListExposeTheSlaOfTheLatestVersion() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Published", null);
    definition.publish(2);
    when(definitionRepository.findByIdAndTenantIdAndDeletedFalse(definition.getId(), tenantId))
        .thenReturn(Optional.of(definition));
    when(definitionRepository.findByTenantIdAndDeletedFalse(tenantId))
        .thenReturn(List.of(definition));
    WorkflowVersion latest =
        new WorkflowVersion(
            tenantId, definition.getId(), 2, graphWith(null), WorkflowStatus.PUBLISHED);
    latest.updateProcessSla(policy("{\"targetSeconds\":1800,\"warningOffsetsSeconds\":[60]}"));
    when(versionRepository.findTopByWorkflowIdOrderByVersionDesc(definition.getId()))
        .thenReturn(Optional.of(latest));

    WorkflowDefinitionResponse read = service.get(tenantId, definition.getId());
    assertThat(read.processSla()).isEqualTo(new ProcessSlaDto(1800L, List.of(60L)));
    assertThat(service.list(tenantId).get(0).processSla())
        .isEqualTo(new ProcessSlaDto(1800L, List.of(60L)));
  }

  @Test
  void publishAndRollbackExposeTheSlaOfTheTargetVersion() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Release", null);
    when(definitionRepository.findByIdAndTenantIdAndDeletedFalse(definition.getId(), tenantId))
        .thenReturn(Optional.of(definition));
    WorkflowVersion latest =
        new WorkflowVersion(tenantId, definition.getId(), 1, graphWith(null), WorkflowStatus.DRAFT);
    latest.updateProcessSla(policy("{\"targetSeconds\":900}"));
    when(versionRepository.findTopByWorkflowIdOrderByVersionDesc(definition.getId()))
        .thenReturn(Optional.of(latest));

    WorkflowDefinitionResponse published = service.publish(tenantId, definition.getId());
    assertThat(published.processSla().targetSeconds()).isEqualTo(900L);

    WorkflowVersion older =
        new WorkflowVersion(
            tenantId, definition.getId(), 1, graphWith(null), WorkflowStatus.PUBLISHED);
    older.updateProcessSla(policy("{\"targetMinutes\":5}"));
    when(versionRepository.findByWorkflowIdAndVersion(definition.getId(), 1))
        .thenReturn(Optional.of(older));
    assertThat(service.rollback(tenantId, definition.getId(), 1).processSla().targetSeconds())
        .isEqualTo(300L);
  }

  @Test
  void processSlaOfVersionReadsTheSnapshotAndToleratesAMissingVersion() {
    UUID definitionId = UUID.randomUUID();
    WorkflowVersion version =
        new WorkflowVersion(tenantId, definitionId, 3, graphWith(null), WorkflowStatus.PUBLISHED);
    version.updateProcessSla(policy("{\"targetSeconds\":1200,\"warningOffsetsSeconds\":[120]}"));
    when(versionRepository.findByWorkflowIdAndVersionAndTenantId(definitionId, 3, tenantId))
        .thenReturn(Optional.of(version));
    when(versionRepository.findByWorkflowIdAndVersionAndTenantId(definitionId, 4, tenantId))
        .thenReturn(Optional.empty());

    assertThat(service.processSlaOfVersion(tenantId, definitionId, 3))
        .get()
        .extracting("targetSeconds", "warningOffsetsSeconds")
        .containsExactly(1200L, List.of(120L));
    assertThat(service.processSlaOfVersion(tenantId, definitionId, 4)).isEmpty();
  }
}
