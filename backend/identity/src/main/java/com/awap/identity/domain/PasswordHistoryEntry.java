package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One previously used password hash for an account (issue #422).
 *
 * <p>Only the hash is stored, never the clear-text password, and the row is tenant-scoped so the
 * password policy can look at the recent history without crossing tenants.
 */
@Entity
@Table(name = "password_history")
public class PasswordHistoryEntry {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(name = "password_hash", nullable = false)
  private String passwordHash;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected PasswordHistoryEntry() {}

  public PasswordHistoryEntry(UUID tenantId, UUID userId, String passwordHash, Instant createdAt) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.userId = userId;
    this.passwordHash = passwordHash;
    this.createdAt = createdAt;
  }

  public UUID getId() {
    return id;
  }

  public String getPasswordHash() {
    return passwordHash;
  }
}
