package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoAuthRequest;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.Tenant;
import com.awap.identity.infrastructure.OidcIdTokenVerifier;
import com.awap.identity.infrastructure.OidcTokenClient;
import com.awap.identity.infrastructure.TenantRepository;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * OpenID Connect authorization-code flow with PKCE, nonce validation, JIT provisioning and RBAC
 * claim mapping. Tenant discovery + state issuance is public; the callback verifies state, the code
 * exchange and the ID token before a local session is issued.
 */
@Service
public class OidcSsoService {

  private final TenantRepository tenantRepository;
  private final SsoProviderService providerService;
  private final SsoStateService stateService;
  private final OidcTokenClient tokenClient;
  private final OidcIdTokenVerifier tokenVerifier;
  private final SsoAccountService accountService;
  private final SsoRoleMapper roleMapper;
  private final Environment environment;
  private final String publicBaseUrl;

  public OidcSsoService(
      TenantRepository tenantRepository,
      SsoProviderService providerService,
      SsoStateService stateService,
      OidcTokenClient tokenClient,
      OidcIdTokenVerifier tokenVerifier,
      SsoAccountService accountService,
      SsoRoleMapper roleMapper,
      Environment environment,
      @Value("${awap.public-base-url:http://localhost:3000}") String publicBaseUrl) {
    this.tenantRepository = tenantRepository;
    this.providerService = providerService;
    this.stateService = stateService;
    this.tokenClient = tokenClient;
    this.tokenVerifier = tokenVerifier;
    this.accountService = accountService;
    this.roleMapper = roleMapper;
    this.environment = environment;
    this.publicBaseUrl = trimTrailingSlash(publicBaseUrl);
  }

  /** Builds the IdP authorization redirect URL and persists the one-time state. */
  @Transactional
  public String authorizationUrl(String tenantSlug, UUID providerId) {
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
    if (provider.getProtocol() != SsoProtocol.OIDC) {
      throw new AwapException(
          ErrorCode.SSO_PROVIDER_INVALID,
          HttpStatus.BAD_REQUEST,
          "The SSO provider is not an OIDC provider.");
    }
    String nonce = SsoStateService.randomToken(24);
    String verifier = SsoStateService.randomToken(32);
    String state =
        stateService.create(tenant.getId(), providerId, SsoProtocol.OIDC, nonce, verifier, "");
    Map<String, String> query = new LinkedHashMap<>();
    query.put("response_type", "code");
    query.put("client_id", provider.getClientId());
    query.put("redirect_uri", redirectUri());
    query.put("scope", "openid email profile");
    query.put("state", state);
    query.put("nonce", nonce);
    query.put("code_challenge", challenge(verifier));
    query.put("code_challenge_method", "S256");
    return provider.getAuthorizationEndpoint() + "?" + encodeQuery(query);
  }

  /** Completes the callback: state, code exchange, ID token validation and local session. */
  @Transactional
  public TokenPair completeCallback(String code, String state) {
    if (code == null || code.isBlank()) {
      throw new AwapException(
          ErrorCode.SSO_TOKEN_INVALID,
          HttpStatus.BAD_REQUEST,
          "The authorization code is missing.");
    }
    SsoAuthRequest request = stateService.consume(state);
    SsoProvider provider =
        providerService.requireEnabled(request.getTenantId(), request.getProviderId());
    if (provider.getProtocol() != SsoProtocol.OIDC || request.getProtocol() != SsoProtocol.OIDC) {
      throw new AwapException(
          ErrorCode.SSO_STATE_INVALID,
          HttpStatus.BAD_REQUEST,
          "The SSO state does not match the provider protocol.");
    }
    String clientSecret = environment.getProperty(provider.getClientSecretRef());
    if (clientSecret == null || clientSecret.isBlank()) {
      throw new AwapException(
          ErrorCode.SSO_PROVIDER_MISCONFIGURED,
          HttpStatus.INTERNAL_SERVER_ERROR,
          "The SSO provider credential is not configured.");
    }
    String idToken =
        tokenClient.exchangeCode(
            provider.getTokenEndpoint(),
            provider.getClientId(),
            clientSecret,
            code,
            redirectUri(),
            request.getCodeVerifier() == null ? "" : request.getCodeVerifier());
    Jwt jwt =
        tokenVerifier.verify(
            provider.getJwksUri(),
            provider.getIssuer(),
            provider.getClientId(),
            request.getNonce() == null ? "" : request.getNonce(),
            idToken);
    Map<String, List<String>> claims = toClaims(jwt);
    Role role =
        roleMapper.resolve(
            provider.getRoleClaim(),
            claims,
            providerService.readRoleMappings(provider),
            provider.getDefaultRole());
    String email =
        firstNonBlank(jwt.getClaimAsString("email"), jwt.getClaimAsString("preferred_username"));
    return accountService.signIn(
        provider.getTenantId(),
        provider.getId(),
        jwt.getSubject(),
        email,
        jwt.getClaimAsString("name"),
        role);
  }

  /** Redirect URI registered at the IdP; the public base URL is the browser-facing origin. */
  public String redirectUri() {
    return publicBaseUrl + "/api/v1/auth/sso/oidc/callback";
  }

  static Map<String, List<String>> toClaims(Jwt jwt) {
    Map<String, List<String>> claims = new LinkedHashMap<>();
    jwt.getClaims()
        .forEach(
            (name, value) -> {
              if (value instanceof Collection<?> collection) {
                List<String> values = new ArrayList<>();
                collection.forEach(item -> values.add(String.valueOf(item)));
                claims.put(name, values);
              } else if (value != null) {
                claims.put(name, List.of(String.valueOf(value)));
              }
            });
    return claims;
  }

  private static String challenge(String verifier) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is not available", ex);
    }
  }

  private static String encodeQuery(Map<String, String> query) {
    StringBuilder builder = new StringBuilder();
    query.forEach(
        (key, value) -> {
          if (!builder.isEmpty()) {
            builder.append('&');
          }
          builder
              .append(URLEncoder.encode(key, StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8));
        });
    return builder.toString();
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return "";
  }

  private static String trimTrailingSlash(String value) {
    String trimmed = value == null ? "" : value.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }
}
