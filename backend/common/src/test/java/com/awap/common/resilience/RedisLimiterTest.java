package com.awap.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RedisLimiterTest {

  private static final Duration WINDOW = Duration.ofSeconds(60);

  @Test
  void allowsExactlyTheLimitAndRefusesTheNextRequest() {
    FakeCounter counter = new FakeCounter();
    RedisLimiter limiter = new RedisLimiter(counter, 3, WINDOW, FailureMode.FAIL_CLOSED);

    assertThat(limiter.acquire("rl:auth:1.2.3.4")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("rl:auth:1.2.3.4")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("rl:auth:1.2.3.4")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("rl:auth:1.2.3.4")).isEqualTo(SlidingWindowLimiter.Decision.LIMITED);
    assertThat(counter.increments).hasValue(4);
  }

  @Test
  void keepsKeysIndependent() {
    RedisLimiter limiter = new RedisLimiter(new FakeCounter(), 1, WINDOW, FailureMode.FAIL_CLOSED);

    assertThat(limiter.acquire("a")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("b")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("a")).isEqualTo(SlidingWindowLimiter.Decision.LIMITED);
  }

  @Test
  void passesTheWindowToTheCounter() {
    RecordingCounter counter = new RecordingCounter();
    RedisLimiter limiter = new RedisLimiter(counter, 1, WINDOW, FailureMode.FAIL_CLOSED);

    limiter.acquire("k");

    assertThat(counter.windows).containsEntry("k", WINDOW);
  }

  @Test
  void failsClosedWhenTheStoreIsUnavailable() {
    RedisLimiter limiter =
        new RedisLimiter(new FailingCounter(), 1, WINDOW, FailureMode.FAIL_CLOSED);

    assertThat(limiter.acquire("k")).isEqualTo(SlidingWindowLimiter.Decision.UNAVAILABLE);
  }

  @Test
  void failsOpenWhenTheStoreIsUnavailableAndTheCallerOptedIn() {
    RedisLimiter limiter = new RedisLimiter(new FailingCounter(), 1, WINDOW, FailureMode.FAIL_OPEN);

    assertThat(limiter.acquire("k")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
  }

  @Test
  void exposesItsAccounting() {
    RedisLimiter limiter = new RedisLimiter(new FakeCounter(), 300, WINDOW, FailureMode.FAIL_OPEN);

    assertThat(limiter.limit()).isEqualTo(300);
    assertThat(limiter.window()).isEqualTo(WINDOW);
    assertThat(limiter.failureMode()).isEqualTo(FailureMode.FAIL_OPEN);
  }

  @Test
  void theLuaScriptIsTheSingleCanonicalIncrementAndExpireBody() {
    assertThat(RedisLimiter.INCREMENT_SCRIPT)
        .isEqualTo(
            "local current = redis.call('INCR', KEYS[1]) "
                + "if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
                + "return current");
    // ARGV[1] is the window: the expiry is only set on creation, so a burst cannot extend it.
    assertThat(RedisLimiter.INCREMENT_SCRIPT).contains("EXPIRE").contains("ARGV[1]");
  }

  @Test
  void rejectsAnInvalidConfiguration() {
    FakeCounter counter = new FakeCounter();

    assertThatThrownBy(() -> new RedisLimiter(null, 1, WINDOW, FailureMode.FAIL_CLOSED))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new RedisLimiter(counter, 0, WINDOW, FailureMode.FAIL_CLOSED))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("limit");
    assertThatThrownBy(() -> new RedisLimiter(counter, 1, Duration.ZERO, FailureMode.FAIL_CLOSED))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("window");
    assertThatThrownBy(() -> new RedisLimiter(counter, 1, null, FailureMode.FAIL_CLOSED))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RedisLimiter(counter, 1, WINDOW, null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(
            () -> new RedisLimiter(counter, 1, WINDOW, FailureMode.FAIL_CLOSED).acquire(null))
        .isInstanceOf(NullPointerException.class);
  }

  private static final class FakeCounter implements WindowCounter {

    private final Map<String, AtomicInteger> counters = new HashMap<>();
    private final AtomicInteger increments = new AtomicInteger();

    @Override
    public long incrementAndGet(String key, Duration window) {
      increments.incrementAndGet();
      return counters.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
    }
  }

  private static final class RecordingCounter implements WindowCounter {

    private final Map<String, Duration> windows = new HashMap<>();

    @Override
    public long incrementAndGet(String key, Duration window) {
      windows.put(key, window);
      return 1L;
    }
  }

  private static final class FailingCounter implements WindowCounter {

    @Override
    public long incrementAndGet(String key, Duration window) {
      throw new IllegalStateException("Redis is unreachable");
    }
  }
}
