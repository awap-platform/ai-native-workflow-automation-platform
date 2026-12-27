package com.awap.tenancy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TenantPurgeSchedulerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

  private final TenantDeletionRepository requests = mock(TenantDeletionRepository.class);
  private final TenantPurgeWorker worker = mock(TenantPurgeWorker.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private TenantPurgeScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler = new TenantPurgeScheduler(requests, worker, registry, clock);
  }

  @Test
  void runDueIsolatesAFailingRequestAndStillPurgesTheNextOne() {
    UUID failing = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    when(requests.findReady(NOW)).thenReturn(List.of(ready(failing), ready(second)));
    when(worker.purge(failing)).thenThrow(new IllegalStateException("database gone"));
    when(worker.purge(second))
        .thenReturn(
            new TenantPurgeOutcome(
                new TenantDeletionRequest(
                    second, TENANT, ADMIN, NOW, NOW, TenantDeletionStatus.COMPLETED, NOW, null),
                null));

    int purged = scheduler.runDue();

    assertThat(purged).isEqualTo(1);
    verify(requests)
        .markStatus(failing, TenantDeletionStatus.FAILED, "WORKER: database gone", null);
    verify(requests, never()).markStatus(second, TenantDeletionStatus.FAILED, null, null);
    assertThat(registry.counter(TenantPurgeWorker.FAILED_METRIC).count()).isEqualTo(1.0);
  }

  @Test
  void aLongFailureMessageIsCappedAtFiveHundredCharacters() {
    UUID failing = UUID.randomUUID();
    when(requests.findReady(NOW)).thenReturn(List.of(ready(failing)));
    String longMessage = "x".repeat(600);
    when(worker.purge(failing)).thenThrow(new IllegalStateException(longMessage));

    scheduler.runDue();

    verify(requests)
        .markStatus(
            eqRequest(failing),
            eqStatus(),
            org.mockito.ArgumentMatchers.argThat(reason -> reason.length() == 500),
            any());
  }

  @Test
  void scheduledRunDelegatesToRunDue() {
    when(requests.findReady(NOW)).thenReturn(List.of());

    scheduler.scheduledRun();

    verify(requests).findReady(NOW);
  }

  private static TenantDeletionRequest ready(UUID id) {
    return new TenantDeletionRequest(
        id, TENANT, ADMIN, NOW, NOW, TenantDeletionStatus.READY, null, null);
  }

  private static UUID eqRequest(UUID id) {
    return org.mockito.ArgumentMatchers.eq(id);
  }

  private static TenantDeletionStatus eqStatus() {
    return org.mockito.ArgumentMatchers.eq(TenantDeletionStatus.FAILED);
  }
}
