package com.awap.tenancy.domain;

/** Status of a tenant deletion request (issue 652). */
public enum TenantDeletionStatus {
  PENDING,
  READY,
  IN_PROGRESS,
  COMPLETED,
  FAILED
}
