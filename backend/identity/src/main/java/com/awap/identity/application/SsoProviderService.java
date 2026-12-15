package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.SsoProviderConfig;
import com.awap.identity.infrastructure.SsoProviderRepository;
import com.awap.identity.interfaces.dto.PublicSsoProviderResponse;
import com.awap.identity.interfaces.dto.SsoProviderRequest;
import com.awap.identity.interfaces.dto.SsoProviderResponse;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant-admin management of SSO identity providers and public sign-in discovery. */
@Service
public class SsoProviderService {

  private static final String ENTITY_TYPE = "SSO_PROVIDER";

  private final SsoProviderRepository providerRepository;
  private final OrganizationAuditEventRepository auditEventRepository;
  private final ObjectMapper objectMapper;

  public SsoProviderService(
      SsoProviderRepository providerRepository,
      OrganizationAuditEventRepository auditEventRepository,
      ObjectMapper objectMapper) {
    this.providerRepository = providerRepository;
    this.auditEventRepository = auditEventRepository;
    this.objectMapper = objectMapper;
  }

  @Transactional(readOnly = true)
  public List<SsoProviderResponse> list(UUID tenantId) {
    return providerRepository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(tenantId).stream()
        .map(this::toResponse)
        .toList();
  }

  @Transactional(readOnly = true)
  public List<PublicSsoProviderResponse> listEnabled(UUID tenantId) {
    return providerRepository
        .findByTenantIdAndEnabledTrueAndDeletedFalseOrderByDisplayNameAsc(tenantId)
        .stream()
        .map(
            provider ->
                new PublicSsoProviderResponse(
                    provider.getId(), provider.getProtocol().name(), provider.getDisplayName()))
        .toList();
  }

  @Transactional
  public SsoProviderResponse create(UUID tenantId, UUID actorId, SsoProviderRequest request) {
    SsoProviderConfig config = validate(request);
    requireUniqueName(tenantId, config.displayName(), null);
    SsoProvider provider = new SsoProvider(tenantId, config, Instant.now());
    providerRepository.save(provider);
    audit(tenantId, actorId, provider.getId(), "SSO_PROVIDER_CREATED", null, describe(config));
    return toResponse(provider);
  }

  @Transactional
  public SsoProviderResponse update(
      UUID tenantId, UUID actorId, UUID providerId, SsoProviderRequest request) {
    SsoProvider provider = requireProvider(tenantId, providerId);
    SsoProviderConfig config = validate(request);
    requireUniqueName(tenantId, config.displayName(), providerId);
    String oldValue = describe(provider.toConfig());
    provider.update(config, Instant.now());
    providerRepository.save(provider);
    audit(tenantId, actorId, providerId, "SSO_PROVIDER_UPDATED", oldValue, describe(config));
    return toResponse(provider);
  }

  @Transactional
  public void delete(UUID tenantId, UUID actorId, UUID providerId) {
    SsoProvider provider = requireProvider(tenantId, providerId);
    provider.markDeleted(Instant.now());
    providerRepository.save(provider);
    audit(
        tenantId,
        actorId,
        providerId,
        "SSO_PROVIDER_DELETED",
        describe(provider.toConfig()),
        "deleted");
  }

  @Transactional(readOnly = true)
  public SsoProvider requireEnabled(UUID tenantId, UUID providerId) {
    SsoProvider provider = requireProvider(tenantId, providerId);
    if (!provider.isEnabled()) {
      throw new AwapException(
          ErrorCode.SSO_PROVIDER_NOT_FOUND,
          HttpStatus.NOT_FOUND,
          "The SSO provider is disabled or was not found.");
    }
    return provider;
  }

