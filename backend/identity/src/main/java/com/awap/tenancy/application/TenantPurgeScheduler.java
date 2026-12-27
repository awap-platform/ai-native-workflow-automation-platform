package com.awap.tenancy.application;

import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Scheduled pass over the confirmed tenant deletion requests whose cooling-off window elapsed
 * (issue 652). The pass calls the worker through its transactional proxy and isolates a failing
 * request from the next one; a failure is recorded on the request and counted.
 */
@Service
@ConditionalOnProperty(
    name = "awap.privacy.tenant-deletion.worker-enabled",
    havingValue = "true",
    matchIfMissing = true)
public class TenantPurgeScheduler {

  private static final int MAX_FAILURE_REASON = 500;
  private static final Logger log = LoggerFactory.getLogger(TenantPurgeScheduler.class);

  private final TenantDeletionRepository requests;
  private final TenantPurgeWorker worker;
  private final MeterRegistry meterRegistry;
  private final Clock clock;

  @Autowired
  public TenantPurgeScheduler(
      TenantDeletionRepository requests, TenantPurgeWorker worker, MeterRegistry meterRegistry) {
    this(requests, worker, meterRegistry, Clock.systemUTC());
  }

  public TenantPurgeScheduler(
      TenantDeletionRepository requests,
      TenantPurgeWorker worker,
      MeterRegistry meterRegistry,
      Clock clock) {
    this.requests = requests;
    this.worker = worker;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
  }

  /** Scheduled pass over the confirmed requests whose cooling-off window has elapsed. */
  @Scheduled(fixedDelayString = "${awap.privacy.tenant-deletion.worker-interval-ms:60000}")
  public void scheduledRun() {
    runDue();
  }

  /**
   * Runs every READY request; a failure is recorded per request and does not block the next one.
   */
  public int runDue() {
    int purged = 0;
    for (TenantDeletionRequest request : requests.findReady(clock.instant())) {
      try {
        worker.purge(request.id());
        purged++;
      } catch (RuntimeException failure) {
        String reason = truncate("WORKER: " + failure.getMessage());
        requests.markStatus(request.id(), TenantDeletionStatus.FAILED, reason, null);
        meterRegistry.counter(TenantPurgeWorker.FAILED_METRIC).increment();
        log.warn("Tenant deletion {} failed before its steps: {}", request.id(), reason);
      }
    }
    return purged;
  }

  private static String truncate(String reason) {
    return reason.substring(0, Math.min(reason.length(), MAX_FAILURE_REASON));
  }
}
