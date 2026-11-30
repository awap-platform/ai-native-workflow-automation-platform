package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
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
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.workflow.domain.WorkflowDefinition;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

/** Unit coverage for the idempotent-start insert and its collision outcomes (issue #411). */
class WorkflowStartIdempotencyTest {

  private final WorkflowInstanceRepository instances = mock(WorkflowInstanceRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final IdempotencyRaceMetrics metrics = new IdempotencyRaceMetrics(registry);
  private final WorkflowStartIdempotency idempotency =
      new WorkflowStartIdempotency(instances, new EngineMapperImpl(), metrics);

  private final UUID tenantId = UUID.randomUUID();

  private WorkflowDefinition definition() {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    return definition;
  }

  private WorkflowInstance existing(UUID definitionId, String contextJson) {
    return new WorkflowInstance(
        tenantId, definitionId, 1, WorkflowState.RUNNING, "key-1", contextJson);
  }

  private StartWorkflowRequest request(
      WorkflowDefinition definition, String idempotencyKey, String contextJson) {
    return new StartWorkflowRequest(definition.getId(), idempotencyKey, contextJson);
  }

  private void stubInsertedRow(WorkflowInstance inserted) {
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(1);
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.of(inserted));
  }

  @Test
  void insertReturnsACreatedResult() {
    WorkflowDefinition definition = definition();
    WorkflowInstance inserted =
        new WorkflowInstance(tenantId, definition.getId(), 1, WorkflowState.CREATED, "key-1", "{}");
    stubInsertedRow(inserted);

    WorkflowStartIdempotency.StartAttempt result =
        idempotency.insertOrReplay(tenantId, request(definition, "key-1", "{}"), definition);

    assertThat(result.replayed()).isFalse();
    assertThat(result.instance().getId()).isEqualTo(inserted.getId());
    assertThat(result.instance().getState()).isEqualTo(WorkflowState.CREATED);
  }

  @Test
  void blankKeyIsNormalizedToNullBeforeTheInsert() {
    WorkflowDefinition definition = definition();
    WorkflowInstance inserted =
        new WorkflowInstance(tenantId, definition.getId(), 1, WorkflowState.CREATED, null, "{}");
    stubInsertedRow(inserted);

    idempotency.insertOrReplay(tenantId, request(definition, "   ", "{}"), definition);

    ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
    verify(instances)
        .insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), key.capture());
    assertThat(key.getValue()).isNull();
  }

  @Test
  void nonBlankKeyIsPassedThroughUnchanged() {
    WorkflowDefinition definition = definition();
    WorkflowInstance inserted =
        new WorkflowInstance(tenantId, definition.getId(), 1, WorkflowState.CREATED, "key-1", "{}");
    stubInsertedRow(inserted);

    idempotency.insertOrReplay(tenantId, request(definition, "key-1", "{}"), definition);

    verify(instances)
        .insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), eq("key-1"));
  }

  @Test
  void collisionWithMatchingPayloadReplaysTheWinner() {
    WorkflowDefinition definition = definition();
    WorkflowInstance winner = existing(definition.getId(), "{}");
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);
    when(instances.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(winner));

    WorkflowStartIdempotency.StartAttempt result =
        idempotency.insertOrReplay(tenantId, request(definition, "key-1", "{}"), definition);

    assertThat(result.replayed()).isTrue();
    assertThat(result.instance().getId()).isEqualTo(winner.getId());
    assertThat(registry.counter("awap.idempotency.races", "outcome", "replayed").count())
        .isEqualTo(1.0);
  }

  @Test
  void collisionWithADifferentWorkflowConflicts() {
    WorkflowDefinition definition = definition();
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);
    when(instances.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing(UUID.randomUUID(), "{}")));

    assertThatThrownBy(
            () ->
                idempotency.insertOrReplay(
                    tenantId, request(definition, "key-1", "{}"), definition))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
              assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
            });
    assertThat(registry.counter("awap.idempotency.races", "outcome", "conflict").count())
        .isEqualTo(1.0);
  }

  @Test
  void collisionWithADifferentContextConflicts() {
    WorkflowDefinition definition = definition();
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);
    when(instances.findByTenantIdAndIdempotencyKey(tenantId, "key-1"))
        .thenReturn(Optional.of(existing(definition.getId(), "{\"amount\":10}")));

    assertThatThrownBy(
            () ->
                idempotency.insertOrReplay(
                    tenantId, request(definition, "key-1", "{\"amount\":20}"), definition))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
    assertThat(registry.counter("awap.idempotency.races", "outcome", "conflict").count())
        .isEqualTo(1.0);
  }

  @Test
  void zeroRowsWithABlankKeyIsAnError() {
    WorkflowDefinition definition = definition();
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);

    assertThatThrownBy(
            () -> idempotency.insertOrReplay(tenantId, request(definition, null, "{}"), definition))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
    assertThat(registry.counter("awap.idempotency.races", "outcome", "error").count())
        .isEqualTo(1.0);
  }

  @Test
  void integrityViolationOnTheInsertIsRecordedAndRethrown() {
    WorkflowDefinition definition = definition();
    DataIntegrityViolationException failure = new DataIntegrityViolationException("boom");
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenThrow(failure);

    assertThatThrownBy(
            () ->
                idempotency.insertOrReplay(
                    tenantId, request(definition, "key-1", "{}"), definition))
        .isSameAs(failure);
    assertThat(registry.counter("awap.idempotency.races", "outcome", "error").count())
        .isEqualTo(1.0);
  }

  @Test
  void collisionWithNothingToReplayIsAnError() {
    WorkflowDefinition definition = definition();
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(0);
    when(instances.findByTenantIdAndIdempotencyKey(tenantId, "key-1")).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                idempotency.insertOrReplay(
                    tenantId, request(definition, "key-1", "{}"), definition))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
    assertThat(registry.counter("awap.idempotency.races", "outcome", "error").count())
        .isEqualTo(1.0);
  }

  @Test
  void insertedRowThatCannotBeRefetchedIsNotFound() {
    WorkflowDefinition definition = definition();
    when(instances.insertIfAbsent(any(), any(), any(), anyInt(), anyString(), any(), any()))
        .thenReturn(1);
    when(instances.findByIdAndTenantIdAndDeletedFalse(any(), eq(tenantId)))
        .thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                idempotency.insertOrReplay(
                    tenantId, request(definition, "key-1", "{}"), definition))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Test
  void replayExistingReturnsTheCurrentStateWhenThePayloadMatches() {
    WorkflowDefinition definition = definition();
    WorkflowInstance winner = existing(definition.getId(), null);

    WorkflowStartResult result =
        idempotency.replayExisting(winner, request(definition, "key-1", null));

    assertThat(result.replayed()).isTrue();
    assertThat(result.instance().id()).isEqualTo(winner.getId());
    assertThat(result.instance().state()).isEqualTo("RUNNING");
  }

  @Test
  void replayExistingConflictsWhenTheContextDiffers() {
    WorkflowDefinition definition = definition();
    WorkflowInstance winner = existing(definition.getId(), "{\"a\":1}");

    assertThatThrownBy(
            () -> idempotency.replayExisting(winner, request(definition, "key-1", "{\"b\":2}")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
              assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT);
            });
  }
}
