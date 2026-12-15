package com.awap.identity.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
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
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public SSO entry points: provider discovery, protocol start, callbacks and federated logout. */
@RestController
@RequestMapping("/api/v1/auth/sso")
public class SsoAuthController {

  private final SsoLoginService loginService;
  private final AuthService authService;
  private final JwtService jwtService;
  private final JwtDenylist jwtDenylist;
  private final boolean cookieSecure;
  private final String cookieSameSite;

  public SsoAuthController(
      SsoLoginService loginService,
      AuthService authService,
      JwtService jwtService,
      JwtDenylist jwtDenylist,
      @Value("${awap.security.cookie-secure:false}") boolean cookieSecure,
      @Value("${awap.security.cookie-same-site:Lax}") String cookieSameSite) {
    this.loginService = loginService;
    this.authService = authService;
    this.jwtService = jwtService;
    this.jwtDenylist = jwtDenylist;
    this.cookieSecure = cookieSecure;
    this.cookieSameSite = cookieSameSite;
  }

  @GetMapping("/{tenantSlug}/providers")
  public ResponseEntity<List<PublicSsoProviderResponse>> providers(
      @PathVariable String tenantSlug) {
    return ResponseEntity.ok(loginService.listProviders(tenantSlug));
  }

  @GetMapping("/{tenantSlug}/providers/{providerId}/start")
  public ResponseEntity<Void> start(
      @PathVariable String tenantSlug, @PathVariable UUID providerId) {
    return ResponseEntity.status(HttpStatus.FOUND)
        .location(URI.create(loginService.start(tenantSlug, providerId)))
        .build();
  }

  @GetMapping("/oidc/callback")
  public ResponseEntity<Void> oidcCallback(
      @RequestParam(name = "code", required = false) String code,
      @RequestParam(name = "state", required = false) String state,
      @RequestParam(name = "error", required = false) String error,
      HttpServletResponse response) {
    if (error != null && !error.isBlank()) {
      throw new AwapException(
          ErrorCode.UNAUTHORIZED,
          HttpStatus.UNAUTHORIZED,
          "The identity provider did not complete the sign-in.");
    }
    TokenPair pair = loginService.completeOidc(code, state);
    return redirectWithSession(pair, response);
  }

  @PostMapping("/saml/acs")
  public ResponseEntity<Void> samlAcs(
      @RequestParam(name = "SAMLResponse") String samlResponse,
      @RequestParam(name = "RelayState") String relayState,
      HttpServletResponse response) {
    TokenPair pair = loginService.completeSaml(samlResponse, relayState);
    return redirectWithSession(pair, response);
  }

  /** Revokes the local session, clears the cookies and returns the IdP end-session URL. */
  @PostMapping("/logout")
  public ResponseEntity<SsoLogoutResponse> logout(
      @CookieValue(name = "awap_refresh_token", required = false) String refreshToken,
      @CookieValue(name = "awap_access_token", required = false) String accessToken,
      HttpServletResponse response) {
    TenantContext.Context context =
        TenantContext.current()
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.UNAUTHORIZED,
                        HttpStatus.UNAUTHORIZED,
                        "Authentication is required."));
    authService.logout(refreshToken);
    revokeAccessToken(accessToken);
    AuthCookieSupport.clearTokenCookies(response, cookieSecure, cookieSameSite);
    String redirectUrl = loginService.logoutUrl(context.tenantId(), context.userId());
    return ResponseEntity.ok(new SsoLogoutResponse(redirectUrl));
  }

  private ResponseEntity<Void> redirectWithSession(TokenPair pair, HttpServletResponse response) {
    AuthCookieSupport.writeTokenCookies(response, pair, cookieSecure, cookieSameSite);
    return ResponseEntity.status(HttpStatus.FOUND)
        .location(URI.create(loginService.successRedirectUrl()))
        .build();
  }

  private void revokeAccessToken(String accessToken) {
    if (accessToken == null || accessToken.isBlank()) {
      return;
    }
    try {
      Claims claims = jwtService.parse(accessToken);
      jwtDenylist.deny(claims.getId(), claims.getExpiration().toInstant());
    } catch (RuntimeException ignored) {
      // An expired or malformed token has nothing useful to revoke.
    }
  }
}
