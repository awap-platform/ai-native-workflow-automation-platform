package com.awap.notification.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

/** Tenant- and user-scoped mobile device token. The raw token is never stored in clear text. */
@Entity
@Table(
    name = "device_tokens",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uq_device_tokens_tenant_hash",
            columnNames = {"tenant_id", "token_hash"}))
public class DeviceToken {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private DevicePlatform platform;

  @Column(name = "token_hash", nullable = false, length = 64)
  private String tokenHash;

  @Column(name = "token_ciphertext", nullable = false, columnDefinition = "TEXT")
  private String tokenCiphertext;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "last_seen_at", nullable = false)
  private Instant lastSeenAt;

  @Column(name = "revoked_at")
  private Instant revokedAt;

  protected DeviceToken() {}

  public DeviceToken(
      UUID tenantId,
      UUID userId,
      DevicePlatform platform,
      String tokenHash,
      String tokenCiphertext,
      Instant now) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.userId = userId;
    this.platform = platform;
    this.tokenHash = tokenHash;
    this.tokenCiphertext = tokenCiphertext;
    this.createdAt = now;
    this.lastSeenAt = now;
  }

  public UUID getId() {
    return id;
  }

  public UUID getUserId() {
    return userId;
  }

  public DevicePlatform getPlatform() {
    return platform;
  }

  public String getTokenHash() {
    return tokenHash;
  }

  public String getTokenCiphertext() {
    return tokenCiphertext;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getLastSeenAt() {
    return lastSeenAt;
  }

  public Instant getRevokedAt() {
    return revokedAt;
  }

  public boolean isActive() {
    return revokedAt == null;
  }

  public void refresh(DevicePlatform newPlatform, String newCiphertext, Instant now) {
    this.platform = newPlatform;
    this.tokenCiphertext = newCiphertext;
    this.lastSeenAt = now;
    this.revokedAt = null;
  }

  public void revoke(Instant now) {
    if (this.revokedAt == null) {
      this.revokedAt = now;
    }
  }
}
