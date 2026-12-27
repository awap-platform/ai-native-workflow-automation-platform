package com.awap.tenancy.application;

import com.awap.common.api.AwapException;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionEvidenceRepository;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import com.awap.tenancy.infrastructure.TenantPurgeRepository;
import com.awap.tenancy.infrastructure.TenantPurgeStepRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resumable tenant purge worker (issue 652).
 *
 * <p>The purge runs as an ordered step list: revoke the tenant sessions, delete every tenant table
 * in dependency order through the guarded definer function, delete every object version in the
 * tenant buckets and finally keep the anonymised tenant record. Every finished step is recorded, so
 * a resumed run skips it and never counts a row twice. A failing step leaves the request in {@code
 * FAILED} with the step name and the next run resumes from the next unfinished step. The worker is
 * scheduled; it also runs inline when a platform admin confirms a deletion.
 */
@Service
public class TenantPurgeWorker {

  public static final String COMPLETED_METRIC = "awap.tenant.deletion.completed";
  public static final String FAILED_METRIC = "awap.tenant.deletion.failed";
  public static final String PENDING_GAUGE = "awap.tenant.deletion.pending";
  static final String SESSIONS_REVOKED = "SESSIONS_REVOKED";
  static final String OBJECT_STORE_PURGED = "OBJECT_STORE_PURGED";
  static final String TENANT_ANONYMISED = "TENANT_ANONYMISED";
  static final String TABLE_PREFIX = "TABLE:";
  private static final int MAX_FAILURE_REASON = 500;
  private static final Logger log = LoggerFactory.getLogger(TenantPurgeWorker.class);

  private final TenantDeletionRepository requests;
  private final TenantPurgeStepRepository steps;
  private final TenantPurgeRepository purge;
  private final TenantDeletionEvidenceRepository evidence;
  private final TenantObjectStore objectStore;
  private final MeterRegistry meterRegistry;
  private final Clock clock;

  @Autowired
  public TenantPurgeWorker(
      TenantDeletionRepository requests,
      TenantPurgeStepRepository steps,
      TenantPurgeRepository purge,
      TenantDeletionEvidenceRepository evidence,
      TenantObjectStore objectStore,
      MeterRegistry meterRegistry) {
    this(requests, steps, purge, evidence, objectStore, meterRegistry, Clock.systemUTC());
  }

  public TenantPurgeWorker(
      TenantDeletionRepository requests,
      TenantPurgeStepRepository steps,
      TenantPurgeRepository purge,
      TenantDeletionEvidenceRepository evidence,
      TenantObjectStore objectStore,
      MeterRegistry meterRegistry,
      Clock clock) {
    this.requests = requests;
    this.steps = steps;
    this.purge = purge;
    this.evidence = evidence;
    this.objectStore = objectStore;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
    Gauge.builder(PENDING_GAUGE, requests, TenantDeletionRepository::countOpenRequests)
        .description("Tenant deletion requests that are still open")
        .register(meterRegistry);
  }

  /** Executes or resumes one confirmed request. */
  @Transactional
  public TenantPurgeOutcome purge(UUID requestId) {
    TenantDeletionRequest request =
        requests
            .findRequest(requestId)
            .orElseThrow(
                () -> AwapException.notFound("The tenant deletion request was not found."));
    if (request.status() == TenantDeletionStatus.COMPLETED) {
      TenantDeletionEvidence existing =
          evidence
              .findByRequestId(requestId)
              .orElseThrow(
                  () -> AwapException.notFound("The tenant deletion evidence was not found."));
      return new TenantPurgeOutcome(request, existing);
    }
    if (request.status() == TenantDeletionStatus.PENDING) {
      throw AwapException.conflict("The tenant deletion request is not confirmed yet.");
    }
    requests.markStatus(requestId, TenantDeletionStatus.IN_PROGRESS, null, null);
    Map<String, Integer> counts = new LinkedHashMap<>(steps.completedSteps(requestId));
    Map<String, Integer> objectCounts =
        new LinkedHashMap<>(
            steps.detail(requestId, OBJECT_STORE_PURGED).orElseGet(LinkedHashMap::new));
    for (String step : plan(request.tenantId())) {
      if (counts.containsKey(step)) {
        continue;
      }
      int rows;
      Map<String, Integer> detail = Map.of();
      try {
        rows = execute(step, request.tenantId());
        if (OBJECT_STORE_PURGED.equals(step)) {
          detail = Map.of("versions", rows);
          objectCounts = new LinkedHashMap<>(detail);
        }
      } catch (RuntimeException failure) {
        String reason = truncate(step + ": " + failure.getMessage());
        requests.markStatus(requestId, TenantDeletionStatus.FAILED, reason, null);
        meterRegistry.counter(FAILED_METRIC).increment();
        return new TenantPurgeOutcome(
            withStatus(request, TenantDeletionStatus.FAILED, null, reason), null);
      }
      steps.record(requestId, request.tenantId(), step, rows, detail, clock.instant());
      counts.put(step, rows);
    }
    Instant completedAt = clock.instant();
    int totalRows = counts.values().stream().mapToInt(Integer::intValue).sum();
    int totalObjects = objectCounts.values().stream().mapToInt(Integer::intValue).sum();
    TenantDeletionEvidence row =
        new TenantDeletionEvidence(
            UUID.randomUUID(),
            requestId,
            request.tenantId(),
            completedAt,
            request.requestedBy(),
            counts,
            objectCounts,
            totalRows,
            totalObjects);
    evidence.insert(row);
    requests.markStatus(requestId, TenantDeletionStatus.COMPLETED, null, completedAt);
    meterRegistry.counter(COMPLETED_METRIC).increment();
    return new TenantPurgeOutcome(
        withStatus(request, TenantDeletionStatus.COMPLETED, completedAt, null), row);
  }

  /** The ordered purge plan: sessions, every tenant table in dependency order, objects, tenant. */
  List<String> plan(UUID tenantId) {
    List<String> plan = new ArrayList<>();
    plan.add(SESSIONS_REVOKED);
    for (String table : purge.tenantTables()) {
      plan.add(TABLE_PREFIX + table);
    }
    plan.add(OBJECT_STORE_PURGED);
    plan.add(TENANT_ANONYMISED);
    return plan;
  }

  private int execute(String step, UUID tenantId) {
    if (SESSIONS_REVOKED.equals(step)) {
      return purge.revokeSessions(tenantId);
    }
    if (OBJECT_STORE_PURGED.equals(step)) {
      return objectStore.deleteTenantObjects(tenantId);
    }
    if (TENANT_ANONYMISED.equals(step)) {
      return purge.anonymiseTenant(tenantId);
    }
    return purge.purgeTable(tenantId, step.substring(TABLE_PREFIX.length()));
  }

  private static String truncate(String reason) {
    return reason.substring(0, Math.min(reason.length(), MAX_FAILURE_REASON));
  }

  private static TenantDeletionRequest withStatus(
      TenantDeletionRequest request,
      TenantDeletionStatus status,
      Instant completedAt,
      String failureReason) {
    return new TenantDeletionRequest(
        request.id(),
        request.tenantId(),
        request.requestedBy(),
        request.requestedAt(),
        request.executeAfter(),
        status,
        completedAt,
        failureReason);
  }
}
