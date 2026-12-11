package com.awap.identity.infrastructure;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Remembers the refresh token issued inside the rotation grace window (issue 532).
 *
 * <p>Only SHA-256 hashes of refresh tokens are stored, so the previous value cannot be recovered from
 * the database. A client that fans out two refresh calls therefore receives two different tokens for
 * the same session, which a mobile SDK or a retry loop has to reconcile. This cache keeps the raw
 * value for the length of the grace window — the only period in which the reuse is treated as a
 * concurrent refresh rather than an attack — so the second call can answer with the identical token.
 *
 * <p>The value is a credential: it is never logged, it lives for the grace window only, and the key
 * is namespaced by family. Redis is shared across replicas; when it is disabled or unavailable the
 * in-process entry carries the window, which is the documented single-instance degradation.
 */
@Component
public class RefreshIdempotencyCache {

  private static final Logger log = LoggerFactory.getLogger(RefreshIdempotencyCache.class);

  /** Key namespace; one entry per token family, never one per user. */
  static final String KEY_PREFIX = "auth:refresh-idem:";

  private final StringRedisTemplate redisTemplate;
  private final Cache<String, String> local;
  private final Duration window;

  @org.springframework.beans.factory.annotation.Autowired
  public RefreshIdempotencyCache(
      ObjectProvider<StringRedisTemplate> redisTemplateProvider,
      @Value("${awap.auth.refresh-grace-seconds:10}") long graceSeconds) {
    this(
        redisTemplateProvider.getIfAvailable(),
        Duration.ofSeconds(Math.max(0L, graceSeconds)));
  }

  RefreshIdempotencyCache(StringRedisTemplate redisTemplate, Duration window) {
    this.redisTemplate = redisTemplate;
    this.window = window;
    // A zero window disables the cache entirely: a caller that asks for no grace gets no replay.
    this.local =
        window.isZero()
            ? null
            : Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(window).build();
  }

  /** A cache that remembers nothing, used where no grace window is configured (tests, window 0). */
  public static RefreshIdempotencyCache disabled() {
    return new RefreshIdempotencyCache(null, Duration.ZERO);
  }

  /** Stores the raw refresh token for {@code familyId}; the first value in the window wins. */
  public void remember(UUID familyId, String rawToken) {
    if (familyId == null || rawToken == null || rawToken.isBlank() || local == null) {
      return;
    }
    String key = familyId.toString();
    if (local.getIfPresent(key) == null) {
      local.put(key, rawToken);
    }
    if (redisTemplate == null) {
      return;
    }
    try {
      // SET NX: a concurrent rotation that got there first keeps its token, so both callers converge
      // on one value instead of racing to overwrite each other.
      redisTemplate.opsForValue().setIfAbsent(KEY_PREFIX + key, rawToken, window);
    } catch (RuntimeException ex) {
      // A cache outage must never fail a legitimate refresh; the in-process entry still answers.
      log.debug("Could not persist the refresh idempotency entry: {}", ex.getMessage());
    }
  }

  /** The token issued inside the window for this family, if the window is still open. */
  public Optional<String> recall(UUID familyId) {
    if (familyId == null || local == null) {
      return Optional.empty();
    }
    String key = familyId.toString();
    String cached = local.getIfPresent(key);
    if (cached != null) {
      return Optional.of(cached);
    }
    if (redisTemplate == null) {
      return Optional.empty();
    }
    try {
      return Optional.ofNullable(redisTemplate.opsForValue().get(KEY_PREFIX + key))
          .filter(value -> !value.isBlank());
    } catch (RuntimeException ex) {
      log.debug("Could not read the refresh idempotency entry: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  /** The configured window, exposed so the caller can report it in the metric description. */
  public Duration window() {
    return window;
  }
}
