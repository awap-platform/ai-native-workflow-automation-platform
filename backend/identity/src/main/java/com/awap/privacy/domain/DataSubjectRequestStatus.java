package com.awap.privacy.domain;

/**
 * Lifecycle of a data subject request.
 *
 * <p>A request starts {@code REQUESTED}, becomes {@code VERIFIED} when a different actor confirms
 * the requester, runs {@code IN_PROGRESS} while the table steps execute, and ends {@code COMPLETED}
 * (with one evidence row) or {@code PARTIAL_FAILURE} (a step failed and the run can resume).
 */
public enum DataSubjectRequestStatus {
  REQUESTED,
  VERIFIED,
  IN_PROGRESS,
  COMPLETED,
  PARTIAL_FAILURE
}
