package com.awap.identity.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/** Stateless JWT security configuration with a tenant on-boarding entry point. */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

  private final JwtAuthenticationFilter jwtAuthenticationFilter;
  private final AuthRateLimitFilter authRateLimitFilter;
  private final IdempotencyFilter idempotencyFilter;
  private final ObjectProvider<GeneralRateLimitFilter> generalRateLimitFilterProvider;
  private final boolean publicMetrics;

  public SecurityConfig(
      JwtAuthenticationFilter jwtAuthenticationFilter,
      AuthRateLimitFilter authRateLimitFilter,
      IdempotencyFilter idempotencyFilter,
      ObjectProvider<GeneralRateLimitFilter> generalRateLimitFilterProvider,
      @Value("${awap.metrics.public:false}") boolean publicMetrics) {
    this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    this.authRateLimitFilter = authRateLimitFilter;
    this.idempotencyFilter = idempotencyFilter;
    this.generalRateLimitFilterProvider = generalRateLimitFilterProvider;
    this.publicMetrics = publicMetrics;
  }

  /**
   * Writes Argon2id, reads the legacy BCrypt hashes and reports them as upgradable (issue #422).
   */
  @Bean
  public PasswordEncoder passwordEncoder() {
    return new MigratingPasswordEncoder();
  }

  /** Disables the auto-configured in-memory basic-auth user. */
  @Bean
  public UserDetailsService userDetailsService() {
    return username -> {
      throw new UsernameNotFoundException("Basic auth is disabled");
    };
  }

  @Bean
  public ProblemDetailsAuthenticationEntryPoint problemDetailsAuthenticationEntryPoint(
      ObjectMapper objectMapper) {
    return new ProblemDetailsAuthenticationEntryPoint(objectMapper);
  }

  @Bean
  public ProblemDetailsAccessDeniedHandler problemDetailsAccessDeniedHandler(
      ObjectMapper objectMapper) {
    return new ProblemDetailsAccessDeniedHandler(objectMapper);
  }

  @Bean
  public SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      ProblemDetailsAuthenticationEntryPoint authenticationEntryPoint,
      ProblemDetailsAccessDeniedHandler accessDeniedHandler)
      throws Exception {
    http.csrf(
            csrf ->
                csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                    // The SPA reads the raw XSRF-TOKEN cookie and echoes it in X-XSRF-TOKEN.
                    // Spring Security 7 defaults to the XOR handler, which expects a masked
                    // value and would reject the raw token during a live UI request.
                    .csrfTokenRequestHandler(csrfTokenRequestHandler())
                    // Issue #403: refresh is cookie-authenticated and state changing, so it must
                    // carry X-XSRF-TOKEN. The readable CSRF cookie is independent of the access
                    // token lifetime, which is what keeps silent refresh working after expiry.
                    .ignoringRequestMatchers(
                        "/api/v1/auth/login",
                        "/api/v1/tenants",
                        "/api/v1/tenants/signup/resend",
                        "/api/v1/tenant-invitations/*/accept",
                        "/api/v1/auth/sso/saml/acs",
                        "/internal/tools/**"))
        .cors(Customizer.withDefaults())
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            eh ->
                eh.authenticationEntryPoint(authenticationEntryPoint)
                    .accessDeniedHandler(accessDeniedHandler))
        .authorizeHttpRequests(
            auth -> {
              auth.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info")
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/refresh")
                  .permitAll()
                  // Phase 3 SSO: provider discovery, IdP redirect start and the two callbacks are
                  // used before a local session exists; state/nonce/PKCE or the signed assertion
                  // authenticates the callback itself.
                  .requestMatchers(HttpMethod.GET, "/api/v1/auth/sso/*/providers")
                  .permitAll()
                  .requestMatchers(HttpMethod.GET, "/api/v1/auth/sso/*/providers/*/start")
                  .permitAll()
                  .requestMatchers(HttpMethod.GET, "/api/v1/auth/sso/oidc/callback")
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, "/api/v1/auth/sso/saml/acs")
                  .permitAll()
                  // Issue #422: the UI renders the policy from this document, so it is public.
                  .requestMatchers(HttpMethod.GET, "/api/v1/auth/password-policy")
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, "/api/v1/tenants")
                  .permitAll()
                  // Issue 529: the verification link and its resend are used by a person who has no
                  // session yet. Without these two rules the link in the e-mail answers 401 and the
                  // workspace can never be activated from the browser.
                  .requestMatchers(HttpMethod.GET, "/api/v1/tenants/signup/verify")
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, "/api/v1/tenants/signup/resend")
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, "/api/v1/tenant-invitations/*/accept")
                  .permitAll()
                  // Internal AI tools authenticate with the service token in the controller,
                  // not with a browser JWT. CSRF is also disabled for this machine-to-machine path.
                  .requestMatchers("/internal/tools/**")
                  .permitAll();
              // Prometheus cannot present a user token. The endpoint is public only when the
              // operator enables awap.metrics.public (local full stack / in-cluster scrape).
              // Otherwise even an authenticated user JWT is denied (issue #409): metrics are a
              // machine surface, never a user-permission surface.
              if (publicMetrics) {
                auth.requestMatchers("/actuator/prometheus").permitAll();
              } else {
                auth.requestMatchers("/actuator/prometheus").denyAll();
              }
              auth.anyRequest().authenticated();
            })
        .addFilterBefore(authRateLimitFilter, UsernamePasswordAuthenticationFilter.class)
        .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
        .addFilterAfter(idempotencyFilter, UsernamePasswordAuthenticationFilter.class);
    generalRateLimitFilterProvider.ifAvailable(
        filter -> http.addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class));
    return http.build();
  }

  /** Resolves the raw token written by CookieCsrfTokenRepository for the browser client. */
  static CsrfTokenRequestHandler csrfTokenRequestHandler() {
    return new CsrfTokenRequestAttributeHandler();
  }

  /** CORS allowlist for the frontend origin(s). */
  @Bean
  public CorsConfigurationSource corsConfigurationSource(
      @Value("${awap.security.cors-allowed-origins:http://localhost:3000,http://127.0.0.1:3000}")
          String allowedOrigins) {
    CorsConfiguration configuration = new CorsConfiguration();
    configuration.setAllowedOrigins(Arrays.asList(allowedOrigins.split(",")));
    configuration.setAllowedMethods(
        Arrays.asList("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
    // X-Tenant-Id and X-XSRF-TOKEN are sent by the browser client on every tenant-scoped call and
    // on state-changing calls respectively. Without them in the preflight allow-list the live stack
    // rejects the actual request before Spring Security can read the tenant or CSRF token.
    configuration.setAllowedHeaders(
        Arrays.asList(
            "Authorization",
            "Content-Type",
            "Idempotency-Key",
            "X-Tenant-Id",
            "X-XSRF-TOKEN",
            "X-Correlation-Id"));
    // Issue 537: a cross-origin SPA can only read a response header that is explicitly exposed.
    // Without these two the error state loses the correlation ID a user quotes to support, and the
    // client never sees the Retry-After of a 429. Expose only these two, never the whole response.
    configuration.setExposedHeaders(Arrays.asList("X-Correlation-Id", "Retry-After"));
    configuration.setAllowCredentials(true);
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", configuration);
    // The SAML ACS and OIDC callback are top-level browser navigations from the identity provider
    // origin: a SAML POST binding form submits from the IdP page and OIDC redirects back from it.
    // CORS does not govern those navigations, so the filter must not reject them as an invalid
    // CORS request; the one-time state and the assertion signature guard both endpoints.
    return request -> {
      String path = request.getRequestURI();
      if (path != null
          && (path.endsWith("/api/v1/auth/sso/saml/acs")
              || path.endsWith("/api/v1/auth/sso/oidc/callback"))) {
        return null;
      }
      return source.getCorsConfiguration(request);
    };
  }
}
