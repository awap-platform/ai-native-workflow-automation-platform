package com.awap.engine.application;

import com.awap.engine.domain.ExecutionLogRetentionPolicy;
import com.awap.engine.infrastructure.ExecutionLogRetentionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Purges execution logs past the configured retention window (issue 653).
 *
 * <p>The pass iterates active tenants only (a tenant pending deletion is owned by the tenant purge
 * worker), drains each tenant in bounded batches through {@link ExecutionLogBatchPurger}, pauses
 * between batches and records one purge counter per tenant. A failed archive stops that tenant for
 * the run, deletes nothing for the failed batch and increments the archive-failure counter; other
 * tenants still run.
 */
@Service
public class ExecutionLogRetentionScheduler {

  public static final String PURGED_METRIC = "awap.executionlog.retention.purged";
  public static final String ARCHIVE_FAILED_METRIC = "awap.executionlog.retention.archive_failed";
  public static final String TENANT_TAG = "tenant";

  private static final Logger log = LoggerFactory.getLogger(ExecutionLogRetentionScheduler.class);

  private final ExecutionLogRetentionRepository repository;
  private final ExecutionLogBatchPurger purger;
  private final ExecutionLogRetentionPolicy policy;
  private final ExecutionLogRetentionOverride policyOverride;
  private final boolean enabled;
  private final Duration batchPause;
  private final Clock clock;
  private final MeterRegistry meterRegistry;

  @Autowired
  public ExecutionLogRetentionScheduler(
      ExecutionLogRetentionRepository repository,
      ExecutionLogBatchPurger purger,
      MeterRegistry meterRegistry,
      ExecutionLogRetentionOverride policyOverride,
      @Value("${awap.execution-log.retention.enabled:true}") boolean enabled,
      @Value("${awap.execution-log.retention.days:7}") long retentionDays,
      @Value("${awap.execution-log.retention.batch-size:500}") int batchSize,
      @Value("${awap.execution-log.retention.archive-enabled:true}") boolean archiveEnabled,
      @Value("${awap.execution-log.retention.pause-ms:10}") long pauseMs) {
    this(
        repository,
        purger,
        new ExecutionLogRetentionPolicy(Duration.ofDays(retentionDays), batchSize, archiveEnabled),
        enabled,
        Duration.ofMillis(pauseMs),
        Clock.systemUTC(),
        meterRegistry,
        policyOverride);
  }

  public ExecutionLogRetentionScheduler(
      ExecutionLogRetentionRepository repository,
      ExecutionLogBatchPurger purger,
      ExecutionLogRetentionPolicy policy,
      boolean enabled,
      Duration batchPause,
      Clock clock,
      MeterRegistry meterRegistry) {
    this(repository, purger, policy, enabled, batchPause, clock, meterRegistry, null);
  }

  public ExecutionLogRetentionScheduler(
      ExecutionLogRetentionRepository repository,
      ExecutionLogBatchPurger purger,
      ExecutionLogRetentionPolicy policy,
      boolean enabled,
      Duration batchPause,
      Clock clock,
      MeterRegistry meterRegistry,
      ExecutionLogRetentionOverride policyOverride) {
    if (batchPause == null || batchPause.isNegative()) {
      throw new IllegalArgumentException("The execution log batch pause must not be negative.");
    }
    this.repository = repository;
    this.purger = purger;
    this.policy = policy;
    this.policyOverride = policyOverride;
    this.enabled = enabled;
    this.batchPause = batchPause;
    this.clock = clock;
    this.meterRegistry = meterRegistry;
  }

  /** Runs one retention pass across active tenants and returns the totals. */
  @Scheduled(cron = "${awap.execution-log.retention.cron:0 15 3 * * *}")
  public PurgeResult purgeExpired() {
    if (!enabled) {
      return new PurgeResult(0, 0);
    }
    Instant now = clock.instant();
    int totalDeleted = 0;
    int archiveFailures = 0;
    for (UUID tenantId : repository.findActiveTenantIds()) {
      Instant cutoff = tenantCutoff(tenantId, now);
      int tenantDeleted = 0;
      while (true) {
        ExecutionLogBatchPurger.BatchOutcome outcome;
        try {
          outcome = purger.purgeBatch(tenantId, cutoff, policy);
        } catch (ExecutionLogArchiveException failure) {
          archiveFailures++;
          Counter.builder(ARCHIVE_FAILED_METRIC)
              .tag(TENANT_TAG, tenantId.toString())
              .register(meterRegistry)
              .increment();
          log.warn(
              "Execution log retention stopped for tenant {} after archive failure.", tenantId);
          break;
        }
        if (outcome.claimed() == 0) {
          break;
        }
        tenantDeleted += outcome.deleted();
        pauseBetweenBatches();
      }
      if (tenantDeleted > 0) {
        Counter.builder(PURGED_METRIC)
            .tag(TENANT_TAG, tenantId.toString())
            .register(meterRegistry)
            .increment(tenantDeleted);
        totalDeleted += tenantDeleted;
        log.info(
            "Execution log retention purged {} rows for tenant {} older than {} (window: {}).",
            tenantDeleted,
            tenantId,
            cutoff,
            policy.retention());
      }
    }
    return new PurgeResult(totalDeleted, archiveFailures);
  }

  private Instant tenantCutoff(UUID tenantId, Instant now) {
    if (policyOverride != null) {
      Integer days = policyOverride.daysFor(tenantId);
      if (days != null && days > 0) {
        return now.minus(Duration.ofDays(days));
      }
    }
    return policy.cutoff(now);
  }

  private void pauseBetweenBatches() {
    if (batchPause.isZero()) {
      return;
    }
    try {
      Thread.sleep(batchPause.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Outcome of one pass. */
  public record PurgeResult(int deleted, int archiveFailures) {}
}
