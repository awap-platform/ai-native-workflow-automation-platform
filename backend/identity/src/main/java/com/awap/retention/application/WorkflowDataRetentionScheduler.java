package com.awap.retention.application;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionPolicy;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Archives then purges expired workflow data per tenant and class (issue 654).
 *
 * <p>Only active tenants are visited; a tenant pending deletion belongs to the tenant purge worker.
 * Each class drains in bounded batches through {@link RetentionBatchPurger}, pausing between
 * batches, and emits archived, purged and archive-failure counters tagged by class and tenant.
 * Execution logs keep their dedicated scheduler, which reads the same tenant override for that
 * class.
 */
@Service
public class WorkflowDataRetentionScheduler {

  public static final String PURGED_METRIC = "awap.workflowdata.retention.purged";
  public static final String ARCHIVED_METRIC = "awap.workflowdata.retention.archived";
  public static final String ARCHIVE_FAILED_METRIC = "awap.workflowdata.retention.archive_failed";
  public static final String CLASS_TAG = "class";
  public static final String TENANT_TAG = "tenant";

  private static final Logger log = LoggerFactory.getLogger(WorkflowDataRetentionScheduler.class);
  private static final List<RetentionDataClass> SCHEDULED_CLASSES =
      List.of(
          RetentionDataClass.WORKFLOW_INSTANCE,
          RetentionDataClass.FORM_SUBMISSION,
          RetentionDataClass.TASK,
          RetentionDataClass.TASK_COMMENT,
          RetentionDataClass.ATTACHMENT);

  private final RetentionPurgeRepository repository;
  private final RetentionBatchPurger purger;
  private final RetentionPolicyService policyService;
  private final boolean enabled;
  private final int batchSize;
  private final boolean archiveEnabled;
  private final Duration batchPause;
  private final Clock clock;
  private final MeterRegistry meterRegistry;

  @Autowired
  public WorkflowDataRetentionScheduler(
      RetentionPurgeRepository repository,
      RetentionBatchPurger purger,
      RetentionPolicyService policyService,
      MeterRegistry meterRegistry,
      @Value("${awap.retention.workflow-data.enabled:true}") boolean enabled,
      @Value("${awap.retention.workflow-data.batch-size:500}") int batchSize,
      @Value("${awap.retention.workflow-data.archive-enabled:true}") boolean archiveEnabled,
      @Value("${awap.retention.workflow-data.pause-ms:10}") long pauseMs) {
    this(
        repository,
        purger,
        policyService,
        enabled,
        batchSize,
        archiveEnabled,
        Duration.ofMillis(pauseMs),
        Clock.systemUTC(),
        meterRegistry);
  }

  public WorkflowDataRetentionScheduler(
      RetentionPurgeRepository repository,
      RetentionBatchPurger purger,
      RetentionPolicyService policyService,
      boolean enabled,
      int batchSize,
      boolean archiveEnabled,
      Duration batchPause,
      Clock clock,
      MeterRegistry meterRegistry) {
    if (batchSize < 1 || batchSize > 5000) {
      throw new IllegalArgumentException("The retention batch size must be between 1 and 5000.");
    }
    if (batchPause == null || batchPause.isNegative()) {
      throw new IllegalArgumentException("The retention batch pause must not be negative.");
    }
    this.repository = repository;
    this.purger = purger;
    this.policyService = policyService;
    this.enabled = enabled;
    this.batchSize = batchSize;
    this.archiveEnabled = archiveEnabled;
    this.batchPause = batchPause;
    this.clock = clock;
    this.meterRegistry = meterRegistry;
  }

  /** Runs one retention pass across active tenants and returns the totals. */
  @Scheduled(cron = "${awap.retention.workflow-data.cron:0 30 3 * * *}")
  public PurgeResult purgeExpired() {
    if (!enabled) {
      return new PurgeResult(0, 0, 0);
    }
    Instant now = clock.instant();
    int totalDeleted = 0;
    int totalArchived = 0;
    int archiveFailures = 0;
    for (UUID tenantId : repository.findActiveTenantIds()) {
      Map<RetentionDataClass, RetentionPolicy> policies = policyService.effectivePolicies(tenantId);
      for (RetentionDataClass dataClass : SCHEDULED_CLASSES) {
        Instant cutoff = policies.get(dataClass).cutoff(now);
        int deleted = 0;
        int archived = 0;
        while (true) {
          RetentionBatchPurger.BatchOutcome outcome;
          try {
            outcome = purger.purgeBatch(tenantId, dataClass, cutoff, batchSize, archiveEnabled);
          } catch (RetentionArchiveException failure) {
            archiveFailures++;
            Counter.builder(ARCHIVE_FAILED_METRIC)
                .tag(CLASS_TAG, dataClass.name())
                .tag(TENANT_TAG, tenantId.toString())
                .register(meterRegistry)
                .increment();
            log.warn(
                "Workflow data retention stopped for {} of tenant {} after archive failure.",
                dataClass,
                tenantId);
            break;
          }
          if (outcome.claimed() == 0) {
            break;
          }
          deleted += outcome.deleted();
          archived += outcome.archived();
          pauseBetweenBatches();
        }
        if (deleted > 0) {
          Counter.builder(PURGED_METRIC)
              .tag(CLASS_TAG, dataClass.name())
              .tag(TENANT_TAG, tenantId.toString())
              .register(meterRegistry)
              .increment(deleted);
          totalDeleted += deleted;
        }
        if (archived > 0) {
          Counter.builder(ARCHIVED_METRIC)
              .tag(CLASS_TAG, dataClass.name())
              .tag(TENANT_TAG, tenantId.toString())
              .register(meterRegistry)
              .increment(archived);
          totalArchived += archived;
        }
      }
    }
    return new PurgeResult(totalDeleted, totalArchived, archiveFailures);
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
  public record PurgeResult(int deleted, int archived, int archiveFailures) {}
}
