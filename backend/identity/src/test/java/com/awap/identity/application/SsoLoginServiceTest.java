package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoIdentity;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.domain.SsoProvider;
import com.awap.identity.domain.SsoProviderConfig;
import com.awap.identity.domain.Tenant;
import com.awap.identity.infrastructure.SsoIdentityRepository;
import com.awap.identity.infrastructure.SsoProviderRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.interfaces.dto.PublicSsoProviderResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SsoLoginServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID PROVIDER_ID = UUID.randomUUID();
  private static final UUID USER_ID = UUID.randomUUID();

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final SsoProviderService providerService = mock(SsoProviderService.class);
  private final OidcSsoService oidc = mock(OidcSsoService.class);
  private final SamlSsoService saml = mock(SamlSsoService.class);
  private final SsoIdentityRepository identityRepository = mock(SsoIdentityRepository.class);
  private final SsoProviderRepository providerRepository = mock(SsoProviderRepository.class);
  private SsoLoginService service;

  @BeforeEach
  void setUp() {
    service =
        new SsoLoginService(
            tenantRepository,
            providerService,
            oidc,
            saml,
            identityRepository,
            providerRepository,
            "https://app.example.test/");
  }

  private static SsoProvider provider(SsoProtocol protocol, boolean enabled, String endSession) {
    return new SsoProvider(
        TENANT_ID,
        new SsoProviderConfig(
            protocol,
            "IdP",
            enabled,
            "",
            "",
            "",
            "",
            endSession,
            "client-1",
            "",
            "roles",
            "{}",
            Role.EMPLOYEE,
            "https://idp.example.test/sso",
            "https://idp.example.test",
            "cert"),
        Instant.parse("2026-12-01T00:00:00Z"));
  }

  @Test
  void listProvidersReturnsEnabledProvidersOrEmptyForUnknownTenant() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    List<PublicSsoProviderResponse> providers =
        List.of(new PublicSsoProviderResponse(PROVIDER_ID, "OIDC", "Corp IdP"));
    when(providerService.listEnabled(tenant.getId())).thenReturn(providers);

    assertThat(service.listProviders("acme")).isSameAs(providers);

    when(tenantRepository.findBySlugRls("missing")).thenReturn(Optional.empty());
    assertThat(service.listProviders("missing")).isEmpty();
  }

  @Test
  void startDispatchesByProtocolAndRejectsUnknownTenant() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findBySlugRls("acme")).thenReturn(Optional.of(tenant));
    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.OIDC, true, ""));
    when(oidc.authorizationUrl("acme", PROVIDER_ID)).thenReturn("https://idp.test/authorize");
    assertThat(service.start("acme", PROVIDER_ID)).isEqualTo("https://idp.test/authorize");

    when(providerService.requireEnabled(tenant.getId(), PROVIDER_ID))
        .thenReturn(provider(SsoProtocol.SAML, true, ""));
    when(saml.start("acme", PROVIDER_ID)).thenReturn("https://idp.test/sso");
    assertThat(service.start("acme", PROVIDER_ID)).isEqualTo("https://idp.test/sso");

    when(tenantRepository.findBySlugRls("missing")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.start("missing", PROVIDER_ID))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void callbackDelegationAndSuccessRedirect() {
    TokenPair pair = new TokenPair("a", "r", 900L);
    when(oidc.completeCallback("code", "state")).thenReturn(pair);
    when(saml.completeAcs("resp", "relay")).thenReturn(pair);

    assertThat(service.completeOidc("code", "state")).isSameAs(pair);
    assertThat(service.completeSaml("resp", "relay")).isSameAs(pair);
    assertThat(service.successRedirectUrl()).isEqualTo("https://app.example.test/");
  }

  @Test
  void logoutUrlIsEmptyWhenTheUserHasNoFederatedIdentity() {
    when(identityRepository.findByTenantIdAndUserId(TENANT_ID, USER_ID)).thenReturn(List.of());
    assertThat(service.logoutUrl(TENANT_ID, USER_ID)).isEmpty();
  }

  @Test
  void logoutUrlSkipsUnusableProvidersAndBuildsTheEndSessionUrl() {
    SsoIdentity missing = identity();
    SsoIdentity disabledIdentity = identity();
    SsoIdentity samlIdentity = identity();
    SsoIdentity noEndpointIdentity = identity();
    SsoIdentity usableIdentity = identity();
    when(identityRepository.findByTenantIdAndUserId(TENANT_ID, USER_ID))
        .thenReturn(
            List.of(missing, disabledIdentity, samlIdentity, noEndpointIdentity, usableIdentity));
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(missing.getProviderId(), TENANT_ID))
        .thenReturn(Optional.empty());
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(
            disabledIdentity.getProviderId(), TENANT_ID))
        .thenReturn(Optional.of(provider(SsoProtocol.OIDC, false, "https://idp.test/logout")));
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(
            samlIdentity.getProviderId(), TENANT_ID))
        .thenReturn(Optional.of(provider(SsoProtocol.SAML, true, "https://idp.test/logout")));
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(
            noEndpointIdentity.getProviderId(), TENANT_ID))
        .thenReturn(Optional.of(provider(SsoProtocol.OIDC, true, "")));
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(
            usableIdentity.getProviderId(), TENANT_ID))
        .thenReturn(Optional.of(provider(SsoProtocol.OIDC, true, "https://idp.test/logout")));

    String url = service.logoutUrl(TENANT_ID, USER_ID);

    assertThat(url)
        .isEqualTo(
            "https://idp.test/logout?client_id=client-1&post_logout_redirect_uri=https%3A%2F%2Fapp.example.test%2F");
  }

  @Test
  void logoutUrlUsesAmpersandWhenTheEndpointAlreadyHasAQuery() {
    SsoIdentity identity = identity();
    when(identityRepository.findByTenantIdAndUserId(TENANT_ID, USER_ID))
        .thenReturn(List.of(identity));
    when(providerRepository.findByIdAndTenantIdAndDeletedFalse(identity.getProviderId(), TENANT_ID))
        .thenReturn(
            Optional.of(provider(SsoProtocol.OIDC, true, "https://idp.test/logout?tenant=1")));

    assertThat(service.logoutUrl(TENANT_ID, USER_ID))
        .startsWith("https://idp.test/logout?tenant=1&client_id=");
  }

  private static SsoIdentity identity() {
    return new SsoIdentity(TENANT_ID, UUID.randomUUID(), USER_ID, "sub", Instant.now());
  }
}
