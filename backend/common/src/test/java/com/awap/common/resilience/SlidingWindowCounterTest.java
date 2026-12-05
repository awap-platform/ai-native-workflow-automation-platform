package com.awap.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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

class SlidingWindowCounterTest {

  private static final Duration WINDOW = Duration.ofSeconds(60);

  private static final class MutableClock extends Clock {

    private Instant now = Instant.parse("2026-12-05T10:00:00Z");

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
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
  void allowsUpToTheLimitInsideTheWindow() {
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, new MutableClock());

    assertThat(counter.tryAcquire("tenant", 2)).isTrue();
    assertThat(counter.tryAcquire("tenant", 2)).isTrue();
    assertThat(counter.tryAcquire("tenant", 2)).isFalse();
    assertThat(counter.count("tenant")).isEqualTo(2);
  }

  @Test
  void slidesInsteadOfResettingOnABucketBoundary() {
    MutableClock clock = new MutableClock();
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, clock);
    counter.tryAcquire("tenant", 2);
    clock.advance(Duration.ofSeconds(30));
    counter.tryAcquire("tenant", 2);
    assertThat(counter.tryAcquire("tenant", 2)).isFalse();

    // Only the first hit has left the window; one slot is available again.
    clock.advance(Duration.ofSeconds(31));
    assertThat(counter.count("tenant")).isEqualTo(1);
    assertThat(counter.tryAcquire("tenant", 2)).isTrue();
    assertThat(counter.tryAcquire("tenant", 2)).isFalse();
  }

  @Test
  void prunesExpiredHitsWhenTheNextAcquireArrives() {
    MutableClock clock = new MutableClock();
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, clock);
    counter.tryAcquire("tenant", 1);

    clock.advance(Duration.ofSeconds(61));

    assertThat(counter.tryAcquire("tenant", 1)).isTrue();
  }

  @Test
  void keepsAHitThatSitsExactlyOnTheCutoff() {
    MutableClock clock = new MutableClock();
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, clock);
    counter.tryAcquire("tenant", 1);

    clock.advance(WINDOW);
    // Exactly on the cutoff: retained, so the budget is still spent.
    assertThat(counter.count("tenant")).isEqualTo(1);
    assertThat(counter.tryAcquire("tenant", 1)).isFalse();

    clock.advance(Duration.ofMillis(1));
    assertThat(counter.count("tenant")).isZero();
    assertThat(counter.tryAcquire("tenant", 1)).isTrue();
  }

  @Test
  void keepsKeysIndependentAndReportsUnknownKeysAsEmpty() {
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, new MutableClock());

    assertThat(counter.tryAcquire("a", 1)).isTrue();
    assertThat(counter.tryAcquire("b", 1)).isTrue();
    assertThat(counter.tryAcquire("a", 1)).isFalse();
    assertThat(counter.count("missing")).isZero();
  }

  @Test
  void allowsExactlyNRequestsUnderConcurrency() throws Exception {
    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, new MutableClock());
    ExecutorService pool = Executors.newFixedThreadPool(16);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger allowed = new AtomicInteger();
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int index = 0; index < 100; index++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  if (counter.tryAcquire("tenant", 10)) {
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
  void exposesTheWindow() {
    assertThat(new SlidingWindowCounter(WINDOW, new MutableClock()).window()).isEqualTo(WINDOW);
  }

  @Test
  void rejectsAnInvalidConfiguration() {
    MutableClock clock = new MutableClock();

    assertThatThrownBy(() -> new SlidingWindowCounter(Duration.ZERO, clock))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("window");
    assertThatThrownBy(() -> new SlidingWindowCounter(null, clock))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SlidingWindowCounter(WINDOW, null))
        .isInstanceOf(NullPointerException.class);

    SlidingWindowCounter counter = new SlidingWindowCounter(WINDOW, clock);
    assertThatThrownBy(() -> counter.tryAcquire("k", 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("limit");
    assertThatThrownBy(() -> counter.tryAcquire(null, 1)).isInstanceOf(NullPointerException.class);
  }
}
