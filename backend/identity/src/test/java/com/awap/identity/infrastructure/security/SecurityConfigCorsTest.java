package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

/** Guards the browser-facing CORS allow-list used by the live Next.js frontend. */
class SecurityConfigCorsTest {

  @Test
  void preflightAllowsTenantAndCsrfHeadersFromTheFrontendOrigin() {
    @SuppressWarnings("unchecked")
    ObjectProvider<GeneralRateLimitFilter> rateLimitFilters = mock(ObjectProvider.class);
    SecurityConfig config =
        new SecurityConfig(
            mock(JwtAuthenticationFilter.class),
            mock(AuthRateLimitFilter.class),
            mock(IdempotencyFilter.class),
            rateLimitFilters,
            false);

    CorsConfigurationSource source = config.corsConfigurationSource("http://localhost:3000");
    MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/v1/tasks");
    request.addHeader(HttpHeaders.ORIGIN, "http://localhost:3000");

    CorsConfiguration cors = source.getCorsConfiguration(request);

    assertThat(cors).isNotNull();
    assertThat(cors.getAllowedHeaders())
        .contains(
            "Authorization", "Content-Type", "Idempotency-Key", "X-Tenant-Id", "X-XSRF-TOKEN");
    assertThat(cors.checkOrigin("http://localhost:3000")).isEqualTo("http://localhost:3000");
  }

  /**
   * Issue 537: a cross-origin SPA can only read a response header that CORS explicitly exposes. The
   * error state renders `X-Correlation-Id` and a 429 renders `Retry-After`; without these entries
   * the browser drops both and the user has nothing to quote to support.
   */
  @Test
  void theResponseExposesOnlyTheCorrelationAndRetryAfterHeaders() {
    @SuppressWarnings("unchecked")
    ObjectProvider<GeneralRateLimitFilter> rateLimitFilters = mock(ObjectProvider.class);
    SecurityConfig config =
        new SecurityConfig(
            mock(JwtAuthenticationFilter.class),
            mock(AuthRateLimitFilter.class),
            mock(IdempotencyFilter.class),
            rateLimitFilters,
            false);

    CorsConfigurationSource source = config.corsConfigurationSource("http://localhost:3000");
    CorsConfiguration cors =
        source.getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/tasks"));

    assertThat(cors).isNotNull();
    assertThat(cors.getExposedHeaders())
        .containsExactlyInAnyOrder("X-Correlation-Id", "Retry-After");
  }

  /**
   * Issue 623: the stub IdP posts the SAML assertion and redirects the OIDC callback from its own
   * origin. Those two endpoints are browser navigations, not SPA calls, so the CORS filter must
   * leave them alone while every other path keeps the allowlist.
   */
  @Test
  void ssoBrowserCallbacksSkipCorsValidationWhileOtherPathsKeepTheAllowlist() {
    @SuppressWarnings("unchecked")
    ObjectProvider<GeneralRateLimitFilter> rateLimitFilters = mock(ObjectProvider.class);
    SecurityConfig config =
        new SecurityConfig(
            mock(JwtAuthenticationFilter.class),
            mock(AuthRateLimitFilter.class),
            mock(IdempotencyFilter.class),
            rateLimitFilters,
            false);
    CorsConfigurationSource source = config.corsConfigurationSource("http://localhost:3000");

    MockHttpServletRequest acs = new MockHttpServletRequest("POST", "/api/v1/auth/sso/saml/acs");
    acs.addHeader(HttpHeaders.ORIGIN, "http://stub-idp:9095");
    MockHttpServletRequest callback =
        new MockHttpServletRequest("GET", "/api/v1/auth/sso/oidc/callback");
    callback.addHeader(HttpHeaders.ORIGIN, "http://stub-idp:9095");
    assertThat(source.getCorsConfiguration(acs)).isNull();
    assertThat(source.getCorsConfiguration(callback)).isNull();

    MockHttpServletRequest api = new MockHttpServletRequest("POST", "/api/v1/tasks");
    api.addHeader(HttpHeaders.ORIGIN, "http://stub-idp:9095");
    CorsConfiguration cors = source.getCorsConfiguration(api);
    assertThat(cors).isNotNull();
    assertThat(cors.checkOrigin("http://stub-idp:9095")).isNull();
  }

  @Test
  void csrfRequestHandlerAcceptsTheRawCookieTokenSentByTheSpa() {
    CsrfTokenRequestHandler handler = SecurityConfig.csrfTokenRequestHandler();
    CsrfToken token = new DefaultCsrfToken("X-XSRF-TOKEN", "_csrf", "raw-token");
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/tasks");
    request.addHeader("X-XSRF-TOKEN", "raw-token");

    assertThat(handler.resolveCsrfTokenValue(request, token)).isEqualTo("raw-token");
  }
}
