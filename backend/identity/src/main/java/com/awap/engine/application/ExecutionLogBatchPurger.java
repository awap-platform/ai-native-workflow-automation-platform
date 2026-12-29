package com.awap.engine.application;

import com.awap.engine.domain.ExecutionLogRecord;
import com.awap.engine.domain.ExecutionLogRetentionPolicy;
import com.awap.engine.infrastructure.ExecutionLogRetentionRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One bounded, transactional execution-log retention batch (issue 653).
 *
 * <p>The flow is claim, archive, delete. A claim failure or delete failure rolls the transaction
 * back; an archive failure releases the claim before rethrowing so no row is deleted without an
 * archive record and the next scheduled run can retry the same rows.
 */
@Component
public class ExecutionLogBatchPurger {

  private static final Logger log = LoggerFactory.getLogger(ExecutionLogBatchPurger.class);

  private final ExecutionLogRetentionRepository repository;
  private final ExecutionLogArchiver archiver;
  private final RetentionTransaction transaction;

  public ExecutionLogBatchPurger(
      ExecutionLogRetentionRepository repository,
      ExecutionLogArchiver archiver,
      RetentionTransaction transaction) {
    this.repository = repository;
    this.archiver = archiver;
    this.transaction = transaction;
  }

  /** Claims, archives and deletes one batch; returns the claimed and deleted row counts. */
  public BatchOutcome purgeBatch(
      UUID tenantId, Instant cutoff, ExecutionLogRetentionPolicy policy) {
    UUID token = UUID.randomUUID();
    return transaction.execute(
        () -> {
          List<ExecutionLogRecord> batch =
              repository.claimBatch(tenantId, cutoff, policy.batchSize(), token);
          if (batch.isEmpty()) {
            return new BatchOutcome(0, 0);
          }
          if (policy.archiveEnabled()) {
            try {
              archiver.archive(tenantId, batch);
            } catch (RuntimeException failure) {
              repository.releaseClaim(tenantId, token);
              log.warn(
                  "Execution log archive failed for tenant {} ({} rows); nothing deleted.",
                  tenantId,
                  batch.size(),
                  failure);
              throw failure instanceof ExecutionLogArchiveException archiveFailure
                  ? archiveFailure
                  : new ExecutionLogArchiveException(
                      "Failed to archive execution logs for tenant " + tenantId, failure);
            }
          }
          int deleted = repository.deleteClaim(tenantId, token);
          return new BatchOutcome(batch.size(), deleted);
        });
  }

  /** Rows claimed and rows physically deleted in one batch. */
  public record BatchOutcome(int claimed, int deleted) {}
}
