package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

/** Link between an external IdP subject and a local user account. */
@Entity
@Table(
    name = "sso_identities",
    uniqueConstraints = {
      @UniqueConstraint(
          name = "uq_sso_identity_external",
          columnNames = {"provider_id", "external_subject"}),
      @UniqueConstraint(
          name = "uq_sso_identity_user",
          columnNames = {"provider_id", "user_id"})
    })
public class SsoIdentity {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "provider_id", nullable = false)
  private UUID providerId;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(name = "external_subject", nullable = false, length = 512)
  private String externalSubject;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected SsoIdentity() {}

  public SsoIdentity(
      UUID tenantId, UUID providerId, UUID userId, String externalSubject, Instant createdAt) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.providerId = providerId;
    this.userId = userId;
    this.externalSubject = externalSubject;
    this.createdAt = createdAt;
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getProviderId() {
    return providerId;
  }

  public UUID getUserId() {
    return userId;
  }

  public String getExternalSubject() {
    return externalSubject;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
