package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.Tenant;
import com.awap.identity.infrastructure.SsoIdentityRepository;
import com.awap.identity.infrastructure.SsoProviderRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.interfaces.dto.PublicSsoProviderResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Facade over the OIDC/SAML flows for the public SSO controller and federated logout. */
@Service
public class SsoLoginService {

  private final TenantRepository tenantRepository;
  private final SsoProviderService providerService;
  private final OidcSsoService oidcSsoService;
  private final SamlSsoService samlSsoService;
  private final SsoIdentityRepository identityRepository;
  private final SsoProviderRepository providerRepository;
  private final String publicBaseUrl;

  public SsoLoginService(
      TenantRepository tenantRepository,
      SsoProviderService providerService,
      OidcSsoService oidcSsoService,
      SamlSsoService samlSsoService,
      SsoIdentityRepository identityRepository,
      SsoProviderRepository providerRepository,
      @Value("${awap.public-base-url:http://localhost:3000}") String publicBaseUrl) {
    this.tenantRepository = tenantRepository;
    this.providerService = providerService;
    this.oidcSsoService = oidcSsoService;
    this.samlSsoService = samlSsoService;
    this.identityRepository = identityRepository;
    this.providerRepository = providerRepository;
    this.publicBaseUrl = trimTrailingSlash(publicBaseUrl);
  }

  /** Enabled providers for the sign-in page; an unknown tenant yields an empty list. */
  @Transactional(readOnly = true)
  public List<PublicSsoProviderResponse> listProviders(String tenantSlug) {
    return tenantRepository
        .findBySlugRls(tenantSlug)
        .map(tenant -> providerService.listEnabled(tenant.getId()))
        .orElse(List.of());
  }

  /**
   * Starts the protocol-specific sign-in redirect for a tenant provider. The transaction is
   * writable: the protocol start persists the one-time state row that the callback consumes, and a
   * read-only outer transaction would suppress that insert (live OIDC/SAML sign-in failed with
   * AWAP-IDN-0021).
   */
  @Transactional
  public String start(String tenantSlug, UUID providerId) {
    Tenant tenant =
        tenantRepository
            .findBySlugRls(tenantSlug)
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_NOT_FOUND,
                        HttpStatus.NOT_FOUND,
                        "The tenant was not found."));
    SsoProvider provider = providerService.requireEnabled(tenant.getId(), providerId);
    return provider.getProtocol() == SsoProtocol.OIDC
        ? oidcSsoService.authorizationUrl(tenantSlug, providerId)
        : samlSsoService.start(tenantSlug, providerId);
  }

  public TokenPair completeOidc(String code, String state) {
    return oidcSsoService.completeCallback(code, state);
  }

  public TokenPair completeSaml(String samlResponse, String relayState) {
    return samlSsoService.completeAcs(samlResponse, relayState);
  }

  /** Browser-facing landing page after a successful federated sign-in. */
  public String successRedirectUrl() {
    return publicBaseUrl + "/";
  }

  /**
   * RP-initiated logout URL for the user's OIDC provider, or an empty string when the user has no
   * federated identity or the provider did not configure an end-session endpoint.
   */
  @Transactional(readOnly = true)
  public String logoutUrl(UUID tenantId, UUID userId) {
    for (var identity : identityRepository.findByTenantIdAndUserId(tenantId, userId)) {
      SsoProvider provider =
          providerRepository
              .findByIdAndTenantIdAndDeletedFalse(identity.getProviderId(), tenantId)
              .orElse(null);
      if (provider == null
          || !provider.isEnabled()
          || provider.getProtocol() != SsoProtocol.OIDC
          || provider.getEndSessionEndpoint().isBlank()) {
        continue;
      }
      String separator = provider.getEndSessionEndpoint().contains("?") ? "&" : "?";
      return provider.getEndSessionEndpoint()
          + separator
          + "client_id="
          + urlEncode(provider.getClientId())
          + "&post_logout_redirect_uri="
          + urlEncode(publicBaseUrl + "/");
    }
    return "";
  }

  private static String urlEncode(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
  }

  private static String trimTrailingSlash(String value) {
    String trimmed = value == null ? "" : value.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }
}
