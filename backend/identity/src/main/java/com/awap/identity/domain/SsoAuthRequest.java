package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One-time SSO authorization state. Stores the SHA-256 hash of the state parameter plus the nonce,
 * PKCE verifier or SAML request id that must match the callback. Consuming is a conditional update
 * so two concurrent callbacks cannot both use the same state.
 */
@Entity
@Table(name = "sso_auth_requests")
public class SsoAuthRequest {

  @Id
  @Column(name = "state_hash", nullable = false, length = 64)
  private String stateHash;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Column(name = "provider_id", nullable = false)
  private UUID providerId;

  @Column(nullable = false, length = 16)
  private String protocol;

  @Column private String nonce;

  @Column(name = "code_verifier")
  private String codeVerifier;

  @Column(name = "request_id")
  private String requestId;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  @Column(nullable = false)
  private boolean consumed;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected SsoAuthRequest() {}

  public SsoAuthRequest(
      String stateHash,
      UUID tenantId,
      UUID providerId,
      SsoProtocol protocol,
      String nonce,
      String codeVerifier,
      String requestId,
      Instant expiresAt,
      Instant createdAt) {
    this.stateHash = stateHash;
    this.tenantId = tenantId;
    this.providerId = providerId;
    this.protocol = protocol.name();
    this.nonce = nonce;
    this.codeVerifier = codeVerifier;
    this.requestId = requestId;
    this.expiresAt = expiresAt;
    this.consumed = false;
    this.createdAt = createdAt;
  }

  public String getStateHash() {
    return stateHash;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getProviderId() {
    return providerId;
  }

  public SsoProtocol getProtocol() {
    return SsoProtocol.valueOf(protocol);
  }

  public String getNonce() {
    return nonce;
  }

  public String getCodeVerifier() {
    return codeVerifier;
  }

  public String getRequestId() {
    return requestId;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public boolean isConsumed() {
    return consumed;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
