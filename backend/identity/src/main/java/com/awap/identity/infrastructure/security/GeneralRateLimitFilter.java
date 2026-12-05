package com.awap.identity.infrastructure.security;

import com.awap.common.resilience.FailureMode;
import com.awap.common.resilience.RedisLimiter;
import com.awap.common.resilience.SlidingWindowLimiter;
import com.awap.common.resilience.SlidingWindowLimiter.Decision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * General API rate limit (300 requests/min per client IP) backed by Redis.
 *
 * <p>Since issue #421 the accounting runs through the shared {@code SlidingWindowLimiter} kernel:
 * the same {@code INCR + EXPIRE} body as the auth filter, one key namespace ({@code rl:}, unchanged
 * so a rolling deploy keeps counting), one place where the failure behaviour is stated. The limit
 * is an availability budget, so an unreachable store fails <b>closed</b> with 503 instead of
 * silently dropping the budget for every client; before the extraction an unreachable store
 * surfaced as a 500 from an uncaught Redis exception.
 */
@Component
@ConditionalOnProperty(name = "awap.rate-limit.enabled", havingValue = "true")
public class GeneralRateLimitFilter extends OncePerRequestFilter {

  private static final long LIMIT = 300;
  private static final long WINDOW_SECONDS = 60;
  private static final Duration WINDOW = Duration.ofSeconds(WINDOW_SECONDS);
  private static final String KEY_PREFIX = "rl:";

  private final SlidingWindowLimiter limiter;
  private final ClientIpResolver clientIpResolver;

  @org.springframework.beans.factory.annotation.Autowired
  public GeneralRateLimitFilter(
      StringRedisTemplate redisTemplate, ClientIpResolver clientIpResolver) {
    this(
        new RedisLimiter(
            new RedisWindowCounter(redisTemplate), LIMIT, WINDOW, FailureMode.FAIL_CLOSED),
        clientIpResolver);
  }

  public GeneralRateLimitFilter(StringRedisTemplate redisTemplate) {
    this(redisTemplate, ClientIpResolver.none());
  }

  GeneralRateLimitFilter(SlidingWindowLimiter limiter, ClientIpResolver clientIpResolver) {
    this.limiter = limiter;
    this.clientIpResolver = clientIpResolver;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    String key = KEY_PREFIX + clientIpResolver.rateLimitKey(request);
    Decision decision = limiter.acquire(key);
    switch (decision) {
      case LIMITED -> reject(response);
      case UNAVAILABLE -> unavailable(response);
      case ALLOWED -> filterChain.doFilter(request, response);
    }
  }

  /** The limiter in use; exposed so the Redis/local parity test can assert the configuration. */
  SlidingWindowLimiter limiter() {
    return limiter;
  }

  private void reject(HttpServletResponse response) throws IOException {
    response.setStatus(429);
    response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            "{\"title\":\"Too Many Requests\",\"status\":429,"
                + "\"detail\":\"Rate limit exceeded. Retry later.\"}");
  }

  private void unavailable(HttpServletResponse response) throws IOException {
    response.setStatus(503);
    response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            "{\"title\":\"Service Unavailable\",\"status\":503,"
                + "\"detail\":\"Rate limiting is temporarily unavailable.\"}");
  }
}
