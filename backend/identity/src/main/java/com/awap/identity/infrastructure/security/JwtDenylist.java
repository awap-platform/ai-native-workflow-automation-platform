package com.awap.identity.infrastructure.security;

import com.awap.identity.application.AccessTokenRevocation;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Revoked access-token {@code jti} values (issue #405). A Caffeine cache fronts Redis so a revoked
 * token is rejected immediately on the node that performed the logout; the Redis entry carries the
 * token's remaining lifetime so the denylist cannot grow without bound.
 */
@Component
public class JwtDenylist implements AccessTokenRevocation {

  private static final Logger log = LoggerFactory.getLogger(JwtDenylist.class);
  static final String KEY_PREFIX = "jwt:deny:";

  private final StringRedisTemplate redisTemplate;
  private final Cache<String, Instant> local =
      Caffeine.newBuilder().maximumSize(50_000).expireAfterWrite(Duration.ofDays(1)).build();

  public JwtDenylist(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
    this(redisTemplateProvider, true);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public JwtDenylist(
      ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      @org.springframework.beans.factory.annotation.Value(
              "${awap.security.jwt.denylist-redis:true}")
          boolean redisEnabled) {
    this.redisTemplate = redisEnabled ? redisTemplateProvider.getIfAvailable() : null;
  }

  @Override
  public void deny(String jti, Instant expiresAt) {
    if (jti == null || jti.isBlank() || expiresAt == null) {
      return;
    }
    local.put(jti, expiresAt);
    if (redisTemplate == null) {
      return;
    }
    Duration ttl = Duration.between(Instant.now(), expiresAt);
    if (ttl.isNegative() || ttl.isZero()) {
      return;
    }
    try {
      redisTemplate.opsForValue().set(KEY_PREFIX + jti, "1", ttl);
    } catch (RuntimeException ex) {
      log.warn("Could not persist the JWT denylist entry: {}", ex.getMessage());
    }
  }

  /** Outcome of a denylist lookup. The filter uses it to tag the denial metric. */
  public enum Lookup {
    ALLOWED,
    DENIED,
    UNAVAILABLE
  }

  /**
   * Fail-closed: a Redis outage reports {@link Lookup#UNAVAILABLE}, and {@link #isDenied(String)}
   * treats it as denied rather than silently allowing the token.
   */
  public Lookup check(String jti) {
    if (jti == null || jti.isBlank()) {
      return Lookup.ALLOWED;
    }
    Instant localExpiry = local.getIfPresent(jti);
    if (localExpiry != null) {
      if (localExpiry.isAfter(Instant.now())) {
        return Lookup.DENIED;
      }
      local.invalidate(jti);
    }
    if (redisTemplate == null) {
      return Lookup.ALLOWED;
    }
    try {
      return Boolean.TRUE.equals(redisTemplate.hasKey(KEY_PREFIX + jti))
          ? Lookup.DENIED
          : Lookup.ALLOWED;
    } catch (RuntimeException ex) {
      log.warn("JWT denylist lookup failed; denying the token: {}", ex.getMessage());
      return Lookup.UNAVAILABLE;
    }
  }

  public boolean isDenied(String jti) {
    return check(jti) != Lookup.ALLOWED;
  }

  /** Test/diagnostic helper. */
  public Optional<Instant> localExpiry(String jti) {
    return Optional.ofNullable(local.getIfPresent(jti));
  }
}
