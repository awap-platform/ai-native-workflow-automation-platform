package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoAuthRequest;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.SsoProviderConfig;
import com.awap.identity.domain.Tenant;
import com.awap.identity.infrastructure.SamlAssertionValidator;
import com.awap.identity.infrastructure.SsoAssertionReplayRepository;
import com.awap.identity.infrastructure.TenantRepository;
import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class SamlSsoServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID PROVIDER_ID = UUID.randomUUID();
  private static final TokenPair PAIR = new TokenPair("access", "refresh", 900L);

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final SsoProviderService providerService = mock(SsoProviderService.class);
  private final SsoStateService stateService = mock(SsoStateService.class);
  private final SamlAssertionValidator validator = mock(SamlAssertionValidator.class);
  private final SsoAccountService accountService = mock(SsoAccountService.class);
  private final SsoRoleMapper roleMapper = mock(SsoRoleMapper.class);
  private final SsoAssertionReplayRepository replayRepository =
      mock(SsoAssertionReplayRepository.class);
  private SamlSsoService service;

  @BeforeEach
  void setUp() {
    service =
        new SamlSsoService(
            tenantRepository,
            providerService,
            stateService,
            validator,
            accountService,
            roleMapper,
            replayRepository,
            "https://app.example.test/",
            "sp<&>\"'");
  }

  private static SsoProvider provider(SsoProtocol protocol, String ssoUrl) {
    return new SsoProvider(
        TENANT_ID,
        new SsoProviderConfig(
            protocol,
            "Corp SAML",
            true,
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "roles",
            "{\"managers\":\"MANAGER\"}",
            Role.EMPLOYEE,
            ssoUrl,
            "https://idp.example.test",
            "cert"),
        Instant.parse("2026-12-01T00:00:00Z"));
  }

  private static SsoAuthRequest request(SsoProtocol protocol, String requestId) {
    return new SsoAuthRequest(
        "hash",
        TENANT_ID,
        PROVIDER_ID,
        protocol,
        null,
        null,
        requestId,
        Instant.parse("2026-12-01T10:10:00Z"),
        Instant.parse("2026-12-01T10:00:00Z"));
  }

  private void tenantAndProvider(SsoProvider provider) {
    when(tenantRepository.findBySlugRls("acme"))
        .thenReturn(Optional.of(new Tenant("acme", "Acme", "FREE", 10, 5, 100)));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID)).thenReturn(provider);
  }

  @Test
  void startBuildsARedirectUrlCarryingTheDeflatedAuthnRequest() throws Exception {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.SAML, "https://idp.example.test/sso?tenant=acme"));
    when(stateService.create(
            eq(tenant.getId()), eq(PROVIDER_ID), eq(SsoProtocol.SAML), eq(""), eq(""), anyString()))
        .thenReturn("state-1");

    String url = service.start("acme", PROVIDER_ID);

    assertThat(url).startsWith("https://idp.example.test/sso?tenant=acme&SAMLRequest=");
    assertThat(url).contains("RelayState=state-1");
    String encoded =
        URLDecoder.decode(
            url.substring(url.indexOf("SAMLRequest=") + 12, url.indexOf("&RelayState")),
            StandardCharsets.UTF_8);
    byte[] xmlBytes;
    try (InflaterInputStream inflater =
        new InflaterInputStream(
            new ByteArrayInputStream(Base64.getDecoder().decode(encoded)), new Inflater(true))) {
      xmlBytes = inflater.readAllBytes();
    }
    String xml = new String(xmlBytes, StandardCharsets.UTF_8);
    assertThat(xml)
        .contains("samlp:AuthnRequest")
        .contains(
            "AssertionConsumerServiceURL=\"https://app.example.test/api/v1/auth/sso/saml/acs\"")
        .contains("<saml:Issuer>sp&lt;&amp;&gt;&quot;&apos;</saml:Issuer>");
  }

  @Test
  void startAppendsAmpersandWhenTheSsoUrlAlreadyHasAQueryAndRejectsBadInputs() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.SAML, "https://idp.example.test/sso"));
    when(stateService.create(any(), any(), any(), any(), any(), any())).thenReturn("state-2");

    assertThat(service.start("acme", PROVIDER_ID)).contains("/sso?SAMLRequest=");

    when(tenantRepository.findBySlugRls("missing")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.start("missing", PROVIDER_ID))
        .isInstanceOf(AwapException.class);

    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC, "https://idp.example.test/sso"));
    assertThatThrownBy(() -> service.start("acme", PROVIDER_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not a SAML provider");
  }

  @Test
  void completeAcsValidatesStateProtocolAndBase64() {
    assertThatThrownBy(() -> service.completeAcs(null, "state"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("missing");
    assertThatThrownBy(() -> service.completeAcs(" ", "state")).isInstanceOf(AwapException.class);

    when(stateService.consume("state-1")).thenReturn(request(SsoProtocol.SAML, "_req"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC, "https://idp.example.test/sso"));
    assertThatThrownBy(() -> service.completeAcs("PHhtbC8+", "state-1"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("does not match");

    when(stateService.consume("state-2")).thenReturn(request(SsoProtocol.OIDC, "_req"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.SAML, "https://idp.example.test/sso"));
    assertThatThrownBy(() -> service.completeAcs("PHhtbC8+", "state-2"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("does not match");

    when(stateService.consume("state-3")).thenReturn(request(SsoProtocol.SAML, "_req"));
    assertThatThrownBy(() -> service.completeAcs("%%%not-base64", "state-3"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_ASSERTION_INVALID));
  }

  @Test
  void completeAcsValidatesTheAssertionRecordsTheReplayAndSignsIn() {
    SsoAuthRequest state = request(SsoProtocol.SAML, "_req-1");
    when(stateService.consume("state-1")).thenReturn(state);
    SsoProvider provider = provider(SsoProtocol.SAML, "https://idp.example.test/sso");
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID)).thenReturn(provider);
    when(providerService.readRoleMappings(provider)).thenReturn(Map.of("managers", Role.MANAGER));
    String xml = "<saml2:Response/>";
    SamlAssertion assertion =
        new SamlAssertion(
            "_assertion-1",
            "ada@idp.test",
            "ada@example.test",
            "Ada",
            Map.of("roles", List.of("managers")),
            Instant.parse("2026-12-01T10:05:00Z"));
    when(validator.validate(
            eq(xml),
            eq("cert"),
            eq("https://idp.example.test"),
            eq("sp<&>\"'"),
            eq("https://app.example.test/api/v1/auth/sso/saml/acs"),
            eq("_req-1"),
            any()))
        .thenReturn(assertion);
    when(roleMapper.resolve(
            eq("roles"), any(), eq(Map.of("managers", Role.MANAGER)), eq(Role.EMPLOYEE)))
        .thenReturn(Role.MANAGER);
    when(accountService.signIn(
            eq(TENANT_ID),
            any(),
            eq("ada@idp.test"),
            eq("ada@example.test"),
            eq("Ada"),
            eq(Role.MANAGER)))
        .thenReturn(PAIR);

    TokenPair pair =
        service.completeAcs(
            Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8)), "state-1");

    assertThat(pair).isSameAs(PAIR);
    verify(replayRepository).insertReplay("_assertion-1", Instant.parse("2026-12-01T10:05:00Z"));
  }

  @Test
  void completeAcsHandlesMissingRequestIdAndDuplicateReplay() {
    SsoAuthRequest state = request(SsoProtocol.SAML, null);
    when(stateService.consume("state-1")).thenReturn(state);
    SsoProvider provider = provider(SsoProtocol.SAML, "https://idp.example.test/sso");
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID)).thenReturn(provider);
    SamlAssertion assertion =
        new SamlAssertion(
            "_assertion-2",
            "ada@idp.test",
            "ada@example.test",
            "Ada",
            Map.of(),
            Instant.parse("2026-12-01T10:05:00Z"));
    when(validator.validate(any(), any(), any(), any(), any(), eq(""), any()))
        .thenReturn(assertion);
    when(roleMapper.resolve(any(), any(), any(), any())).thenReturn(Role.EMPLOYEE);
    when(accountService.signIn(any(), any(), any(), any(), any(), any())).thenReturn(PAIR);
    org.mockito.Mockito.doThrow(new DataIntegrityViolationException("duplicate"))
        .when(replayRepository)
        .insertReplay("_assertion-2", Instant.parse("2026-12-01T10:05:00Z"));

    assertThatThrownBy(() -> service.completeAcs("PHhtbC8+", "state-1"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_ASSERTION_REPLAYED));
  }

  @Test
  void purgeExpiredReplaysAndExposeTheAcsUrl() {
    when(replayRepository.deleteByExpiresAtBefore(any())).thenReturn(4L);
    assertThat(service.purgeExpiredReplays()).isEqualTo(4);
    assertThat(service.acsUrl()).isEqualTo("https://app.example.test/api/v1/auth/sso/saml/acs");
  }
}
