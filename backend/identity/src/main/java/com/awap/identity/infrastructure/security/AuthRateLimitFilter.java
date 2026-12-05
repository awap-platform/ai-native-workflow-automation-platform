package com.awap.identity.infrastructure.security;

import com.awap.common.resilience.FailureMode;
import com.awap.common.resilience.LocalLimiter;
import com.awap.common.resilience.RedisLimiter;
import com.awap.common.resilience.SlidingWindowLimiter;
import com.awap.common.resilience.SlidingWindowLimiter.Decision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rate limits auth endpoints (login/register/refresh) per client IP: 10 requests per 60s window.
 *
 * <p>When {@code awap.auth-rate-limit.redis} is enabled the counter lives in Redis behind the
 * shared atomic {@code INCR + EXPIRE} kernel, so brute-force protection is correct across multiple
 * backend replicas. When Redis is unreachable the filter fails <b>closed</b> (503) for auth
 * endpoints rather than silently allowing brute-force attempts; this trade-off is documented in
 * {@code docs/operations-runbook.md}. When Redis is disabled it falls back to the in-memory {@link
 * LocalLimiter} for local development.
 *
 * <p>Since issue #421 the accounting and the fail-open/fail-closed decision live in {@code
 * com.awap.common.resilience}, so this filter and {@link GeneralRateLimitFilter} run the same code
 * path with different budgets.
 */
@Component
public class AuthRateLimitFilter extends OncePerRequestFilter {

  static final int DEFAULT_LIMIT = 10;
  static final long WINDOW_SECONDS = 60;
  static final String KEY_PREFIX = "rl:auth:";

  private static final Duration WINDOW = Duration.ofSeconds(WINDOW_SECONDS);

  private final boolean enabled;
  private final int limit;
  private final boolean redisEnabled;
  private final SlidingWindowLimiter limiter;
  private final ClientIpResolver clientIpResolver;

  /**
   * The limit and the on/off switch are configurable because a synthetic multi-tenant load test
   * logs 1000 tenants in from one host, which the per-IP brute-force budget would otherwise
   * throttle to ~10 logins per minute (about 100 minutes for the seed alone). Deployed environments
   * keep the defaults; only the CI load-test Compose invocation sets {@code
   * AUTH_RATE_LIMIT_ENABLED=false}.
   */
  @org.springframework.beans.factory.annotation.Autowired
  public AuthRateLimitFilter(
      @Value("${awap.auth-rate-limit.enabled:true}") boolean enabled,
      @Value("${awap.auth-rate-limit.limit:10}") int limit,
      @Value("${awap.auth-rate-limit.redis:false}") boolean redisEnabled,
      ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      ClientIpResolver clientIpResolver) {
    this(
        enabled,
        limit,
        redisEnabled,
        redisTemplateProvider.getIfAvailable(),
        clientIpResolver,
        Clock.systemUTC());
  }

  public AuthRateLimitFilter(
      boolean enabled,
      int limit,
      boolean redisEnabled,
      ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
    this(enabled, limit, redisEnabled, redisTemplateProvider, ClientIpResolver.none());
  }

  AuthRateLimitFilter(
      boolean enabled,
      int limit,
      boolean redisEnabled,
      StringRedisTemplate redisTemplate,
      ClientIpResolver clientIpResolver,
      Clock clock) {
    this.enabled = enabled;
    this.limit = Math.max(1, limit);
    this.redisEnabled = redisEnabled;
    this.clientIpResolver = clientIpResolver;
    this.limiter = limiterFor(redisEnabled, redisTemplate, this.limit, clock);
  }

  private static SlidingWindowLimiter limiterFor(
      boolean redisEnabled, StringRedisTemplate redisTemplate, int limit, Clock clock) {
    if (redisEnabled && redisTemplate != null) {
      // Fail closed: an auth budget that cannot be checked must not become an open door.
      return new RedisLimiter(
          new RedisWindowCounter(redisTemplate), limit, WINDOW, FailureMode.FAIL_CLOSED);
    }
    if (redisEnabled) {
      // Redis was requested but no template is available: every request must answer 503.
      return new RedisLimiter(
          (key, window) -> {
            throw new IllegalStateException("Redis rate-limit store is not configured.");
          },
          limit,
          WINDOW,
          FailureMode.FAIL_CLOSED);
    }
    return new LocalLimiter(limit, WINDOW, clock);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    if (!enabled) {
      return true;
    }
    String path = request.getRequestURI();
    return !(HttpMethod.POST.matches(request.getMethod())
        && (path.endsWith("/auth/login")
            || path.endsWith("/auth/register")
            || path.endsWith("/auth/refresh")));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    String ip = clientIpResolver.rateLimitKey(request);

    Decision decision = limiter.acquire(KEY_PREFIX + ip);
    switch (decision) {
      case LIMITED -> reject(response);
      case UNAVAILABLE -> failClosed(response);
      case ALLOWED -> filterChain.doFilter(request, response);
    }
  }

  /** The limiter in use; exposed so the Redis/local parity test can assert the configuration. */
  SlidingWindowLimiter limiter() {
    return limiter;
  }

  boolean redisEnabled() {
    return redisEnabled;
  }

  int limit() {
    return limit;
  }

  private void reject(HttpServletResponse response) throws IOException {
    response.setStatus(429);
    response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            "{\"type\":\"about:blank\",\"title\":\"Too Many Requests\",\"status\":429,"
                + "\"detail\":\"Rate limit exceeded. Retry later.\"}");
  }

  private void failClosed(HttpServletResponse response) throws IOException {
    response.setStatus(503);
    response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            "{\"type\":\"about:blank\",\"title\":\"Service Unavailable\",\"status\":503,"
                + "\"detail\":\"Authentication is temporarily unavailable.\"}");
  }
}
