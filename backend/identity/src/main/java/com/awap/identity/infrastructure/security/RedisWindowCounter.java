package com.awap.identity.infrastructure.security;

import com.awap.common.resilience.RedisLimiter;
import com.awap.common.resilience.WindowCounter;
import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Redis adapter for the shared {@link WindowCounter} port (issue #421).
 *
 * <p>The {@code INCR + EXPIRE} script body is <b>not</b> defined here: it is published once by
 * {@link RedisLimiter#INCREMENT_SCRIPT} so the two former servlet filters and this adapter cannot
 * drift apart. The counter is atomic across replicas, and the expiry is only set when the key is
 * created, so a burst inside one window cannot extend it.
 *
 * <p>A missing script result is treated as {@code 0}: a {@code null} reply means the key was not
 * readable and the request is allowed, which is what both filters did before the extraction.
 */
public class RedisWindowCounter implements WindowCounter {

  private final StringRedisTemplate redisTemplate;
  private final DefaultRedisScript<Long> script =
      new DefaultRedisScript<>(RedisLimiter.INCREMENT_SCRIPT, Long.class);

  public RedisWindowCounter(StringRedisTemplate redisTemplate) {
    if (redisTemplate == null) {
      throw new IllegalArgumentException("redisTemplate is required.");
    }
    this.redisTemplate = redisTemplate;
  }

  @Override
  public long incrementAndGet(String key, Duration window) {
    Long current = redisTemplate.execute(script, List.of(key), String.valueOf(window.getSeconds()));
    return current == null ? 0L : current;
  }
}
