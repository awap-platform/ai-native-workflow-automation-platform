package com.awap.identity.application;

import java.time.Instant;
import java.util.UUID;

/**
 * A pending signup that needs its verification link delivered (issue 522).
 *
 * <p>Published in-process inside the signup transaction. The notification module listens and writes
 * the delivery row on the same transaction, so a rollback sends nothing; identity must not depend
 * on the notification module itself, which would close a module cycle.
 *
 * <p>The event carries the raw token because the notification module renders the link. It is an
 * in-process object and is never serialised, logged or persisted.
 */
public record TenantSignupVerificationRequested(
    UUID tenantId,
    String tenantSlug,
    String tenantName,
    String adminName,
    String adminEmail,
    UUID tokenId,
    String rawToken,
    Instant expiresAt) {

  /** Never print the token, even if somebody logs the event by accident. */
  @Override
  public String toString() {
    return "TenantSignupVerificationRequested[tenantId="
        + tenantId
        + ", tenantSlug="
        + tenantSlug
        + ", tokenId="
        + tokenId
        + ", expiresAt="
        + expiresAt
        + "]";
  }
}
