package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** A tenant's SSO identity provider configuration (OIDC or SAML). */
@Entity
@Table(name = "sso_providers")
public class SsoProvider {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(name = "tenant_id", nullable = false)
  private UUID tenantId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  private SsoProtocol protocol;

  @Column(name = "display_name", nullable = false, length = 200)
  private String displayName;

  @Column(nullable = false)
  private boolean enabled;

  @Column(nullable = false, columnDefinition = "TEXT")
  private String issuer;

  @Column(name = "authorization_endpoint", nullable = false, columnDefinition = "TEXT")
  private String authorizationEndpoint;

  @Column(name = "token_endpoint", nullable = false, columnDefinition = "TEXT")
  private String tokenEndpoint;

  @Column(name = "jwks_uri", nullable = false, columnDefinition = "TEXT")
  private String jwksUri;

  @Column(name = "end_session_endpoint", nullable = false, columnDefinition = "TEXT")
  private String endSessionEndpoint;

  @Column(name = "client_id", nullable = false, columnDefinition = "TEXT")
  private String clientId;

  /** Name of the environment/Vault property holding the client secret; never the secret itself. */
  @Column(name = "client_secret_ref", nullable = false, columnDefinition = "TEXT")
  private String clientSecretRef;

  @Column(name = "role_claim", nullable = false, length = 128)
  private String roleClaim;

  @Column(name = "role_mappings", nullable = false, columnDefinition = "TEXT")
  private String roleMappingsJson;

  @Enumerated(EnumType.STRING)
  @Column(name = "default_role", nullable = false, length = 32)
  private Role defaultRole;

  @Column(name = "saml_sso_url", nullable = false, columnDefinition = "TEXT")
  private String samlSsoUrl;

  @Column(name = "saml_entity_id", nullable = false, columnDefinition = "TEXT")
  private String samlEntityId;

  @Column(name = "saml_certificate_pem", nullable = false, columnDefinition = "TEXT")
  private String samlCertificatePem;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Column(nullable = false)
  private boolean deleted;

  protected SsoProvider() {}

  public SsoProvider(UUID tenantId, SsoProviderConfig config, Instant now) {
    this.id = UUID.randomUUID();
    this.tenantId = tenantId;
    this.createdAt = now;
    this.updatedAt = now;
    this.deleted = false;
    apply(config, now);
  }

  public void update(SsoProviderConfig config, Instant now) {
    apply(config, now);
    this.updatedAt = now;
  }

  private void apply(SsoProviderConfig config, Instant now) {
    this.protocol = config.protocol();
    this.displayName = config.displayName().trim();
    this.enabled = config.enabled();
    this.issuer = config.issuer();
    this.authorizationEndpoint = config.authorizationEndpoint();
    this.tokenEndpoint = config.tokenEndpoint();
    this.jwksUri = config.jwksUri();
    this.endSessionEndpoint = config.endSessionEndpoint();
    this.clientId = config.clientId();
    this.clientSecretRef = config.clientSecretRef();
    this.roleClaim = config.roleClaim();
    this.roleMappingsJson = config.roleMappingsJson();
    this.defaultRole = config.defaultRole();
    this.samlSsoUrl = config.samlSsoUrl();
    this.samlEntityId = config.samlEntityId();
    this.samlCertificatePem = config.samlCertificatePem();
    this.updatedAt = now;
  }

  public void markDeleted(Instant now) {
    this.deleted = true;
    this.updatedAt = now;
  }

  public UUID getId() {
    return id;
  }

  public UUID getTenantId() {
    return tenantId;
  }

  public SsoProtocol getProtocol() {
    return protocol;
  }

  public String getDisplayName() {
    return displayName;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public String getIssuer() {
    return issuer;
  }

  public String getAuthorizationEndpoint() {
    return authorizationEndpoint;
  }

  public String getTokenEndpoint() {
    return tokenEndpoint;
  }

  public String getJwksUri() {
    return jwksUri;
  }

  public String getEndSessionEndpoint() {
    return endSessionEndpoint;
  }

  public String getClientId() {
    return clientId;
  }

  public String getClientSecretRef() {
    return clientSecretRef;
  }

  public String getRoleClaim() {
    return roleClaim;
  }

  public String getRoleMappingsJson() {
    return roleMappingsJson;
  }

  public Role getDefaultRole() {
    return defaultRole;
  }

  public String getSamlSsoUrl() {
    return samlSsoUrl;
  }

  public String getSamlEntityId() {
    return samlEntityId;
  }

  public String getSamlCertificatePem() {
    return samlCertificatePem;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public boolean isDeleted() {
    return deleted;
  }

  /** Rebuilds the immutable configuration record from the persisted row. */
  public SsoProviderConfig toConfig() {
    return new SsoProviderConfig(
        protocol,
        displayName,
        enabled,
        issuer,
        authorizationEndpoint,
        tokenEndpoint,
        jwksUri,
        endSessionEndpoint,
        clientId,
        clientSecretRef,
        roleClaim,
        roleMappingsJson,
        defaultRole,
        samlSsoUrl,
        samlEntityId,
        samlCertificatePem);
  }
}
