package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.engine.domain.ExecutionLogRecord;
import com.awap.engine.domain.ExecutionLogRetentionPolicy;
import com.awap.engine.infrastructure.ExecutionLogRetentionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

/** Scheduler, batch purger and failure/boundary behaviour of execution-log retention (653). */
class ExecutionLogRetentionSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-12-29T03:15:00Z");
  private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_TENANT = UUID.fromString("22222222-2222-2222-2222-222222222222");

  private final ExecutionLogRetentionRepository repository =
      mock(ExecutionLogRetentionRepository.class);
  private final ExecutionLogBatchPurger purger = mock(ExecutionLogBatchPurger.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ExecutionLogRetentionPolicy policy =
      new ExecutionLogRetentionPolicy(Duration.ofDays(7), 2, true);

  private ExecutionLogRetentionScheduler scheduler(boolean enabled) {
    return new ExecutionLogRetentionScheduler(
        repository,
        purger,
        policy,
        enabled,
        Duration.ZERO,
        Clock.fixed(NOW, ZoneOffset.UTC),
        registry);
  }

  private static ExecutionLogRecord record(UUID tenant) {
    return new ExecutionLogRecord(
        UUID.randomUUID(),
        tenant,
        UUID.randomUUID(),
        "node-1",
        "TASK",
        "NODE_COMPLETED",
        "{}",
        NOW.minus(Duration.ofDays(10)));
  }

  private static RetentionTransaction noTransaction() {
    return new RetentionTransaction() {
      @Override
      public <T> T execute(java.util.function.Supplier<T> work) {
        return work.get();
      }
    };
  }

  @Test
  void purgesRowsOlderThanTheWindowInBatchesAndLoopsUntilDrained() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(2, 2),
            new ExecutionLogBatchPurger.BatchOutcome(1, 1),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));

    ExecutionLogRetentionScheduler.PurgeResult result = scheduler(true).purgeExpired();

    assertThat(result.deleted()).isEqualTo(3);
    verify(purger, org.mockito.Mockito.times(3)).purgeBatch(eq(TENANT), any(), eq(policy));
    ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
    verify(purger, org.mockito.Mockito.atLeastOnce())
        .purgeBatch(eq(TENANT), cutoff.capture(), eq(policy));
    assertThat(cutoff.getValue()).isEqualTo(NOW.minus(Duration.ofDays(7)));
  }

  @Test
  void emitsAMetricWithTheDeletedCountPerTenant() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT, OTHER_TENANT));
    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(2, 2),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));
    when(purger.purgeBatch(eq(OTHER_TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(1, 1),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));

    ExecutionLogRetentionScheduler.PurgeResult result = scheduler(true).purgeExpired();

    assertThat(result.deleted()).isEqualTo(3);
    Counter tenantCounter =
        registry
            .get(ExecutionLogRetentionScheduler.PURGED_METRIC)
            .tag(ExecutionLogRetentionScheduler.TENANT_TAG, TENANT.toString())
            .counter();
    Counter otherCounter =
        registry
            .get(ExecutionLogRetentionScheduler.PURGED_METRIC)
            .tag(ExecutionLogRetentionScheduler.TENANT_TAG, OTHER_TENANT.toString())
            .counter();
    assertThat(tenantCounter.count()).isEqualTo(2.0);
    assertThat(otherCounter.count()).isEqualTo(1.0);
  }

  @Test
  void archivesRowsBeforeDeletingThem() {
    ExecutionLogRecord row = record(TENANT);
    when(repository.claimBatch(eq(TENANT), any(), anyInt(), any())).thenReturn(List.of(row));
    when(repository.deleteClaim(eq(TENANT), any())).thenReturn(1);
    ExecutionLogArchiver archiver = mock(ExecutionLogArchiver.class);
    ExecutionLogBatchPurger batchPurger =
        new ExecutionLogBatchPurger(repository, archiver, noTransaction());

    ExecutionLogBatchPurger.BatchOutcome outcome = batchPurger.purgeBatch(TENANT, NOW, policy);

    assertThat(outcome.claimed()).isEqualTo(1);
    assertThat(outcome.deleted()).isEqualTo(1);
    InOrder order = inOrder(archiver, repository);
    order.verify(archiver).archive(TENANT, List.of(row));
    order.verify(repository).deleteClaim(eq(TENANT), any());
  }

  @Test
  void deletesWithoutArchivingWhenArchivingIsDisabled() {
    ExecutionLogRecord row = record(TENANT);
    when(repository.claimBatch(eq(TENANT), any(), anyInt(), any())).thenReturn(List.of(row));
    when(repository.deleteClaim(eq(TENANT), any())).thenReturn(1);
    ExecutionLogArchiver archiver = mock(ExecutionLogArchiver.class);
    ExecutionLogBatchPurger batchPurger =
        new ExecutionLogBatchPurger(repository, archiver, noTransaction());
    ExecutionLogRetentionPolicy noArchive =
        new ExecutionLogRetentionPolicy(Duration.ofDays(7), 2, false);

    ExecutionLogBatchPurger.BatchOutcome outcome = batchPurger.purgeBatch(TENANT, NOW, noArchive);

    assertThat(outcome.deleted()).isEqualTo(1);
    verifyNoInteractions(archiver);
    verify(repository).deleteClaim(eq(TENANT), any());
  }

  @Test
  void keepsARowExactlyAtTheBoundary() {
    ExecutionLogRetentionPolicy local =
        new ExecutionLogRetentionPolicy(Duration.ofDays(7), 2, true);

    assertThat(local.isExpired(local.cutoff(NOW), NOW)).isFalse();
    assertThat(local.isExpired(local.cutoff(NOW).minusSeconds(1), NOW)).isTrue();
  }

  @Test
  void keepsAllRowsWhenTheFeatureIsDisabled() {
    ExecutionLogRetentionScheduler.PurgeResult result = scheduler(false).purgeExpired();

    assertThat(result.deleted()).isZero();
    assertThat(result.archiveFailures()).isZero();
    verifyNoInteractions(repository, purger);
  }

  @Test
  void rejectsZeroOrNegativeRetentionConfigurationAtStartup() {
    ExecutionLogRetentionRepository repo = mock(ExecutionLogRetentionRepository.class);
    ExecutionLogBatchPurger batchPurger = mock(ExecutionLogBatchPurger.class);
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    assertThatThrownBy(
            () ->
                new ExecutionLogRetentionScheduler(
                    repo, batchPurger, meterRegistry, null, true, 0, 100, true, 10))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be positive");
    assertThatThrownBy(
            () ->
                new ExecutionLogRetentionScheduler(
                    repo, batchPurger, meterRegistry, null, true, -1, 100, true, 10))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be positive");
    assertThatThrownBy(
            () ->
                new ExecutionLogRetentionScheduler(
                    repo, batchPurger, meterRegistry, null, true, 7, 100, true, -5))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("pause");
  }

  @Test
  void recordsAnArchiveFailureAndDeletesNothingForThatBatch() {
    ExecutionLogRecord row = record(TENANT);
    when(repository.claimBatch(eq(TENANT), any(), anyInt(), any())).thenReturn(List.of(row));
    ExecutionLogArchiver archiver = mock(ExecutionLogArchiver.class);
    org.mockito.Mockito.doThrow(new ExecutionLogArchiveException("disk full", null))
        .when(archiver)
        .archive(eq(TENANT), any());
    ExecutionLogBatchPurger batchPurger =
        new ExecutionLogBatchPurger(repository, archiver, noTransaction());

    assertThatThrownBy(() -> batchPurger.purgeBatch(TENANT, NOW, policy))
        .isInstanceOf(ExecutionLogArchiveException.class)
        .hasMessageContaining("disk full");
    verify(repository).releaseClaim(eq(TENANT), any());
    verify(repository, never()).deleteClaim(any(), any());
  }

  @Test
  void pausesBetweenBatchesAndHandlesInterruption() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(1, 1),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));
    ExecutionLogRetentionScheduler pausing =
        new ExecutionLogRetentionScheduler(
            repository,
            purger,
            policy,
            true,
            Duration.ofMillis(1),
            Clock.fixed(NOW, ZoneOffset.UTC),
            registry);
    assertThat(pausing.purgeExpired().deleted()).isEqualTo(1);

    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(1, 1),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));
    Thread.currentThread().interrupt();
    try {
      assertThat(pausing.purgeExpired().deleted()).isEqualTo(1);
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void usesTheTenantExecutionLogOverrideWhenPresent() {
    ExecutionLogRetentionOverride policyRepository = mock(ExecutionLogRetentionOverride.class);
    when(policyRepository.daysFor(TENANT)).thenReturn(3);
    when(policyRepository.daysFor(OTHER_TENANT)).thenReturn(null);
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT, OTHER_TENANT));
    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenReturn(new ExecutionLogBatchPurger.BatchOutcome(0, 0));
    when(purger.purgeBatch(eq(OTHER_TENANT), any(), eq(policy)))
        .thenReturn(new ExecutionLogBatchPurger.BatchOutcome(0, 0));
    ExecutionLogRetentionScheduler tenantAware =
        new ExecutionLogRetentionScheduler(
            repository,
            purger,
            policy,
            true,
            Duration.ZERO,
            Clock.fixed(NOW, ZoneOffset.UTC),
            registry,
            policyRepository);

    tenantAware.purgeExpired();

    verify(purger).purgeBatch(eq(TENANT), eq(NOW.minus(Duration.ofDays(3))), eq(policy));
    verify(purger).purgeBatch(eq(OTHER_TENANT), eq(NOW.minus(Duration.ofDays(7))), eq(policy));
  }

  @Test
  void commitsTheBatchThroughTheTransactionBoundary() {
    org.springframework.transaction.PlatformTransactionManager manager =
        mock(org.springframework.transaction.PlatformTransactionManager.class);
    org.springframework.transaction.TransactionStatus status =
        new org.springframework.transaction.support.SimpleTransactionStatus(true);
    when(manager.getTransaction(any())).thenReturn(status);
    SpringRetentionTransaction transaction = new SpringRetentionTransaction(manager);

    assertThat(transaction.execute(() -> "archived")).isEqualTo("archived");
    verify(manager).commit(status);
  }

  @Test
  void wrapsANonArchiveFailureAndStopsOnlyTheAffectedTenant() {
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT, OTHER_TENANT));
    when(purger.purgeBatch(eq(TENANT), any(), eq(policy)))
        .thenThrow(new ExecutionLogArchiveException("archive failed", null));
    when(purger.purgeBatch(eq(OTHER_TENANT), any(), eq(policy)))
        .thenReturn(
            new ExecutionLogBatchPurger.BatchOutcome(1, 1),
            new ExecutionLogBatchPurger.BatchOutcome(0, 0));

    ExecutionLogRetentionScheduler.PurgeResult result = scheduler(true).purgeExpired();

    assertThat(result.archiveFailures()).isEqualTo(1);
    assertThat(result.deleted()).isEqualTo(1);
    assertThat(
            registry
                .get(ExecutionLogRetentionScheduler.ARCHIVE_FAILED_METRIC)
                .tag(ExecutionLogRetentionScheduler.TENANT_TAG, TENANT.toString())
                .counter()
                .count())
        .isEqualTo(1.0);

    // A plain runtime failure from the archiver is wrapped in the archive exception.
    when(repository.claimBatch(eq(TENANT), any(), anyInt(), any()))
        .thenReturn(List.of(record(TENANT)));
    ExecutionLogArchiver broken = mock(ExecutionLogArchiver.class);
    org.mockito.Mockito.doThrow(new IllegalStateException("io error"))
        .when(broken)
        .archive(eq(TENANT), any());
    ExecutionLogBatchPurger batchPurger =
        new ExecutionLogBatchPurger(repository, broken, noTransaction());
    assertThatThrownBy(() -> batchPurger.purgeBatch(TENANT, NOW, policy))
        .isInstanceOf(ExecutionLogArchiveException.class)
        .hasMessageContaining("Failed to archive");
  }
}
