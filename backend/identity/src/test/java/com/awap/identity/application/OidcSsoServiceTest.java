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
import com.awap.identity.infrastructure.OidcIdTokenVerifier;
import com.awap.identity.infrastructure.OidcTokenClient;
import com.awap.identity.infrastructure.TenantRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.jwt.Jwt;

class OidcSsoServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID PROVIDER_ID = UUID.randomUUID();
  private static final TokenPair PAIR = new TokenPair("access", "refresh", 900L);

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final SsoProviderService providerService = mock(SsoProviderService.class);
  private final SsoStateService stateService = mock(SsoStateService.class);
  private final OidcTokenClient tokenClient = mock(OidcTokenClient.class);
  private final OidcIdTokenVerifier tokenVerifier = mock(OidcIdTokenVerifier.class);
  private final SsoAccountService accountService = mock(SsoAccountService.class);
  private final SsoRoleMapper roleMapper = mock(SsoRoleMapper.class);
  private final MockEnvironment environment = new MockEnvironment();
  private OidcSsoService service;

  @BeforeEach
  void setUp() {
    service =
        new OidcSsoService(
            tenantRepository,
            providerService,
            stateService,
            tokenClient,
            tokenVerifier,
            accountService,
            roleMapper,
            environment,
            "https://app.example.test///");
  }

  private static SsoProvider provider(SsoProtocol protocol) {
    return new SsoProvider(
        TENANT_ID,
        new SsoProviderConfig(
            protocol,
            "Corp IdP",
            true,
            "https://idp.example.test",
            "https://idp.example.test/authorize",
            "https://idp.example.test/token",
            "https://idp.example.test/jwks",
            "https://idp.example.test/logout",
            "client-1",
            "IDP_CLIENT_SECRET",
            "roles",
            "{\"managers\":\"MANAGER\"}",
            Role.EMPLOYEE,
            "",
            "",
            ""),
        Instant.parse("2026-12-01T00:00:00Z"));
  }

  private static SsoAuthRequest request(SsoProtocol protocol, String nonce, String verifier) {
    return new SsoAuthRequest(
        "hash",
        TENANT_ID,
        PROVIDER_ID,
        protocol,
        nonce,
        verifier,
        null,
        Instant.parse("2026-12-01T10:10:00Z"),
        Instant.parse("2026-12-01T10:00:00Z"));
  }

  private static Jwt jwt(String email, String preferredUsername, String name) {
    Jwt.Builder builder =
        Jwt.withTokenValue("token")
            .header("alg", "RS256")
            .subject("subject-1")
            .issuedAt(Instant.parse("2026-12-01T10:00:00Z"))
            .expiresAt(Instant.parse("2026-12-01T10:15:00Z"));
    if (email != null) {
      builder.claim("email", email);
    }
    if (preferredUsername != null) {
      builder.claim("preferred_username", preferredUsername);
    }
    if (name != null) {
      builder.claim("name", name);
    }
    builder.claim("roles", List.of("managers"));
    return builder.build();
  }

  private void tenantAndProvider(SsoProvider provider) {
    when(tenantRepository.findBySlugRls("acme"))
        .thenReturn(Optional.of(new Tenant("acme", "Acme", "FREE", 10, 5, 100)));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID)).thenReturn(provider);
  }

  @Test
  void authorizationUrlContainsPkceStateNonceAndRedirect() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC));
    when(stateService.create(
            eq(tenant.getId()),
            eq(PROVIDER_ID),
            eq(SsoProtocol.OIDC),
            anyString(),
            anyString(),
            eq("")))
        .thenReturn("state-1");

    String url = service.authorizationUrl("acme", PROVIDER_ID);

    assertThat(url)
        .startsWith("https://idp.example.test/authorize?")
        .contains("response_type=code")
        .contains("client_id=client-1")
        .contains(
            "redirect_uri=https%3A%2F%2Fapp.example.test%2Fapi%2Fv1%2Fauth%2Fsso%2Foidc%2Fcallback")
        .contains("scope=openid")
        .contains("state=state-1")
        .contains("code_challenge_method=S256");
  }

  @Test
  void authorizationUrlRejectsUnknownTenantUnknownProviderAndWrongProtocol() {
    when(tenantRepository.findBySlugRls("missing")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.authorizationUrl("missing", PROVIDER_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("tenant was not found");

    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    SsoProvider saml = provider(SsoProtocol.SAML);
    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID)).thenReturn(saml);
    assertThatThrownBy(() -> service.authorizationUrl("acme", PROVIDER_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not an OIDC provider");
  }

  @Test
  void callbackRejectsMissingCodeAndConsumesStateWithProtocolChecks() {
    assertThatThrownBy(() -> service.completeCallback(null, "state"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("authorization code");
    assertThatThrownBy(() -> service.completeCallback(" ", "state"))
        .isInstanceOf(AwapException.class);

    when(stateService.consume("state-1"))
        .thenReturn(request(SsoProtocol.OIDC, "nonce", "verifier"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.SAML));
    assertThatThrownBy(() -> service.completeCallback("code", "state-1"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("does not match");

    when(stateService.consume("state-2"))
        .thenReturn(request(SsoProtocol.SAML, "nonce", "verifier"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC));
    assertThatThrownBy(() -> service.completeCallback("code", "state-2"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("does not match");
  }

  @Test
  void callbackRequiresTheConfiguredClientSecretWithoutLeakingIt() {
    when(stateService.consume("state-1"))
        .thenReturn(request(SsoProtocol.OIDC, "nonce", "verifier"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC));

    assertThatThrownBy(() -> service.completeCallback("code", "state-1"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_PROVIDER_MISCONFIGURED))
        .hasMessageNotContaining("secret");
  }

  @Test
  void callbackExchangesTheCodeVerifiesTheTokenMapsTheRoleAndSignsIn() {
    environment.setProperty("IDP_CLIENT_SECRET", "client-secret");
    SsoAuthRequest state = request(SsoProtocol.OIDC, "nonce-1", "verifier-1");
    when(stateService.consume("state-1")).thenReturn(state);
    SsoProvider provider = provider(SsoProtocol.OIDC);
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID)).thenReturn(provider);
    when(providerService.readRoleMappings(provider)).thenReturn(Map.of("managers", Role.MANAGER));
    when(tokenClient.exchangeCode(
            "https://idp.example.test/token",
            "client-1",
            "client-secret",
            "code-1",
            "https://app.example.test/api/v1/auth/sso/oidc/callback",
            "verifier-1"))
        .thenReturn("id-token");
    Jwt jwt = jwt("ada@example.test", null, "Ada");
    when(tokenVerifier.verify(
            "https://idp.example.test/jwks",
            "https://idp.example.test",
            "client-1",
            "nonce-1",
            "id-token"))
        .thenReturn(jwt);
    when(roleMapper.resolve(
            eq("roles"), any(), eq(Map.of("managers", Role.MANAGER)), eq(Role.EMPLOYEE)))
        .thenReturn(Role.MANAGER);
    when(accountService.signIn(
            eq(TENANT_ID),
            any(),
            eq("subject-1"),
            eq("ada@example.test"),
            eq("Ada"),
            eq(Role.MANAGER)))
        .thenReturn(PAIR);

    assertThat(service.completeCallback("code-1", "state-1")).isSameAs(PAIR);
    verify(accountService)
        .signIn(
            eq(TENANT_ID),
            any(),
            eq("subject-1"),
            eq("ada@example.test"),
            eq("Ada"),
            eq(Role.MANAGER));
  }

  @Test
  void callbackFallsBackToPreferredUsernameAndToleratesMissingNonceAndVerifier() {
    environment.setProperty("IDP_CLIENT_SECRET", "secret");
    when(stateService.consume("state-1")).thenReturn(request(SsoProtocol.OIDC, null, null));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC));
    when(tokenClient.exchangeCode(
            "https://idp.example.test/token",
            "client-1",
            "secret",
            "code-1",
            "https://app.example.test/api/v1/auth/sso/oidc/callback",
            ""))
        .thenReturn("id-token");
    Jwt jwt = jwt("", "ada@example.test", null);
    when(tokenVerifier.verify(
            "https://idp.example.test/jwks",
            "https://idp.example.test",
            "client-1",
            "",
            "id-token"))
        .thenReturn(jwt);
    when(roleMapper.resolve(anyString(), any(), any(), any())).thenReturn(Role.EMPLOYEE);
    when(accountService.signIn(
            eq(TENANT_ID),
            any(),
            eq("subject-1"),
            eq("ada@example.test"),
            eq(null),
            eq(Role.EMPLOYEE)))
        .thenReturn(PAIR);

    assertThat(service.completeCallback("code-1", "state-1")).isSameAs(PAIR);
  }

  @Test
  void callbackPassesEmptyEmailWhenTheTokenHasNone() {
    environment.setProperty("IDP_CLIENT_SECRET", "secret");
    when(stateService.consume("state-1")).thenReturn(request(SsoProtocol.OIDC, "n", "v"));
    when(providerService.requireEnabled(TENANT_ID, PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC));
    when(tokenClient.exchangeCode(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn("id-token");
    when(tokenVerifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(jwt(null, null, null));
    when(roleMapper.resolve(anyString(), any(), any(), any())).thenReturn(Role.EMPLOYEE);
    when(accountService.signIn(
            eq(TENANT_ID), any(), eq("subject-1"), eq(""), eq(null), eq(Role.EMPLOYEE)))
        .thenReturn(PAIR);

    assertThat(service.completeCallback("code-1", "state-1")).isSameAs(PAIR);
  }

  @Test
  void toClaimsFlattensCollectionsAndSkipsNullValues() {
    Jwt mocked = mock(Jwt.class);
    java.util.Map<String, Object> claims = new java.util.LinkedHashMap<>();
    claims.put("groups", List.of("a", "b"));
    claims.put("email", "ada@example.test");
    claims.put("empty", null);
    when(mocked.getClaims()).thenReturn(claims);

    Map<String, List<String>> converted = OidcSsoService.toClaims(mocked);

    assertThat(converted.get("groups")).containsExactly("a", "b");
    assertThat(converted.get("email")).containsExactly("ada@example.test");
    assertThat(converted).doesNotContainKey("empty");
  }

  @Test
  void redirectUriTrimsTrailingSlashes() {
    assertThat(service.redirectUri())
        .isEqualTo("https://app.example.test/api/v1/auth/sso/oidc/callback");
  }
}
