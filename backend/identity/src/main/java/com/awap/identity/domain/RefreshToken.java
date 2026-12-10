package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.annotation.CreatedBy;

/**
 * A refresh token that can be rotated and revoked.
 *
 * <p>Since issue #423 every token belongs to a <em>family</em>: one family per login session, kept
 * across rotations. Presenting an already-rotated token means somebody else holds a copy, so the
 * whole family is revoked (see {@code RefreshTokenRotationService}).
 */
@Entity
@Table(name = "refresh_tokens")
public class RefreshToken {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(nullable = false)
  private String tokenHash;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  @Column(nullable = false)
  private boolean revoked;

  @Column(name = "family_id", nullable = false)
  private UUID familyId;

  @Column(name = "replaced_by")
  private UUID replacedBy;

  @Column(name = "replaced_at")
  private Instant replacedAt;

  @Column(name = "reuse_detected", nullable = false)
  private boolean reuseDetected;

  @Column(name = "access_jti")
  private UUID accessJti;

  @Column(name = "access_expires_at")
  private Instant accessExpiresAt;

  @CreatedBy
  @Column(name = "created_by")
  private UUID createdBy;

  protected RefreshToken() {}

  /**
   * Legacy constructor: the token starts its own family.
   *
   * @deprecated use {@link #issued(UUID, UUID, String, Instant, UUID)} so a rotation can inherit
   *     the family of the login session.
   */
  @Deprecated
  public RefreshToken(UUID tenantId, UUID userId, String tokenHash, Instant expiresAt) {
    this(tenantId, userId, tokenHash, expiresAt, UUID.randomUUID());
  }

  private RefreshToken(
      UUID tenantId, UUID userId, String tokenHash, Instant expiresAt, UUID familyId) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.userId = userId;
    this.tokenHash = tokenHash;
    this.expiresAt = expiresAt;
    this.revoked = false;
    this.familyId = familyId == null ? UUID.randomUUID() : familyId;
    this.reuseDetected = false;
  }

  /** A freshly issued token inside {@code familyId}. */
  public static RefreshToken issued(
      UUID tenantId, UUID userId, String tokenHash, Instant expiresAt, UUID familyId) {
    return issued(tenantId, userId, tokenHash, expiresAt, familyId, null, null);
  }

  /**
   * A freshly issued token inside {@code familyId} that also remembers the access token issued with
   * it (issue 523), so a family revocation can denylist that token's {@code jti}.
   */
  public static RefreshToken issued(
      UUID tenantId,
      UUID userId,
      String tokenHash,
      Instant expiresAt,
      UUID familyId,
      UUID accessJti,
      Instant accessExpiresAt) {
    if (tokenHash == null || tokenHash.isBlank()) {
      throw new IllegalArgumentException("tokenHash is required.");
    }
    if (expiresAt == null) {
      throw new IllegalArgumentException("expiresAt is required.");
    }
    RefreshToken token = new RefreshToken(tenantId, userId, tokenHash, expiresAt, familyId);
    token.accessJti = accessJti;
    token.accessExpiresAt = accessExpiresAt;
    return token;
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getUserId() {
    return userId;
  }

  public String getTokenHash() {
    return tokenHash;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public boolean isRevoked() {
    return revoked;
  }

  public UUID getFamilyId() {
    return familyId;
  }

  public UUID getReplacedBy() {
    return replacedBy;
  }

  public Instant getReplacedAt() {
    return replacedAt;
  }

  public boolean isReuseDetected() {
    return reuseDetected;
  }

  /** The {@code jti} of the access token issued together with this refresh token (issue 523). */
  public UUID getAccessJti() {
    return accessJti;
  }

  public Instant getAccessExpiresAt() {
    return accessExpiresAt;
  }

  public boolean isExpired(Instant now) {
    return !expiresAt.isAfter(now);
  }

  /** Marks this token as revoked without recording a rotation. */
  public void revoke() {
    this.revoked = true;
  }

  /** Records that this token was rotated into {@code replacementId} at {@code at}. */
  public void rotateInto(UUID replacementId, Instant at) {
    this.revoked = true;
    this.replacedBy = replacementId;
    this.replacedAt = at;
  }

  /** Flags the family as compromised by a reuse attempt. */
  public void markReuseDetected() {
    this.reuseDetected = true;
  }
}
