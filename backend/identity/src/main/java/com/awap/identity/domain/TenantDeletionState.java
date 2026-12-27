package com.awap.identity.domain;

/** Lifecycle of a tenant (issue 652): active, pending deletion with cooling-off, or deleted. */
public enum TenantDeletionState {
  ACTIVE,
  PENDING_DELETION,
  DELETED
}
