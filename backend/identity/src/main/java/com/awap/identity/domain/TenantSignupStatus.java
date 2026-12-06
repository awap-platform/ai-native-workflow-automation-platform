package com.awap.identity.domain;

/** Lifecycle of a self-service tenant signup (issue #424). */
public enum TenantSignupStatus {
  /** Created by a public signup; the admin cannot log in until the address is verified. */
  PENDING_VERIFICATION,
  /** Verified or provisioned by an operator; fully usable. */
  ACTIVE
}
