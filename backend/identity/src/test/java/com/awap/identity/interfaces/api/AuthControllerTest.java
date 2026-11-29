package com.awap.identity.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.identity.application.AuthService;
import com.awap.identity.application.TokenPair;
import com.awap.identity.domain.Role;
import com.awap.identity.infrastructure.security.JwtDenylist;
import com.awap.identity.infrastructure.security.JwtProperties;
import com.awap.identity.infrastructure.security.JwtService;
import com.awap.identity.interfaces.dto.LoginRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;

/** Verifies that auth cookies always carry HttpOnly, Secure and SameSite flags. */
class AuthControllerTest {

  @Test
  void loginWritesCookiesWithSecurityFlags() {
    AuthService authService = mock(AuthService.class);
    when(authService.login("acme", "user@example.com", "pw"))
        .thenReturn(new TokenPair("access", "refresh", 900L));

    AuthController controller = new AuthController(authService, true, "Strict");
    HttpServletResponse response = mock(HttpServletResponse.class);

    controller.login(new LoginRequest("acme", "user@example.com", "pw"), response);

    ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
    verify(response, times(3)).addHeader(eq(HttpHeaders.SET_COOKIE), captor.capture());
    List<String> cookies = captor.getAllValues();

    assertThat(cookies).hasSize(3);
    assertThat(cookies.get(0))
        .contains("awap_access_token")
        .contains("HttpOnly")
        .contains("Secure")
        .contains("SameSite=Strict");
    assertThat(cookies.get(1))
        .contains("awap_refresh_token")
        .contains("HttpOnly")
        .contains("Secure")
        .contains("SameSite=Strict");
    assertThat(cookies.get(2)).contains("awap_session").contains("SameSite=Strict");
  }

  @Test
  void logoutClearsCookiesWithMatchingPaths() {
    AuthService authService = mock(AuthService.class);
    AuthController controller = new AuthController(authService, true, "Strict");
    HttpServletResponse response = mock(HttpServletResponse.class);

    controller.logout(null, "refresh-token", null, response);

    verify(authService).logout("refresh-token");
    ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
    verify(response, times(3)).addHeader(eq(HttpHeaders.SET_COOKIE), captor.capture());
    List<String> cookies = captor.getAllValues();
    assertThat(cookies.get(0))
        .contains("awap_access_token")
        .contains("Max-Age=0")
        .contains("Path=/")
        .contains("HttpOnly");
    assertThat(cookies.get(1))
        .contains("awap_refresh_token")
        .contains("Max-Age=0")
        .contains("Path=/api/v1/auth")
        .contains("HttpOnly");
    assertThat(cookies.get(2))
        .contains("awap_session")
        .contains("Max-Age=0")
        .contains("Path=/")
        .doesNotContain("HttpOnly");
  }

  @Test
  void logoutWithoutARefreshCookieStillClearsTheCookies() {
    AuthService authService = mock(AuthService.class);
    AuthController controller = new AuthController(authService, true, "Strict");
    HttpServletResponse response = mock(HttpServletResponse.class);

    controller.logout(null, "   ", null, response);

    verify(authService).logout("   ");
    verify(response, times(3))
        .addHeader(eq(HttpHeaders.SET_COOKIE), org.mockito.ArgumentMatchers.anyString());
  }

  @Test
  void logoutRevokesTheAccessTokenJti() {
    AuthService authService = mock(AuthService.class);
    JwtService jwtService = new JwtService(jwtProperties());
    JwtDenylist denylist = mock(JwtDenylist.class);
    AuthController controller =
        new AuthController(authService, true, "Strict", jwtService, denylist);
    String accessToken =
        jwtService.generateAccessToken(
            UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);

    controller.logout(null, null, accessToken, mock(HttpServletResponse.class));

    ArgumentCaptor<String> jti = ArgumentCaptor.forClass(String.class);
    verify(denylist).deny(jti.capture(), any(Instant.class));
    assertThat(jti.getValue()).isNotBlank();
  }

  @Test
  void logoutIgnoresAnUnparseableAccessToken() {
    AuthService authService = mock(AuthService.class);
    JwtDenylist denylist = mock(JwtDenylist.class);
    AuthController controller =
        new AuthController(authService, true, "Strict", new JwtService(jwtProperties()), denylist);

    controller.logout(null, null, "not-a-jwt", mock(HttpServletResponse.class));

    verify(denylist, never()).deny(any(), any());
  }

  private static JwtProperties jwtProperties() {
    return new JwtProperties(
        "test-secret-0123456789abcdef0123456789abcdef", Duration.ofMinutes(15), Duration.ofDays(7));
  }
}
