package com.awap.retention.application;

import com.awap.engine.application.RetentionTransaction;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One bounded, transactional workflow data retention batch (issue 654).
 *
 * <p>The flow is claim, archive, delete. Archiving runs before deletion; an archive failure
 * releases the claim and deletes nothing for that batch. The claim and delete helpers re-check the
 * eligibility predicate and hold flag, so an active reference added mid-batch keeps the row.
 */
@Component
public class RetentionBatchPurger {

  private static final Logger log = LoggerFactory.getLogger(RetentionBatchPurger.class);

  private final RetentionPurgeRepository repository;
  private final RetentionArchiver archiver;
  private final RetentionTransaction transaction;

  public RetentionBatchPurger(
      RetentionPurgeRepository repository,
      RetentionArchiver archiver,
      RetentionTransaction transaction) {
    this.repository = repository;
    this.archiver = archiver;
    this.transaction = transaction;
  }

  /** Claims, archives and deletes one batch for a class; returns the row counts. */
  public BatchOutcome purgeBatch(
      UUID tenantId,
      RetentionDataClass dataClass,
      Instant cutoff,
      int batchSize,
      boolean archiveEnabled) {
    UUID token = UUID.randomUUID();
    return transaction.execute(
        () -> {
          List<RetentionRecord> batch =
              repository.claimBatch(dataClass, tenantId, cutoff, batchSize, token);
          if (batch.isEmpty()) {
            return new BatchOutcome(0, 0, 0);
          }
          if (archiveEnabled) {
            try {
              archiver.archive(tenantId, dataClass, batch);
            } catch (RuntimeException failure) {
              repository.releaseClaim(dataClass, tenantId, token);
              log.warn(
                  "Retention archive failed for {} of tenant {} ({} rows); nothing deleted.",
                  dataClass,
                  tenantId,
                  batch.size(),
                  failure);
              throw failure instanceof RetentionArchiveException archiveFailure
                  ? archiveFailure
                  : new RetentionArchiveException(
                      "Failed to archive " + dataClass + " for tenant " + tenantId, failure);
            }
          }
          int deleted = repository.deleteClaim(dataClass, tenantId, token, cutoff);
          return new BatchOutcome(batch.size(), archiveEnabled ? batch.size() : 0, deleted);
        });
  }

  /** Rows claimed, rows archived and rows physically deleted in one batch. */
  public record BatchOutcome(int claimed, int archived, int deleted) {}
}
