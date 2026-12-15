package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.SsoProviderConfig;
import com.awap.identity.infrastructure.SsoProviderRepository;
import com.awap.identity.interfaces.dto.PublicSsoProviderResponse;
import com.awap.identity.interfaces.dto.SsoProviderRequest;
import com.awap.identity.interfaces.dto.SsoProviderResponse;
import com.awap.identity.testsupport.TestCertificates;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SsoProviderServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID PROVIDER_ID = UUID.randomUUID();

  private final SsoProviderRepository repository = mock(SsoProviderRepository.class);
  private final OrganizationAuditEventRepository auditRepository =
      mock(OrganizationAuditEventRepository.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private SsoProviderService service;

  @BeforeEach
  void setUp() {
    service = new SsoProviderService(repository, auditRepository, objectMapper);
  }

  private static SsoProviderRequest oidcRequest() {
    return new SsoProviderRequest(
        "oidc",
        "Corp IdP",
        true,
        "https://idp.test",
        "https://idp.test/authorize",
        "https://idp.test/token",
        "https://idp.test/jwks",
        "https://idp.test/logout",
        "client-1",
        "IDP_SECRET_REF",
        "roles",
        Map.of("managers", "MANAGER"),
        "MANAGER",
        null,
        null,
        null);
  }

  private static SsoProviderRequest samlRequest() {
    return new SsoProviderRequest(
        "saml",
        "Corp SAML",
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        "https://idp.test/sso",
        "https://idp.test",
        TestCertificates.selfSigned().pem());
  }

  private static SsoProvider provider(String json) {
    return new SsoProvider(
        TENANT,
        new SsoProviderConfig(
            com.awap.identity.domain.SsoProtocol.OIDC,
            "Corp IdP",
            true,
            "",
            "",
            "",
            "",
            "",
            "client",
            "",
            "roles",
            json,
            Role.EMPLOYEE,
            "",
            "",
            ""),
        Instant.parse("2026-12-01T00:00:00Z"));
  }

  private void noExisting() {
    when(repository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(TENANT))
        .thenReturn(List.of());
  }

  @Test
  void createOidcPersistsNormalizedConfigAndWritesAnAuditRow() {
    noExisting();

    SsoProviderResponse response = service.create(TENANT, ACTOR, oidcRequest());

    assertThat(response.protocol()).isEqualTo("OIDC");
    assertThat(response.roleMappings()).containsEntry("managers", "MANAGER");
    assertThat(response.defaultRole()).isEqualTo("MANAGER");
    assertThat(response.issuer()).isEqualTo("https://idp.test");
    ArgumentCaptor<SsoProvider> saved = ArgumentCaptor.forClass(SsoProvider.class);
    verify(repository).save(saved.capture());
    assertThat(saved.getValue().getTenantId()).isEqualTo(TENANT);
    ArgumentCaptor<OrganizationAuditEvent> audit =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(auditRepository).save(audit.capture());
    assertThat(audit.getValue().getAction()).isEqualTo("SSO_PROVIDER_CREATED");
  }

  @Test
  void createSamlUsesDefaultsAndProducesAPublicProjection() {
    noExisting();

    SsoProviderResponse response = service.create(TENANT, ACTOR, samlRequest());

    assertThat(response.protocol()).isEqualTo("SAML");
    assertThat(response.enabled()).isTrue();
    assertThat(response.roleClaim()).isEqualTo("roles");
    assertThat(response.defaultRole()).isEqualTo("EMPLOYEE");
    assertThat(response.samlEntityId()).isEqualTo("https://idp.test");

    SsoProvider stored = new SsoProvider(TENANT, service.validate(oidcRequest()), Instant.now());
    when(repository.findByTenantIdAndEnabledTrueAndDeletedFalseOrderByDisplayNameAsc(TENANT))
        .thenReturn(List.of(stored));
    List<PublicSsoProviderResponse> publicList = service.listEnabled(TENANT);
    assertThat(publicList).hasSize(1);
    assertThat(publicList.get(0).displayName()).isEqualTo("Corp IdP");
  }

  @Test
  void createRejectsDuplicateDisplayNamesAndUpdateRejectsOtherDuplicates() {
    SsoProvider existing =
        new SsoProvider(
            TENANT,
            new SsoProviderConfig(
                com.awap.identity.domain.SsoProtocol.OIDC,
                "corp idp",
                true,
                "",
                "",
                "",
                "",
                "",
                "c",
                "",
                "roles",
                "{}",
                Role.EMPLOYEE,
                "",
                "",
                ""),
            Instant.now());
    when(repository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(TENANT))
        .thenReturn(List.of(existing));

    assertThatThrownBy(() -> service.create(TENANT, ACTOR, oidcRequest()))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.RESOURCE_CONFLICT));
    when(repository.findByIdAndTenantIdAndDeletedFalse(PROVIDER_ID, TENANT))
        .thenReturn(Optional.of(existing));
    assertThatThrownBy(() -> service.update(TENANT, ACTOR, PROVIDER_ID, oidcRequest()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("already exists");
  }

  @Test
  void updateAndDeleteMutateTheProviderAndAudit() {
    SsoProvider existing = provider("{}");
    when(repository.findByIdAndTenantIdAndDeletedFalse(PROVIDER_ID, TENANT))
        .thenReturn(Optional.of(existing));
    noExisting();

    SsoProviderResponse updated = service.update(TENANT, ACTOR, PROVIDER_ID, samlRequest());

    assertThat(updated.protocol()).isEqualTo("SAML");
    verify(repository).save(existing);
    ArgumentCaptor<OrganizationAuditEvent> audits =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(auditRepository, org.mockito.Mockito.times(1)).save(audits.capture());
    assertThat(audits.getValue().getAction()).isEqualTo("SSO_PROVIDER_UPDATED");

    service.delete(TENANT, ACTOR, PROVIDER_ID);
    assertThat(existing.isDeleted()).isTrue();
    verify(auditRepository, org.mockito.Mockito.times(2)).save(any());
  }

  @Test
  void updateAllowsKeepingItsOwnNameAndRequireProviderFailsForUnknownIds() {
    SsoProvider existing = provider("{}");
    UUID existingId = existing.getId();
    when(repository.findByIdAndTenantIdAndDeletedFalse(existingId, TENANT))
        .thenReturn(Optional.of(existing));
    when(repository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(TENANT))
        .thenReturn(List.of(existing));

    assertThat(service.update(TENANT, ACTOR, existingId, oidcRequest()).displayName())
        .isEqualTo("Corp IdP");

    when(repository.findByIdAndTenantIdAndDeletedFalse(existingId, TENANT))
        .thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.requireProvider(TENANT, existingId))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not found");
  }

  @Test
  void requireEnabledReturnsAnEnabledProvider() {
    SsoProvider enabled = provider("{}");
    when(repository.findByIdAndTenantIdAndDeletedFalse(PROVIDER_ID, TENANT))
        .thenReturn(Optional.of(enabled));

    assertThat(service.requireEnabled(TENANT, PROVIDER_ID)).isSameAs(enabled);
  }

  @Test
  void requireEnabledRejectsDisabledProviders() {
    SsoProvider disabled =
        new SsoProvider(
            TENANT,
            new SsoProviderConfig(
                com.awap.identity.domain.SsoProtocol.OIDC,
                "Corp IdP",
                false,
                "",
                "",
                "",
                "",
                "",
                "client",
                "",
                "roles",
                "{}",
                Role.EMPLOYEE,
                "",
                "",
                ""),
            Instant.now());
    when(repository.findByIdAndTenantIdAndDeletedFalse(PROVIDER_ID, TENANT))
        .thenReturn(Optional.of(disabled));

    assertThatThrownBy(() -> service.requireEnabled(TENANT, PROVIDER_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("disabled");
  }

  @Test
  void listProjectsStoredProvidersAndToleratesMalformedMappingsJson() {
    when(repository.findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(TENANT))
        .thenReturn(List.of(provider("{not-json")));

    List<SsoProviderResponse> list = service.list(TENANT);

    assertThat(list).hasSize(1);
    assertThat(list.get(0).roleMappings()).isEmpty();
  }

  @Test
  void readRoleMappingsParsesValidJsonAndFallsBackOnInvalid() {
    assertThat(service.readRoleMappings(provider("{\"managers\":\"MANAGER\"}")))
        .containsEntry("managers", Role.MANAGER);
    assertThat(service.readRoleMappings(provider("{bad"))).isEmpty();
    assertThat(service.readRoleMappings(provider("{\"x\":\"NOT_A_ROLE\"}"))).isEmpty();
  }

  @Test
  void validateRejectsMalformedRequestsAndProtocolFields() {
    assertInvalid(null);
    assertInvalid(withProtocol("LDAP"));
    assertInvalid(withProtocol(" "));
    assertInvalid(withName(" "));
    assertInvalid(withName("x".repeat(201)));
    assertInvalid(withDefaultRole("NOT_A_ROLE"));
    assertInvalid(withMappings(Map.of(" ", "MANAGER")));
    assertInvalid(withMappings(Map.of("managers", " ")));
    assertInvalid(withMappings(Map.of("managers", "NOT_A_ROLE")));
    assertInvalid(withField(oidcRequest(), "issuer", "http://idp.test"));
    assertInvalid(withField(oidcRequest(), "issuer", "https://user@idp.test"));
    assertInvalid(withField(oidcRequest(), "issuer", "not a url"));
    assertInvalid(withField(oidcRequest(), "issuer", ""));
    assertInvalid(withField(oidcRequest(), "authorizationEndpoint", "http://idp.test/a"));
    assertInvalid(withField(oidcRequest(), "tokenEndpoint", ""));
    assertInvalid(withField(oidcRequest(), "jwksUri", ""));
    assertInvalid(withField(oidcRequest(), "endSessionEndpoint", "http://idp.test/logout"));
    assertInvalid(withField(oidcRequest(), "clientId", ""));
    assertInvalid(withField(oidcRequest(), "clientSecretRef", ""));
    assertInvalid(withField(samlRequest(), "samlSsoUrl", "http://idp.test/sso"));
    assertInvalid(withField(samlRequest(), "samlEntityId", ""));
    assertInvalid(withField(samlRequest(), "samlCertificatePem", ""));
    assertInvalid(withField(samlRequest(), "samlCertificatePem", "not-a-cert"));
    assertInvalid(
        withField(
            samlRequest(),
            "samlCertificatePem",
            "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----"));
  }

  @Test
  void validateAcceptsBlankOptionalFieldsAndDefaultRoleFallback() {
    SsoProviderRequest request =
        new SsoProviderRequest(
            "OIDC",
            "Name",
            false,
            "https://idp.test",
            "https://idp.test/a",
            "https://idp.test/t",
            "https://idp.test/j",
            "",
            "client",
            "REF",
            "",
            null,
            null,
            null,
            null,
            null);
    SsoProviderConfig config = service.validate(request);
    assertThat(config.enabled()).isFalse();
    assertThat(config.roleClaim()).isEqualTo("roles");
    assertThat(config.defaultRole()).isEqualTo(Role.EMPLOYEE);
    assertThat(config.roleMappingsJson()).isEqualTo("{}");
    assertThat(service.validate(samlRequest()).samlSsoUrl()).isEqualTo("https://idp.test/sso");
  }

  @Test
  void mappingSerializationFailureIsSurfacedAsIllegalState() throws Exception {
    ObjectMapper failing = mock(ObjectMapper.class);
    when(failing.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") {});
    SsoProviderService failingService =
        new SsoProviderService(repository, auditRepository, failing);

    assertThatThrownBy(() -> failingService.validate(oidcRequest()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("serialize role mappings");
  }

  private void assertInvalid(SsoProviderRequest request) {
    assertThatThrownBy(() -> service.validate(request))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_PROVIDER_INVALID));
  }

  private static SsoProviderRequest withProtocol(String protocol) {
    return new SsoProviderRequest(
        protocol,
        "Name",
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        Map.of(),
        "EMPLOYEE",
        null,
        null,
        null);
  }

  private static SsoProviderRequest withName(String name) {
    return new SsoProviderRequest(
        "OIDC",
        name,
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        Map.of(),
        "EMPLOYEE",
        null,
        null,
        null);
  }

  private static SsoProviderRequest withDefaultRole(String role) {
    return new SsoProviderRequest(
        "OIDC",
        "Name",
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        Map.of(),
        role,
        null,
        null,
        null);
  }

  private static SsoProviderRequest withMappings(Map<String, String> mappings) {
    return new SsoProviderRequest(
        "OIDC",
        "Name",
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        mappings,
        "EMPLOYEE",
        null,
        null,
        null);
  }

  private static SsoProviderRequest withField(SsoProviderRequest r, String field, String value) {
    if (field.equals("samlSsoUrl")) {
      return new SsoProviderRequest(
          r.protocol(),
          r.displayName(),
          r.enabled(),
          r.issuer(),
          r.authorizationEndpoint(),
          r.tokenEndpoint(),
          r.jwksUri(),
          r.endSessionEndpoint(),
          r.clientId(),
          r.clientSecretRef(),
          r.roleClaim(),
          r.roleMappings(),
          r.defaultRole(),
          value,
          r.samlEntityId(),
          r.samlCertificatePem());
    }
    if (field.equals("samlEntityId")) {
      return new SsoProviderRequest(
          r.protocol(),
          r.displayName(),
          r.enabled(),
          r.issuer(),
          r.authorizationEndpoint(),
          r.tokenEndpoint(),
          r.jwksUri(),
          r.endSessionEndpoint(),
          r.clientId(),
          r.clientSecretRef(),
          r.roleClaim(),
          r.roleMappings(),
          r.defaultRole(),
          r.samlSsoUrl(),
          value,
          r.samlCertificatePem());
    }
    if (field.equals("samlCertificatePem")) {
      return new SsoProviderRequest(
          r.protocol(),
          r.displayName(),
          r.enabled(),
          r.issuer(),
          r.authorizationEndpoint(),
          r.tokenEndpoint(),
          r.jwksUri(),
          r.endSessionEndpoint(),
          r.clientId(),
          r.clientSecretRef(),
          r.roleClaim(),
          r.roleMappings(),
          r.defaultRole(),
          r.samlSsoUrl(),
          r.samlEntityId(),
          value);
    }
    return new SsoProviderRequest(
        r.protocol(),
        r.displayName(),
        r.enabled(),
        field.equals("issuer") ? value : r.issuer(),
        field.equals("authorizationEndpoint") ? value : r.authorizationEndpoint(),
        field.equals("tokenEndpoint") ? value : r.tokenEndpoint(),
        field.equals("jwksUri") ? value : r.jwksUri(),
        field.equals("endSessionEndpoint") ? value : r.endSessionEndpoint(),
        field.equals("clientId") ? value : r.clientId(),
        field.equals("clientSecretRef") ? value : r.clientSecretRef(),
        r.roleClaim(),
        r.roleMappings(),
        r.defaultRole(),
        r.samlSsoUrl(),
        r.samlEntityId(),
        r.samlCertificatePem());
  }
}
