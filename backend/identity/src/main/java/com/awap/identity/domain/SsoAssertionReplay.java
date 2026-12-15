package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Replay guard for SAML assertions. The assertion id is the primary key, so a second presentation
 * of the same assertion fails the insert even across application replicas.
 */
@Entity
@Table(name = "sso_assertion_replays")
public class SsoAssertionReplay {

  @Id
  @Column(name = "assertion_id", nullable = false, length = 512)
  private String assertionId;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  protected SsoAssertionReplay() {}

  public SsoAssertionReplay(String assertionId, Instant expiresAt) {
    this.assertionId = assertionId;
    this.expiresAt = expiresAt;
  }

  public String getAssertionId() {
    return assertionId;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }
}
