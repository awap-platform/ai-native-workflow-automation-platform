package com.awap.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LocalLimiterTest {

  private static final Duration WINDOW = Duration.ofSeconds(60);

  /** A clock that only moves when the test says so. */
  private static final class MutableClock extends Clock {

    private Instant now = Instant.parse("2026-12-05T10:00:00Z");

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }
  }

  @Test
  void allowsExactlyNRequestsPerWindow() {
    LocalLimiter limiter = new LocalLimiter(3, WINDOW, new MutableClock());

    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.LIMITED);
    assertThat(limiter.count("ip")).isEqualTo(4L);
  }

  @Test
  void mirrorsTheRedisWindowRollover() {
    MutableClock clock = new MutableClock();
    LocalLimiter limiter = new LocalLimiter(1, WINDOW, clock);

    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    clock.advance(Duration.ofSeconds(59));
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.LIMITED);
    clock.advance(Duration.ofSeconds(1));
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.count("ip")).isEqualTo(1L);
  }

  @Test
  void theWindowStartsAtTheFirstRequestAndIsNotExtendedByLaterOnes() {
    MutableClock clock = new MutableClock();
    LocalLimiter limiter = new LocalLimiter(2, WINDOW, clock);

    limiter.acquire("ip");
    clock.advance(Duration.ofSeconds(30));
    limiter.acquire("ip");
    clock.advance(Duration.ofSeconds(31));
    // 61s after the first request: the window has rolled even though the last request was 31s ago.
    assertThat(limiter.acquire("ip")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
  }

  @Test
  void keepsKeysIndependent() {
    LocalLimiter limiter = new LocalLimiter(1, WINDOW, new MutableClock());

    assertThat(limiter.acquire("a")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("b")).isEqualTo(SlidingWindowLimiter.Decision.ALLOWED);
    assertThat(limiter.acquire("a")).isEqualTo(SlidingWindowLimiter.Decision.LIMITED);
    assertThat(limiter.count("unknown")).isZero();
  }

  @Test
  void allowsExactlyNRequestsUnderConcurrency() throws Exception {
    LocalLimiter limiter = new LocalLimiter(10, WINDOW, new MutableClock());
    int threads = 100;
    ExecutorService pool = Executors.newFixedThreadPool(16);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger allowed = new AtomicInteger();
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int index = 0; index < threads; index++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  if (limiter.acquire("ip") == SlidingWindowLimiter.Decision.ALLOWED) {
                    allowed.incrementAndGet();
                  }
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(allowed).hasValue(10);
  }

  @Test
  void evictsExpiredKeysWhenTheBoundIsReached() {
    MutableClock clock = new MutableClock();
    LocalLimiter limiter = new LocalLimiter(1, WINDOW, clock);
    for (int index = 0; index < LocalLimiter.MAX_KEYS; index++) {
      limiter.acquire("key-" + index);
    }
    assertThat(limiter.trackedKeys()).isEqualTo(LocalLimiter.MAX_KEYS);

    clock.advance(WINDOW);
    limiter.acquire("fresh");

    assertThat(limiter.trackedKeys()).isEqualTo(1);
  }

  @Test
  void exposesItsAccounting() {
    LocalLimiter limiter = new LocalLimiter(300, WINDOW, new MutableClock());

    assertThat(limiter.limit()).isEqualTo(300);
    assertThat(limiter.window()).isEqualTo(WINDOW);
  }

  @Test
  void rejectsAnInvalidConfiguration() {
    MutableClock clock = new MutableClock();

    assertThatThrownBy(() -> new LocalLimiter(0, WINDOW, clock))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("limit");
    assertThatThrownBy(() -> new LocalLimiter(1, Duration.ZERO, clock))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("window");
    assertThatThrownBy(() -> new LocalLimiter(1, null, clock))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LocalLimiter(1, WINDOW, null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new LocalLimiter(1, WINDOW, clock).acquire(null))
        .isInstanceOf(NullPointerException.class);
  }
}
