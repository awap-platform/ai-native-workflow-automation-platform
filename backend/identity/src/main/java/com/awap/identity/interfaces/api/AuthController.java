package com.awap.identity.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.AuthService;
import com.awap.identity.application.TokenPair;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.security.JwtDenylist;
import com.awap.identity.infrastructure.security.JwtService;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.identity.interfaces.dto.LoginRequest;
import com.awap.identity.interfaces.dto.MessageResponse;
import com.awap.identity.interfaces.dto.RefreshRequest;
import com.awap.identity.interfaces.dto.TenantMembershipResponse;
import com.awap.identity.interfaces.dto.TokenResponse;
import com.awap.identity.interfaces.dto.UserResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authentication endpoints: login, logout, refresh and current user. */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

  /** Single source of truth for cookie names and paths used by write and clear. */
  private static final Map<String, String> COOKIE_PATHS;

  static {
    Map<String, String> paths = new LinkedHashMap<>();
    paths.put("awap_access_token", "/");
    paths.put("awap_refresh_token", "/api/v1/auth");
    paths.put("awap_session", "/");
    COOKIE_PATHS = Collections.unmodifiableMap(paths);
  }

  private final AuthService authService;
  private final boolean cookieSecure;
  private final String cookieSameSite;
  private final JwtService jwtService;
  private final JwtDenylist jwtDenylist;

  public AuthController(
      AuthService authService,
      @Value("${awap.security.cookie-secure:false}") boolean cookieSecure,
      @Value("${awap.security.cookie-same-site:Lax}") String cookieSameSite) {
    this(authService, cookieSecure, cookieSameSite, null, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public AuthController(
      AuthService authService,
      @Value("${awap.security.cookie-secure:false}") boolean cookieSecure,
      @Value("${awap.security.cookie-same-site:Lax}") String cookieSameSite,
      JwtService jwtService,
      JwtDenylist jwtDenylist) {
    this.authService = authService;
    this.cookieSecure = cookieSecure;
    this.cookieSameSite = cookieSameSite;
    this.jwtService = jwtService;
    this.jwtDenylist = jwtDenylist;
  }

  @PostMapping("/login")
  public ResponseEntity<TokenResponse> login(
      @Valid @RequestBody LoginRequest request, HttpServletResponse response) {
    TokenPair pair = authService.login(request.tenantSlug(), request.email(), request.password());
    writeTokenCookies(response, pair);
    return ResponseEntity.ok(new TokenResponse(null, null, pair.expiresIn()));
  }

  @PostMapping("/refresh")
  public ResponseEntity<TokenResponse> refresh(
      @RequestBody(required = false) @Valid RefreshRequest request,
      @CookieValue(name = "awap_refresh_token", required = false) String refreshToken,
      HttpServletResponse response) {
    String token =
        refreshToken != null ? refreshToken : (request != null ? request.refreshToken() : null);
    if (token == null) {
      throw new AwapException(
          ErrorCode.REFRESH_TOKEN_INVALID,
          HttpStatus.UNAUTHORIZED,
          "Refresh token is invalid or expired.");
    }
    TokenPair pair = authService.refresh(token);
    writeTokenCookies(response, pair);
    return ResponseEntity.ok(new TokenResponse(null, null, pair.expiresIn()));
  }

  @PostMapping("/logout")
  public ResponseEntity<MessageResponse> logout(
      @RequestBody(required = false) @Valid RefreshRequest request,
      @CookieValue(name = "awap_refresh_token", required = false) String refreshToken,
      @CookieValue(name = "awap_access_token", required = false) String accessToken,
      HttpServletResponse response) {
    String token =
        refreshToken != null ? refreshToken : (request != null ? request.refreshToken() : null);
    authService.logout(token);
    revokeAccessToken(accessToken);
    clearTokenCookies(response);
    return ResponseEntity.ok(new MessageResponse("Logged out."));
  }

  private void revokeAccessToken(String accessToken) {
    if (jwtService == null || jwtDenylist == null || accessToken == null || accessToken.isBlank()) {
      return;
    }
    try {
      io.jsonwebtoken.Claims claims = jwtService.parse(accessToken);
      jwtDenylist.deny(claims.getId(), claims.getExpiration().toInstant());
    } catch (RuntimeException ignored) {
      // An expired or malformed token has nothing useful to revoke.
    }
  }

  @GetMapping("/me")
  public ResponseEntity<UserResponse> me() {
    UUID userId = currentUserId();
    User user = authService.me(userId);
    return ResponseEntity.ok(
        new UserResponse(
            user.getId(),
            user.getTenantId(),
            user.getEmail(),
            user.getFullName(),
            user.getRole().name()));
  }

  @GetMapping("/tenants")
  public ResponseEntity<List<TenantMembershipResponse>> tenants() {
    User user = authService.me(currentUserId());
    return ResponseEntity.ok(
        List.of(new TenantMembershipResponse(user.getTenantId(), user.getRole().name())));
  }

  /**
   * Forces a CSRF token to be generated so {@link org.springframework.security.web.csrf
   * .CookieCsrfTokenRepository} writes the readable XSRF-TOKEN cookie before the SPA's first
   * state-changing request. A plain GET otherwise never triggers token generation.
   */
  @GetMapping("/csrf")
  public ResponseEntity<Map<String, String>> csrf(CsrfToken csrfToken) {
    return ResponseEntity.ok(Map.of("token", csrfToken.getToken()));
  }

  private void writeTokenCookies(HttpServletResponse response, TokenPair pair) {
    COOKIE_PATHS.forEach(
        (name, path) ->
            response.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie.from(name, valueOf(name, pair))
                    .httpOnly(!isSessionCookie(name))
                    .secure(cookieSecure)
                    .sameSite(cookieSameSite)
                    .path(path)
                    .maxAge(maxAgeOf(name, pair))
                    .build()
                    .toString()));
  }

  private void clearTokenCookies(HttpServletResponse response) {
    COOKIE_PATHS.forEach(
        (name, path) ->
            response.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie.from(name, "")
                    .httpOnly(!isSessionCookie(name))
                    .secure(cookieSecure)
                    .sameSite(cookieSameSite)
                    .path(path)
                    .maxAge(0)
                    .build()
                    .toString()));
  }

  private static boolean isSessionCookie(String name) {
    return "awap_session".equals(name);
  }

  private static String valueOf(String name, TokenPair pair) {
    return switch (name) {
      case "awap_access_token" -> pair.accessToken();
      case "awap_refresh_token" -> pair.refreshToken();
      default -> "1";
    };
  }

  private static Duration maxAgeOf(String name, TokenPair pair) {
    return "awap_access_token".equals(name)
        ? Duration.ofSeconds(pair.expiresIn())
        : Duration.ofDays(7);
  }

  private UUID currentUserId() {
    return TenantContext.current()
        .map(TenantContext.Context::userId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }
}
