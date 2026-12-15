package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoAuthRequest;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.Tenant;
import com.awap.identity.infrastructure.SamlAssertionValidator;
import com.awap.identity.infrastructure.SsoAssertionReplayRepository;
import com.awap.identity.infrastructure.TenantRepository;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.zip.Deflater;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SAML 2.0 SP-initiated Web Browser SSO (HTTP-Redirect request, HTTP-POST ACS).
 *
 * <p>The AuthnRequest id is stored with the one-time state; the ACS requires a signed assertion,
 * validates issuer/audience/destination/recipient/InResponseTo/time window, records the assertion
 * id in the replay guard and then performs JIT provisioning and RBAC mapping.
 */
@Service
public class SamlSsoService {

  private final TenantRepository tenantRepository;
  private final SsoProviderService providerService;
  private final SsoStateService stateService;
  private final SamlAssertionValidator validator;
  private final SsoAccountService accountService;
  private final SsoRoleMapper roleMapper;
  private final SsoAssertionReplayRepository replayRepository;
  private final String publicBaseUrl;
  private final String spEntityId;

  public SamlSsoService(
      TenantRepository tenantRepository,
      SsoProviderService providerService,
      SsoStateService stateService,
      SamlAssertionValidator validator,
      SsoAccountService accountService,
      SsoRoleMapper roleMapper,
      SsoAssertionReplayRepository replayRepository,
      @Value("${awap.public-base-url:http://localhost:3000}") String publicBaseUrl,
      @Value("${awap.sso.sp-entity-id:awap-platform}") String spEntityId) {
    this.tenantRepository = tenantRepository;
    this.providerService = providerService;
    this.stateService = stateService;
    this.validator = validator;
    this.accountService = accountService;
    this.roleMapper = roleMapper;
    this.replayRepository = replayRepository;
    this.publicBaseUrl = trimTrailingSlash(publicBaseUrl);
    this.spEntityId = spEntityId;
  }

  /** Builds the HTTP-Redirect binding URL carrying the deflated AuthnRequest and RelayState. */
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
    if (provider.getProtocol() != SsoProtocol.SAML) {
      throw new AwapException(
          ErrorCode.SSO_PROVIDER_INVALID,
          HttpStatus.BAD_REQUEST,
          "The SSO provider is not a SAML provider.");
    }
    String requestId = "_" + UUID.randomUUID().toString().replace("-", "");
    String state =
        stateService.create(tenant.getId(), providerId, SsoProtocol.SAML, "", "", requestId);
    String authnRequest = authnRequest(provider, requestId);
    String encoded = URLEncoder.encode(deflateBase64(authnRequest), StandardCharsets.UTF_8);
    return provider.getSamlSsoUrl()
        + (provider.getSamlSsoUrl().contains("?") ? "&" : "?")
        + "SAMLRequest="
        + encoded
        + "&RelayState="
        + URLEncoder.encode(state, StandardCharsets.UTF_8);
  }

  /** Validates the posted SAML Response, enforces replay protection and issues a local session. */
  @Transactional
  public TokenPair completeAcs(String samlResponse, String relayState) {
    if (samlResponse == null || samlResponse.isBlank()) {
      throw assertionInvalid("The SAMLResponse is missing.");
    }
    SsoAuthRequest request = stateService.consume(relayState);
    SsoProvider provider =
        providerService.requireEnabled(request.getTenantId(), request.getProviderId());
    if (provider.getProtocol() != SsoProtocol.SAML || request.getProtocol() != SsoProtocol.SAML) {
      throw new AwapException(
          ErrorCode.SSO_STATE_INVALID,
          HttpStatus.BAD_REQUEST,
          "The SSO state does not match the provider protocol.");
    }
    String xml = decode(samlResponse);
    SamlAssertion assertion =
        validator.validate(
            xml,
            provider.getSamlCertificatePem(),
            provider.getSamlEntityId(),
            spEntityId,
            acsUrl(),
            request.getRequestId() == null ? "" : request.getRequestId(),
            Instant.now());
    recordReplay(assertion.assertionId(), assertion.expiresAt());
    Role role =
        roleMapper.resolve(
            provider.getRoleClaim(),
            assertion.attributes(),
            providerService.readRoleMappings(provider),
            provider.getDefaultRole());
    return accountService.signIn(
        provider.getTenantId(),
        provider.getId(),
        assertion.subject(),
        assertion.email(),
        assertion.fullName(),
        role);
  }

  /** Purges expired replay-guard rows; a row may be dropped only after the assertion expired. */
  @Scheduled(fixedDelay = 3_600_000L)
  @Transactional
  public int purgeExpiredReplays() {
    return (int) replayRepository.deleteByExpiresAtBefore(Instant.now());
  }

  public String acsUrl() {
    return publicBaseUrl + "/api/v1/auth/sso/saml/acs";
  }

  private void recordReplay(String assertionId, Instant expiresAt) {
    try {
      replayRepository.insertReplay(assertionId, expiresAt);
    } catch (DataIntegrityViolationException ex) {
      throw new AwapException(
          ErrorCode.SSO_ASSERTION_REPLAYED,
          HttpStatus.UNAUTHORIZED,
          "The SAML assertion was already used.");
    }
  }

  private String authnRequest(SsoProvider provider, String requestId) {
    return "<samlp:AuthnRequest"
        + " xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\""
        + " xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\""
        + " ID=\""
        + requestId
        + "\" Version=\"2.0\" IssueInstant=\""
        + Instant.now()
        + "\" Destination=\""
        + escapeXml(provider.getSamlSsoUrl())
        + "\" ProtocolBinding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST\""
        + " AssertionConsumerServiceURL=\""
        + escapeXml(acsUrl())
        + "\"><saml:Issuer>"
        + escapeXml(spEntityId)
        + "</saml:Issuer></samlp:AuthnRequest>";
  }

  private static String deflateBase64(String xml) {
    byte[] input = xml.getBytes(StandardCharsets.UTF_8);
    Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
    try {
      deflater.setInput(input);
      deflater.finish();
      byte[] buffer = new byte[input.length + 64];
      int length = deflater.deflate(buffer);
      return Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(buffer, length));
    } finally {
      deflater.end();
    }
  }

  private static String decode(String base64) {
    try {
      byte[] bytes = Base64.getMimeDecoder().decode(base64.trim());
      return new String(bytes, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException ex) {
      throw assertionInvalid("The SAMLResponse is not valid base64.");
    }
  }

  private static String escapeXml(String value) {
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;");
  }

  private static AwapException assertionInvalid(String detail) {
    return new AwapException(ErrorCode.SSO_ASSERTION_INVALID, HttpStatus.UNAUTHORIZED, detail);
  }

  private static String trimTrailingSlash(String value) {
    String trimmed = value == null ? "" : value.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }
}
