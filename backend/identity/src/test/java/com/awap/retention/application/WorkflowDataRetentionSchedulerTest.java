package com.awap.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.engine.application.RetentionTransaction;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionPolicy;
import com.awap.retention.domain.RetentionRecord;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/** Workflow data retention scheduler and batch purger behaviour (issue 654). */
class WorkflowDataRetentionSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

  private final RetentionPurgeRepository repository = mock(RetentionPurgeRepository.class);
  private final RetentionBatchPurger purger = mock(RetentionBatchPurger.class);
  private final RetentionPolicyService policyService = mock(RetentionPolicyService.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private static RetentionTransaction noTransaction() {
    return new RetentionTransaction() {
      @Override
      public <T> T execute(Supplier<T> work) {
        return work.get();
      }
    };
  }

  private static Map<RetentionDataClass, RetentionPolicy> policies() {
    Map<RetentionDataClass, RetentionPolicy> map = new EnumMap<>(RetentionDataClass.class);
    for (RetentionDataClass dataClass : RetentionDataClass.values()) {
      map.put(dataClass, new RetentionPolicy(dataClass, dataClass.defaultRetentionDays()));
    }
    return map;
  }

  private WorkflowDataRetentionScheduler scheduler(boolean enabled, Duration pause, int batchSize) {
    return new WorkflowDataRetentionScheduler(
        repository,
        purger,
        policyService,
        enabled,
        batchSize,
        true,
        pause,
        Clock.fixed(NOW, ZoneOffset.UTC),
        registry);
  }

  private static RetentionRecord record() {
    return new RetentionRecord(
        UUID.randomUUID(), "{\"id\":\"x\"}", Instant.parse("2026-01-01T00:00:00Z"));
  }

  @Test
  void archivesEligibleRowsBeforeDeletionAndEmitsArchivedAndDeletedMetrics() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
    when(policyService.effectivePolicies(TENANT)).thenReturn(policies());
    when(purger.purgeBatch(any(), any(), any(), anyInt(), anyBoolean()))
        .thenReturn(new RetentionBatchPurger.BatchOutcome(0, 0, 0));
    when(purger.purgeBatch(
            eq(TENANT), eq(RetentionDataClass.WORKFLOW_INSTANCE), any(), anyInt(), anyBoolean()))
        .thenReturn(
            new RetentionBatchPurger.BatchOutcome(2, 2, 2),
            new RetentionBatchPurger.BatchOutcome(0, 0, 0));

    WorkflowDataRetentionScheduler.PurgeResult result =
        scheduler(true, Duration.ZERO, 2).purgeExpired();

    assertThat(result.deleted()).isEqualTo(2);
    assertThat(result.archived()).isEqualTo(2);
    assertThat(result.archiveFailures()).isZero();
    verify(purger, times(2))
        .purgeBatch(
            eq(TENANT),
            eq(RetentionDataClass.WORKFLOW_INSTANCE),
            eq(NOW.minusSeconds(365 * 86_400L)),
            eq(2),
            eq(true));
    assertThat(
            registry
                .get(WorkflowDataRetentionScheduler.PURGED_METRIC)
                .tag(WorkflowDataRetentionScheduler.CLASS_TAG, "WORKFLOW_INSTANCE")
                .tag(WorkflowDataRetentionScheduler.TENANT_TAG, TENANT.toString())
                .counter()
                .count())
        .isEqualTo(2.0);
    assertThat(
            registry
                .get(WorkflowDataRetentionScheduler.ARCHIVED_METRIC)
                .tag(WorkflowDataRetentionScheduler.CLASS_TAG, "WORKFLOW_INSTANCE")
                .tag(WorkflowDataRetentionScheduler.TENANT_TAG, TENANT.toString())
                .counter()
                .count())
        .isEqualTo(2.0);
  }

  @Test
  void archivesBatchBeforeDeletingItAndSkipsArchiveWhenDisabled() {
    RetentionRecord row = record();
    when(repository.claimBatch(eq(RetentionDataClass.TASK), eq(TENANT), any(), anyInt(), any()))
        .thenReturn(List.of(row));
    when(repository.deleteClaim(eq(RetentionDataClass.TASK), eq(TENANT), any(), any()))
        .thenReturn(1);
    RetentionArchiver archiver = mock(RetentionArchiver.class);
    RetentionBatchPurger batchPurger =
        new RetentionBatchPurger(repository, archiver, noTransaction());

    RetentionBatchPurger.BatchOutcome outcome =
        batchPurger.purgeBatch(TENANT, RetentionDataClass.TASK, NOW, 10, true);

    assertThat(outcome.claimed()).isEqualTo(1);
    assertThat(outcome.archived()).isEqualTo(1);
    assertThat(outcome.deleted()).isEqualTo(1);
    InOrder order = inOrder(archiver, repository);
    order.verify(archiver).archive(TENANT, RetentionDataClass.TASK, List.of(row));
    order.verify(repository).deleteClaim(eq(RetentionDataClass.TASK), eq(TENANT), any(), any());

    RetentionBatchPurger.BatchOutcome noArchive =
        batchPurger.purgeBatch(TENANT, RetentionDataClass.TASK, NOW, 10, false);
    assertThat(noArchive.archived()).isZero();
    verify(archiver, times(1)).archive(any(), any(), any());
  }

  @Test
  void deletesNothingForABatchWhoseArchiveWriteFailed() {
    when(repository.claimBatch(
            eq(RetentionDataClass.TASK_COMMENT), eq(TENANT), any(), anyInt(), any()))
        .thenReturn(List.of(record()));
    RetentionArchiver broken = mock(RetentionArchiver.class);
    org.mockito.Mockito.doThrow(new RetentionArchiveException("disk full", null))
        .when(broken)
        .archive(any(), any(), any());
    RetentionBatchPurger batchPurger =
        new RetentionBatchPurger(repository, broken, noTransaction());

    assertThatThrownBy(
            () -> batchPurger.purgeBatch(TENANT, RetentionDataClass.TASK_COMMENT, NOW, 10, true))
        .isInstanceOf(RetentionArchiveException.class)
        .hasMessageContaining("disk full");
    verify(repository).releaseClaim(eq(RetentionDataClass.TASK_COMMENT), eq(TENANT), any());
    verify(repository, never()).deleteClaim(any(), any(), any(), any());
  }

  @Test
  void recordsAnArchiveFailureAndContinuesWithTheNextClass() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
    when(policyService.effectivePolicies(TENANT)).thenReturn(policies());
    when(purger.purgeBatch(any(), any(), any(), anyInt(), anyBoolean()))
        .thenReturn(new RetentionBatchPurger.BatchOutcome(0, 0, 0));
    when(purger.purgeBatch(eq(TENANT), eq(RetentionDataClass.TASK), any(), anyInt(), anyBoolean()))
        .thenThrow(new RetentionArchiveException("archive failed", null));
    when(purger.purgeBatch(
            eq(TENANT), eq(RetentionDataClass.TASK_COMMENT), any(), anyInt(), anyBoolean()))
        .thenReturn(
            new RetentionBatchPurger.BatchOutcome(1, 1, 1),
            new RetentionBatchPurger.BatchOutcome(0, 0, 0));

    WorkflowDataRetentionScheduler.PurgeResult result =
        scheduler(true, Duration.ZERO, 5).purgeExpired();

    assertThat(result.archiveFailures()).isEqualTo(1);
    assertThat(result.deleted()).isEqualTo(1);
    assertThat(
            registry
                .get(WorkflowDataRetentionScheduler.ARCHIVE_FAILED_METRIC)
                .tag(WorkflowDataRetentionScheduler.CLASS_TAG, "TASK")
                .tag(WorkflowDataRetentionScheduler.TENANT_TAG, TENANT.toString())
                .counter()
                .count())
        .isEqualTo(1.0);

    when(repository.claimBatch(eq(RetentionDataClass.TASK), eq(TENANT), any(), anyInt(), any()))
        .thenReturn(List.of(record()));
    RetentionArchiver broken = mock(RetentionArchiver.class);
    org.mockito.Mockito.doThrow(new IllegalStateException("io error"))
        .when(broken)
        .archive(any(), any(), any());
    RetentionBatchPurger batchPurger =
        new RetentionBatchPurger(repository, broken, noTransaction());
    assertThatThrownBy(() -> batchPurger.purgeBatch(TENANT, RetentionDataClass.TASK, NOW, 10, true))
        .isInstanceOf(RetentionArchiveException.class)
        .hasMessageContaining("Failed to archive");
  }

  @Test
  void keepsAllRowsWhenTheFeatureIsDisabled() {
    WorkflowDataRetentionScheduler.PurgeResult result =
        scheduler(false, Duration.ZERO, 5).purgeExpired();

    assertThat(result.deleted()).isZero();
    assertThat(result.archived()).isZero();
    assertThat(result.archiveFailures()).isZero();
    verifyNoInteractions(repository, purger, policyService);
  }

  @Test
  void pausesBetweenBatchesAndHandlesInterruption() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
    when(policyService.effectivePolicies(TENANT)).thenReturn(policies());
    when(purger.purgeBatch(any(), any(), any(), anyInt(), anyBoolean()))
        .thenReturn(new RetentionBatchPurger.BatchOutcome(0, 0, 0));
    when(purger.purgeBatch(eq(TENANT), eq(RetentionDataClass.TASK), any(), anyInt(), anyBoolean()))
        .thenReturn(
            new RetentionBatchPurger.BatchOutcome(1, 1, 1),
            new RetentionBatchPurger.BatchOutcome(0, 0, 0));
    WorkflowDataRetentionScheduler pausing = scheduler(true, Duration.ofMillis(1), 5);
    assertThat(pausing.purgeExpired().deleted()).isEqualTo(1);

    when(purger.purgeBatch(eq(TENANT), eq(RetentionDataClass.TASK), any(), anyInt(), anyBoolean()))
        .thenReturn(
            new RetentionBatchPurger.BatchOutcome(1, 1, 1),
            new RetentionBatchPurger.BatchOutcome(0, 0, 0));
    Thread.currentThread().interrupt();
    try {
      assertThat(pausing.purgeExpired().deleted()).isEqualTo(1);
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void rejectsAnOutOfRangeBatchSizeOrNegativePause() {
    assertThatThrownBy(() -> scheduler(true, Duration.ZERO, 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("batch size");
    assertThatThrownBy(() -> scheduler(true, Duration.ZERO, 5001))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("batch size");
    assertThatThrownBy(() -> scheduler(true, Duration.ofMillis(-1), 10))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("pause");
  }
}
