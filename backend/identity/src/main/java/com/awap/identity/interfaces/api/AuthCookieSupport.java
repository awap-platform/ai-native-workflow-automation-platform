package com.awap.identity.interfaces.api;

import com.awap.identity.application.TokenPair;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

/** Writes and clears the session cookies shared by password and SSO sign-in. */
final class AuthCookieSupport {

  /** Single source of truth for cookie names and paths used by write and clear. */
  private static final Map<String, String> COOKIE_PATHS;

  static {
    Map<String, String> paths = new LinkedHashMap<>();
    paths.put("awap_access_token", "/");
    paths.put("awap_refresh_token", "/api/v1/auth");
    paths.put("awap_session", "/");
    COOKIE_PATHS = Collections.unmodifiableMap(paths);
  }

  private AuthCookieSupport() {}

  static void writeTokenCookies(
      HttpServletResponse response, TokenPair pair, boolean secure, String sameSite) {
    COOKIE_PATHS.forEach(
        (name, path) ->
            response.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie.from(name, valueOf(name, pair))
                    .httpOnly(!isSessionCookie(name))
                    .secure(secure)
                    .sameSite(sameSite)
                    .path(path)
                    .maxAge(maxAgeOf(name, pair))
                    .build()
                    .toString()));
  }

  static void clearTokenCookies(HttpServletResponse response, boolean secure, String sameSite) {
    COOKIE_PATHS.forEach(
        (name, path) ->
            response.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie.from(name, "")
                    .httpOnly(!isSessionCookie(name))
                    .secure(secure)
                    .sameSite(sameSite)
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
}
