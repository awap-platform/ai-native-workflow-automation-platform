package com.awap.common.resilience;

import java.time.Duration;

/**
 * Atomic fixed-window counter port behind {@link RedisLimiter} (issue #421).
 *
 * <p>The port exists so the shared kernel stays JDK-only (see {@code ResilienceArchitectureTest}):
 * {@code common.resilience} must not depend on Spring Data Redis or Caffeine. The Redis adapter in
 * the identity module implements this port with the canonical Lua script published by {@link
 * RedisLimiter}, so the {@code INCR + EXPIRE} body exists exactly once in the code base.
 */
@FunctionalInterface
public interface WindowCounter {

  /**
   * Increments the counter for {@code key} and returns the new value.
   *
   * <p>Implementations must set the window expiry when the counter is created and must be atomic
   * across replicas.
   *
   * @param key counter key, already namespaced by the caller
   * @param window window length applied when the counter is created
   * @return the counter value after the increment
   */
  long incrementAndGet(String key, Duration window);
}
