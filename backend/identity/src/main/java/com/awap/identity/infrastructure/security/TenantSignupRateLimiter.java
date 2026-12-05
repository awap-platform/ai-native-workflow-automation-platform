package com.awap.identity.infrastructure.security;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.common.api.RateLimitedException;
import com.awap.common.resilience.FailureMode;
import com.awap.common.resilience.LocalLimiter;
import com.awap.common.resilience.RedisLimiter;
import com.awap.common.resilience.SlidingWindowLimiter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Budgets for the public signup endpoint (issue #424).
 *
 * <p>Three independent budgets, each with its own key prefix so a scripted flood of {@code POST
 * /api/v1/tenants} cannot drain the login budget:
 *
 * <ul>
 *   <li>per client IP: 3 per hour, with a 5 per 10 minutes burst window;
 *   <li>per normalised e-mail: 1 per 24 hours so one person cannot farm tenants;
 *   <li>per resend: 1 per minute.
 * </ul>
 *
 * <p>Fail-closed: when Redis is configured but unavailable the endpoint answers {@code 503} instead
 * of turning into an open door (the same rule the auth filter follows).
 */
@Component
public class TenantSignupRateLimiter {

  static final String IP_PREFIX = "rl:signup:ip:";
  static final String BURST_PREFIX = "rl:signup:burst:";
  static final String EMAIL_PREFIX = "rl:signup:email:";
  static final String RESEND_PREFIX = "rl:signup:resend:";

  private static final Duration HOUR = Duration.ofHours(1);
  private static final Duration BURST_WINDOW = Duration.ofMinutes(10);
  private static final Duration DAY = Duration.ofDays(1);
  private static final Duration RESEND_WINDOW = Duration.ofSeconds(60);

  private final boolean enabled;
  private final SlidingWindowLimiter ipLimiter;
  private final SlidingWindowLimiter burstLimiter;
  private final SlidingWindowLimiter emailLimiter;
  private final SlidingWindowLimiter resendLimiter;

  @Autowired
  public TenantSignupRateLimiter(
      @Value("${awap.tenant-signup.rate-limit.enabled:true}") boolean enabled,
      @Value("${awap.tenant-signup.rate-limit.ip-per-hour:3}") int ipPerHour,
      @Value("${awap.tenant-signup.rate-limit.ip-burst:5}") int ipBurst,
      @Value("${awap.tenant-signup.rate-limit.redis:false}") boolean redisEnabled,
      org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> redisProvider) {
    this(
        enabled,
        build(ipPerHour, HOUR, redisEnabled, redisProvider.getIfAvailable()),
        build(ipBurst, BURST_WINDOW, redisEnabled, redisProvider.getIfAvailable()),
        build(1, DAY, redisEnabled, redisProvider.getIfAvailable()),
        build(1, RESEND_WINDOW, redisEnabled, redisProvider.getIfAvailable()));
  }

  TenantSignupRateLimiter(
      boolean enabled,
      SlidingWindowLimiter ipLimiter,
      SlidingWindowLimiter burstLimiter,
      SlidingWindowLimiter emailLimiter,
      SlidingWindowLimiter resendLimiter) {
    this.enabled = enabled;
    this.ipLimiter = ipLimiter;
    this.burstLimiter = burstLimiter;
    this.emailLimiter = emailLimiter;
    this.resendLimiter = resendLimiter;
  }

  private static SlidingWindowLimiter build(
      int limit, Duration window, boolean redisEnabled, StringRedisTemplate redisTemplate) {
    if (redisEnabled && redisTemplate != null) {
      return new RedisLimiter(
          new RedisWindowCounter(redisTemplate), limit, window, FailureMode.FAIL_CLOSED);
    }
    if (redisEnabled) {
      return new RedisLimiter(
          (key, scope) -> {
            throw new IllegalStateException("Redis rate-limit store is not configured.");
          },
          limit,
          window,
          FailureMode.FAIL_CLOSED);
    }
    return new LocalLimiter(limit, window, Clock.systemUTC());
  }

  public void checkIp(String ip) {
    acquire(ipLimiter, IP_PREFIX + ip, HOUR.toSeconds());
    acquire(burstLimiter, BURST_PREFIX + ip, BURST_WINDOW.toSeconds());
  }

  public void checkEmail(String normalisedEmail) {
    acquire(emailLimiter, EMAIL_PREFIX + normalisedEmail, DAY.toSeconds());
  }

  public void checkResend(String normalisedEmail) {
    acquire(resendLimiter, RESEND_PREFIX + normalisedEmail, RESEND_WINDOW.toSeconds());
  }

  private void acquire(SlidingWindowLimiter limiter, String key, long windowSeconds) {
    if (!enabled) {
      return;
    }
    switch (limiter.acquire(key)) {
      case LIMITED ->
          throw new RateLimitedException(
              ErrorCode.TENANT_SIGNUP_RATE_LIMITED,
              "Too many signup attempts. Retry later.",
              windowSeconds);
      case UNAVAILABLE ->
          throw new AwapException(
              ErrorCode.GENERIC_INTERNAL_ERROR,
              HttpStatus.SERVICE_UNAVAILABLE,
              "Signup is temporarily unavailable.");
      case ALLOWED -> {
        // Budget available.
      }
    }
  }
}
