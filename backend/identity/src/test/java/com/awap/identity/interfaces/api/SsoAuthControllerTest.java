package com.awap.identity.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.application.AuthService;
import com.awap.identity.application.SsoLoginService;
import com.awap.identity.application.TokenPair;
import com.awap.identity.infrastructure.security.JwtDenylist;
import com.awap.identity.infrastructure.security.JwtService;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.identity.interfaces.dto.PublicSsoProviderResponse;
import com.awap.identity.interfaces.dto.SsoLogoutResponse;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class SsoAuthControllerTest {

  private final SsoLoginService loginService = mock(SsoLoginService.class);
  private final AuthService authService = mock(AuthService.class);
  private final JwtService jwtService = mock(JwtService.class);
  private final JwtDenylist denylist = mock(JwtDenylist.class);
  private final SsoAuthController controller =
      new SsoAuthController(loginService, authService, jwtService, denylist, true, "Strict");

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  @Test
  void providersReturnsThePublicList() {
    List<PublicSsoProviderResponse> providers =
        List.of(new PublicSsoProviderResponse(UUID.randomUUID(), "OIDC", "Corp IdP"));
    when(loginService.listProviders("acme")).thenReturn(providers);

    ResponseEntity<List<PublicSsoProviderResponse>> response = controller.providers("acme");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isEqualTo(providers);
  }

  @Test
  void startRedirectsToTheIdentityProvider() {
    when(loginService.start("acme", UUID.fromString("00000000-0000-0000-0000-000000000001")))
        .thenReturn("https://idp.test/authorize");

    ResponseEntity<Void> response =
        controller.start("acme", UUID.fromString("00000000-0000-0000-0000-000000000001"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    assertThat(response.getHeaders().getLocation()).hasToString("https://idp.test/authorize");
  }

  @Test
  void oidcCallbackRejectsProviderErrorsAndRedirectsWithCookies() {
    HttpServletResponse servletResponse = mock(HttpServletResponse.class);
    assertThatThrownBy(() -> controller.oidcCallback(null, null, "access_denied", servletResponse))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("did not complete");

    TokenPair pair = new TokenPair("access", "refresh", 900L);
    when(loginService.completeOidc("code", "state")).thenReturn(pair);
    when(loginService.successRedirectUrl()).thenReturn("https://app.test/");

    ResponseEntity<Void> response = controller.oidcCallback("code", "state", null, servletResponse);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    assertThat(response.getHeaders().getLocation()).hasToString("https://app.test/");
    ArgumentCaptor<String> cookies = ArgumentCaptor.forClass(String.class);
    verify(servletResponse, times(3)).addHeader(eq(HttpHeaders.SET_COOKIE), cookies.capture());
    assertThat(cookies.getAllValues().get(0)).contains("awap_access_token").contains("Secure");
  }

  @Test
  void samlAcsRedirectsWithCookies() {
    HttpServletResponse servletResponse = mock(HttpServletResponse.class);
    when(loginService.completeSaml("response", "relay")).thenReturn(new TokenPair("a", "r", 900L));
    when(loginService.successRedirectUrl()).thenReturn("https://app.test/");

    ResponseEntity<Void> response = controller.samlAcs("response", "relay", servletResponse);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    verify(servletResponse, times(3)).addHeader(eq(HttpHeaders.SET_COOKIE), any());
  }

  @Test
  void logoutRevokesTheSessionClearsCookiesAndReturnsTheFederatedUrl() {
    UUID tenantId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    TenantContext.set(tenantId, userId, "MANAGER");
    HttpServletResponse servletResponse = mock(HttpServletResponse.class);
    Claims claims = mock(Claims.class);
    when(claims.getId()).thenReturn("jti-1");
    when(claims.getExpiration()).thenReturn(Date.from(Instant.parse("2026-12-01T10:15:00Z")));
    when(jwtService.parse("access-token")).thenReturn(claims);
    when(loginService.logoutUrl(tenantId, userId)).thenReturn("https://idp.test/logout");

    ResponseEntity<SsoLogoutResponse> response =
        controller.logout("refresh-token", "access-token", servletResponse);

    assertThat(response.getBody().redirectUrl()).isEqualTo("https://idp.test/logout");
    verify(authService).logout("refresh-token");
    verify(denylist).deny("jti-1", Instant.parse("2026-12-01T10:15:00Z"));
    verify(servletResponse, times(3)).addHeader(eq(HttpHeaders.SET_COOKIE), any());
  }

  @Test
  void logoutWithoutTokensStillClearsCookiesAndIgnoresUnparseableAccessTokens() {
    UUID tenantId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    TenantContext.set(tenantId, userId, "MANAGER");
    HttpServletResponse servletResponse = mock(HttpServletResponse.class);
    when(jwtService.parse("bad")).thenThrow(new IllegalArgumentException("malformed"));
    when(loginService.logoutUrl(tenantId, userId)).thenReturn("");

    assertThat(controller.logout(null, "bad", servletResponse).getBody().redirectUrl()).isEmpty();
    assertThat(controller.logout(null, " ", servletResponse).getBody().redirectUrl()).isEmpty();
    verify(denylist, never()).deny(any(), any());
  }

  @Test
  void logoutRequiresAnAuthenticatedContext() {
    HttpServletResponse servletResponse = mock(HttpServletResponse.class);
    assertThatThrownBy(() -> controller.logout(null, null, servletResponse))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Authentication is required");
  }
}
