package com.awap.engine.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.workflow.domain.ProcessSlaPolicy;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Deadline snapshot and pause/resume arithmetic of the process SLA on instances (issue 624). */
class WorkflowInstanceProcessSlaTest {

  private static final Instant START = Instant.parse("2026-06-01T08:00:00Z");

  private WorkflowInstance running() {
    WorkflowInstance instance =
        new WorkflowInstance(
            UUID.randomUUID(), UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");
    instance.applyProcessSla(new ProcessSlaPolicy(3600L, List.of(300L, 900L)), START);
    return instance;
  }

  @Test
  void snapshotsThePolicyAndComputesTheDeadlineAtStart() {
    WorkflowInstance instance = running();

    assertThat(instance.getSlaDeadlineAt()).isEqualTo(Instant.parse("2026-06-01T09:00:00Z"));
    assertThat(instance.getSlaTargetSeconds()).isEqualTo(3600L);
    assertThat(instance.getSlaWarningOffsetsSeconds()).containsExactly(300L, 900L);
    assertThat(instance.getSlaPausedAt()).isNull();
  }

  @Test
  void anInstanceWithoutAPolicyKeepsNullSlaFields() {
    WorkflowInstance instance =
        new WorkflowInstance(
            UUID.randomUUID(), UUID.randomUUID(), 1, WorkflowState.RUNNING, null, "{}");

    assertThat(instance.getSlaDeadlineAt()).isNull();
    assertThat(instance.getSlaTargetSeconds()).isNull();
    assertThat(instance.getSlaWarningOffsetsSeconds()).isEmpty();

    instance.applyProcessSla(new ProcessSlaPolicy(600L, List.of()), START);
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(Instant.parse("2026-06-01T08:10:00Z"));
    instance.applyProcessSla(null, START);
    assertThat(instance.getSlaDeadlineAt()).isNull();
    assertThat(instance.getSlaTargetSeconds()).isNull();
  }

  @Test
  void pausingFreezesTheClockAndResumingExtendsTheDeadline() {
    WorkflowInstance instance = running();
    Instant originalDeadline = instance.getSlaDeadlineAt();

    instance.pause(Instant.parse("2026-06-01T08:10:00Z"));
    assertThat(instance.getState()).isEqualTo(WorkflowState.PAUSED);
    assertThat(instance.getSlaPausedAt()).isEqualTo(Instant.parse("2026-06-01T08:10:00Z"));
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(originalDeadline);

    instance.resume(Instant.parse("2026-06-01T08:40:00Z"));
    assertThat(instance.getState()).isEqualTo(WorkflowState.RUNNING);
    assertThat(instance.getSlaPausedAt()).isNull();
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(originalDeadline.plusSeconds(1800));
  }

  @Test
  void aSecondPauseResumeCycleAccumulatesAndATinyPauseNeverShrinksTheDeadline() {
    WorkflowInstance instance = running();
    Instant deadline = instance.getSlaDeadlineAt();

    instance.pause(Instant.parse("2026-06-01T08:10:00Z"));
    instance.resume(Instant.parse("2026-06-01T08:20:00Z"));
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(deadline.plusSeconds(600));

    Instant afterFirst = instance.getSlaDeadlineAt();
    instance.pause(Instant.parse("2026-06-01T08:21:00.500Z"));
    instance.resume(Instant.parse("2026-06-01T08:21:00.800Z"));
    assertThat(instance.getSlaDeadlineAt()).isEqualTo(afterFirst);
  }

  @Test
  void pauseAndResumeWithoutAnSlaStillChangeStateOnly() {
    WorkflowInstance instance =
        new WorkflowInstance(
            UUID.randomUUID(), UUID.randomUUID(), 1, WorkflowState.WAITING, null, "{}");

    instance.pause(Instant.parse("2026-06-01T08:10:00Z"));
    assertThat(instance.getSlaPausedAt()).isNull();
    instance.resume(Instant.parse("2026-06-01T08:20:00Z"));
    assertThat(instance.getState()).isEqualTo(WorkflowState.RUNNING);
    assertThat(instance.getSlaDeadlineAt()).isNull();
  }

  @Test
  void statePreconditionsStillGuardPauseAndResume() {
    WorkflowInstance instance =
        new WorkflowInstance(
            UUID.randomUUID(), UUID.randomUUID(), 1, WorkflowState.CREATED, null, "{}");
    assertThatThrownBy(() -> instance.pause(Instant.parse("2026-06-01T08:10:00Z")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> instance.resume(Instant.parse("2026-06-01T08:10:00Z")))
        .isInstanceOf(IllegalStateException.class);
  }
}
