package com.awap.dr.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.dr.domain.ErasureWindow;
import com.awap.dr.infrastructure.ErasureWindowRepository;
import com.awap.dr.infrastructure.RestoreOverrideRepository;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exposes the erasure watermark and evaluates restore window checks (issue 655).
 *
 * <p>The minimum allowed restore point is the latest completed erasure for the tenant. The check
 * parses only UTC instants, treats missing metadata as blocking when the tenant has a prior erasure
 * request, and delegates an override to the audited repository with its re-erasure follow-up.
 */
@Service
public class ErasureWindowService {

  private final ErasureWindowRepository repository;
  private final RestoreOverrideRepository recorder;

  public ErasureWindowService(
      ErasureWindowRepository repository, RestoreOverrideRepository recorder) {
    this.repository = repository;
    this.recorder = recorder;
  }

  /** Returns the minimum allowed restore point for a system administrator. */
  @Transactional(readOnly = true)
  public ErasureWindow minimumRestorePoint(UUID tenantId, String callerRole) {
    if (!"SYSTEM_ADMIN".equals(callerRole)) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only system administrators can read the erasure window.");
    }
    if (tenantId == null) {
      throw AwapException.validation("tenantId is required.");
    }
    return new ErasureWindow(tenantId, repository.latestErasureAt(tenantId).orElse(null));
  }

  /** Evaluates a restore target against the tenant erasure window. */
  @Transactional(readOnly = true)
  public RestoreWindowCheck.Decision check(
      UUID tenantId,
      String restoreTimestamp,
      boolean allowOverride,
      UUID actorId,
      String overrideReason) {
    if (tenantId == null) {
      throw AwapException.validation("tenantId is required.");
    }
    Instant restore = RestoreWindowCheck.parseUtcTimestamp(restoreTimestamp);
    Instant latest = repository.latestErasureAt(tenantId).orElse(null);
    boolean metadataExpected = repository.hasPriorErasureRequests(tenantId);
    RestoreWindowCheck.Request request =
        new RestoreWindowCheck.Request(
            tenantId, restore, latest, metadataExpected, allowOverride, actorId, overrideReason);
    return RestoreWindowCheck.evaluate(request, recorder);
  }
}
