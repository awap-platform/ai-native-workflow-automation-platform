package com.awap.privacy.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One data subject request row.
 *
 * @param id request id
 * @param tenantId owning tenant
 * @param subjectId the data subject (a user id inside the tenant)
 * @param type erasure or access
 * @param status lifecycle status
 * @param requestedBy actor that opened the request
 * @param requestedAt when the request was opened
 * @param verifiedBy actor that confirmed the requester, null until verified
 * @param verifiedAt when the request was verified, null until verified
 * @param completedAt when the erasure completed, null otherwise
 * @param failureReason the step and message of the last failure, null when none
 */
public record DataSubjectRequest(
    UUID id,
    UUID tenantId,
    UUID subjectId,
    DataSubjectRequestType type,
    DataSubjectRequestStatus status,
    UUID requestedBy,
    Instant requestedAt,
    UUID verifiedBy,
    Instant verifiedAt,
    Instant completedAt,
    String failureReason) {

  /** True when the request was verified and can be executed. */
  public boolean verified() {
    return verifiedBy != null && verifiedAt != null;
  }
}