  @Transactional(readOnly = true)
  public SsoProvider requireProvider(UUID tenantId, UUID providerId) {
    return providerRepository
        .findByIdAndTenantIdAndDeletedFalse(providerId, tenantId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.SSO_PROVIDER_NOT_FOUND,
                    HttpStatus.NOT_FOUND,
                    "The SSO provider was not found."));
  }

  private void requireUniqueName(UUID tenantId, String displayName, UUID currentId) {
    providerRepository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(tenantId).stream()
        .filter(provider -> currentId == null || !provider.getId().equals(currentId))
        .filter(provider -> provider.getDisplayName().equalsIgnoreCase(displayName))
        .findFirst()
        .ifPresent(
            provider -> {
              throw new AwapException(
                  ErrorCode.RESOURCE_CONFLICT,
                  HttpStatus.CONFLICT,
                  "An SSO provider with this display name already exists.");
            });
  }

  /** Validates every protocol-specific field and returns the immutable configuration record. */
  SsoProviderConfig validate(SsoProviderRequest request) {
    if (request == null) {
      throw invalid("SSO provider payload is required.");
    }
    SsoProtocol protocol = parseProtocol(request.protocol());
    String displayName = trimmed(request.displayName());
    if (displayName.isBlank() || displayName.length() > 200) {
      throw invalid("displayName is required and must be at most 200 characters.");
    }
    Role defaultRole = parseRole(request.defaultRole(), Role.EMPLOYEE);
    Map<String, Role> mappings = parseRoleMappings(request.roleMappings());
    String roleClaim = trimmed(request.roleClaim());
    if (roleClaim.isBlank()) {
      roleClaim = "roles";
    }
    boolean enabled = request.enabled() == null || request.enabled();
    if (protocol == SsoProtocol.OIDC) {
      String issuer = requireHttps("issuer", request.issuer());
      String authorizationEndpoint =
          requireHttps("authorizationEndpoint", request.authorizationEndpoint());
      String tokenEndpoint = requireHttps("tokenEndpoint", request.tokenEndpoint());
      String jwksUri = requireHttps("jwksUri", request.jwksUri());
      String endSession = optionalHttps("endSessionEndpoint", request.endSessionEndpoint());
      String clientId = trimmed(request.clientId());
      String clientSecretRef = trimmed(request.clientSecretRef());
      if (clientId.isBlank() || clientSecretRef.isBlank()) {
        throw invalid("OIDC requires clientId and clientSecretRef.");
      }
      return new SsoProviderConfig(
          protocol,
          displayName,
          enabled,
          issuer,
          authorizationEndpoint,
          tokenEndpoint,
          jwksUri,
          endSession,
          clientId,
          clientSecretRef,
          roleClaim,
          serializeMappings(mappings),
          defaultRole,
          "",
          "",
          "");
    }
    String ssoUrl = requireHttps("samlSsoUrl", request.samlSsoUrl());
    String entityId = trimmed(request.samlEntityId());
    String certificatePem = trimmed(request.samlCertificatePem());
    if (entityId.isBlank() || certificatePem.isBlank()) {
      throw invalid("SAML requires samlEntityId and samlCertificatePem.");
    }
    validateCertificate(certificatePem);
    return new SsoProviderConfig(
        protocol,
        displayName,
        enabled,
        "",
        "",
        "",
        "",
        "",
        "",
        "",
        roleClaim,
        serializeMappings(mappings),
        defaultRole,
        ssoUrl,
        entityId,
        certificatePem);
  }

  private static SsoProtocol parseProtocol(String raw) {
    if (raw == null || raw.isBlank()) {
      throw invalid("protocol is required (OIDC or SAML).");
    }
    try {
      return SsoProtocol.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw invalid("protocol must be OIDC or SAML.");
    }
  }

  private static Role parseRole(String raw, Role fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      return Role.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw invalid("defaultRole is not a known role.");
    }
  }

  private Map<String, Role> parseRoleMappings(Map<String, String> raw) {
    Map<String, Role> result = new LinkedHashMap<>();
    if (raw == null) {
      return result;
    }
    for (Map.Entry<String, String> entry : raw.entrySet()) {
      String claimValue = entry.getKey() == null ? "" : entry.getKey().trim();
      if (claimValue.isBlank()) {
        throw invalid("roleMappings keys must not be blank.");
      }
      if (entry.getValue() == null || entry.getValue().isBlank()) {
        throw invalid("roleMappings values must name a role.");
      }
      try {
        result.put(claimValue, Role.valueOf(entry.getValue().trim().toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException ex) {
        throw invalid("roleMappings targets an unknown role: " + entry.getValue());
      }
    }
    return result;
  }

  private String serializeMappings(Map<String, Role> mappings) {
    Map<String, String> serializable = new LinkedHashMap<>();
    mappings.forEach((key, value) -> serializable.put(key, value.name()));
    try {
      return objectMapper.writeValueAsString(serializable);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Unable to serialize role mappings.", ex);
    }
  }

  private static String requireHttps(String field, String raw) {
    String value = trimmed(raw);
    if (value.isBlank()) {
      throw invalid(field + " is required.");
    }
    if (!isHttpsUrl(value)) {
      throw invalid(field + " must be an https URL.");
    }
    return value;
  }

  private static String optionalHttps(String field, String raw) {
    String value = trimmed(raw);
    if (value.isBlank()) {
      return "";
    }
    if (!isHttpsUrl(value)) {
      throw invalid(field + " must be an https URL.");
    }
    return value;
  }

  static boolean isHttpsUrl(String value) {
    try {
      URI uri = new URI(value);
      return "https".equalsIgnoreCase(uri.getScheme())
          && uri.getHost() != null
          && !uri.getHost().isBlank()
          && uri.getRawUserInfo() == null;
    } catch (URISyntaxException ex) {
      return false;
    }
  }

  private static void validateCertificate(String pem) {
    try {
      String base64 =
          pem.replace("-----BEGIN CERTIFICATE-----", "")
              .replace("-----END CERTIFICATE-----", "")
              .replaceAll("\\s", "");
      byte[] der = Base64.getDecoder().decode(base64);
      X509Certificate certificate =
          (X509Certificate)
              CertificateFactory.getInstance("X.509")
                  .generateCertificate(new ByteArrayInputStream(der));
      if (certificate == null) {
        throw invalid("samlCertificatePem is not a valid X.509 certificate.");
      }
    } catch (java.security.cert.CertificateException | IllegalArgumentException ex) {
      throw invalid("samlCertificatePem is not a valid X.509 certificate.");
    }
  }

  private void audit(
      UUID tenantId, UUID actorId, UUID entityId, String action, String oldValue, String newValue) {
    auditEventRepository.save(
        new OrganizationAuditEvent(
            tenantId, ENTITY_TYPE, entityId, action, oldValue, newValue, actorId));
  }

  private SsoProviderResponse toResponse(SsoProvider provider) {
    return new SsoProviderResponse(
        provider.getId(),
        provider.getProtocol().name(),
        provider.getDisplayName(),
        provider.isEnabled(),
        provider.getIssuer(),
        provider.getAuthorizationEndpoint(),
        provider.getTokenEndpoint(),
        provider.getJwksUri(),
        provider.getEndSessionEndpoint(),
        provider.getClientId(),
        provider.getClientSecretRef(),
        provider.getRoleClaim(),
        readMappings(provider.getRoleMappingsJson()),
        provider.getDefaultRole().name(),
        provider.getSamlSsoUrl(),
        provider.getSamlEntityId(),
        provider.getSamlCertificatePem(),
        provider.getCreatedAt(),
        provider.getUpdatedAt());
  }

  /** Parses persisted role mappings; a malformed row is treated as an empty map. */
  public Map<String, Role> readRoleMappings(SsoProvider provider) {
    try {
      Map<String, String> raw =
          objectMapper.readValue(
              provider.getRoleMappingsJson(), new TypeReference<Map<String, String>>() {});
      Map<String, Role> result = new LinkedHashMap<>();
      raw.forEach((key, value) -> result.put(key, Role.valueOf(value)));
      return result;
    } catch (JsonProcessingException | IllegalArgumentException ex) {
      return Map.of();
    }
  }

  private Map<String, String> readMappings(String json) {
    try {
      return objectMapper.readValue(json, new TypeReference<Map<String, String>>() {});
    } catch (JsonProcessingException ex) {
      return Map.of();
    }
  }

  private static String describe(SsoProviderConfig config) {
    return config.protocol().name() + ":" + config.displayName() + ":enabled=" + config.enabled();
  }

  private static String trimmed(String value) {
    return value == null ? "" : value.trim();
  }

  private static AwapException invalid(String detail) {
    return new AwapException(ErrorCode.SSO_PROVIDER_INVALID, HttpStatus.BAD_REQUEST, detail);
  }
}
