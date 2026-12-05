package com.awap.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RetryPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

  private static RetryPolicy notificationShape() {
    return RetryPolicy.exact(
        3, List.of(Duration.ofMillis(1_000), Duration.ofMillis(5_000), Duration.ofMillis(25_000)));
  }

  @Test
  void returnsTheConfiguredSequenceForAttemptsOneToFive() {
    RetryPolicy policy = notificationShape();

    assertThat(policy.nextDelay(1)).isEqualTo(Duration.ofSeconds(1));
    assertThat(policy.nextDelay(2)).isEqualTo(Duration.ofSeconds(5));
    assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(25));
    // Attempts beyond the configured list reuse the longest delay instead of failing.
    assertThat(policy.nextDelay(4)).isEqualTo(Duration.ofSeconds(25));
    assertThat(policy.nextDelay(5)).isEqualTo(Duration.ofSeconds(25));
  }

  @Test
  void clampsAttemptsBelowOneToTheFirstDelay() {
    RetryPolicy policy = notificationShape();

    assertThat(policy.nextDelay(0)).isEqualTo(Duration.ofSeconds(1));
    assertThat(policy.nextDelay(-7)).isEqualTo(Duration.ofSeconds(1));
  }

  @Test
  void jitterStaysWithinTheConfiguredRatio() {
    RetryPolicy policy = RetryPolicy.of(5, List.of(Duration.ofSeconds(10)), 0.2d, Duration.ZERO);

    assertThat(policy.nextDelay(1, -1.0d)).isEqualTo(Duration.ofMillis(8_000));
    assertThat(policy.nextDelay(1, 0.0d)).isEqualTo(Duration.ofMillis(10_000));
    assertThat(policy.nextDelay(1, 1.0d)).isEqualTo(Duration.ofMillis(12_000));
    assertThat(policy.nextDelay(1, 0.5d)).isEqualTo(Duration.ofMillis(11_000));
  }

  @Test
  void positiveOnlyRollReproducesTheWebhookJitterShape() {
    RetryPolicy policy = RetryPolicy.of(5, List.of(Duration.ofSeconds(1)), 0.2d, Duration.ZERO);

    // Webhook deliveries passed Math.random() (0..1), which never shortened a delay.
    assertThat(policy.nextDelay(1, 0.0d)).isEqualTo(Duration.ofSeconds(1));
    assertThat(policy.nextDelay(1, 0.999d))
        .isBetween(Duration.ofSeconds(1), Duration.ofMillis(1_200));
  }

  @Test
  void jitterNeverGoesBelowOneMillisecond() {
    RetryPolicy policy = RetryPolicy.of(1, List.of(Duration.ofMillis(1)), 1.0d, Duration.ZERO);

    assertThat(policy.nextDelay(1, -1.0d)).isEqualTo(Duration.ofMillis(1));
  }

  @ParameterizedTest
  @ValueSource(doubles = {-1.01d, 1.01d, Double.NaN})
  void rejectsRollsOutsideTheUnitRange(double roll) {
    RetryPolicy policy = notificationShape();

    assertThatThrownBy(() -> policy.nextDelay(1, roll))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("roll");
  }

  @Test
  void shouldRetryFollowsTheAttemptBudget() {
    RetryPolicy policy = notificationShape();

    assertThat(policy.hasAttemptsLeft(0)).isTrue();
    assertThat(policy.hasAttemptsLeft(2)).isTrue();
    assertThat(policy.hasAttemptsLeft(3)).isFalse();
    assertThat(policy.isExhausted(3)).isTrue();
    assertThat(policy.isExhausted(2)).isFalse();
    assertThat(policy.shouldRetry(2, true)).isTrue();
    assertThat(policy.shouldRetry(2, false)).isFalse();
    assertThat(policy.shouldRetry(3, true)).isFalse();
  }

  @Test
  void retryBudgetVocabularyMatchesTheNotificationPolicy() {
    RetryPolicy policy = notificationShape();

    // Notification maxAttempts counts retries after the initial delivery.
    assertThat(policy.shouldRetryAfterFailures(1)).isTrue();
    assertThat(policy.shouldRetryAfterFailures(3)).isTrue();
    assertThat(policy.shouldRetryAfterFailures(4)).isFalse();
  }

  @Test
  void linearFactoryProducesTheSagaSequence() {
    RetryPolicy policy = RetryPolicy.linear(Duration.ofSeconds(1), 1.0d, 3);

    assertThat(policy.delays())
        .containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1));
    assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(1));
    assertThat(policy.jitterRatio()).isZero();
  }

  @Test
  void linearFactoryGrowsGeometricallyWithAFactor() {
    RetryPolicy policy = RetryPolicy.linear(Duration.ofMillis(500), 2.0d, 4);

    assertThat(policy.delays())
        .containsExactly(
            Duration.ofMillis(500),
            Duration.ofMillis(1_000),
            Duration.ofMillis(2_000),
            Duration.ofMillis(4_000));
  }

  @Test
  void fixedFactoryIsLinearWithFactorOne() {
    assertThat(RetryPolicy.fixed(Duration.ofMillis(1_000), 3).delays())
        .isEqualTo(RetryPolicy.linear(Duration.ofMillis(1_000), 1.0d, 3).delays());
  }

  @Test
  void parsesCommaSeparatedMillisecondsAndIgnoresBlankEntries() {
    RetryPolicy policy = RetryPolicy.fromCommaSeparated(" 1000, 5000 ,, 25000, ", 3);

    assertThat(policy.delays())
        .containsExactly(
            Duration.ofMillis(1_000), Duration.ofMillis(5_000), Duration.ofMillis(25_000));
    assertThat(policy.maxAttempts()).isEqualTo(3);
  }

  @Test
  void rejectsABlankOrNonNumericCommaSeparatedSpec() {
    assertThatThrownBy(() -> RetryPolicy.fromCommaSeparated("   ", 3))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.fromCommaSeparated(null, 3))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.fromCommaSeparated(",", 3))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.fromCommaSeparated("1s,2s", 3))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("comma-separated");
  }

  @Test
  void rejectsAnInvalidConstruction() {
    assertThatThrownBy(() -> RetryPolicy.exact(0, List.of(Duration.ofSeconds(1))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxAttempts");
    assertThatThrownBy(() -> RetryPolicy.exact(3, List.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("delay");
    assertThatThrownBy(() -> RetryPolicy.exact(3, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.exact(3, List.of(Duration.ZERO)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("strictly positive");
    assertThatThrownBy(() -> RetryPolicy.exact(3, List.of(Duration.ofMillis(-5))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.of(3, List.of(Duration.ofSeconds(1)), -0.1d, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.of(3, List.of(Duration.ofSeconds(1)), 1.1d, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> RetryPolicy.of(3, List.of(Duration.ofSeconds(1)), 0.0d, Duration.ofMillis(-1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("lease");
  }

  @Test
  void rejectsANullElementInsideTheDelayList() {
    List<Duration> delays = java.util.Arrays.asList(Duration.ofSeconds(1), null);

    assertThatThrownBy(() -> RetryPolicy.exact(3, delays))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("null");
  }

  @Test
  void linearBackoffSaturatesInsteadOfOverflowing() {
    RetryPolicy policy = RetryPolicy.linear(Duration.ofMillis(Long.MAX_VALUE / 2), 3.0d, 3);

    assertThat(policy.delays()).hasSize(3);
    // The second step would overflow; the factory saturates instead of wrapping to a negative
    // delay, so every produced delay stays usable.
    assertThat(policy.delays().get(1)).isEqualTo(policy.delays().get(0));
    assertThat(policy.delays().get(2)).isEqualTo(policy.delays().get(0));
    assertThat(policy.delays()).allSatisfy(delay -> assertThat(delay.toMillis()).isPositive());
  }

  @Test
  void rejectsInvalidLinearParameters() {
    assertThatThrownBy(() -> RetryPolicy.linear(Duration.ZERO, 1.0d, 3))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.linear(Duration.ofSeconds(1), 0.5d, 3))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RetryPolicy.linear(Duration.ofSeconds(1), 1.0d, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nextAttemptAtIsBasedOnTheLaterOfNowAndTheLastAttempt() {
    RetryPolicy policy = notificationShape();

    assertThat(policy.nextAttemptAt(NOW, NOW.minusSeconds(30), 1)).isEqualTo(NOW.plusSeconds(1));
    Instant futureLastAttempt = NOW.plusSeconds(120);
    assertThat(policy.nextAttemptAt(NOW, futureLastAttempt, 2))
        .isEqualTo(futureLastAttempt.plusSeconds(5));
    assertThat(policy.nextAttemptAt(NOW, null, 3)).isEqualTo(NOW.plusSeconds(25));
  }

  @Test
  void nextAttemptAtAppliesTheJitterRoll() {
    RetryPolicy policy = RetryPolicy.of(3, List.of(Duration.ofSeconds(10)), 0.5d, Duration.ZERO);

    assertThat(policy.nextAttemptAt(NOW, NOW, 1, -1.0d)).isEqualTo(NOW.plusSeconds(5));
    assertThat(policy.nextAttemptAt(NOW, NOW, 1, 1.0d)).isEqualTo(NOW.plusSeconds(15));
  }

  @Test
  void leaseDeadlineUsesTheConfiguredLease() {
    RetryPolicy policy =
        RetryPolicy.of(3, List.of(Duration.ofSeconds(1)), 0.0d, Duration.ofSeconds(30));

    assertThat(policy.lease()).isEqualTo(Duration.ofSeconds(30));
    assertThat(policy.leaseDeadline(NOW)).isEqualTo(NOW.plusSeconds(30));
    assertThat(RetryPolicy.exact(3, List.of(Duration.ofSeconds(1))).lease())
        .isEqualTo(Duration.ZERO);
  }

  @Test
  void delaysAreImmutable() {
    RetryPolicy policy = RetryPolicy.exact(3, List.of(Duration.ofSeconds(1)));

    assertThatThrownBy(() -> policy.delays().add(Duration.ofSeconds(2)))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void rejectsNullArgumentsForTimeCalculation() {
    RetryPolicy policy = notificationShape();

    assertThatThrownBy(() -> policy.nextAttemptAt(null, NOW, 1))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> policy.leaseDeadline(null)).isInstanceOf(NullPointerException.class);
  }
}
