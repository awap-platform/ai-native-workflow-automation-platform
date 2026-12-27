package com.awap.tenancy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionEvidenceRepository;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import com.awap.tenancy.infrastructure.TenantPurgeRepository;
import com.awap.tenancy.infrastructure.TenantPurgeStepRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class TenantPurgeWorkerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID REQUEST_ID = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

  private final TenantDeletionRepository requests = mock(TenantDeletionRepository.class);
  private final TenantPurgeStepRepository steps = mock(TenantPurgeStepRepository.class);
  private final TenantPurgeRepository purge = mock(TenantPurgeRepository.class);
  private final TenantDeletionEvidenceRepository evidence =
      mock(TenantDeletionEvidenceRepository.class);
  private final TenantObjectStore objectStore = mock(TenantObjectStore.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private TenantPurgeWorker worker;

  @BeforeEach
  void setUp() {
    worker = new TenantPurgeWorker(requests, steps, purge, evidence, objectStore, registry, clock);
  }

  @Test
  void purgesEveryStepInOrderAndWritesTheEvidence() {
    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.READY)));
    when(steps.completedSteps(REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(steps.detail(REQUEST_ID, TenantPurgeWorker.OBJECT_STORE_PURGED))
        .thenReturn(Optional.empty());
    when(purge.tenantTables()).thenReturn(List.of("task_comments", "users"));
    when(purge.revokeSessions(TENANT)).thenReturn(2);
    when(purge.purgeTable(TENANT, "task_comments")).thenReturn(3);
    when(purge.purgeTable(TENANT, "users")).thenReturn(1);
    when(objectStore.deleteTenantObjects(TENANT)).thenReturn(5);
    when(purge.anonymiseTenant(TENANT)).thenReturn(1);
    when(requests.countOpenRequests()).thenReturn(2);

    TenantPurgeOutcome outcome = worker.purge(REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    assertThat(outcome.request().completedAt()).isEqualTo(NOW);
    TenantDeletionEvidence row = outcome.evidence();
    assertThat(row).isNotNull();
    assertThat(row.tenantId()).isEqualTo(TENANT);
    assertThat(row.actorId()).isEqualTo(ADMIN);
    assertThat(row.deletedAt()).isEqualTo(NOW);
    assertThat(row.tableCounts())
        .containsEntry("SESSIONS_REVOKED", 2)
        .containsEntry("TABLE:task_comments", 3)
        .containsEntry("TABLE:users", 1)
        .containsEntry("OBJECT_STORE_PURGED", 5)
        .containsEntry("TENANT_ANONYMISED", 1);
    assertThat(row.objectCounts()).containsExactly(Map.entry("versions", 5));
    assertThat(row.totalRows()).isEqualTo(12);
    assertThat(row.totalObjects()).isEqualTo(5);

    InOrder order = inOrder(purge, objectStore, steps, evidence, requests);
    order.verify(requests).markStatus(REQUEST_ID, TenantDeletionStatus.IN_PROGRESS, null, null);
    order.verify(purge).revokeSessions(TENANT);
    order.verify(purge).purgeTable(TENANT, "task_comments");
    order.verify(purge).purgeTable(TENANT, "users");
    order.verify(objectStore).deleteTenantObjects(TENANT);
    order.verify(purge).anonymiseTenant(TENANT);
    order.verify(evidence).insert(any(TenantDeletionEvidence.class));
    order.verify(requests).markStatus(REQUEST_ID, TenantDeletionStatus.COMPLETED, null, NOW);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Integer>> detail = ArgumentCaptor.forClass(Map.class);
    verify(steps)
        .record(
            eq(REQUEST_ID),
            eq(TENANT),
            eq(TenantPurgeWorker.OBJECT_STORE_PURGED),
            eq(5),
            detail.capture(),
            eq(NOW));
    assertThat(detail.getValue()).containsExactly(Map.entry("versions", 5));
    verify(steps).record(REQUEST_ID, TENANT, "TABLE:users", 1, Map.of(), NOW);
    assertThat(registry.counter(TenantPurgeWorker.COMPLETED_METRIC).count()).isEqualTo(1.0);
    Gauge gauge = registry.get(TenantPurgeWorker.PENDING_GAUGE).gauge();
    assertThat(gauge.value()).isEqualTo(2.0);
  }

  @Test
  void aResumedRunSkipsCompletedStepsAndNeverCountsARowTwice() {
    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.FAILED)));
    when(purge.tenantTables()).thenReturn(List.of("task_comments", "users"));
    Map<String, Integer> done = new LinkedHashMap<>();
    done.put("SESSIONS_REVOKED", 2);
    done.put("TABLE:task_comments", 3);
    done.put("TABLE:users", 1);
    when(steps.completedSteps(REQUEST_ID)).thenReturn(done);
    when(steps.detail(REQUEST_ID, TenantPurgeWorker.OBJECT_STORE_PURGED))
        .thenReturn(Optional.empty());
    when(objectStore.deleteTenantObjects(TENANT)).thenReturn(5);
    when(purge.anonymiseTenant(TENANT)).thenReturn(1);

    TenantPurgeOutcome outcome = worker.purge(REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    assertThat(outcome.evidence().totalRows()).isEqualTo(2 + 3 + 1 + 5 + 1);
    assertThat(outcome.evidence().objectCounts()).containsExactly(Map.entry("versions", 5));
    verify(purge, never()).revokeSessions(any());
    verify(purge, never()).purgeTable(any(), anyString());
    verify(steps, never())
        .record(eq(REQUEST_ID), eq(TENANT), eq("SESSIONS_REVOKED"), anyInt(), anyMap(), any());
    verify(steps, times(2))
        .record(eq(REQUEST_ID), eq(TENANT), anyString(), anyInt(), anyMap(), any());
  }

  @Test
  void aResumedRunKeepsTheObjectCountOfAnAlreadyCompletedObjectStep() {
    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.READY)));
    when(purge.tenantTables()).thenReturn(List.of());
    Map<String, Integer> done = new LinkedHashMap<>();
    done.put("SESSIONS_REVOKED", 0);
    done.put(TenantPurgeWorker.OBJECT_STORE_PURGED, 7);
    when(steps.completedSteps(REQUEST_ID)).thenReturn(done);
    when(steps.detail(REQUEST_ID, TenantPurgeWorker.OBJECT_STORE_PURGED))
        .thenReturn(Optional.of(Map.of("versions", 7)));
    when(purge.anonymiseTenant(TENANT)).thenReturn(1);

    TenantPurgeOutcome outcome = worker.purge(REQUEST_ID);

    assertThat(outcome.evidence().objectCounts()).containsExactly(Map.entry("versions", 7));
    assertThat(outcome.evidence().totalObjects()).isEqualTo(7);
    assertThat(outcome.evidence().totalRows()).isEqualTo(8);
    verify(objectStore, never()).deleteTenantObjects(any());
  }

  @Test
  void aFailingStepStopsTheRunAndRecordsTheStepAndMessage() {
    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.READY)));
    when(steps.completedSteps(REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(purge.tenantTables()).thenReturn(List.of("users"));
    when(purge.revokeSessions(TENANT)).thenReturn(1);
    when(purge.purgeTable(TENANT, "users")).thenThrow(new IllegalStateException("boom"));
    when(steps.detail(REQUEST_ID, TenantPurgeWorker.OBJECT_STORE_PURGED))
        .thenReturn(Optional.empty());

    TenantPurgeOutcome outcome = worker.purge(REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(TenantDeletionStatus.FAILED);
    assertThat(outcome.request().failureReason()).isEqualTo("TABLE:users: boom");
    assertThat(outcome.evidence()).isNull();
    verify(requests).markStatus(REQUEST_ID, TenantDeletionStatus.FAILED, "TABLE:users: boom", null);
    verify(evidence, never()).insert(any());
    verify(objectStore, never()).deleteTenantObjects(any());
    verify(purge, never()).anonymiseTenant(any());
    assertThat(registry.counter(TenantPurgeWorker.FAILED_METRIC).count()).isEqualTo(1.0);
    assertThat(registry.counter(TenantPurgeWorker.COMPLETED_METRIC).count()).isZero();
  }

  @Test
  void purgeRefusesAnUnconfirmedUnknownOrAlreadyCompletedRequest() {
    when(requests.findRequest(REQUEST_ID)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> worker.purge(REQUEST_ID)).hasMessageContaining("not found");

    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.PENDING)));
    assertThatThrownBy(() -> worker.purge(REQUEST_ID)).hasMessageContaining("not confirmed");

    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.COMPLETED)));
    when(evidence.findByRequestId(REQUEST_ID)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> worker.purge(REQUEST_ID)).hasMessageContaining("evidence");

    TenantDeletionEvidence row =
        new TenantDeletionEvidence(
            UUID.randomUUID(), REQUEST_ID, TENANT, NOW, ADMIN, Map.of(), Map.of(), 0, 0);
    when(evidence.findByRequestId(REQUEST_ID)).thenReturn(Optional.of(row));
    TenantPurgeOutcome replay = worker.purge(REQUEST_ID);
    assertThat(replay.evidence()).isEqualTo(row);
    verify(purge, never()).revokeSessions(any());
    verify(requests, never()).markStatus(any(), any(), any(), any());
  }

  @Test
  void thePlanReviewsSessionsThenEachTableThenObjectsThenTheTenant() {
    when(requests.findRequest(REQUEST_ID))
        .thenReturn(Optional.of(request(TenantDeletionStatus.READY)));
    when(purge.tenantTables()).thenReturn(List.of("alpha", "beta"));
    when(steps.completedSteps(REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(steps.detail(REQUEST_ID, TenantPurgeWorker.OBJECT_STORE_PURGED))
        .thenReturn(Optional.empty());
    when(objectStore.deleteTenantObjects(TENANT)).thenReturn(0);
    when(purge.anonymiseTenant(TENANT)).thenReturn(1);

    worker.purge(REQUEST_ID);

    ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
    verify(steps, times(5))
        .record(eq(REQUEST_ID), eq(TENANT), names.capture(), anyInt(), anyMap(), any());
    assertThat(names.getAllValues())
        .containsExactly(
            "SESSIONS_REVOKED",
            "TABLE:alpha",
            "TABLE:beta",
            "OBJECT_STORE_PURGED",
            "TENANT_ANONYMISED");
  }

  private static TenantDeletionRequest request(TenantDeletionStatus status) {
    return new TenantDeletionRequest(
        REQUEST_ID,
        TENANT,
        ADMIN,
        NOW.minusSeconds(3600),
        NOW.minusSeconds(1800),
        status,
        null,
        null);
  }
}
