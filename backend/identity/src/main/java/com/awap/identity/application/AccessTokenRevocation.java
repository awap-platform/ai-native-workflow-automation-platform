package com.awap.identity.application;

import java.time.Instant;

/**
 * Revokes an access token before it expires (issue 523).
 *
 * <p>Implemented by the JWT denylist in the infrastructure layer; a port keeps the rotation logic
 * independent of the Redis-backed store (and lets the legacy constructor stay denylist-free).
 */
@FunctionalInterface
public interface AccessTokenRevocation {

  /** Denies {@code jti} until {@code expiresAt}; already-expired values are ignored. */
  void deny(String jti, Instant expiresAt);
}
