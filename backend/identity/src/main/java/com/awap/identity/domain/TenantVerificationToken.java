package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Single-use, hashed verification token that turns a pending signup into an active tenant (issue
 * #424). Only the SHA-256 hash is stored; the raw token exists in the e-mail only.
 */
@Entity
@Table(name = "tenant_verification_tokens")
public class TenantVerificationToken {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "token_hash", nullable = false, unique = true)
  private String tokenHash;

  @Column(nullable = false)
  private String email;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  @Column(name = "used_at")
  private Instant usedAt;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected TenantVerificationToken() {}

  public TenantVerificationToken(UUID tenantId, String tokenHash, String email, Instant expiresAt) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.tokenHash = tokenHash;
    this.email = email;
    this.expiresAt = expiresAt;
    this.createdAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public String getTokenHash() {
    return tokenHash;
  }

  public String getEmail() {
    return email;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public Instant getUsedAt() {
    return usedAt;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public boolean isUsed() {
    return usedAt != null;
  }

  public boolean isExpired(Instant now) {
    return !expiresAt.isAfter(now);
  }

  /** True only for a token that was never consumed and is still inside its TTL. */
  public boolean isUsable(Instant now) {
    return !isUsed() && !isExpired(now);
  }

  public void markUsed(Instant now) {
    this.usedAt = now;
  }
}
