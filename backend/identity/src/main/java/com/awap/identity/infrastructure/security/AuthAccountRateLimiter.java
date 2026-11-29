package com.awap.identity.infrastructure.security;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Account-scoped login budget (issue #404). A distributed botnet can rotate IPs, so the per-IP
 * filter alone is not enough; this counter is keyed by {@code tenantSlug|email} and is shared
 * across replicas when Redis is enabled.
 */
@Component
public class AuthAccountRateLimiter {

  static final String KEY_PREFIX = "rl:auth:acct:";
  private static final String SCRIPT =
      "local current = redis.call('INCR', KEYS[1]) "
          + "if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end "
          + "return current";

  private final boolean enabled;
  private final int limit;
  private final long windowSeconds;
  private final boolean redisEnabled;
  private final StringRedisTemplate redisTemplate;
  private final DefaultRedisScript<Long> script = new DefaultRedisScript<>(SCRIPT, Long.class);
  private final Cache<String, AtomicInteger> local;

  @Autowired
  public AuthAccountRateLimiter(
      @Value("${awap.auth-rate-limit.enabled:true}") boolean enabled,
      @Value("${awap.auth-rate-limit.account-limit:20}") int limit,
      @Value("${awap.auth-rate-limit.account-window-seconds:900}") long windowSeconds,
      org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      @Value("${awap.auth-rate-limit.redis:false}") boolean redisEnabled) {
    this(enabled, limit, windowSeconds, redisTemplateProvider.getIfAvailable(), redisEnabled);
  }

  AuthAccountRateLimiter(
      boolean enabled,
      int limit,
      long windowSeconds,
      StringRedisTemplate redisTemplate,
      boolean redisEnabled) {
    this.enabled = enabled;
    this.limit = Math.max(1, limit);
    this.windowSeconds = Math.max(1, windowSeconds);
    this.redisEnabled = redisEnabled;
    this.redisTemplate = redisTemplate;
    this.local =
        Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(this.windowSeconds))
            .maximumSize(20_000)
            .build();
  }

  public static AuthAccountRateLimiter disabled() {
    return new AuthAccountRateLimiter(false, 20, 900, (StringRedisTemplate) null, false);
  }

  public void check(String tenantSlug, String email) {
    if (!enabled) {
      return;
    }
    String key =
        KEY_PREFIX
            + (tenantSlug == null ? "" : tenantSlug.trim().toLowerCase(Locale.ROOT))
            + "|"
            + (email == null ? "" : email.trim().toLowerCase(Locale.ROOT));
    if (redisEnabled) {
      if (redisTemplate == null) {
        throw unavailable();
      }
      try {
        Long count =
            redisTemplate.execute(
                script, List.of(key), String.valueOf(limit), String.valueOf(windowSeconds));
        if (count != null && count > limit) {
          throw exceeded();
        }
        return;
      } catch (AwapException ex) {
        throw ex;
      } catch (Exception ex) {
        throw unavailable();
      }
    }
    AtomicInteger counter = local.get(key, ignored -> new AtomicInteger());
    if (counter.incrementAndGet() > limit) {
      throw exceeded();
    }
  }

  private static AwapException exceeded() {
    return new AwapException(
        ErrorCode.QUOTA_EXCEEDED,
        HttpStatus.TOO_MANY_REQUESTS,
        "Too many sign-in attempts for this account. Try again later.");
  }

  private static AwapException unavailable() {
    return new AwapException(
        ErrorCode.GENERIC_INTERNAL_ERROR,
        HttpStatus.SERVICE_UNAVAILABLE,
        "Authentication is temporarily unavailable.");
  }
}
